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
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Outbound Gboard→hub sync backed by an in-memory {@code id → ClipRow} RAM snapshot.
 *
 * <p>Seeded asynchronously in the background. Mutation {@code before}+{@code after} hooks resolve
 * pre-mutation text from the RAM snapshot with zero SQLite queries on the calling thread and
 * dispatch outbound edits/deletes immediately on commit (0ms artificial delay). Background
 * {@link ContentObserver} wakes coalesce on a dedicated executor as a fallback for unhooked paths.
 */
public final class GboardClipboardSnapshotReconciler {
    static final String TAG = "GboardWebClipboard";
    private static final String LOG_PREFIX = "[snapshot-sync] ";
    private static final Object LOCK = new Object();
    private static final Pattern ID_EQUALS_PARAM_PATTERN =
            Pattern.compile("^(?:\\w+\\.)?_id\\s*=\\s*\\?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern ID_EQUALS_LITERAL_PATTERN =
            Pattern.compile("^(?:\\w+\\.)?_id\\s*=\\s*(\\d+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern ID_IN_PATTERN =
            Pattern.compile("^(?:\\w+\\.)?_id\\s+IN\\s*\\(([^)]+)\\)$", Pattern.CASE_INSENSITIVE);

    private static final ExecutorService RECONCILE_EXECUTOR =
            Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "U32ClipSnapshot");
                t.setDaemon(true);
                return t;
            });
    private static final AtomicBoolean RECONCILE_PENDING = new AtomicBoolean(false);
    private static final AtomicReference<Function<Context, Map<Long, ClipRow>>> QUERY_OVERRIDE =
            new AtomicReference<>();
    private static final CopyOnWriteArrayList<String> ACTIONS_FOR_TESTS =
            new CopyOnWriteArrayList<>();

    private static Map<Long, ClipRow> snapshot = new LinkedHashMap<>();
    private static boolean seeded;
    private static Handler mainHandler;
    private static ContentObserver installedObserver;
    private static Uri installedUri;
    private static Context installedContext;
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

    /** Install ContentObserver + seed baseline RAM snapshot on a background thread (no hub pushes). */
    public static void ensureInstalled(Context context) {
        if (context == null) {
            return;
        }
        Context app = appCtx(context);
        synchronized (LOCK) {
            if (installedContext == app && installedObserver != null) {
                if (!seeded && U32HubSyncClient.isConfigured(app)) {
                    seedIfNeededAsync(app, "ensure-installed-reseed");
                }
                return;
            }
            try {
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
                app.getContentResolver().registerContentObserver(uri, true, observer);
                installedObserver = observer;
                installedUri = uri;
                installedContext = app;
                logInfo("observer registered uri=" + uri);
            } catch (Throwable throwable) {
                logWarn("failed to register clipboard ContentObserver", throwable);
            }
        }
        seedIfNeededAsync(app, "ensure-installed");
    }

    /** Background-seed the RAM snapshot if not yet seeded (no hub pushes). */
    public static void seedIfNeededAsync(Context context, String reason) {
        if (context == null) {
            return;
        }
        Context app = appCtx(context);
        if (!U32HubSyncClient.isConfigured(app) || isSeeded()) {
            return;
        }
        final String seedReason = reason == null ? "seed" : reason;
        RECONCILE_EXECUTOR.execute(() -> {
            if (!isSeeded()) {
                reconcileNow(app, seedReason);
            }
        });
    }

    /** Dispatch a zero-delay background reconcile after a clipboard history mutation. */
    public static void requestReconcile(Context context, String reason) {
        if (context == null) {
            return;
        }
        Context app = appCtx(context);
        if (!U32HubSyncClient.isConfigured(app)) {
            return;
        }
        if (!RECONCILE_PENDING.compareAndSet(false, true)) {
            return;
        }
        final String wakeReason = reason == null ? "wake" : reason;
        RECONCILE_EXECUTOR.execute(() -> {
            RECONCILE_PENDING.set(false);
            reconcileNow(app, wakeReason);
        });
        logInfo("wake reason=" + wakeReason);
    }

    public static boolean isSeeded() {
        synchronized (LOCK) {
            return seeded;
        }
    }

    public static ClipRow getCachedRow(long id) {
        if (id < 0L) {
            return null;
        }
        synchronized (LOCK) {
            return seeded ? snapshot.get(id) : null;
        }
    }

    public static Map<Long, ClipRow> getCachedRows(Collection<Long> ids) {
        Map<Long, ClipRow> out = new LinkedHashMap<>();
        if (ids == null || ids.isEmpty()) {
            return out;
        }
        synchronized (LOCK) {
            if (!seeded) {
                return out;
            }
            for (Long id : ids) {
                if (id == null) {
                    continue;
                }
                ClipRow row = snapshot.get(id);
                if (row != null) {
                    out.put(id, row);
                }
            }
        }
        return out;
    }

    public static Map<Long, ClipRow> findCachedRowsBySelection(
            String selection, String[] selectionArgs) {
        List<Long> ids = parseIdsFromSelection(selection, selectionArgs);
        return ids.isEmpty() ? new LinkedHashMap<>() : getCachedRows(ids);
    }

    public static void applyInsertFromHook(long id, String text, boolean sensitive) {
        if (id < 0L || text == null || text.isEmpty()) {
            return;
        }
        synchronized (LOCK) {
            if (!seeded) {
                return;
            }
            snapshot.put(id, new ClipRow(text, sensitive));
        }
    }

    public static void applyUpdateFromHook(long id, String newText, Boolean sensitiveOverride) {
        if (id < 0L) {
            return;
        }
        synchronized (LOCK) {
            if (!seeded) {
                return;
            }
            ClipRow prev = snapshot.get(id);
            if (prev == null && (newText == null || newText.isEmpty())) {
                return;
            }
            String text = newText != null ? newText : prev.text;
            boolean sensitive = sensitiveOverride != null
                    ? sensitiveOverride
                    : (prev != null && prev.sensitive);
            if (text.isEmpty()) {
                snapshot.remove(id);
            } else {
                snapshot.put(id, new ClipRow(text, sensitive));
            }
        }
    }

    public static void applyDeletesFromHook(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        synchronized (LOCK) {
            if (!seeded) {
                return;
            }
            snapshot.keySet().removeAll(ids);
        }
    }

    static List<Long> parseIdsFromSelection(String selection, String[] selectionArgs) {
        List<Long> ids = new ArrayList<>();
        if (selection == null) {
            return ids;
        }
        String trimmed = selection.trim();
        if (trimmed.isEmpty()) {
            return ids;
        }
        if (ID_EQUALS_PARAM_PATTERN.matcher(trimmed).matches()) {
            if (selectionArgs != null && selectionArgs.length == 1) {
                Long parsed = parseLongOrNull(selectionArgs[0]);
                if (parsed != null) {
                    ids.add(parsed);
                }
            }
            return ids;
        }
        Matcher eqLiteral = ID_EQUALS_LITERAL_PATTERN.matcher(trimmed);
        if (eqLiteral.matches()) {
            Long parsed = parseLongOrNull(eqLiteral.group(1));
            if (parsed != null) {
                ids.add(parsed);
            }
            return ids;
        }
        Matcher inMatcher = ID_IN_PATTERN.matcher(trimmed);
        if (inMatcher.matches()) {
            String inside = inMatcher.group(1);
            String[] parts = inside.split(",");
            int argIndex = 0;
            for (String raw : parts) {
                String token = raw.trim();
                if ("?".equals(token)) {
                    if (selectionArgs == null || argIndex >= selectionArgs.length) {
                        ids.clear();
                        return ids;
                    }
                    Long parsed = parseLongOrNull(selectionArgs[argIndex++]);
                    if (parsed != null) {
                        ids.add(parsed);
                    }
                } else {
                    Long parsed = parseLongOrNull(token);
                    if (parsed == null) {
                        ids.clear();
                        return ids;
                    }
                    ids.add(parsed);
                }
            }
            if (selectionArgs != null && argIndex != selectionArgs.length) {
                ids.clear();
            }
        }
        return ids;
    }

    private static Long parseLongOrNull(String value) {
        if (value == null) {
            return null;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /** Immediate reconcile (tests + background reconciler). */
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

        if (deletedIds.isEmpty() && addedIds.isEmpty() && changedIds.isEmpty()) {
            return;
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
                if (!allowOutbound(app, oldRow)) {
                    continue;
                }
                emitDelete(app, oldRow.text, id);
            }
            for (Long id : addedIds) {
                ClipRow newRow = curr.get(id);
                if (newRow == null || newRow.text.isEmpty() || !allowOutbound(app, newRow)) {
                    continue;
                }
                if (U32HubSyncClient.shouldSuppressLocalUpdate(newRow.text)) {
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

    private static void emitDelete(Context app, String text, long id) {
        logInfo("delete id=" + id + " " + textMeta(text));
        recordAction("delete:" + id + ":" + shortSha(text));
        U32HubSyncClient.rememberLocalDelete(text);
        U32HubSyncClient.pushDeleteAsync(app, text);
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
            lastReconcileElapsedMs = 0L;
        }
        RECONCILE_PENDING.set(false);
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
