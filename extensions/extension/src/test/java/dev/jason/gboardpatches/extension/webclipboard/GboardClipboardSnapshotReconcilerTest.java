package dev.jason.gboardpatches.extension.webclipboard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

/**
 * Evidence that outbound edit/delete uses previous-snapshot text, not mid-mutation capture.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public final class GboardClipboardSnapshotReconcilerTest {
    private final AtomicReference<Map<Long, GboardClipboardSnapshotReconciler.ClipRow>> liveRows =
            new AtomicReference<>(new LinkedHashMap<>());

    @Before
    public void setUp() {
        U32HubSyncClient.clearForTests();
        GboardClipboardSnapshotReconciler.clearForTests();
        GboardWebClipboardCaptureBootstrap.clearClipTextCacheForTests();
        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = WebClipboardPreferences.preferences(app);
        WebClipboardPreferences.setHubEnabled(prefs, true);
        WebClipboardPreferences.setHubUrl(prefs, "http://127.0.0.1:9");
        WebClipboardPreferences.setHubToken(prefs, "tok");
        WebClipboardPreferences.setHubDevice(prefs, "phone");
        WebClipboardPreferences.setHubE2eeKey(
                prefs, "u32k1_EBESExQVFhcYGRobHB0eHyAhIiMkJSYnKCkqKywtLi8");

        liveRows.set(new LinkedHashMap<>());
        GboardClipboardSnapshotReconciler.setQueryOverrideForTests(ctx -> liveRows.get());
    }

    @Test
    public void seedDoesNotPushOutboundActions() {
        putRow(1L, "alpha");
        putRow(2L, "beta");
        GboardClipboardSnapshotReconciler.reconcileNow(
                RuntimeEnvironment.getApplication(), "test-seed");
        assertTrue(GboardClipboardSnapshotReconciler.isSeededForTests());
        assertEquals(2, GboardClipboardSnapshotReconciler.snapshotForTests().size());
        List<String> actions = GboardClipboardSnapshotReconciler.actionsForTests();
        assertEquals(1, actions.size());
        assertTrue(actions.get(0).startsWith("seed:"));
    }

    @Test
    public void deleteUsesPreviousSnapshotTextWithoutLiveRow() {
        putRow(7L, "delete me from gboard");
        GboardClipboardSnapshotReconciler.reconcileNow(
                RuntimeEnvironment.getApplication(), "seed");
        GboardClipboardSnapshotReconciler.actionsForTests().clear();

        // Mutation committed: row is gone. Live query has no text for id 7.
        liveRows.set(new LinkedHashMap<>());
        GboardClipboardSnapshotReconciler.reconcileNow(
                RuntimeEnvironment.getApplication(), "after-ui-delete");

        List<String> actions = GboardClipboardSnapshotReconciler.actionsForTests();
        assertTrue(actions.stream().anyMatch(a -> a.startsWith("delete:7:")));
        // Hub pending-delete bridge remembered the PREVIOUS snapshot text.
        assertEquals(
                "delete me from gboard",
                U32HubSyncClient.consumePendingDeletedTextForEdit("delete me from gboard now"));
    }

    @Test
    public void inPlaceEditUsesPreviousSnapshotOldText() {
        putRow(3L, "call 555-1212");
        GboardClipboardSnapshotReconciler.reconcileNow(
                RuntimeEnvironment.getApplication(), "seed");
        GboardClipboardSnapshotReconciler.actionsForTests().clear();

        Map<Long, GboardClipboardSnapshotReconciler.ClipRow> next = new LinkedHashMap<>();
        next.put(3L, new GboardClipboardSnapshotReconciler.ClipRow("call 555-9999", false));
        liveRows.set(next);
        GboardClipboardSnapshotReconciler.reconcileNow(
                RuntimeEnvironment.getApplication(), "after-ui-edit");

        List<String> actions = GboardClipboardSnapshotReconciler.actionsForTests();
        assertTrue(actions.stream().anyMatch(a -> a.startsWith("edit:3->3:")));
        assertFalse(actions.stream().anyMatch(a -> a.startsWith("delete:")));
        assertFalse(actions.stream().anyMatch(a -> a.startsWith("insert:")));
    }

    @Test
    public void replaceEditCoalescesDeletePlusInsertWithRelatedText() {
        putRow(10L, "hello world");
        GboardClipboardSnapshotReconciler.reconcileNow(
                RuntimeEnvironment.getApplication(), "seed");
        GboardClipboardSnapshotReconciler.actionsForTests().clear();

        Map<Long, GboardClipboardSnapshotReconciler.ClipRow> next = new LinkedHashMap<>();
        next.put(11L, new GboardClipboardSnapshotReconciler.ClipRow("hello worlds", false));
        liveRows.set(next);
        GboardClipboardSnapshotReconciler.reconcileNow(
                RuntimeEnvironment.getApplication(), "after-replace-edit");

        List<String> actions = GboardClipboardSnapshotReconciler.actionsForTests();
        assertTrue(actions.stream().anyMatch(a -> a.startsWith("edit:10->11:")));
        assertFalse(actions.stream().anyMatch(a -> a.startsWith("delete:")));
        assertFalse(actions.stream().anyMatch(a -> a.startsWith("insert:")));
    }

    @Test
    public void sameTextReinsertIsTreatedAsPinReorderNotHubDelete() {
        putRow(4L, "pinned text");
        GboardClipboardSnapshotReconciler.reconcileNow(
                RuntimeEnvironment.getApplication(), "seed");
        GboardClipboardSnapshotReconciler.actionsForTests().clear();

        Map<Long, GboardClipboardSnapshotReconciler.ClipRow> next = new LinkedHashMap<>();
        next.put(5L, new GboardClipboardSnapshotReconciler.ClipRow("pinned text", false));
        liveRows.set(next);
        GboardClipboardSnapshotReconciler.reconcileNow(
                RuntimeEnvironment.getApplication(), "after-pin");

        List<String> actions = GboardClipboardSnapshotReconciler.actionsForTests();
        assertTrue(actions.contains("pin-reorder"));
        assertFalse(actions.stream().anyMatch(a -> a.startsWith("delete:")));
        assertFalse(actions.stream().anyMatch(a -> a.startsWith("insert:")));
        assertFalse(actions.stream().anyMatch(a -> a.startsWith("edit:")));
    }

    @Test
    public void mutationHooksOnlyWakeReconcilerAndDoNotNeedLiveText() {
        putRow(9L, "wake only target");
        GboardClipboardSnapshotReconciler.reconcileNow(
                RuntimeEnvironment.getApplication(), "seed");
        GboardClipboardSnapshotReconciler.actionsForTests().clear();

        Context app = RuntimeEnvironment.getApplication();
        // Simulate UI delete completing before debounce fires: row already gone.
        liveRows.set(new LinkedHashMap<>());
        GboardWebClipboardCaptureBootstrap.beforeClipboardClipsDeleted(
                app, java.util.Collections.singletonList(9L));
        // Force the debounced work immediately.
        GboardClipboardSnapshotReconciler.reconcileNow(app, "forced-after-fqr-wake");

        assertTrue(GboardClipboardSnapshotReconciler.actionsForTests().stream()
                .anyMatch(a -> a.startsWith("delete:9:")));
        assertEquals(
                "wake only target",
                U32HubSyncClient.consumePendingDeletedTextForEdit("wake only target x"));
    }

    @Test
    public void selectionParserResolvesIdEqualsArgsLiteralAndInClause() {
        putRow(10L, "ten");
        putRow(20L, "twenty");
        putRow(30L, "thirty");
        GboardClipboardSnapshotReconciler.reconcileNow(
                RuntimeEnvironment.getApplication(), "seed-selection");

        Map<Long, GboardClipboardSnapshotReconciler.ClipRow> byArg =
                GboardClipboardSnapshotReconciler.findCachedRowsBySelection(
                        "_id = ?", new String[]{"20"});
        assertEquals(1, byArg.size());
        assertEquals("twenty", byArg.get(20L).text);

        Map<Long, GboardClipboardSnapshotReconciler.ClipRow> byLiteral =
                GboardClipboardSnapshotReconciler.findCachedRowsBySelection(
                        "_id = 10", null);
        assertEquals(1, byLiteral.size());
        assertEquals("ten", byLiteral.get(10L).text);

        Map<Long, GboardClipboardSnapshotReconciler.ClipRow> byIn =
                GboardClipboardSnapshotReconciler.findCachedRowsBySelection(
                        "_id IN (?, 30)", new String[]{"10"});
        assertEquals(2, byIn.size());
        assertEquals("ten", byIn.get(10L).text);
        assertEquals("thirty", byIn.get(30L).text);
    }

    private void putRow(long id, String text) {
        Map<Long, GboardClipboardSnapshotReconciler.ClipRow> rows =
                new LinkedHashMap<>(liveRows.get());
        rows.put(id, new GboardClipboardSnapshotReconciler.ClipRow(text, false));
        liveRows.set(rows);
    }
}
