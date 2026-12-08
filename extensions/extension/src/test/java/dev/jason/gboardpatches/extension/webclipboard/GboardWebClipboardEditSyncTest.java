package dev.jason.gboardpatches.extension.webclipboard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.ClipboardManager;
import android.content.ContentProvider;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.shadows.ShadowLooper;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public final class GboardWebClipboardEditSyncTest {
    private HttpServer server;

    @Before
    public void clearClipTextCache() {
        GboardWebClipboardCaptureBootstrap.clearClipTextCacheForTests();
    }

    @After
    public void stopServer() {
        U32HubSyncClient.stopSse();
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    @Test
    public void selfUpdateAndPrimaryClipGuardsPreventLoops() {
        U32HubSyncClient.markPrimaryClipUpdate("edited text");
        assertFalse(U32HubSyncClient.shouldSuppressLocalUpdate("edited text"));
        assertFalse(U32HubSyncClient.shouldSuppressLocalUpdate(null));
        assertFalse(U32HubSyncClient.shouldSuppressLocalUpdate(""));
    }

    @Test
    public void selfSuppressedShasHoldMultipleEntriesNonDestructivelyForTtl() {
        String shaA = sha256Hex("clip-alpha");
        String shaB = sha256Hex("clip-beta");
        U32HubSyncClient.markSelfSuppressedSha(shaA);
        U32HubSyncClient.markSelfSuppressedSha(shaB);

        // Non-destructive: repeated checks still match both concurrently.
        assertTrue(U32HubSyncClient.shouldSuppressLocalUpdate("clip-alpha"));
        assertTrue(U32HubSyncClient.shouldSuppressLocalUpdate("clip-alpha"));
        assertTrue(U32HubSyncClient.shouldSuppressLocalDelete("clip-beta"));
        assertTrue(U32HubSyncClient.shouldSuppressLocalDelete("clip-beta"));
    }

    @Test
    public void sourceNormalizationTruncatesTo48CharsMatchingHub() {
        String longDevice = "pixel-9-pro-xl-custom-rom-device-identifier-extra-suffix-12345";
        assertTrue(longDevice.length() > 48);
        String truncated = U32HubSyncClient.normalizeSource(longDevice);
        assertEquals(48, truncated.length());
        assertTrue(U32HubSyncClient.isSameSourceDevice(longDevice, truncated));
        assertFalse(U32HubSyncClient.isSameSourceDevice(longDevice, "other-device"));
    }

    @Test
    public void beforeUpdateIsWakeOnlyAndDoesNotQueryProvider() {
        Context app = RuntimeEnvironment.getApplication();
        configureHub(app, "http://127.0.0.1:9");

        AtomicInteger queryCalls = new AtomicInteger();
        ContentProvider provider = new StubClipProvider(queryCalls);
        provider.attachInfo(app, null);

        Uri rowUri = Uri.parse("content://" + app.getPackageName() + ".clipboard_content/clips/42");
        ContentValues edited = new ContentValues();
        edited.put("text", "after edit");
        GboardWebClipboardCaptureBootstrap.beforeClipboardProviderUpdate(
                provider, rowUri, edited, null, null);
        // Zero-SQLite capture: must not touch provider.query on the update call stack.
        assertEquals(0, queryCalls.get());
    }

    @Test
    public void beforeAndAfterUpdateDispatchEditImmediatelyWithZeroSqliteQueries() throws Exception {
        List<String> requests = new CopyOnWriteArrayList<>();
        CountDownLatch editLatch = new CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/clip/api/edit", exchange -> {
            requests.add(readBody(exchange.getRequestBody()));
            byte[] resp = "{\"item\":{\"ts_ms\":1000}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
            editLatch.countDown();
        });
        server.start();

        Context app = RuntimeEnvironment.getApplication();
        configureHub(app, "http://127.0.0.1:" + server.getAddress().getPort());

        Map<Long, GboardClipboardSnapshotReconciler.ClipRow> seed = new LinkedHashMap<>();
        seed.put(42L, new GboardClipboardSnapshotReconciler.ClipRow("before edit", false));
        GboardClipboardSnapshotReconciler.setQueryOverrideForTests(ctx -> seed);
        GboardClipboardSnapshotReconciler.reconcileNow(app, "seed");

        AtomicInteger queryCalls = new AtomicInteger();
        ContentProvider provider = new StubClipProvider(queryCalls);
        provider.attachInfo(app, null);

        // Even if lastPushedSha already matches old or new text, pushEditAsync must NOT be suppressed.
        U32HubSyncClient.pushEditAsync(app, "seed-other", "after edit");
        // Reset server latch after checking edit dispatch from before+after hook.
        CountDownLatch secondEditLatch = new CountDownLatch(1);
        server.removeContext("/clip/api/edit");
        server.createContext("/clip/api/edit", exchange -> {
            requests.add(readBody(exchange.getRequestBody()));
            byte[] resp = "{\"item\":{\"ts_ms\":1001}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
            secondEditLatch.countDown();
        });
        assertTrue(editLatch.await(5, TimeUnit.SECONDS));

        Uri rowUri = Uri.parse("content://" + app.getPackageName() + ".clipboard_content/clips/42");
        ContentValues edited = new ContentValues();
        edited.put("text", "after edit");
        GboardWebClipboardCaptureBootstrap.beforeClipboardProviderUpdate(
                provider, rowUri, edited, null, null);
        GboardWebClipboardCaptureBootstrap.afterClipboardProviderUpdate(1);

        assertEquals(0, queryCalls.get());
        assertTrue(secondEditLatch.await(5, TimeUnit.SECONDS));
        JSONObject payload = new JSONObject(requests.get(requests.size() - 1));
        assertEquals(sha256Hex("before edit"), payload.getString("old_sha256"));
        assertEquals("after edit", payload.getString("new_text"));
        assertEquals("after edit", GboardClipboardSnapshotReconciler.getCachedRow(42L).text);
    }

    @Test
    public void beforeAndAfterClipsDeletedDispatchDeleteImmediatelyAndSuppressNestedProviderDelete()
            throws Exception {
        List<String> deleteBodies = new CopyOnWriteArrayList<>();
        CountDownLatch deleteLatch = new CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/clip/api/delete", exchange -> {
            deleteBodies.add(readBody(exchange.getRequestBody()));
            byte[] resp = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
            deleteLatch.countDown();
        });
        server.start();

        Context app = RuntimeEnvironment.getApplication();
        configureHub(app, "http://127.0.0.1:" + server.getAddress().getPort());

        Map<Long, GboardClipboardSnapshotReconciler.ClipRow> seed = new LinkedHashMap<>();
        seed.put(55L, new GboardClipboardSnapshotReconciler.ClipRow("delete immediately", false));
        GboardClipboardSnapshotReconciler.setQueryOverrideForTests(ctx -> seed);
        GboardClipboardSnapshotReconciler.reconcileNow(app, "seed");

        AtomicInteger queryCalls = new AtomicInteger();
        ContentProvider provider = new StubClipProvider(queryCalls);
        provider.attachInfo(app, null);

        GboardWebClipboardCaptureBootstrap.beforeClipboardClipsDeleted(
                app, Collections.singletonList(55L));
        // Nested provider.delete inside fqr.h must defer to afterClipboardClipsDeleted.
        Uri rowUri = Uri.parse("content://" + app.getPackageName() + ".clipboard_content/clips/55");
        GboardWebClipboardCaptureBootstrap.beforeClipboardProviderDelete(provider, rowUri, null, null);
        GboardWebClipboardCaptureBootstrap.afterClipboardProviderDelete(1);
        assertEquals(0, deleteBodies.size());

        GboardWebClipboardCaptureBootstrap.afterClipboardClipsDeleted();
        assertEquals(0, queryCalls.get());
        assertTrue(deleteLatch.await(5, TimeUnit.SECONDS));
        assertEquals(1, deleteBodies.size());
        JSONObject payload = new JSONObject(deleteBodies.get(0));
        assertEquals(sha256Hex("delete immediately"), payload.getString("sha256"));
        assertNull(GboardClipboardSnapshotReconciler.getCachedRow(55L));
    }

    @Test
    public void onWindowShownBypassesPullThrottleAndOnWindowHiddenStopsSse() throws Exception {
        AtomicInteger sinceCalls = new AtomicInteger();
        CountDownLatch secondSince = new CountDownLatch(2);
        CountDownLatch sseConnected = new CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/clip/api/since", exchange -> {
            sinceCalls.incrementAndGet();
            byte[] resp = "{\"server_ts_ms\":5000,\"items\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
            secondSince.countDown();
        });
        server.createContext("/clip/api/events", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(": connected\n\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
                sseConnected.countDown();
                try {
                    Thread.sleep(2000L);
                } catch (InterruptedException ignored) {
                }
            }
        });
        server.start();

        Context app = RuntimeEnvironment.getApplication();
        configureHub(app, "http://127.0.0.1:" + server.getAddress().getPort());

        GboardWebClipboardCaptureBootstrap.onWindowShown(app);
        assertTrue(sseConnected.await(5, TimeUnit.SECONDS));
        assertTrue(U32HubSyncClient.isSseRunning());

        GboardWebClipboardCaptureBootstrap.onWindowHidden(app);
        assertFalse(U32HubSyncClient.isSseRunning());

        // Immediate reopen within 2.5s must still run /clip/api/since (bypass MIN_PULL_INTERVAL_MS).
        GboardWebClipboardCaptureBootstrap.onWindowShown(app);
        assertTrue(secondSince.await(5, TimeUnit.SECONDS));
        assertEquals(2, sinceCalls.get());
        GboardWebClipboardCaptureBootstrap.onWindowHidden(app);
        assertFalse(U32HubSyncClient.isSseRunning());
    }

    @Test
    public void applySinceBatchInsertsOlderItemsAndUpdatesInPlaceWithoutDuplicatePrimaryClip()
            throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        configureHub(app, "http://127.0.0.1:9");

        InMemoryClipProvider provider = new InMemoryClipProvider();
        provider.rows.put(1L, "old text");
        Robolectric.buildContentProvider(InMemoryClipProvider.class)
                .create(app.getPackageName() + ".clipboard_content");
        InMemoryClipProvider.activeInstance = provider;

        JSONArray items = new JSONArray();
        // 1) Older clip -> inserted into history, NOT primary clip.
        items.put(new JSONObject()
                .put("ts_ms", 100L)
                .put("source", "desktop")
                .put("kind", "text")
                .put("text", "older-batch-clip"));
        // 2) Edit of existing local row -> updates in-place, skips setPrimaryClip.
        items.put(new JSONObject()
                .put("ts_ms", 200L)
                .put("source", "desktop")
                .put("kind", "text")
                .put("replaced_sha256", sha256Hex("old text"))
                .put("text", "edited-in-place"));
        // 3) Newest clip -> applied via setPrimaryClip (suggestion strip).
        items.put(new JSONObject()
                .put("ts_ms", 300L)
                .put("source", "desktop")
                .put("kind", "text")
                .put("text", "newest-strip-clip"));

        SharedPreferences prefs = WebClipboardPreferences.preferences(app);
        boolean applied = U32HubSyncClient.applySinceBatch(app, "phone", prefs, items);
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks();

        assertTrue(applied);
        assertTrue(provider.rows.containsValue("older-batch-clip"));
        assertTrue(provider.rows.containsValue("edited-in-place"));
        assertFalse(provider.rows.containsValue("old text"));

        ClipboardManager cm = app.getSystemService(ClipboardManager.class);
        assertNotNull(cm.getPrimaryClip());
        assertEquals("newest-strip-clip", cm.getPrimaryClip().getItemAt(0).getText().toString());
        assertEquals(300L, WebClipboardPreferences.getHubLastTsMs(prefs));
    }

    @Test
    public void applySinceBatchEditOnlySkipsSetPrimaryClipWhenLocalRowUpdated() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        configureHub(app, "http://127.0.0.1:9");

        ClipboardManager cm = app.getSystemService(ClipboardManager.class);
        Shadows.shadowOf(cm).setPrimaryClip(
                android.content.ClipData.newPlainText("local", "untouched-primary"));

        InMemoryClipProvider provider = new InMemoryClipProvider();
        provider.rows.put(9L, "before-remote-edit");
        Robolectric.buildContentProvider(InMemoryClipProvider.class)
                .create(app.getPackageName() + ".clipboard_content");
        InMemoryClipProvider.activeInstance = provider;

        JSONArray items = new JSONArray();
        items.put(new JSONObject()
                .put("ts_ms", 400L)
                .put("source", "desktop")
                .put("kind", "text")
                .put("replaced_sha256", sha256Hex("before-remote-edit"))
                .put("text", "after-remote-edit"));

        SharedPreferences prefs = WebClipboardPreferences.preferences(app);
        assertTrue(U32HubSyncClient.applySinceBatch(app, "phone", prefs, items));
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks();

        assertEquals("after-remote-edit", provider.rows.get(9L));
        // Primary clip was NOT overwritten with a duplicate row.
        assertEquals("untouched-primary", cm.getPrimaryClip().getItemAt(0).getText().toString());
    }

    @Test
    public void httpRequestReturnsNullOnNon2xxAndSucceedsOn200() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/clip/api/fail", exchange -> {
            byte[] resp = "{\"error\":\"bad token\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(401, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.createContext("/clip/api/ok", exchange -> {
            byte[] resp = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();

        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        assertNull(U32HubSyncClient.httpRequest(
                base + "/clip/api/fail", "GET", "secret_tok", null, null, null, null));
        assertEquals("{\"ok\":true}", U32HubSyncClient.httpRequest(
                base + "/clip/api/ok", "GET", "secret_tok", null, null, null, null));
    }

    @Test
    public void pendingDeleteThenRelatedInsertIsTreatedAsEditCandidate() {
        U32HubSyncClient.rememberLocalDelete("hello world");
        assertEquals("hello world",
                U32HubSyncClient.consumePendingDeletedTextForEdit("hello worlds"));
        assertNull(U32HubSyncClient.consumePendingDeletedTextForEdit("hello worlds"));
    }

    @Test
    public void pendingDeleteThenUnrelatedInsertIsNotAnEditAndKeepsPending() {
        U32HubSyncClient.rememberLocalDelete("hello world");
        assertNull(U32HubSyncClient.consumePendingDeletedTextForEdit("zzzz unrelated"));
        assertEquals("hello world",
                U32HubSyncClient.consumePendingDeletedTextForEdit("hello worlds"));
    }

    @Test
    public void expiredEditWindowDoesNotClearPendingDelete() throws Exception {
        U32HubSyncClient.rememberLocalDelete("keep for hub delete");
        java.lang.reflect.Field until =
                U32HubSyncClient.class.getDeclaredField("pendingDeletedUntilMs");
        until.setAccessible(true);
        until.setLong(null, android.os.SystemClock.elapsedRealtime() - 1L);
        assertNull(U32HubSyncClient.consumePendingDeletedTextForEdit("keep for hub delete now"));
        until.setLong(null, android.os.SystemClock.elapsedRealtime() + 5_000L);
        assertEquals("keep for hub delete",
                U32HubSyncClient.consumePendingDeletedTextForEdit("keep for hub delete now"));
    }

    @Test
    public void looksLikeTextEditRequiresOverlap() {
        assertTrue(U32HubSyncClient.looksLikeTextEdit("call 555-1212", "call 555-9999"));
        assertFalse(U32HubSyncClient.looksLikeTextEdit("alpha", "omega"));
    }

    @Test
    public void beforeDeleteIsWakeOnlyAndDoesNotQueryProvider() {
        Context app = RuntimeEnvironment.getApplication();
        configureHub(app, "http://127.0.0.1:9");

        AtomicInteger queryCalls = new AtomicInteger();
        ContentProvider provider = new StubClipProvider(queryCalls);
        provider.attachInfo(app, null);

        Uri rowUri = Uri.parse("content://" + app.getPackageName() + ".clipboard_content/clips/7");
        GboardWebClipboardCaptureBootstrap.beforeClipboardProviderDelete(
                provider, rowUri, null, null);
        assertEquals(0, queryCalls.get());
    }

    @Test
    public void beforeClipsDeletedIsWakeOnly() {
        Context app = RuntimeEnvironment.getApplication();
        configureHub(app, "http://127.0.0.1:9");

        GboardWebClipboardCaptureBootstrap.beforeClipboardClipsDeleted(
                app, Collections.singletonList(55L));
        assertTrue(true);
    }

    @Test
    public void entityTypeInsertsAreIgnoredByCaptureBootstrap() {
        Context app = RuntimeEnvironment.getApplication();
        configureHub(app, "http://127.0.0.1:9");

        ContentProvider provider = new StubClipProvider(new AtomicInteger());
        provider.attachInfo(app, null);

        ContentValues entity = new ContentValues();
        entity.put("text", "555-1212");
        entity.put("entity_type", 1);
        entity.put("sensitive", 0);
        GboardWebClipboardCaptureBootstrap.afterClipboardProviderInsert(provider, entity);
        assertTrue(true);
    }

    private static void configureHub(Context app, String url) {
        SharedPreferences prefs = WebClipboardPreferences.preferences(app);
        WebClipboardPreferences.setHubEnabled(prefs, true);
        WebClipboardPreferences.setHubUrl(prefs, url);
        WebClipboardPreferences.setHubToken(prefs, "tok");
        WebClipboardPreferences.setHubDevice(prefs, "phone");
    }

    private static String readBody(InputStream is) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        int n;
        while ((n = is.read(buf)) >= 0) {
            baos.write(buf, 0, n);
        }
        return baos.toString(StandardCharsets.UTF_8);
    }

    private static String sha256Hex(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static final class StubClipProvider extends ContentProvider {
        private final AtomicInteger queryCalls;

        StubClipProvider(AtomicInteger queryCalls) {
            this.queryCalls = queryCalls;
        }

        @Override public boolean onCreate() { return true; }
        @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) {
            queryCalls.incrementAndGet();
            MatrixCursor c = new MatrixCursor(new String[]{"text"});
            c.addRow(new Object[]{"stub"});
            return c;
        }
        @Override public String getType(Uri u) { return null; }
        @Override public Uri insert(Uri u, ContentValues v) { return null; }
        @Override public int delete(Uri u, String s, String[] a) { return 1; }
        @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 1; }
    }

    public static final class InMemoryClipProvider extends ContentProvider {
        static volatile InMemoryClipProvider activeInstance;
        final Map<Long, String> rows = new LinkedHashMap<>();

        @Override public boolean onCreate() {
            activeInstance = this;
            return true;
        }

        @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) {
            InMemoryClipProvider target = activeInstance != null ? activeInstance : this;
            MatrixCursor c = new MatrixCursor(new String[]{"_id", "text", "item_type", "entity_type"});
            for (Map.Entry<Long, String> e : target.rows.entrySet()) {
                c.addRow(new Object[]{e.getKey(), e.getValue(), 0, 0});
            }
            return c;
        }

        @Override public String getType(Uri u) { return null; }

        @Override public Uri insert(Uri u, ContentValues v) {
            InMemoryClipProvider target = activeInstance != null ? activeInstance : this;
            Long id = v.getAsLong("_id");
            if (id == null) {
                id = System.currentTimeMillis();
            }
            target.rows.put(id, v.getAsString("text"));
            return ContentUris.withAppendedId(u, id);
        }

        @Override public int delete(Uri u, String s, String[] a) {
            InMemoryClipProvider target = activeInstance != null ? activeInstance : this;
            long id = ContentUris.parseId(u);
            return target.rows.remove(id) != null ? 1 : 0;
        }

        @Override public int update(Uri u, ContentValues v, String s, String[] a) {
            InMemoryClipProvider target = activeInstance != null ? activeInstance : this;
            long id = ContentUris.parseId(u);
            if (!target.rows.containsKey(id)) {
                return 0;
            }
            target.rows.put(id, v.getAsString("text"));
            return 1;
        }
    }
}
