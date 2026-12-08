package dev.jason.gboardpatches.extension.webclipboard;

import android.content.Context;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Outbound Gboard→hub sync by snapshot/diff of clipboard history rows.
 *
 * <p>Unlike provider/{@code fqr.h} text-capture hooks, this never tries to read clip text
 * mid-delete/update. Mutation hooks only {@linkplain #requestReconcile wake} a debounced
 * reconcile that diffs the previous id→text map against a fresh ContentResolver query
 * <em>after</em> the mutation commits. Deleted text comes from the previous snapshot.
 */
public final class GboardClipboardSnapshotReconciler {
    static final String TAG = "GboardWebClipboard";
    private static final String LOG_PREFIX = "[snapshot-sync] ";
    private static final long DEBOUNCE_MS = 250L;
    private static final long KEYBOARD_POLL_INTERVAL_MS = 1_500L;
    private static final Object LOCK = new Object();

    private static final AtomicReference<Function<Context, Map<Long, ClipRow>>> QUERY_OVERRIDE =
            new AtomicReference<>();
    private static final CopyOnWriteArrayList<String> ACTIONS_FOR_TESTS =
            new CopyOnWriteArrayList<>();

    private static Map<Long, ClipRow> snapshot = new LinkedHashMap<>();
    private static boolean seeded;
    private static Handler mainHandler;
    private static Runnable pendingReconcile;
    private static ContentObserver installedObserver;
    private static Uri installedUri;
    private static Context installedContext;
    private static boolean keyboardPollArmed;
    private static long lastReconcileElapsedMs;

    private GboardClipboardSnapshotReconciler() {
    }

    /** Row observed in Gboard clipboard history. */
    public static final class ClipRow {
        public final String text;
        public final boolean sensitive;

        public ClipRow(String text, boolean sensitive) {
            this.text = text == null ? "" : text;
            this.sensitive = sensitive;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof ClipRow)) {
                return false;
            }
            ClipRow that = (ClipRow) other;
            return sensitive == that.sensitive && Objects.equals(text, that.text);
        }

        @Override
        public int hashCode() {
            return Objects.hash(text, sensitive);
        }
    }

    /** Install ContentObserver + take baseline snapshot (no hub pushes on seed). */
    public static void ensureInstalled(Context context) {
        if (context == null) {
            return;
        }
        Context app = appCtx(context);
        synchronized (LOCK) {
            if (installedContext == app && installedObserver != null) {
                return;
            }
            Handler handler = mainHandler();
            Uri uri = clipboardCollectionUri(app);
            if (installedObserver != null && installedContext != null && installedUri != null) {
                try {
                    installedContext.getContentResolver()
                            .unregisterContentObserver(installedObserver);
                } catch (Throwable ignored) {
                    // Best effort.
                }
            }
            ContentObserver observer = new ContentObserver(handler) {
                @Override
                public void onChange(boolean selfChange) {
                    requestReconcile(app, "content-observer");
                }

                @Override
                public void onChange(boolean selfChange, Uri changeUri) {
                    requestReconcile(app, "content-observer");
                }
            };
            try {
                app.getContentResolver().registerContentObserver(uri, true, observer);
                installedObserver = observer;
                installedUri = uri;
                installedContext = app;
                logInfo("observer registered uri=" + uri);
            } catch (Throwable throwable) {
                logWarn("failed to register clipboard ContentObserver", throwable);
            }
        }
        requestReconcile(app, "ensure-installed");
    }

    /** Wake a debounced reconcile after a clipboard history mutation. */
    public static void requestReconcile(Context context, String reason) {
        if (context == null) {
            return;
        }
        Context app = appCtx(context);
        if (!U32HubSyncClient.isConfigured(app)) {
            return;
        }
        Handler handler = mainHandler();
        synchronized (LOCK) {
            if (pendingReconcile != null) {
                handler.removeCallbacks(pendingReconcile);
            }
            final String wakeReason = reason == null ? "wake" : reason;
            pendingReconcile = () -> {
                synchronized (LOCK) {
                    pendingReconcile = null;
                }
                reconcileNow(app, wakeReason);
            };
            handler.postDelayed(pendingReconcile, DEBOUNCE_MS);
        }
        logInfo("wake reason=" + reason);
    }

    /** While the IME is foreground, periodically re-diff in case stock skips notifyChange. */
    public static void onKeyboardVisible(Context context) {
        if (context == null) {
            return;
        }
        Context app = appCtx(context);
        requestReconcile(app, "keyboard-open");
        synchronized (LOCK) {
            if (keyboardPollArmed) {
                return;
            }
            keyboardPollArmed = true;
        }
        Handler handler = mainHandler();
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                boolean stillArmed;
                synchronized (LOCK) {
                    stillArmed = keyboardPollArmed;
                }
                if (!stillArmed) {
                    return;
                }
                requestReconcile(app, "keyboard-poll");
                handler.postDelayed(this, KEYBOARD_POLL_INTERVAL_MS);
            }
        }, KEYBOARD_POLL_INTERVAL_MS);
    }

    public static void onKeyboardHidden() {
        synchronized (LOCK) {
            keyboardPollArmed = false;
        }
    }

    /** Immediate reconcile (tests + forced paths). */
    public static void reconcileNow(Context context, String reason) {
        if (context == null) {
            return;
        }
        Context app = appCtx(context);
        if (!U32HubSyncClient.isConfigured(app)) {
            return;
        }
        Map<Long, ClipRow> prev;
        Map<Long, ClipRow> curr;
        boolean firstSeed;
        synchronized (LOCK) {
            prev = new LinkedHashMap<>(snapshot);
            firstSeed = !seeded;
        }
        try {
            curr = queryClipRows(app);
        } catch (Throwable throwable) {
            logWarn("snapshot query failed", throwable);
            return;
        }
        if (curr == null) {
            return;
        }
        synchronized (LOCK) {
            if (firstSeed || !seeded) {
                snapshot = new LinkedHashMap<>(curr);
                seeded = true;
                lastReconcileElapsedMs = SystemClock.elapsedRealtime();
                logInfo("seed size=" + curr.size() + " reason=" + reason);
                recordAction("seed:" + curr.size());
                return;
            }
            prev = new LinkedHashMap<>(snapshot);
        }

        List<Long> deletedIds = new ArrayList<>();
        List<Long> addedIds = new ArrayList<>();
        List<Long> changedIds = new ArrayList<>();
        for (Map.Entry<Long, ClipRow> entry : prev.entrySet()) {
            Long id = entry.getKey();
            ClipRow oldRow = entry.getValue();
            ClipRow newRow = curr.get(id);
            if (newRow == null) {
                deletedIds.add(id);
            } else if (!Objects.equals(oldRow.text, newRow.text)) {
                changedIds.add(id);
            }
        }
        for (Long id : curr.keySet()) {
            if (!prev.containsKey(id)) {
                addedIds.add(id);
            }
        }

        logInfo("diff reason=" + reason
                + " prev=" + prev.size()
                + " curr=" + curr.size()
                + " del=" + deletedIds.size()
                + " add=" + addedIds.size()
                + " edit=" + changedIds.size());

        // Replace-edit: one row gone + one new row with related text → hub edit.
        boolean coalescedReplaceEdit = false;
        if (deletedIds.size() == 1 && addedIds.size() == 1 && changedIds.isEmpty()) {
            ClipRow oldRow = prev.get(deletedIds.get(0));
            ClipRow newRow = curr.get(addedIds.get(0));
            if (oldRow != null && newRow != null
                    && !oldRow.text.isEmpty()
                    && !newRow.text.isEmpty()) {
                if (oldRow.text.equals(newRow.text)) {
                    // Same-text reinsert (pin/reorder): no hub op.
                    logInfo("pin-or-reorder skip idOld=" + deletedIds.get(0)
                            + " idNew=" + addedIds.get(0));
                    recordAction("pin-reorder");
                    coalescedReplaceEdit = true;
                } else if (U32HubSyncClient.looksLikeTextEdit(oldRow.text, newRow.text)) {
                    if (allowOutbound(app, newRow)) {
                        emitEdit(app, oldRow.text, newRow.text, deletedIds.get(0), addedIds.get(0));
                    }
                    coalescedReplaceEdit = true;
                }
            }
        }

        if (!coalescedReplaceEdit) {
            List<Long> outboundDeletes = new ArrayList<>();
            for (Long id : deletedIds) {
                ClipRow oldRow = prev.get(id);
                if (oldRow == null || oldRow.text.isEmpty()) {
                    continue;
                }
                if (U32HubSyncClient.shouldSuppressLocalDelete(oldRow.text)) {
                    logInfo("delete suppressed id=" + id + " " + textMeta(oldRow.text));
                    recordAction("delete-suppressed:" + id);
                    continue;
                }
                outboundDeletes.add(id);
            }
            // Single delete may be half of a replace-edit → delayed bridge.
            // Multi-delete must push immediately (pending slot holds only one text).
            if (outboundDeletes.size() == 1) {
                Long id = outboundDeletes.get(0);
                emitDelete(app, prev.get(id).text, id, /*delayForEditBridge=*/true);
            } else {
                for (Long id : outboundDeletes) {
                    emitDelete(app, prev.get(id).text, id, /*delayForEditBridge=*/false);
                }
            }
            for (Long id : addedIds) {
                ClipRow newRow = curr.get(id);
                if (newRow == null || newRow.text.isEmpty() || !allowOutbound(app, newRow)) {
                    continue;
                }
                String replaced = U32HubSyncClient.consumePendingDeletedTextForEdit(newRow.text);
                if (replaced != null) {
                    emitEdit(app, replaced, newRow.text, -1L, id);
                } else {
                    emitInsert(app, newRow.text, id);
                }
            }
        }

        for (Long id : changedIds) {
            ClipRow oldRow = prev.get(id);
            ClipRow newRow = curr.get(id);
            if (oldRow == null || newRow == null
                    || oldRow.text.isEmpty()
                    || newRow.text.isEmpty()) {
                continue;
            }
            if (U32HubSyncClient.shouldSuppressLocalUpdate(newRow.text)) {
                logInfo("edit suppressed id=" + id + " " + textMeta(newRow.text));
                recordAction("edit-suppressed:" + id);
                continue;
            }
            if (!allowOutbound(app, newRow)) {
                continue;
            }
            emitEdit(app, oldRow.text, newRow.text, id, id);
        }

        synchronized (LOCK) {
            snapshot = new LinkedHashMap<>(curr);
            lastReconcileElapsedMs = SystemClock.elapsedRealtime();
        }
    }

    private static boolean allowOutbound(Context app, ClipRow row) {
        if (row.sensitive && !U32HubSyncClient.isSensitiveSyncAllowed(app)) {
            logInfo("skip sensitive " + textMeta(row.text));
            recordAction("sensitive-skip");
            return false;
        }
        return true;
    }

    private static void emitDelete(Context app, String text, long id, boolean delayForEditBridge) {
        logInfo("delete id=" + id + " delay=" + delayForEditBridge + " " + textMeta(text));
        recordAction("delete:" + id + ":" + shortSha(text));
        if (delayForEditBridge) {
            U32HubSyncClient.scheduleDeleteIfNotEditedAsync(app, text);
        } else {
            U32HubSyncClient.pushDeleteAsync(app, text);
        }
    }

    private static void emitInsert(Context app, String text, long id) {
        logInfo("insert id=" + id + " " + textMeta(text));
        recordAction("insert:" + id + ":" + shortSha(text));
        U32HubSyncClient.pushTextAsync(app, text);
    }

    private static void emitEdit(Context app, String oldText, String newText, long oldId, long newId) {
        logInfo("edit oldId=" + oldId + " newId=" + newId
                + " old=" + textMeta(oldText) + " new=" + textMeta(newText));
        recordAction("edit:" + oldId + "->" + newId + ":" + shortSha(oldText) + "->" + shortSha(newText));
        U32HubSyncClient.pushEditAsync(app, oldText, newText);
    }

    private static Map<Long, ClipRow> queryClipRows(Context app) {
        Function<Context, Map<Long, ClipRow>> override = QUERY_OVERRIDE.get();
        if (override != null) {
            Map<Long, ClipRow> injected = override.apply(app);
            return injected == null ? new LinkedHashMap<>() : new LinkedHashMap<>(injected);
        }
        Map<Long, ClipRow> rows = new LinkedHashMap<>();
        Uri uri = clipboardCollectionUri(app);
        try (Cursor cursor = app.getContentResolver().query(
                uri,
                new String[]{"_id", "text", "entity_type", "sensitive"},
                null,
                null,
                null)) {
            if (cursor == null) {
                return rows;
            }
            int idIdx = cursor.getColumnIndex("_id");
            int textIdx = cursor.getColumnIndex("text");
            int entityIdx = cursor.getColumnIndex("entity_type");
            int sensitiveIdx = cursor.getColumnIndex("sensitive");
            if (idIdx < 0 || textIdx < 0) {
                return rows;
            }
            while (cursor.moveToNext()) {
                if (entityIdx >= 0 && !cursor.isNull(entityIdx) && cursor.getInt(entityIdx) != 0) {
                    continue;
                }
                long id = cursor.getLong(idIdx);
                String text = cursor.getString(textIdx);
                if (text == null || text.isEmpty()) {
                    continue;
                }
                boolean sensitive = sensitiveIdx >= 0
                        && !cursor.isNull(sensitiveIdx)
                        && cursor.getInt(sensitiveIdx) != 0;
                rows.put(id, new ClipRow(text, sensitive));
            }
        }
        return rows;
    }

    static Uri clipboardCollectionUri(Context app) {
        return new Uri.Builder()
                .scheme("content")
                .authority(app.getPackageName() + ".clipboard_content")
                .path("clips")
                .build();
    }

    private static Context appCtx(Context context) {
        Context app = context.getApplicationContext();
        return app != null ? app : context;
    }

    private static Handler mainHandler() {
        Handler existing = mainHandler;
        if (existing != null) {
            return existing;
        }
        synchronized (LOCK) {
            if (mainHandler == null) {
                mainHandler = new Handler(Looper.getMainLooper());
            }
            return mainHandler;
        }
    }

    private static String textMeta(String text) {
        return "len=" + text.length() + " sha8=" + shortSha(text);
    }

    private static String shortSha(String text) {
        String sha = sha256Hex(text);
        return sha.length() <= 8 ? sha : sha.substring(0, 8);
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

    private static void recordAction(String action) {
        ACTIONS_FOR_TESTS.add(action);
    }

    private static void logInfo(String message) {
        try {
            Log.i(TAG, LOG_PREFIX + message);
        } catch (Throwable ignored) {
            // android.util.Log unavailable in some JVM unit tests.
        }
    }

    private static void logWarn(String message, Throwable throwable) {
        try {
            Log.w(TAG, LOG_PREFIX + message, throwable);
        } catch (Throwable ignored) {
            // Best effort.
        }
    }

    // region Test helpers

    static void clearForTests() {
        synchronized (LOCK) {
            snapshot = new LinkedHashMap<>();
            seeded = false;
            keyboardPollArmed = false;
            lastReconcileElapsedMs = 0L;
            if (mainHandler != null && pendingReconcile != null) {
                mainHandler.removeCallbacks(pendingReconcile);
            }
            pendingReconcile = null;
        }
        ACTIONS_FOR_TESTS.clear();
        QUERY_OVERRIDE.set(null);
    }

    static void setQueryOverrideForTests(Function<Context, Map<Long, ClipRow>> override) {
        QUERY_OVERRIDE.set(override);
    }

    static List<String> actionsForTests() {
        return new ArrayList<>(ACTIONS_FOR_TESTS);
    }

    static Map<Long, ClipRow> snapshotForTests() {
        synchronized (LOCK) {
            return new LinkedHashMap<>(snapshot);
        }
    }

    static boolean isSeededForTests() {
        synchronized (LOCK) {
            return seeded;
        }
    }

    static long lastReconcileElapsedForTests() {
        synchronized (LOCK) {
            return lastReconcileElapsedMs;
        }
    }

    // endregion
}
