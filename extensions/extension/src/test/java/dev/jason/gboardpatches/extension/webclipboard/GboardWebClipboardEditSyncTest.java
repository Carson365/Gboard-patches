package dev.jason.gboardpatches.extension.webclipboard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.MatrixCursor;
import android.net.Uri;
import java.util.concurrent.atomic.AtomicInteger;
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
}
