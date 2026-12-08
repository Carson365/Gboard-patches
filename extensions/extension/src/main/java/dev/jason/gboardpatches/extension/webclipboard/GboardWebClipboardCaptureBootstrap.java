package dev.jason.gboardpatches.extension.webclipboard;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.ContentProvider;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.content.SharedPreferences;
import android.inputmethodservice.InputMethodService;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.Window;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class GboardWebClipboardCaptureBootstrap {
    private static final String TAG = "GboardWebClipboard";
    private static final long DUPLICATE_SUPPRESSION_WINDOW_MS = 1_000L;
    private static final long IMAGE_DUPLICATE_SUPPRESSION_WINDOW_MS = 5_000L;
    private static final long INSERT_RECENCY_WINDOW_MS = 60_000L;
    private static final String SELF_INCOMING_URI_SEGMENT =
            "/clipboard_image/" + ClipboardSyncService.INCOMING_IMAGE_PREFIX;
    private static final int PORTAL_PROOF_ATTEMPTS = 3;
    private static final long PORTAL_PROOF_RETRY_DELAY_MS = 150L;
    private static final Object LISTENER_LOCK = new Object();
    private static final ExecutorService LOOPBACK_DISPATCH_EXECUTOR =
            Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "GboardWebClipboardLoopbackIngress");
                thread.setDaemon(true);
                return thread;
            });
    /** Recent clip id→text so delete/update can resolve text without re-querying the provider. */
    private static final Map<Long, String> CLIP_TEXT_BY_ID = new ConcurrentHashMap<>();
    /**
     * Clip ids already captured by {@link #beforeClipboardClipsDeleted} so the provider delete
     * hook does not double-push hub deletes for the same UI action.
     */
    private static final Map<Long, Long> DELETE_CAPTURED_IDS = new ConcurrentHashMap<>();
    private static final long DELETE_CAPTURED_TTL_MS = 5_000L;
    private static final String GBOARD_CLIPBOARD_DB = "gboard_clipboard.db";

    private static volatile Context installedContext;
    private static volatile ClipboardManager installedClipboardManager;
    private static volatile ClipboardManager.OnPrimaryClipChangedListener installedListener;
    private static final int WINDOW_HOOK_MAX_ATTEMPTS = 6;
    private static final long WINDOW_HOOK_RETRY_DELAY_MS = 350L;

    private static volatile String lastDispatchedHash;
    private static volatile long lastDispatchedElapsedMs;
    private static volatile String lastBackfillMarker = "";
    private static volatile int hookedImeIdentityHash;

    private GboardWebClipboardCaptureBootstrap() {
    }

    public static void afterLatinImeOnCreate(Object receiver) {
        try {
            if (!(receiver instanceof Context context)) {
                return;
            }
            ensureClipboardListenerInstalled(context);
            U32HubSyncClient.startSseIfEnabled(context);
            U32HubSyncClient.pullSinceIfNeededAsync(context, false);
            if (receiver instanceof InputMethodService imeService) {
                attachForegroundSyncObserver(imeService, context);
            }
        } catch (Throwable throwable) {
            logWarn("Failed to install Web Clipboard capture bootstrap", throwable);
        }
    }

    private static void attachForegroundSyncObserver(
            InputMethodService imeService, Context context) {
        Context appContext = context.getApplicationContext() != null
                ? context.getApplicationContext()
                : context;
        int imeHash = System.identityHashCode(imeService);
        if (hookedImeIdentityHash == imeHash) {
            return;
        }
        hookedImeIdentityHash = imeHash;
        Handler mainHandler = new Handler(Looper.getMainLooper());
        scheduleWindowObserverAttach(imeService, appContext, mainHandler, 0);
    }

    private static void scheduleWindowObserverAttach(
            InputMethodService imeService, Context appContext, Handler mainHandler, int attempt) {
        try {
            if (tryAttachWindowLayoutObserver(imeService, appContext)
                    || attempt >= WINDOW_HOOK_MAX_ATTEMPTS) {
                return;
            }
            mainHandler.postDelayed(
                    () -> scheduleWindowObserverAttach(
                            imeService, appContext, mainHandler, attempt + 1),
                    WINDOW_HOOK_RETRY_DELAY_MS);
        } catch (Throwable ignored) {
            // Best effort.
        }
    }

    private static boolean tryAttachWindowLayoutObserver(
            InputMethodService imeService, Context appContext) {
        try {
            if (imeService.getWindow() == null) {
                return false;
            }
            Window window = imeService.getWindow().getWindow();
            if (window == null) {
                return false;
            }
            View decorView = window.getDecorView();
            if (decorView == null) {
                return false;
            }
            final boolean[] wasVisible = { decorView.getWindowVisibility() == View.VISIBLE };
            ViewTreeObserver observer = decorView.getViewTreeObserver();
            if (observer == null || !observer.isAlive()) {
                return false;
            }
            observer.addOnGlobalLayoutListener(() -> {
                try {
                    boolean isVisible = decorView.getWindowVisibility() == View.VISIBLE;
                    if (isVisible && !wasVisible[0]) {
                        wasVisible[0] = true;
                        ClipboardManager cm = appContext.getSystemService(ClipboardManager.class);
                        U32HubSyncClient.startSseIfEnabled(appContext);
                        U32HubSyncClient.syncOnKeyboardOpenAsync(
                                appContext, () -> backfillPrimaryClipOnOpen(appContext, cm));
                    } else if (!isVisible) {
                        wasVisible[0] = false;
                    }
                } catch (Throwable ignored) {
                    // Best effort.
                }
            });
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void backfillPrimaryClipOnOpen(Context context, ClipboardManager cm) {
        if (context == null || cm == null || !U32HubSyncClient.isConfigured(context)) {
            return;
        }
        try {
            ClipData clipData = currentClipboardData(cm);
            if (clipData == null
                    || isWebClipboardEcho(clipData)
                    || U32HubSyncClient.shouldSkipClip(context, clipData)) {
                return;
            }
            long clipTs = resolveClipTimestamp(clipData);
            Uri imageUri = extractImageClipUri(context, clipData);
            if (imageUri != null) {
                String marker = imageUri.toString() + ":" + clipTs;
                if (marker.equals(lastBackfillMarker)) {
                    return;
                }
                lastBackfillMarker = marker;
                pushImageUriToHubIfValid(context, imageUri, resolveImageClipMimeType(context, clipData, imageUri));
                return;
            }
            CharSequence text = currentClipboardText(context, clipData);
            if (text == null) {
                return;
            }
            String normalizedText = text.toString();
            if (normalizedText.isEmpty()) {
                return;
            }
            String sha = sha256Hex(normalizedText);
            String marker = sha + ":" + clipTs;
            if (marker.equals(lastBackfillMarker) || sha.equals(U32HubSyncClient.getLastSyncedSha())) {
                lastBackfillMarker = marker;
                return;
            }
            lastBackfillMarker = marker;
            U32HubSyncClient.pushTextAsync(context, normalizedText);
        } catch (Throwable ignored) {
            // Best effort.
        }
    }

    private static long resolveClipTimestamp(ClipData clipData) {
        if (clipData == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return 0L;
        }
        try {
            ClipDescription desc = clipData.getDescription();
            return desc != null ? desc.getTimestamp() : 0L;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    public static void afterClipboardProviderInsert(Object providerObj, Object valuesObj) {
        try {
            if (!(providerObj instanceof ContentProvider provider)
                    || !(valuesObj instanceof ContentValues values)) {
                return;
            }
            Context context = provider.getContext();
            if (context == null) {
                return;
            }
            Context appCtx = context.getApplicationContext() != null
                    ? context.getApplicationContext()
                    : context;
            String uriString = values.getAsString("uri");
            if (uriString != null && uriString.contains(SELF_INCOMING_URI_SEGMENT)) {
                return;
            }
            Integer entityTypeVal = values.getAsInteger("entity_type");
            if (entityTypeVal != null && entityTypeVal != 0) {
                // Gboard entity chips (link/phone/etc.) — not independent clipboard history.
                return;
            }
            Integer sensitiveVal = values.getAsInteger("sensitive");
            boolean isSensitive = sensitiveVal != null && sensitiveVal != 0;
            String text = values.getAsString("text");
            rememberClipIdText(values.getAsLong("_id"), text);
            if (text != null && !text.isEmpty()) {
                if (!isSensitive || U32HubSyncClient.isSensitiveSyncAllowed(appCtx)) {
                    String replaced = U32HubSyncClient.consumePendingDeletedTextForEdit(text);
                    if (replaced != null) {
                        U32HubSyncClient.pushEditAsync(appCtx, replaced, text);
                    } else {
                        U32HubSyncClient.pushTextAsync(appCtx, text);
                    }
                    U32HubSyncClient.pullSinceIfNeededAsync(appCtx, false);
                }
                return;
            }
            if (uriString == null || uriString.isBlank()) {
                return;
            }
            Long timestamp = values.getAsLong("timestamp");
            if (timestamp != null && timestamp > 0L
                    && Math.abs(System.currentTimeMillis() - timestamp) > INSERT_RECENCY_WINDOW_MS) {
                return;
            }
            Context appContext = context.getApplicationContext() != null
                    ? context.getApplicationContext()
                    : context;
            LOOPBACK_DISPATCH_EXECUTOR.execute(
                    () -> dispatchImageUriLoopbackIngress(appContext, uriString));
        } catch (Throwable throwable) {
            logWarn("Failed to capture clipboard provider insert", throwable);
        }
    }

    public static void beforeClipboardProviderUpdate(
            Object providerObj,
            Uri uri,
            ContentValues values,
            String selection,
            String[] selectionArgs) {
        try {
            if (!(providerObj instanceof ContentProvider provider) || values == null || uri == null) {
                return;
            }
            Context context = provider.getContext();
            if (context == null) {
                return;
            }
            Context appCtx = context.getApplicationContext() != null
                    ? context.getApplicationContext()
                    : context;
            if (!U32HubSyncClient.isConfigured(appCtx)) {
                return;
            }
            String newText = values.getAsString("text");
            if (newText == null || newText.isEmpty()
                    || U32HubSyncClient.shouldSuppressLocalUpdate(newText)) {
                return;
            }
            Integer sensitiveVal = values.getAsInteger("sensitive");
            boolean isSensitive = sensitiveVal != null && sensitiveVal != 0;
            if (isSensitive && !U32HubSyncClient.isSensitiveSyncAllowed(appCtx)) {
                return;
            }
            String oldText = queryExistingTextForUpdate(
                    provider, appCtx, uri, selection, selectionArgs);
            if (oldText == null || oldText.isEmpty()) {
                return;
            }
            if (oldText.equals(newText)) {
                return;
            }
            rememberClipIdText(resolveClipId(uri, selection, selectionArgs), newText);
            U32HubSyncClient.pushEditAsync(appCtx, oldText, newText);
            syncPrimaryClipboardIfMatchingOldText(appCtx, oldText, newText);
        } catch (Throwable throwable) {
            logWarn("Failed to capture clipboard provider update", throwable);
        }
    }

    /**
     * Official Gboard UI/prune delete path ({@code fqr.h(Context, List)}). Resolves clip text
     * <em>before</em> {@code ContentResolver.delete} runs, so we are not stuck querying from
     * inside {@code ContentProvider.delete}.
     */
    public static void beforeClipboardClipsDeleted(Object contextObj, Object idsObj) {
        try {
            if (!(contextObj instanceof Context context) || !(idsObj instanceof List<?> ids)) {
                return;
            }
            Context appCtx = context.getApplicationContext() != null
                    ? context.getApplicationContext()
                    : context;
            if (!U32HubSyncClient.isConfigured(appCtx) || ids.isEmpty()) {
                return;
            }
            List<String> texts = new ArrayList<>();
            long now = SystemClock.elapsedRealtime();
            for (Object rawId : ids) {
                Long id = coerceClipId(rawId);
                if (id == null) {
                    continue;
                }
                String text = resolveTextByClipId(appCtx, id);
                DELETE_CAPTURED_IDS.put(id, now);
                CLIP_TEXT_BY_ID.remove(id);
                if (text == null || text.isEmpty()
                        || U32HubSyncClient.shouldSuppressLocalDelete(text)) {
                    continue;
                }
                texts.add(text);
            }
            pruneDeleteCapturedIds(now);
            if (texts.isEmpty()) {
                return;
            }
            if (texts.size() == 1) {
                U32HubSyncClient.scheduleDeleteIfNotEditedAsync(appCtx, texts.get(0));
                return;
            }
            for (String text : texts) {
                U32HubSyncClient.pushDeleteAsync(appCtx, text);
            }
        } catch (Throwable throwable) {
            logWarn("Failed to capture clipboard clips deleted", throwable);
        }
    }

    public static void beforeClipboardProviderDelete(
            Object providerObj,
            Uri uri,
            String selection,
            String[] selectionArgs) {
        try {
            if (!(providerObj instanceof ContentProvider provider) || uri == null) {
                return;
            }
            Context context = provider.getContext();
            if (context == null) {
                return;
            }
            Context appCtx = context.getApplicationContext() != null
                    ? context.getApplicationContext()
                    : context;
            if (!U32HubSyncClient.isConfigured(appCtx)) {
                return;
            }
            Long deletedId = resolveClipId(uri, selection, selectionArgs);
            if (deletedId != null && wasDeleteCaptured(deletedId)) {
                CLIP_TEXT_BY_ID.remove(deletedId);
                return;
            }
            List<String> texts = queryExistingTextsForDelete(
                    provider, appCtx, uri, selection, selectionArgs);
            if (texts.size() == 1) {
                String only = texts.get(0);
                if (only != null && !only.isEmpty()
                        && !U32HubSyncClient.shouldSuppressLocalDelete(only)) {
                    // May be a replace-edit; delay hub delete briefly for a related insert.
                    U32HubSyncClient.scheduleDeleteIfNotEditedAsync(appCtx, only);
                }
                if (deletedId != null) {
                    CLIP_TEXT_BY_ID.remove(deletedId);
                }
                return;
            }
            for (String text : texts) {
                if (text == null || text.isEmpty()
                        || U32HubSyncClient.shouldSuppressLocalDelete(text)) {
                    continue;
                }
                U32HubSyncClient.pushDeleteAsync(appCtx, text);
            }
            if (deletedId != null) {
                CLIP_TEXT_BY_ID.remove(deletedId);
            }
        } catch (Throwable throwable) {
            logWarn("Failed to capture clipboard provider delete", throwable);
        }
    }

    private static String queryExistingTextForUpdate(
            ContentProvider provider,
            Context appCtx,
            Uri uri,
            String selection,
            String[] selectionArgs) {
        List<String> texts = queryExistingTexts(provider, appCtx, uri, selection, selectionArgs);
        return texts.isEmpty() ? null : texts.get(0);
    }

    private static List<String> queryExistingTextsForDelete(
            ContentProvider provider,
            Context appCtx,
            Uri uri,
            String selection,
            String[] selectionArgs) {
        return queryExistingTexts(provider, appCtx, uri, selection, selectionArgs);
    }

    /** Clears the in-memory id→text cache (unit tests only). */
    public static void clearClipTextCacheForTests() {
        CLIP_TEXT_BY_ID.clear();
        DELETE_CAPTURED_IDS.clear();
    }

    private static Long coerceClipId(Object rawId) {
        if (rawId instanceof Long) {
            return (Long) rawId;
        }
        if (rawId instanceof Number) {
            return ((Number) rawId).longValue();
        }
        if (rawId instanceof String) {
            try {
                return Long.parseLong((String) rawId);
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static boolean wasDeleteCaptured(long id) {
        Long at = DELETE_CAPTURED_IDS.get(id);
        if (at == null) {
            return false;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - at > DELETE_CAPTURED_TTL_MS) {
            DELETE_CAPTURED_IDS.remove(id);
            return false;
        }
        return true;
    }

    private static void pruneDeleteCapturedIds(long now) {
        for (Map.Entry<Long, Long> entry : DELETE_CAPTURED_IDS.entrySet()) {
            if (now - entry.getValue() > DELETE_CAPTURED_TTL_MS) {
                DELETE_CAPTURED_IDS.remove(entry.getKey());
            }
        }
    }

    private static String resolveTextByClipId(Context appCtx, long id) {
        String cached = CLIP_TEXT_BY_ID.get(id);
        if (cached != null && !cached.isEmpty()) {
            return cached;
        }
        Uri collectionUri = clipboardCollectionUri(appCtx);
        try (Cursor cursor = appCtx.getContentResolver().query(
                collectionUri,
                new String[]{"text"},
                "_id = ?",
                new String[]{Long.toString(id)},
                null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex("text");
                if (idx >= 0) {
                    String value = cursor.getString(idx);
                    if (value != null && !value.isEmpty()) {
                        rememberClipIdText(id, value);
                        return value;
                    }
                }
            }
        } catch (Throwable ignored) {
            // Fall through to SQLite.
        }
        List<String> fromDb = new ArrayList<>();
        collectTextsFromClipboardDb(
                appCtx, fromDb, "_id = ?", new String[]{Long.toString(id)});
        if (!fromDb.isEmpty()) {
            rememberClipIdText(id, fromDb.get(0));
            return fromDb.get(0);
        }
        return null;
    }

    private static List<String> queryExistingTexts(
            ContentProvider provider,
            Context appCtx,
            Uri uri,
            String selection,
            String[] selectionArgs) {
        List<String> texts = new ArrayList<>();
        try {
            Long rowIdFromUri = parseRowIdFromUri(uri);
            Long rowIdFromSelection = parseRowIdFromSelection(selection, selectionArgs);
            Long cacheId = rowIdFromUri != null ? rowIdFromUri : rowIdFromSelection;
            if (cacheId != null) {
                String cached = CLIP_TEXT_BY_ID.get(cacheId);
                if (cached != null && !cached.isEmpty()) {
                    texts.add(cached);
                    return texts;
                }
            }

            Uri collectionUri = clipboardCollectionUri(appCtx);

            // Prefer the row URI when present; never concatenate selection onto "_id = N".
            // Prefer readonly SQLite before in-provider query — ContentResolver.query from inside
            // a provider method can deadlock, and provider.query is often empty mid-mutation.
            if (rowIdFromUri != null) {
                collectTextsFromClipboardDb(
                        appCtx, texts, "_id = ?", new String[]{Long.toString(rowIdFromUri)});
                if (!texts.isEmpty()) {
                    rememberClipIdText(rowIdFromUri, texts.get(0));
                    return texts;
                }
                collectTexts(texts, queryProvider(
                        provider, uri, new String[]{"text"}, null, null));
                if (!texts.isEmpty()) {
                    rememberClipIdText(rowIdFromUri, texts.get(0));
                    return texts;
                }
                collectTexts(texts, queryProvider(
                        provider,
                        collectionUri,
                        new String[]{"text"},
                        "_id = ?",
                        new String[]{Long.toString(rowIdFromUri)}));
                if (!texts.isEmpty()) {
                    rememberClipIdText(rowIdFromUri, texts.get(0));
                }
                return texts;
            }

            // Official Gboard delete: collection URI + "_id = ?" (no row id in the URI).
            if (selection != null && selectionArgs != null && selectionArgs.length > 0) {
                Uri queryUri = uri.getPath() != null && uri.getPath().contains("clips")
                        ? uri
                        : collectionUri;
                collectTexts(texts, queryProvider(
                        provider, queryUri, new String[]{"text"}, selection, selectionArgs));
                if (texts.isEmpty() && queryUri != collectionUri) {
                    collectTexts(texts, queryProvider(
                            provider,
                            collectionUri,
                            new String[]{"text"},
                            selection,
                            selectionArgs));
                }
                if (texts.isEmpty()) {
                    collectTextsFromClipboardDb(appCtx, texts, selection, selectionArgs);
                }
                if (!texts.isEmpty() && rowIdFromSelection != null) {
                    rememberClipIdText(rowIdFromSelection, texts.get(0));
                }
                return texts;
            }

            Uri queryUri = uri.getPath() != null && uri.getPath().contains("clips")
                    ? uri
                    : collectionUri;
            collectTexts(texts, queryProvider(
                    provider, queryUri, new String[]{"text"}, null, null));
        } catch (Throwable ignored) {
            // Best effort.
        }
        return texts;
    }

    private static Uri clipboardCollectionUri(Context appCtx) {
        return new Uri.Builder()
                .scheme("content")
                .authority(appCtx.getPackageName() + ".clipboard_content")
                .path("clips")
                .build();
    }

    private static Cursor queryProvider(
            ContentProvider provider,
            Uri uri,
            String[] projection,
            String selection,
            String[] selectionArgs) {
        try {
            return provider.query(uri, projection, selection, selectionArgs, null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void collectTextsFromClipboardDb(
            Context appCtx,
            List<String> texts,
            String selection,
            String[] selectionArgs) {
        if (appCtx == null || texts == null) {
            return;
        }
        File dbFile;
        try {
            dbFile = appCtx.getDatabasePath(GBOARD_CLIPBOARD_DB);
        } catch (Throwable ignored) {
            return;
        }
        if (dbFile == null || !dbFile.exists()) {
            return;
        }
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(
                    dbFile.getAbsolutePath(),
                    null,
                    SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
            try (Cursor cursor = db.query(
                    "clips",
                    new String[]{"text"},
                    selection,
                    selectionArgs,
                    null,
                    null,
                    null)) {
                collectTexts(texts, cursor);
            }
        } catch (Throwable ignored) {
            // Best effort — stock schema/path may differ on exotic forks.
        } finally {
            if (db != null) {
                try {
                    db.close();
                } catch (Throwable ignored) {
                    // Best effort.
                }
            }
        }
    }

    private static void rememberClipIdText(Long id, String text) {
        if (id == null || id < 0L || text == null || text.isEmpty()) {
            return;
        }
        CLIP_TEXT_BY_ID.put(id, text);
    }

    private static Long resolveClipId(Uri uri, String selection, String[] selectionArgs) {
        Long fromUri = parseRowIdFromUri(uri);
        return fromUri != null ? fromUri : parseRowIdFromSelection(selection, selectionArgs);
    }

    private static Long parseRowIdFromUri(Uri uri) {
        if (uri == null) {
            return null;
        }
        try {
            long rowId = ContentUris.parseId(uri);
            return rowId >= 0L ? rowId : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Long parseRowIdFromSelection(String selection, String[] selectionArgs) {
        if (selection == null
                || selectionArgs == null
                || selectionArgs.length != 1
                || !selection.replace(" ", "").toLowerCase(Locale.US).contains("_id=?")) {
            return null;
        }
        try {
            return Long.parseLong(selectionArgs[0]);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void collectTexts(List<String> texts, Cursor cursor) {
        if (cursor == null) {
            return;
        }
        try (Cursor owned = cursor) {
            int idx = owned.getColumnIndex("text");
            if (idx < 0) {
                return;
            }
            while (owned.moveToNext()) {
                String value = owned.getString(idx);
                if (value != null && !value.isEmpty()) {
                    texts.add(value);
                }
            }
        } catch (Throwable ignored) {
            // Best effort.
        }
    }

    private static void syncPrimaryClipboardIfMatchingOldText(
            Context appCtx, String oldText, String newText) {
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                ClipboardManager cm = appCtx.getSystemService(ClipboardManager.class);
                if (cm == null) {
                    return;
                }
                ClipData clipData = currentClipboardData(cm);
                CharSequence cur = currentClipboardText(appCtx, clipData);
                if (cur != null && oldText.equals(cur.toString())) {
                    U32HubSyncClient.markPrimaryClipUpdate(newText);
                    cm.setPrimaryClip(ClipData.newPlainText(
                            ClipboardSyncIngressContract.WEB_CLIPBOARD_LABEL, newText));
                }
            } catch (Throwable ignored) {
                // Best effort.
            }
        });
    }

    private static void ensureClipboardListenerInstalled(Context context) {
        Context appContext = context.getApplicationContext() != null
                ? context.getApplicationContext()
                : context;
        synchronized (LISTENER_LOCK) {
            if (installedContext == appContext && installedListener != null) {
                return;
            }

            if (installedClipboardManager != null && installedListener != null) {
                try {
                    installedClipboardManager.removePrimaryClipChangedListener(installedListener);
                } catch (Throwable ignored) {
                    // Best effort.
                }
            }

            ClipboardManager clipboardManager = appContext.getSystemService(ClipboardManager.class);
            if (clipboardManager == null) {
                return;
            }

            ClipboardManager.OnPrimaryClipChangedListener listener =
                    () -> dispatchClipboardEvent(appContext, clipboardManager);
            clipboardManager.addPrimaryClipChangedListener(listener);
            installedContext = appContext;
            installedClipboardManager = clipboardManager;
            installedListener = listener;
        }
    }

    private static void dispatchClipboardEvent(Context context, ClipboardManager clipboardManager) {
        if (context == null || clipboardManager == null) {
            return;
        }
        try {
            LOOPBACK_DISPATCH_EXECUTOR.execute(
                    () -> dispatchLoopbackIngress(context, clipboardManager));
        } catch (Throwable ignored) {
            // Best effort.
        }
    }

    private static void dispatchLoopbackIngress(Context context,
            ClipboardManager clipboardManager) {
        try {
            ClipData clipData = currentClipboardData(clipboardManager);
            if (clipData == null || isWebClipboardEcho(clipData) || U32HubSyncClient.shouldSkipClip(context, clipData)) {
                return;
            }
            Uri imageUri = extractImageClipUri(context, clipData);
            if (imageUri != null) {
                lastBackfillMarker = imageUri.toString() + ":" + resolveClipTimestamp(clipData);
                String declaredMime = resolveImageClipMimeType(context, clipData, imageUri);
                ResolvedImagePayload payload = readAndDetectImagePayload(context, imageUri, declaredMime);
                if (payload == null) {
                    return;
                }
                U32HubSyncClient.pushImageAsync(context, payload.bytes, payload.mime, payload.fileName);
                return;
            }
            CharSequence text = currentClipboardText(context, clipData);
            if (text == null) {
                return;
            }
            String normalizedText = text.toString();
            if (normalizedText.isEmpty()) {
                return;
            }

            lastBackfillMarker = sha256Hex(normalizedText) + ":" + resolveClipTimestamp(clipData);
            U32HubSyncClient.pushTextAsync(context, normalizedText);
        } catch (Throwable ignored) {
            // Best effort.
        }
    }

    private static void dispatchImageUriLoopbackIngress(Context context, String uriString) {
        try {
            if (context == null || uriString == null || uriString.isBlank()) {
                return;
            }
            if (!U32HubSyncClient.isConfigured(context)) {
                return;
            }
            Uri uri;
            try {
                uri = Uri.parse(uriString);
            } catch (Throwable ignored) {
                return;
            }
            if (uri == null || !"content".equalsIgnoreCase(uri.getScheme())) {
                return;
            }
            String declaredMime = null;
            try {
                declaredMime = context.getContentResolver().getType(uri);
            } catch (Throwable ignored) {
                // Fall back to magic-byte sniffing.
            }
            ResolvedImagePayload payload = readAndDetectImagePayload(context, uri, declaredMime);
            if (payload != null) {
                U32HubSyncClient.pushImageAsync(context, payload.bytes, payload.mime, payload.fileName);
            }
        } catch (Throwable ignored) {
            // Best effort.
        }
    }

    private static void pushImageUriToHubIfValid(Context context, Uri uri, String declaredMime) {
        ResolvedImagePayload payload = readAndDetectImagePayload(context, uri, declaredMime);
        if (payload != null) {
            U32HubSyncClient.pushImageAsync(context, payload.bytes, payload.mime, payload.fileName);
        }
    }

    private static ResolvedImagePayload readAndDetectImagePayload(
            Context context, Uri uri, String declaredMime) {
        if (context == null || uri == null) {
            return null;
        }
        byte[] imageBytes = readUriBytesBounded(
                context,
                uri,
                WebClipboardMediaStore.MAX_IMAGE_BYTES);
        if (imageBytes == null || imageBytes.length == 0) {
            return null;
        }
        String resolvedMime = WebClipboardMediaStore.detectMimeType(imageBytes, declaredMime);
        if (resolvedMime == null) {
            return null;
        }
        return new ResolvedImagePayload(imageBytes, resolvedMime, uri.getLastPathSegment());
    }

    private static void dispatchImagePayloadWithConfig(
            ResolvedImagePayload payload, RuntimeConfig config) {
        if (payload == null || config == null) {
            return;
        }
        String hash = WebClipboardMediaStore.sha256Hex(payload.bytes);
        long now = SystemClock.elapsedRealtime();
        if (hash.equals(lastDispatchedHash)
                && now - lastDispatchedElapsedMs <= IMAGE_DUPLICATE_SUPPRESSION_WINDOW_MS) {
            return;
        }
        try {
            boolean accepted = ClipboardSyncLoopbackIngressClient.submitPhoneClipboardImage(
                    payload.bytes,
                    payload.mime,
                    payload.fileName,
                    config.port,
                    config.loopbackIngressToken);
            if (accepted) {
                lastDispatchedHash = hash;
                lastDispatchedElapsedMs = SystemClock.elapsedRealtime();
            }
        } catch (Throwable ignored) {
            // Best effort.
        }
    }

    private static final class ResolvedImagePayload {
        final byte[] bytes;
        final String mime;
        final String fileName;

        ResolvedImagePayload(byte[] bytes, String mime, String fileName) {
            this.bytes = bytes;
            this.mime = mime;
            this.fileName = fileName;
        }
    }

    private static boolean isExpectedPortalWithRetry(RuntimeConfig runtimeConfig) {
        if (runtimeConfig == null) {
            return false;
        }
        for (int attempt = 1; attempt <= PORTAL_PROOF_ATTEMPTS; attempt++) {
            if (ClipboardSyncLoopbackIngressClient.isExpectedPortal(
                    runtimeConfig.port,
                    runtimeConfig.loopbackIngressToken)) {
                return true;
            }
            if (attempt < PORTAL_PROOF_ATTEMPTS) {
                sleepBeforePortalProofRetry();
            }
        }
        return false;
    }

    private static void sleepBeforePortalProofRetry() {
        try {
            Thread.sleep(PORTAL_PROOF_RETRY_DELAY_MS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static RuntimeLookup webClipboardRuntimeConfig(Context context) {
        try {
            SharedPreferences preferences = WebClipboardPreferences.preferences(context);
            if (!WebClipboardPreferences.isEnabled(preferences)) {
                return RuntimeLookup.unavailable();
            }
            String loopbackIngressToken =
                    WebClipboardPreferences.getLoopbackIngressToken(preferences);
            if (!ClipboardSyncLoopbackAuth.isUsableToken(loopbackIngressToken)) {
                return RuntimeLookup.unavailable();
            }
            return RuntimeLookup.available(new RuntimeConfig(
                    WebClipboardPreferences.readPort(preferences),
                    loopbackIngressToken));
        } catch (Throwable ignored) {
            return RuntimeLookup.unavailable();
        }
    }

    private static ClipData currentClipboardData(ClipboardManager clipboardManager) {
        try {
            if (!clipboardManager.hasPrimaryClip()) {
                return null;
            }
            return clipboardManager.getPrimaryClip();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isWebClipboardEcho(ClipData clipData) {
        try {
            ClipDescription description = clipData.getDescription();
            CharSequence label = description == null ? null : description.getLabel();
            return ClipboardSyncIngressContract.WEB_CLIPBOARD_LABEL.contentEquals(
                    label == null ? "" : label);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static CharSequence currentClipboardText(Context context, ClipData clipData) {
        try {
            if (clipData == null || clipData.getItemCount() <= 0) {
                return null;
            }
            return clipData.getItemAt(0).coerceToText(context);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Uri extractImageClipUri(Context context, ClipData clipData) {
        try {
            if (clipData == null || clipData.getItemCount() <= 0) {
                return null;
            }
            ClipData.Item item = clipData.getItemAt(0);
            Uri uri = item == null ? null : item.getUri();
            if (uri == null || !"content".equalsIgnoreCase(uri.getScheme())) {
                return null;
            }
            String mimeType = resolveImageClipMimeType(context, clipData, uri);
            return mimeType != null && mimeType.toLowerCase(Locale.US).startsWith("image/")
                    ? uri
                    : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String resolveImageClipMimeType(Context context, ClipData clipData, Uri uri) {
        try {
            ClipDescription description = clipData == null ? null : clipData.getDescription();
            if (description != null) {
                int count = description.getMimeTypeCount();
                for (int index = 0; index < count; index++) {
                    String mime = description.getMimeType(index);
                    if (mime != null && mime.toLowerCase(Locale.US).startsWith("image/")) {
                        return mime;
                    }
                }
            }
            if (context != null && uri != null) {
                String resolved = context.getContentResolver().getType(uri);
                if (resolved != null && resolved.toLowerCase(Locale.US).startsWith("image/")) {
                    return resolved;
                }
            }
        } catch (Throwable ignored) {
            // Best effort.
        }
        return null;
    }

    private static byte[] readUriBytesBounded(Context context, Uri uri, int maxBytes) {
        try (InputStream input = context.getContentResolver().openInputStream(uri)) {
            if (input == null) {
                return null;
            }
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[16_384];
            int total = 0;
            int read;
            while ((read = input.read(buffer)) >= 0) {
                total += read;
                if (total > maxBytes) {
                    return null;
                }
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void logWarn(String message, Throwable throwable) {
        try {
            Log.w(TAG, message, throwable);
        } catch (Throwable ignored) {
            // android.util.Log is unavailable in local JVM unit tests.
        }
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder(bytes.length * 2);
            for (byte current : bytes) {
                builder.append(Character.forDigit((current >> 4) & 0xF, 16));
                builder.append(Character.forDigit(current & 0xF, 16));
            }
            return builder.toString();
        } catch (NoSuchAlgorithmException exception) {
            return Integer.toHexString(value.hashCode());
        }
    }

    private static final class RuntimeConfig {
        final int port;
        final String loopbackIngressToken;

        RuntimeConfig(int port, String loopbackIngressToken) {
            this.port = port;
            this.loopbackIngressToken = loopbackIngressToken;
        }
    }

    private static final class RuntimeLookup {
        final RuntimeConfig config;

        private RuntimeLookup(RuntimeConfig config) {
            this.config = config;
        }

        static RuntimeLookup available(RuntimeConfig config) {
            return new RuntimeLookup(config);
        }

        static RuntimeLookup unavailable() {
            return new RuntimeLookup(null);
        }
    }
}
