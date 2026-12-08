package dev.jason.gboardpatches.extension.webclipboard;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.ContentProvider;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class GboardWebClipboardCaptureBootstrap {
    private static final String TAG = "GboardWebClipboard";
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
    private static final ThreadLocal<PendingUpdate> PENDING_PROVIDER_UPDATE = new ThreadLocal<>();
    private static final ThreadLocal<PendingDelete> PENDING_PROVIDER_DELETE = new ThreadLocal<>();
    private static final ThreadLocal<PendingClipsDelete> PENDING_CLIPS_DELETED = new ThreadLocal<>();

    private static volatile Context installedContext;
    private static volatile ClipboardManager installedClipboardManager;
    private static volatile ClipboardManager.OnPrimaryClipChangedListener installedListener;
    private static volatile boolean windowVisible;

    private static volatile String lastDispatchedHash;
    private static volatile long lastDispatchedElapsedMs;
    private static volatile String lastBackfillMarker = "";

    private GboardWebClipboardCaptureBootstrap() {
    }

    public static void afterLatinImeOnCreate(Object receiver) {
        try {
            if (!(receiver instanceof Context context)) {
                return;
            }
            Context appContext = appCtx(context);
            ensureClipboardListenerInstalled(appContext);
            GboardClipboardSnapshotReconciler.ensureInstalled(appContext);
        } catch (Throwable throwable) {
            logWarn("Failed to install Web Clipboard capture bootstrap", throwable);
        }
    }

    public static void onWindowShown(Object receiver) {
        try {
            if (!(receiver instanceof Context context)) {
                return;
            }
            Context appContext = appCtx(context);
            windowVisible = true;
            ensureClipboardListenerInstalled(appContext);
            GboardClipboardSnapshotReconciler.ensureInstalled(appContext);
            ClipboardManager cm = appContext.getSystemService(ClipboardManager.class);
            U32HubSyncClient.syncOnKeyboardOpenAsync(
                    appContext, () -> backfillPrimaryClipOnOpen(appContext, cm));
            U32HubSyncClient.startSseIfEnabled(appContext);
        } catch (Throwable throwable) {
            logWarn("Failed to handle Web Clipboard onWindowShown", throwable);
        }
    }

    public static void onWindowHidden(Object receiver) {
        try {
            windowVisible = false;
            U32HubSyncClient.stopSse();
        } catch (Throwable throwable) {
            logWarn("Failed to handle Web Clipboard onWindowHidden", throwable);
        }
    }

    public static boolean isWindowVisible() {
        return windowVisible;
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
            Context appContext = appCtx(context);
            String uriString = values.getAsString("uri");
            if (uriString != null && uriString.contains(SELF_INCOMING_URI_SEGMENT)) {
                return;
            }
            Integer entityTypeVal = values.getAsInteger("entity_type");
            if (entityTypeVal != null && entityTypeVal != 0) {
                // Gboard entity chips (link/phone/etc.) — not independent clipboard history.
                return;
            }
            String text = values.getAsString("text");
            if (text != null && !text.isEmpty()) {
                Long rowId = values.getAsLong("_id");
                boolean sensitive = isSensitiveValue(values);
                if (GboardClipboardSnapshotReconciler.isSeeded() && rowId != null) {
                    GboardClipboardSnapshotReconciler.applyInsertFromHook(rowId, text, sensitive);
                    if (U32HubSyncClient.isConfigured(appContext)
                            && !U32HubSyncClient.shouldSuppressLocalUpdate(text)
                            && (!sensitive || U32HubSyncClient.isSensitiveSyncAllowed(appContext))) {
                        String replaced = U32HubSyncClient.consumePendingDeletedTextForEdit(text);
                        if (replaced != null) {
                            U32HubSyncClient.pushEditAsync(appContext, replaced, text);
                        } else {
                            U32HubSyncClient.pushTextAsync(appContext, text);
                        }
                    }
                } else {
                    GboardClipboardSnapshotReconciler.requestReconcile(appContext, "provider-insert");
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
            LOOPBACK_DISPATCH_EXECUTOR.execute(
                    () -> dispatchImageUriLoopbackIngress(appContext, uriString));
        } catch (Throwable throwable) {
            logWarn("Failed to capture clipboard provider insert", throwable);
        }
    }

    /**
     * Pre-commit capture from the RAM snapshot (zero SQLite queries).
     */
    public static void beforeClipboardProviderUpdate(
            Object providerObj,
            Uri uri,
            ContentValues values,
            String selection,
            String[] selectionArgs) {
        try {
            PENDING_PROVIDER_UPDATE.remove();
            if (!(providerObj instanceof ContentProvider provider)) {
                return;
            }
            Context context = provider.getContext();
            if (context == null) {
                return;
            }
            Context appContext = appCtx(context);
            if (!U32HubSyncClient.isConfigured(appContext)) {
                return;
            }
            long rowId = parseClipRowId(uri);
            String newText = values != null ? values.getAsString("text") : null;
            Boolean sensitiveOverride = parseSensitiveOverride(values);
            GboardClipboardSnapshotReconciler.ClipRow oldRow = rowId >= 0L
                    ? GboardClipboardSnapshotReconciler.getCachedRow(rowId)
                    : null;
            Map<Long, GboardClipboardSnapshotReconciler.ClipRow> capturedRows = rowId < 0L
                    ? GboardClipboardSnapshotReconciler.findCachedRowsBySelection(
                            selection, selectionArgs)
                    : Collections.emptyMap();
            PENDING_PROVIDER_UPDATE.set(new PendingUpdate(
                    appContext, rowId, oldRow, capturedRows, newText, sensitiveOverride));
        } catch (Throwable throwable) {
            logWarn("Failed to capture pre-update clipboard snapshot", throwable);
        }
    }

    /**
     * Post-commit update dispatch (0ms delay, zero SQLite queries when row was in RAM snapshot).
     */
    public static void afterClipboardProviderUpdate(int updatedRows) {
        PendingUpdate pending = PENDING_PROVIDER_UPDATE.get();
        PENDING_PROVIDER_UPDATE.remove();
        if (pending == null || updatedRows <= 0) {
            return;
        }
        try {
            if (pending.rowId >= 0L && pending.oldRow != null) {
                String effectiveText = pending.newText != null
                        ? pending.newText
                        : pending.oldRow.text;
                boolean effectiveSensitive = pending.sensitiveOverride != null
                        ? pending.sensitiveOverride
                        : pending.oldRow.sensitive;
                GboardClipboardSnapshotReconciler.applyUpdateFromHook(
                        pending.rowId, effectiveText, effectiveSensitive);
                if (pending.newText != null
                        && !pending.newText.isEmpty()
                        && !pending.oldRow.text.isEmpty()
                        && !pending.oldRow.text.equals(pending.newText)
                        && !U32HubSyncClient.shouldSuppressLocalUpdate(pending.newText)
                        && (!effectiveSensitive
                                || U32HubSyncClient.isSensitiveSyncAllowed(pending.appCtx))) {
                    U32HubSyncClient.pushEditAsync(
                            pending.appCtx, pending.oldRow.text, pending.newText);
                }
                return;
            }
            if (pending.rowId < 0L && !pending.capturedRows.isEmpty()) {
                for (Map.Entry<Long, GboardClipboardSnapshotReconciler.ClipRow> entry
                        : pending.capturedRows.entrySet()) {
                    long id = entry.getKey();
                    GboardClipboardSnapshotReconciler.ClipRow oldRow = entry.getValue();
                    String effectiveText = pending.newText != null ? pending.newText : oldRow.text;
                    boolean effectiveSensitive = pending.sensitiveOverride != null
                            ? pending.sensitiveOverride
                            : oldRow.sensitive;
                    GboardClipboardSnapshotReconciler.applyUpdateFromHook(
                            id, effectiveText, effectiveSensitive);
                    if (pending.newText != null
                            && !pending.newText.isEmpty()
                            && !oldRow.text.isEmpty()
                            && !oldRow.text.equals(pending.newText)
                            && !U32HubSyncClient.shouldSuppressLocalUpdate(pending.newText)
                            && (!effectiveSensitive
                                    || U32HubSyncClient.isSensitiveSyncAllowed(pending.appCtx))) {
                        U32HubSyncClient.pushEditAsync(
                                pending.appCtx, oldRow.text, pending.newText);
                    }
                }
                return;
            }
            GboardClipboardSnapshotReconciler.requestReconcile(
                    pending.appCtx, "provider-update-after");
        } catch (Throwable throwable) {
            logWarn("Failed to dispatch post-update clipboard sync", throwable);
        }
    }

    /**
     * Official Gboard UI/prune delete path ({@code fqr.h(Context, List)}): RAM snapshot pre-capture.
     */
    public static void beforeClipboardClipsDeleted(Object contextObj, Object idsObj) {
        try {
            PENDING_CLIPS_DELETED.remove();
            if (!(contextObj instanceof Context context)) {
                return;
            }
            Context appContext = appCtx(context);
            if (!U32HubSyncClient.isConfigured(appContext)) {
                return;
            }
            List<Long> ids = extractLongIds(idsObj);
            Map<Long, GboardClipboardSnapshotReconciler.ClipRow> capturedRows =
                    GboardClipboardSnapshotReconciler.getCachedRows(ids);
            PENDING_CLIPS_DELETED.set(new PendingClipsDelete(appContext, ids, capturedRows));
        } catch (Throwable throwable) {
            logWarn("Failed to capture pre-delete clipboard clips", throwable);
        }
    }

    /**
     * Official Gboard UI/prune delete commit hook: dispatches deletes immediately with 0ms delay.
     */
    public static void afterClipboardClipsDeleted() {
        PendingClipsDelete pending = PENDING_CLIPS_DELETED.get();
        PENDING_CLIPS_DELETED.remove();
        if (pending == null) {
            return;
        }
        try {
            if (!pending.capturedRows.isEmpty()
                    && pending.capturedRows.size() == pending.ids.size()) {
                GboardClipboardSnapshotReconciler.applyDeletesFromHook(
                        pending.capturedRows.keySet());
                for (GboardClipboardSnapshotReconciler.ClipRow row
                        : pending.capturedRows.values()) {
                    if (row.text.isEmpty()
                            || U32HubSyncClient.shouldSuppressLocalDelete(row.text)) {
                        continue;
                    }
                    if (row.sensitive && !U32HubSyncClient.isSensitiveSyncAllowed(pending.appCtx)) {
                        continue;
                    }
                    U32HubSyncClient.rememberLocalDelete(row.text);
                    U32HubSyncClient.pushDeleteAsync(pending.appCtx, row.text);
                }
                return;
            }
            if (!pending.ids.isEmpty()) {
                GboardClipboardSnapshotReconciler.requestReconcile(
                        pending.appCtx, "fqr-h-delete-after");
            }
        } catch (Throwable throwable) {
            logWarn("Failed to dispatch post-delete clipboard clips sync", throwable);
        }
    }

    /**
     * Pre-delete capture from the RAM snapshot (zero SQLite queries).
     */
    public static void beforeClipboardProviderDelete(
            Object providerObj,
            Uri uri,
            String selection,
            String[] selectionArgs) {
        try {
            PENDING_PROVIDER_DELETE.remove();
            if (!(providerObj instanceof ContentProvider provider)) {
                return;
            }
            Context context = provider.getContext();
            if (context == null) {
                return;
            }
            Context appContext = appCtx(context);
            if (!U32HubSyncClient.isConfigured(appContext)) {
                return;
            }
            long rowId = parseClipRowId(uri);
            Map<Long, GboardClipboardSnapshotReconciler.ClipRow> capturedRows =
                    new LinkedHashMap<>();
            if (rowId >= 0L) {
                GboardClipboardSnapshotReconciler.ClipRow row =
                        GboardClipboardSnapshotReconciler.getCachedRow(rowId);
                if (row != null) {
                    capturedRows.put(rowId, row);
                }
            } else {
                capturedRows.putAll(GboardClipboardSnapshotReconciler.findCachedRowsBySelection(
                        selection, selectionArgs));
            }
            PENDING_PROVIDER_DELETE.set(new PendingDelete(appContext, capturedRows));
        } catch (Throwable throwable) {
            logWarn("Failed to capture pre-delete provider snapshot", throwable);
        }
    }

    /**
     * Post-delete dispatch (0ms delay). Defers to {@link #afterClipboardClipsDeleted()} when
     * invoked inside {@code fqr.h}.
     */
    public static void afterClipboardProviderDelete(int deletedRows) {
        PendingDelete pending = PENDING_PROVIDER_DELETE.get();
        PENDING_PROVIDER_DELETE.remove();
        if (pending == null || deletedRows <= 0) {
            return;
        }
        try {
            if (PENDING_CLIPS_DELETED.get() != null) {
                return;
            }
            if (!pending.capturedRows.isEmpty()) {
                GboardClipboardSnapshotReconciler.applyDeletesFromHook(
                        pending.capturedRows.keySet());
                for (GboardClipboardSnapshotReconciler.ClipRow row
                        : pending.capturedRows.values()) {
                    if (row.text.isEmpty()
                            || U32HubSyncClient.shouldSuppressLocalDelete(row.text)) {
                        continue;
                    }
                    if (row.sensitive && !U32HubSyncClient.isSensitiveSyncAllowed(pending.appCtx)) {
                        continue;
                    }
                    U32HubSyncClient.rememberLocalDelete(row.text);
                    U32HubSyncClient.pushDeleteAsync(pending.appCtx, row.text);
                }
                return;
            }
            GboardClipboardSnapshotReconciler.requestReconcile(
                    pending.appCtx, "provider-delete-after");
        } catch (Throwable throwable) {
            logWarn("Failed to dispatch post-delete provider sync", throwable);
        }
    }

    /** Clears in-memory outbound caches (unit tests only). */
    public static void clearClipTextCacheForTests() {
        PENDING_PROVIDER_UPDATE.remove();
        PENDING_PROVIDER_DELETE.remove();
        PENDING_CLIPS_DELETED.remove();
        windowVisible = false;
        U32HubSyncClient.clearForTests();
        GboardClipboardSnapshotReconciler.clearForTests();
    }

    private static long parseClipRowId(Uri uri) {
        if (uri == null) {
            return -1L;
        }
        try {
            return ContentUris.parseId(uri);
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    private static boolean isSensitiveValue(ContentValues values) {
        Boolean boolVal = parseSensitiveOverride(values);
        return boolVal != null && boolVal;
    }

    private static Boolean parseSensitiveOverride(ContentValues values) {
        if (values == null || !values.containsKey("sensitive")) {
            return null;
        }
        Object raw = values.get("sensitive");
        if (raw instanceof Boolean b) {
            return b;
        }
        if (raw instanceof Number n) {
            return n.intValue() != 0;
        }
        if (raw instanceof String s) {
            return "1".equals(s) || "true".equalsIgnoreCase(s);
        }
        return null;
    }

    private static List<Long> extractLongIds(Object idsObj) {
        if (!(idsObj instanceof List<?> rawList) || rawList.isEmpty()) {
            return Collections.emptyList();
        }
        List<Long> ids = new ArrayList<>(rawList.size());
        for (Object item : rawList) {
            if (item instanceof Number n) {
                ids.add(n.longValue());
            }
        }
        return ids;
    }

    private static Context appCtx(Context context) {
        Context app = context.getApplicationContext();
        return app != null ? app : context;
    }

    private static void ensureClipboardListenerInstalled(Context context) {
        Context appContext = appCtx(context);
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

    private static final class PendingUpdate {
        final Context appCtx;
        final long rowId;
        final GboardClipboardSnapshotReconciler.ClipRow oldRow;
        final Map<Long, GboardClipboardSnapshotReconciler.ClipRow> capturedRows;
        final String newText;
        final Boolean sensitiveOverride;

        PendingUpdate(
                Context appCtx,
                long rowId,
                GboardClipboardSnapshotReconciler.ClipRow oldRow,
                Map<Long, GboardClipboardSnapshotReconciler.ClipRow> capturedRows,
                String newText,
                Boolean sensitiveOverride) {
            this.appCtx = appCtx;
            this.rowId = rowId;
            this.oldRow = oldRow;
            this.capturedRows = capturedRows;
            this.newText = newText;
            this.sensitiveOverride = sensitiveOverride;
        }
    }

    private static final class PendingDelete {
        final Context appCtx;
        final Map<Long, GboardClipboardSnapshotReconciler.ClipRow> capturedRows;

        PendingDelete(
                Context appCtx,
                Map<Long, GboardClipboardSnapshotReconciler.ClipRow> capturedRows) {
            this.appCtx = appCtx;
            this.capturedRows = capturedRows;
        }
    }

    private static final class PendingClipsDelete {
        final Context appCtx;
        final List<Long> ids;
        final Map<Long, GboardClipboardSnapshotReconciler.ClipRow> capturedRows;

        PendingClipsDelete(
                Context appCtx,
                List<Long> ids,
                Map<Long, GboardClipboardSnapshotReconciler.ClipRow> capturedRows) {
            this.appCtx = appCtx;
            this.ids = ids;
            this.capturedRows = capturedRows;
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
