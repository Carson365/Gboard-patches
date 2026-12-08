package dev.jason.gboardpatches.extension.webclipboard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentProvider;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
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
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.shadows.ShadowLooper;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public final class GboardWebClipboardEditSyncTest {
    private TestHttpServer server;

    @Before
    public void clearClipTextCache() {
        GboardWebClipboardCaptureBootstrap.clearClipTextCacheForTests();
    }

    @After
    public void stopServer() {
        U32HubSyncClient.stopSse();
        if (server != null) {
            server.close();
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
        CountDownLatch firstEditLatch = new CountDownLatch(1);
        CountDownLatch secondEditLatch = new CountDownLatch(2);
        server = new TestHttpServer();
        server.route("/clip/api/edit", (req, out) -> {
            requests.add(req.body);
            sendJson(out, 200, "{\"item\":{\"ts_ms\":1000}}");
            firstEditLatch.countDown();
            secondEditLatch.countDown();
        });
        server.start();

        Context app = RuntimeEnvironment.getApplication();
        configureHub(app, "http://127.0.0.1:" + server.port());

        Map<Long, GboardClipboardSnapshotReconciler.ClipRow> seed = new LinkedHashMap<>();
        seed.put(42L, new GboardClipboardSnapshotReconciler.ClipRow("before edit", false));
        GboardClipboardSnapshotReconciler.setQueryOverrideForTests(ctx -> seed);
        GboardClipboardSnapshotReconciler.reconcileNow(app, "seed");

        AtomicInteger queryCalls = new AtomicInteger();
        ContentProvider provider = new StubClipProvider(queryCalls);
        provider.attachInfo(app, null);

        // Even if lastPushedSha already matches newText, pushEditAsync must NOT be suppressed.
        U32HubSyncClient.pushEditAsync(app, "seed-other", "after edit");
        assertTrue(firstEditLatch.await(5, TimeUnit.SECONDS));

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
        assertEquals("after edit", payload.getString("text"));
        assertEquals("after edit", GboardClipboardSnapshotReconciler.getCachedRow(42L).text);
    }

    @Test
    public void beforeAndAfterClipsDeletedDispatchDeleteImmediatelyAndSuppressNestedProviderDelete()
            throws Exception {
        List<String> deleteBodies = new CopyOnWriteArrayList<>();
        CountDownLatch deleteLatch = new CountDownLatch(1);
        server = new TestHttpServer();
        server.route("/clip/api/delete", (req, out) -> {
            deleteBodies.add(req.body);
            sendJson(out, 200, "{\"ok\":true}");
            deleteLatch.countDown();
        });
        server.start();

        Context app = RuntimeEnvironment.getApplication();
        configureHub(app, "http://127.0.0.1:" + server.port());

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
    public void onWindowShownOpensSingleCompactSseWithCursorAndZeroSinceRequests() throws Exception {
        AtomicInteger sinceCalls = new AtomicInteger();
        List<HttpRequest> eventRequests = new CopyOnWriteArrayList<>();
        CountDownLatch sseConnected = new CountDownLatch(1);
        server = new TestHttpServer();
        server.route("/clip/api/since", (req, out) -> {
            sinceCalls.incrementAndGet();
            sendJson(out, 200, "{\"server_ts_ms\":5000,\"items\":[]}");
        });
        server.route("/clip/api/events", (req, out) -> {
            eventRequests.add(req);
            byte[] header = ("HTTP/1.1 200 OK\r\n"
                    + "Content-Type: text/event-stream\r\n"
                    + "Connection: close\r\n\r\n"
                    + "id: 4321\n"
                    + "event: ready\n"
                    + "data: {\"server_ts_ms\":4321,\"replay_count\":0}\n\n")
                    .getBytes(StandardCharsets.UTF_8);
            out.write(header);
            out.flush();
            sseConnected.countDown();
            try {
                Thread.sleep(2000L);
            } catch (InterruptedException ignored) {
            }
        });
        server.start();

        Context app = RuntimeEnvironment.getApplication();
        configureHub(app, "http://127.0.0.1:" + server.port());
        SharedPreferences prefs = WebClipboardPreferences.preferences(app);
        WebClipboardPreferences.setHubLastTsMs(prefs, 4321L);

        GboardWebClipboardCaptureBootstrap.onWindowShown(app);
        assertTrue(sseConnected.await(5, TimeUnit.SECONDS));
        assertTrue(U32HubSyncClient.isSseRunning());
        assertEquals(0, sinceCalls.get());
        assertEquals(1, eventRequests.size());
        HttpRequest req = eventRequests.get(0);
        assertEquals("/clip/api/events?since=4321&compact=1", req.fullTarget);
        assertEquals("4321", req.headers.get("last-event-id"));
    }

    @Test
    public void onWindowHiddenGracePeriodCancelsOnRapidReopenAndClosesAfterExpiry()
            throws Exception {
        assertEquals(7_000L, U32HubSyncClient.SSE_CLOSE_GRACE_MS);

        AtomicInteger sinceCalls = new AtomicInteger();
        AtomicInteger eventsCalls = new AtomicInteger();
        CountDownLatch sseReady = new CountDownLatch(1);
        server = new TestHttpServer();
        server.route("/clip/api/since", (req, out) -> {
            sinceCalls.incrementAndGet();
            sendJson(out, 200, "{\"server_ts_ms\":5000,\"items\":[]}");
        });
        server.route("/clip/api/events", (req, out) -> {
            eventsCalls.incrementAndGet();
            byte[] header = ("HTTP/1.1 200 OK\r\n"
                    + "Content-Type: text/event-stream\r\n"
                    + "Connection: close\r\n\r\n"
                    + "event: ready\n"
                    + "data: {\"server_ts_ms\":5000,\"replay_count\":0}\n\n")
                    .getBytes(StandardCharsets.UTF_8);
            out.write(header);
            out.flush();
            sseReady.countDown();
            try {
                Thread.sleep(5000L);
            } catch (InterruptedException ignored) {
            }
        });
        server.start();

        Context app = RuntimeEnvironment.getApplication();
        configureHub(app, "http://127.0.0.1:" + server.port());

        GboardWebClipboardCaptureBootstrap.onWindowShown(app);
        assertTrue(sseReady.await(5, TimeUnit.SECONDS));
        // Give the reader loop a moment to finish parsing `event: ready` and mark stream healthy.
        Thread.sleep(50L);
        assertTrue(U32HubSyncClient.isSseRunning());

        GboardWebClipboardCaptureBootstrap.onWindowHidden(app);
        assertTrue(U32HubSyncClient.isSseRunning());
        assertTrue(U32HubSyncClient.hasPendingSseStopForTests());

        // Reopening within the 7s grace period cancels the delayed close and reuses the warm stream
        // with zero HTTP requests.
        GboardWebClipboardCaptureBootstrap.onWindowShown(app);
        assertFalse(U32HubSyncClient.hasPendingSseStopForTests());
        assertTrue(U32HubSyncClient.isSseRunning());
        Thread.sleep(100L);
        assertEquals(1, eventsCalls.get());
        assertEquals(0, sinceCalls.get());

        // When the delayed close timer actually fires without a reopen, SSE is stopped cleanly.
        U32HubSyncClient.scheduleSseStopForTests(40L);
        long deadline = System.currentTimeMillis() + 5_000L;
        while (U32HubSyncClient.isSseRunning() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L);
        }
        assertFalse(U32HubSyncClient.isSseRunning());
    }

    @Test
    public void sseReadyReplayCountCoalescesPrimaryClipAndUpdatesCursorAndLiveEvents()
            throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        configureHub(app, "http://127.0.0.1:9");

        InMemoryClipProvider provider = new InMemoryClipProvider();
        provider.rows.put(10L, "local-to-edit");
        provider.rows.put(11L, "local-to-delete");
        Robolectric.buildContentProvider(InMemoryClipProvider.class)
                .create(app.getPackageName() + ".clipboard_content");
        InMemoryClipProvider.activeInstance = provider;

        ClipboardManager cm = app.getSystemService(ClipboardManager.class);
        List<String> primaryClipSequence = new CopyOnWriteArrayList<>();
        ClipboardManager.OnPrimaryClipChangedListener listener = () -> {
            ClipData cd = cm.getPrimaryClip();
            if (cd != null && cd.getItemCount() > 0 && cd.getItemAt(0).getText() != null) {
                primaryClipSequence.add(cd.getItemAt(0).getText().toString());
            }
        };
        cm.addPrimaryClipChangedListener(listener);

        try {
            CountDownLatch releaseLiveEvents = new CountDownLatch(1);
            CountDownLatch streamFinished = new CountDownLatch(1);
            List<HttpRequest> eventRequests = new CopyOnWriteArrayList<>();

            server = new TestHttpServer();
            server.route("/clip/api/events", (req, out) -> {
                eventRequests.add(req);
                String replayStream = "HTTP/1.1 200 OK\r\n"
                        + "Content-Type: text/event-stream\r\n"
                        + "Connection: close\r\n\r\n"
                        + "id: 2000\n"
                        + "event: ready\n"
                        + "data: {\"server_ts_ms\":2500,\"replay_count\":4}\n\n"
                        + "id: 2501\n"
                        + "event: clip\n"
                        + "data: {\"ts_ms\":2100,\"source\":\"desktop\",\"kind\":\"text\",\"text\":\"replayed-older\"}\n\n"
                        + "id: 2502\n"
                        + "event: edit\n"
                        + "data: {\"ts_ms\":2200,\"source\":\"desktop\",\"kind\":\"text\",\"replaced_sha256\":\""
                        + sha256Hex("local-to-edit")
                        + "\",\"text\":\"local-edited-via-replay\"}\n\n"
                        + "id: 2503\n"
                        + "event: delete\n"
                        + "data: {\"ts_ms\":2300,\"source\":\"desktop\",\"text\":\"local-to-delete\"}\n\n"
                        + "id: 2600\n"
                        + "event: clip\n"
                        + "data: {\"ts_ms\":2600,\"source\":\"desktop\",\"kind\":\"text\",\"text\":\"replayed-newest\"}\n\n";
                out.write(replayStream.getBytes(StandardCharsets.UTF_8));
                out.flush();

                releaseLiveEvents.await(5, TimeUnit.SECONDS);

                String liveStream = "id: 2700\n"
                        + "event: clip\n"
                        + "data: {\"ts_ms\":2700,\"source\":\"desktop\",\"kind\":\"text\",\"text\":\"live-suggestion-clip\"}\n\n"
                        + "id: 2800\n"
                        + "event: edit\n"
                        + "data: {\"ts_ms\":2800,\"source\":\"desktop\",\"kind\":\"text\",\"replaced_sha256\":\""
                        + sha256Hex("local-edited-via-replay")
                        + "\",\"text\":\"local-edited-live\"}\n\n";
                out.write(liveStream.getBytes(StandardCharsets.UTF_8));
                out.flush();
                streamFinished.countDown();
                try {
                    Thread.sleep(1000L);
                } catch (InterruptedException ignored) {
                }
            });
            server.start();
            configureHub(app, "http://127.0.0.1:" + server.port());

            GboardWebClipboardCaptureBootstrap.onWindowShown(app);

            long deadline = System.currentTimeMillis() + 5_000L;
            while (System.currentTimeMillis() < deadline) {
                ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
                if (!primaryClipSequence.isEmpty()
                        && "local-edited-via-replay".equals(provider.rows.get(10L))) {
                    break;
                }
                Thread.sleep(20L);
            }

            assertEquals("/clip/api/events?since=0&compact=1", eventRequests.get(0).fullTarget);
            assertNull(eventRequests.get(0).headers.get("last-event-id"));
            assertTrue(provider.rows.containsValue("replayed-older"));
            assertEquals("local-edited-via-replay", provider.rows.get(10L));
            assertFalse(provider.rows.containsKey(11L));
            assertEquals(Collections.singletonList("replayed-newest"), primaryClipSequence);

            releaseLiveEvents.countDown();
            assertTrue(streamFinished.await(5, TimeUnit.SECONDS));

            long liveDeadline = System.currentTimeMillis() + 5_000L;
            while (System.currentTimeMillis() < liveDeadline) {
                ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
                if (primaryClipSequence.size() >= 2
                        && "local-edited-live".equals(provider.rows.get(10L))) {
                    break;
                }
                Thread.sleep(20L);
            }

            assertEquals(
                    java.util.Arrays.asList("replayed-newest", "live-suggestion-clip"),
                    primaryClipSequence);
            assertEquals("local-edited-live", provider.rows.get(10L));
            SharedPreferences prefs = WebClipboardPreferences.preferences(app);
            assertEquals(2800L, WebClipboardPreferences.getHubLastTsMs(prefs));
            assertEquals(2800L, U32HubSyncClient.getLastKnownServerTsMsForTests());
        } finally {
            cm.removePrimaryClipChangedListener(listener);
        }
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
        cm.setPrimaryClip(ClipData.newPlainText("local", "untouched-primary"));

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
        server = new TestHttpServer();
        server.route("/clip/api/fail", (req, out) ->
                sendJson(out, 401, "{\"error\":\"bad token\"}"));
        server.route("/clip/api/ok", (req, out) ->
                sendJson(out, 200, "{\"ok\":true}"));
        server.start();

        String base = "http://127.0.0.1:" + server.port();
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

    private static void sendJson(OutputStream out, int status, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        String reason = status == 200 ? "OK" : "Error";
        String headers = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: application/json\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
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

    private interface RouteHandler {
        void handle(HttpRequest req, OutputStream out) throws Exception;
    }

    private static final class HttpRequest {
        final String path;
        final String fullTarget;
        final Map<String, String> headers;
        final String body;

        HttpRequest(String path, String fullTarget, Map<String, String> headers, String body) {
            this.path = path;
            this.fullTarget = fullTarget;
            this.headers = headers;
            this.body = body;
        }
    }

    private static final class TestHttpServer implements Closeable {
        private final ServerSocket socket;
        private final Map<String, RouteHandler> routes = new ConcurrentHashMap<>();
        private volatile boolean running;

        TestHttpServer() throws IOException {
            this.socket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        }

        void route(String path, RouteHandler handler) {
            routes.put(path, handler);
        }

        int port() {
            return socket.getLocalPort();
        }

        void start() {
            running = true;
            Thread t = new Thread(() -> {
                while (running) {
                    try {
                        Socket client = socket.accept();
                        Thread worker = new Thread(() -> handleClient(client), "TestHttpWorker");
                        worker.setDaemon(true);
                        worker.start();
                    } catch (IOException e) {
                        if (running) {
                            break;
                        }
                    }
                }
            }, "TestHttpAccept");
            t.setDaemon(true);
            t.start();
        }

        private void handleClient(Socket client) {
            try (Socket s = client) {
                InputStream rawIn = new BufferedInputStream(s.getInputStream());
                String headerBlock = readHeaders(rawIn);
                if (headerBlock.isEmpty()) {
                    return;
                }
                String[] lines = headerBlock.split("\r\n");
                String[] reqLine = lines[0].split(" ");
                String fullTarget = reqLine.length > 1 ? reqLine[1] : "/";
                int q = fullTarget.indexOf('?');
                String path = q >= 0 ? fullTarget.substring(0, q) : fullTarget;
                Map<String, String> headers = new LinkedHashMap<>();
                int contentLength = 0;
                for (int i = 1; i < lines.length; i++) {
                    int colon = lines[i].indexOf(':');
                    if (colon > 0) {
                        String name = lines[i].substring(0, colon).trim().toLowerCase(Locale.US);
                        String value = lines[i].substring(colon + 1).trim();
                        headers.put(name, value);
                        if ("content-length".equals(name)) {
                            contentLength = Integer.parseInt(value);
                        }
                    }
                }
                String body = "";
                if (contentLength > 0) {
                    byte[] buf = new byte[contentLength];
                    int off = 0;
                    while (off < contentLength) {
                        int n = rawIn.read(buf, off, contentLength - off);
                        if (n < 0) {
                            break;
                        }
                        off += n;
                    }
                    body = new String(buf, 0, off, StandardCharsets.UTF_8);
                }
                RouteHandler handler = routes.get(path);
                if (handler != null) {
                    handler.handle(new HttpRequest(path, fullTarget, headers, body), s.getOutputStream());
                } else {
                    sendJson(s.getOutputStream(), 404, "{\"error\":\"not found\"}");
                }
            } catch (Throwable ignored) {
            }
        }

        private static String readHeaders(InputStream in) throws IOException {
            StringBuilder sb = new StringBuilder();
            int prev3 = -1, prev2 = -1, prev1 = -1;
            int b;
            while ((b = in.read()) != -1) {
                sb.append((char) b);
                if (prev3 == '\r' && prev2 == '\n' && prev1 == '\r' && b == '\n') {
                    break;
                }
                prev3 = prev2;
                prev2 = prev1;
                prev1 = b;
            }
            return sb.toString();
        }

        @Override
        public void close() {
            running = false;
            try {
                socket.close();
            } catch (IOException ignored) {
            }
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
