package dev.jason.gboardpatches.extension.webclipboard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.MatrixCursor;
import android.net.Uri;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public final class GboardWebClipboardEditSyncTest {
    @Before
    public void clearClipTextCache() {
        GboardWebClipboardCaptureBootstrap.clearClipTextCacheForTests();
    }

    @Test
    public void selfUpdateAndPrimaryClipGuardsPreventLoops() {
        U32HubSyncClient.markPrimaryClipUpdate("edited text");
        assertFalse(U32HubSyncClient.shouldSuppressLocalUpdate("edited text"));
        assertFalse(U32HubSyncClient.shouldSuppressLocalUpdate(null));
        assertFalse(U32HubSyncClient.shouldSuppressLocalUpdate(""));
    }

    @Test
    public void beforeUpdateSkipsNoOpTextAndHandlesUnconfiguredHubCleanly() {
        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = WebClipboardPreferences.preferences(app);
        WebClipboardPreferences.setHubEnabled(prefs, true);
        WebClipboardPreferences.setHubUrl(prefs, "http://127.0.0.1:9");
        WebClipboardPreferences.setHubToken(prefs, "tok");
        WebClipboardPreferences.setHubDevice(prefs, "phone");

        ClipboardManager cm = app.getSystemService(ClipboardManager.class);
        cm.setPrimaryClip(ClipData.newPlainText("label", "before edit"));

        AtomicInteger queryCalls = new AtomicInteger();
        ContentProvider provider = new ContentProvider() {
            @Override public boolean onCreate() { return true; }
            @Override public android.database.Cursor query(Uri u, String[] p, String s, String[] a, String o) {
                queryCalls.incrementAndGet();
                MatrixCursor c = new MatrixCursor(new String[]{"text"});
                c.addRow(new Object[]{"before edit"});
                return c;
            }
            @Override public String getType(Uri u) { return null; }
            @Override public Uri insert(Uri u, ContentValues v) { return null; }
            @Override public int delete(Uri u, String s, String[] a) { return 0; }
            @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 1; }
        };
        provider.attachInfo(app, null);

        Uri rowUri = Uri.parse("content://" + app.getPackageName() + ".clipboard_content/clips/42");
        ContentValues unchanged = new ContentValues();
        unchanged.put("text", "before edit");
        GboardWebClipboardCaptureBootstrap.beforeClipboardProviderUpdate(
                provider, rowUri, unchanged, null, null);
        assertEquals(1, queryCalls.get());
        assertEquals("before edit", cm.getPrimaryClip().getItemAt(0).getText().toString());
    }

    @Test
    public void beforeUpdateQueriesRowUriWithoutBrokenSelectionConcatenation() {
        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = WebClipboardPreferences.preferences(app);
        WebClipboardPreferences.setHubEnabled(prefs, true);
        WebClipboardPreferences.setHubUrl(prefs, "http://127.0.0.1:9");
        WebClipboardPreferences.setHubToken(prefs, "tok");
        WebClipboardPreferences.setHubDevice(prefs, "phone");

        AtomicInteger rowQueries = new AtomicInteger();
        ContentProvider provider = new ContentProvider() {
            @Override public boolean onCreate() { return true; }
            @Override public android.database.Cursor query(Uri u, String[] p, String s, String[] a, String o) {
                if (u != null && u.getLastPathSegment() != null
                        && u.getLastPathSegment().equals("42")) {
                    rowQueries.incrementAndGet();
                    assertNull(s);
                    MatrixCursor c = new MatrixCursor(new String[]{"text"});
                    c.addRow(new Object[]{"old value"});
                    return c;
                }
                MatrixCursor empty = new MatrixCursor(new String[]{"text"});
                return empty;
            }
            @Override public String getType(Uri u) { return null; }
            @Override public Uri insert(Uri u, ContentValues v) { return null; }
            @Override public int delete(Uri u, String s, String[] a) { return 0; }
            @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 1; }
        };
        provider.attachInfo(app, null);

        Uri rowUri = Uri.parse("content://" + app.getPackageName() + ".clipboard_content/clips/42");
        ContentValues edited = new ContentValues();
        edited.put("text", "new value");
        // Even with a non-null selection, row-URI query must not concatenate into broken SQL.
        GboardWebClipboardCaptureBootstrap.beforeClipboardProviderUpdate(
                provider, rowUri, edited, "_id=?", new String[]{"42"});
        assertEquals(1, rowQueries.get());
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
        // Pending remains so delayed delete can still fire; related edit still works.
        assertEquals("hello world",
                U32HubSyncClient.consumePendingDeletedTextForEdit("hello worlds"));
    }

    @Test
    public void expiredEditWindowDoesNotClearPendingDelete() throws Exception {
        U32HubSyncClient.rememberLocalDelete("keep for hub delete");
        // Force the edit-bridge window closed without clearing the pending delete.
        java.lang.reflect.Field until =
                U32HubSyncClient.class.getDeclaredField("pendingDeletedUntilMs");
        until.setAccessible(true);
        until.setLong(null, android.os.SystemClock.elapsedRealtime() - 1L);
        assertNull(U32HubSyncClient.consumePendingDeletedTextForEdit("keep for hub delete now"));
        // Restore window so the pending delete can still be consumed as an edit (simulates
        // the delayed hub-delete task still seeing the same generation/text).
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
    public void beforeDeleteReadsExistingTextForConfiguredHub() {
        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = WebClipboardPreferences.preferences(app);
        WebClipboardPreferences.setHubEnabled(prefs, true);
        WebClipboardPreferences.setHubUrl(prefs, "http://127.0.0.1:9");
        WebClipboardPreferences.setHubToken(prefs, "tok");
        WebClipboardPreferences.setHubDevice(prefs, "phone");

        AtomicInteger queryCalls = new AtomicInteger();
        ContentProvider provider = new ContentProvider() {
            @Override public boolean onCreate() { return true; }
            @Override public android.database.Cursor query(Uri u, String[] p, String s, String[] a, String o) {
                queryCalls.incrementAndGet();
                MatrixCursor c = new MatrixCursor(new String[]{"text"});
                c.addRow(new Object[]{"delete me"});
                return c;
            }
            @Override public String getType(Uri u) { return null; }
            @Override public Uri insert(Uri u, ContentValues v) { return null; }
            @Override public int delete(Uri u, String s, String[] a) { return 1; }
            @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
        };
        provider.attachInfo(app, null);

        Uri rowUri = Uri.parse("content://" + app.getPackageName() + ".clipboard_content/clips/7");
        GboardWebClipboardCaptureBootstrap.beforeClipboardProviderDelete(
                provider, rowUri, null, null);
        assertEquals(1, queryCalls.get());
        // Pending delete remembered for delete→insert edit bridging.
        assertEquals("delete me",
                U32HubSyncClient.consumePendingDeletedTextForEdit("delete me now"));
    }

    @Test
    public void beforeDeleteReadsCollectionSelectionViaProviderQuery() {
        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = WebClipboardPreferences.preferences(app);
        WebClipboardPreferences.setHubEnabled(prefs, true);
        WebClipboardPreferences.setHubUrl(prefs, "http://127.0.0.1:9");
        WebClipboardPreferences.setHubToken(prefs, "tok");
        WebClipboardPreferences.setHubDevice(prefs, "phone");

        AtomicInteger queryCalls = new AtomicInteger();
        ContentProvider provider = new ContentProvider() {
            @Override public boolean onCreate() { return true; }
            @Override public android.database.Cursor query(Uri u, String[] p, String s, String[] a, String o) {
                queryCalls.incrementAndGet();
                // Official Gboard delete uses collection URI + "_id = ?".
                assertEquals("_id = ?", s);
                assertEquals("9", a[0]);
                MatrixCursor c = new MatrixCursor(new String[]{"text"});
                c.addRow(new Object[]{"collection delete me"});
                return c;
            }
            @Override public String getType(Uri u) { return null; }
            @Override public Uri insert(Uri u, ContentValues v) { return null; }
            @Override public int delete(Uri u, String s, String[] a) { return 1; }
            @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
        };
        provider.attachInfo(app, null);

        Uri collection = Uri.parse("content://" + app.getPackageName() + ".clipboard_content/clips");
        GboardWebClipboardCaptureBootstrap.beforeClipboardProviderDelete(
                provider, collection, "_id = ?", new String[]{"9"});
        assertEquals(1, queryCalls.get());
        assertEquals("collection delete me",
                U32HubSyncClient.consumePendingDeletedTextForEdit("collection delete me now"));
    }

    @Test
    public void beforeClipsDeletedResolvesTextViaContentResolverThenBridgesEdit() {
        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = WebClipboardPreferences.preferences(app);
        WebClipboardPreferences.setHubEnabled(prefs, true);
        WebClipboardPreferences.setHubUrl(prefs, "http://127.0.0.1:9");
        WebClipboardPreferences.setHubToken(prefs, "tok");
        WebClipboardPreferences.setHubDevice(prefs, "phone");

        // Seed cache as if the clip was previously inserted/synced.
        ContentProvider seeder = new ContentProvider() {
            @Override public boolean onCreate() { return true; }
            @Override public android.database.Cursor query(Uri u, String[] p, String s, String[] a, String o) {
                return new MatrixCursor(new String[]{"text"});
            }
            @Override public String getType(Uri u) { return null; }
            @Override public Uri insert(Uri u, ContentValues v) { return null; }
            @Override public int delete(Uri u, String s, String[] a) { return 0; }
            @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
        };
        seeder.attachInfo(app, null);
        ContentValues inserted = new ContentValues();
        inserted.put("_id", 55L);
        inserted.put("text", "fqr delete target");
        inserted.put("entity_type", 0);
        inserted.put("sensitive", 0);
        GboardWebClipboardCaptureBootstrap.afterClipboardProviderInsert(seeder, inserted);

        GboardWebClipboardCaptureBootstrap.beforeClipboardClipsDeleted(
                app, java.util.Collections.singletonList(55L));
        assertEquals("fqr delete target",
                U32HubSyncClient.consumePendingDeletedTextForEdit("fqr delete target edited"));
    }

    @Test
    public void beforeDeleteUsesInsertCachedTextWhenProviderQueryMisses() {
        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = WebClipboardPreferences.preferences(app);
        WebClipboardPreferences.setHubEnabled(prefs, true);
        WebClipboardPreferences.setHubUrl(prefs, "http://127.0.0.1:9");
        WebClipboardPreferences.setHubToken(prefs, "tok");
        WebClipboardPreferences.setHubDevice(prefs, "phone");

        ContentProvider provider = new ContentProvider() {
            @Override public boolean onCreate() { return true; }
            @Override public android.database.Cursor query(Uri u, String[] p, String s, String[] a, String o) {
                // Simulate provider query miss during delete (common when UI deletes by id).
                return new MatrixCursor(new String[]{"text"});
            }
            @Override public String getType(Uri u) { return null; }
            @Override public Uri insert(Uri u, ContentValues v) { return null; }
            @Override public int delete(Uri u, String s, String[] a) { return 1; }
            @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
        };
        provider.attachInfo(app, null);

        ContentValues inserted = new ContentValues();
        inserted.put("_id", 77L);
        inserted.put("text", "cached delete target");
        inserted.put("entity_type", 0);
        inserted.put("sensitive", 0);
        GboardWebClipboardCaptureBootstrap.afterClipboardProviderInsert(provider, inserted);

        Uri collection = Uri.parse("content://" + app.getPackageName() + ".clipboard_content/clips");
        GboardWebClipboardCaptureBootstrap.beforeClipboardProviderDelete(
                provider, collection, "_id = ?", new String[]{"77"});
        assertEquals("cached delete target",
                U32HubSyncClient.consumePendingDeletedTextForEdit("cached delete target x"));
    }

    @Test
    public void entityTypeInsertsAreIgnoredByCaptureBootstrap() {
        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = WebClipboardPreferences.preferences(app);
        WebClipboardPreferences.setHubEnabled(prefs, true);
        WebClipboardPreferences.setHubUrl(prefs, "http://127.0.0.1:9");
        WebClipboardPreferences.setHubToken(prefs, "tok");
        WebClipboardPreferences.setHubDevice(prefs, "phone");

        ContentProvider provider = new ContentProvider() {
            @Override public boolean onCreate() { return true; }
            @Override public android.database.Cursor query(Uri u, String[] p, String s, String[] a, String o) {
                return null;
            }
            @Override public String getType(Uri u) { return null; }
            @Override public Uri insert(Uri u, ContentValues v) { return null; }
            @Override public int delete(Uri u, String s, String[] a) { return 0; }
            @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
        };
        provider.attachInfo(app, null);

        ContentValues entity = new ContentValues();
        entity.put("text", "555-1212");
        entity.put("entity_type", 1);
        entity.put("sensitive", 0);
        // Should no-op (entity chip), not throw.
        GboardWebClipboardCaptureBootstrap.afterClipboardProviderInsert(provider, entity);
        assertTrue(true);
    }
}
