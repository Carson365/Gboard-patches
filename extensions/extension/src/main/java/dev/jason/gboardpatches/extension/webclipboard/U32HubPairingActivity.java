package dev.jason.gboardpatches.extension.webclipboard;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

import java.net.URI;
import java.util.ArrayList;

import dev.jason.gboardpatches.extension.settings.GboardPatchesSettingsActivity;

/**
 * Handles u32clip://pair?... deep-link callbacks from browser authentication.
 */
public final class U32HubPairingActivity extends Activity {
    private static final String CLIPBOARD_FEATURE_CLASS =
            "dev.jason.gboardpatches.extension.clipboard.GboardClipboardSettingsFeature";
    private static final String WEB_CLIPBOARD_FEATURE_CLASS =
            "dev.jason.gboardpatches.extension.clipboard.GboardWebClipboardSettingsFeature";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        handlePairingIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handlePairingIntent(intent);
    }

    private void handlePairingIntent(Intent intent) {
        Uri data = intent != null ? intent.getData() : null;
        if (data == null
                || !"u32clip".equalsIgnoreCase(data.getScheme())
                || !"pair".equalsIgnoreCase(data.getHost())) {
            finish();
            return;
        }
        String hub = trimParam(data.getQueryParameter("hub"));
        String web = trimParam(data.getQueryParameter("web"));
        if ((!hub.isEmpty() && !WebClipboardPreferences.isSecureOrTailscaleUrl(hub))
                || (!web.isEmpty() && !WebClipboardPreferences.isSecureOrTailscaleUrl(web))) {
            Toast.makeText(
                    this,
                    "Only https:// or Tailscale/localhost http:// servers are allowed.",
                    Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        SharedPreferences prefs = WebClipboardPreferences.preferences(this);
        String state = trimParam(data.getQueryParameter("state"));
        String rawUri = data.toString();
        if (WebClipboardPreferences.validateAndConsumePairingState(prefs, state)) {
            applyNow(prefs, rawUri);
            return;
        }

        String targetHost = resolveDisplayHost(!web.isEmpty() ? web : hub);
        int themeRes = isNightMode()
                ? android.R.style.Theme_DeviceDefault_Dialog_Alert
                : android.R.style.Theme_DeviceDefault_Light_Dialog_Alert;
        new AlertDialog.Builder(this, themeRes)
                .setTitle("Connect Clipboard Sync?")
                .setMessage("Link this keyboard's clipboard with " + targetHost + "?")
                .setPositiveButton("Connect", (dialog, which) -> applyNow(prefs, rawUri))
                .setNegativeButton(android.R.string.cancel, (dialog, which) -> finish())
                .setOnCancelListener(dialog -> finish())
                .show();
    }

    private void applyNow(SharedPreferences prefs, String rawUri) {
        try {
            String oldKfp = WebClipboardPreferences.getHubE2eeKeyFingerprint(prefs);
            WebClipboardPreferences.applyPairingBundle(prefs, rawUri);
            String newKfp = WebClipboardPreferences.getHubE2eeKeyFingerprint(prefs);
            if (!newKfp.isEmpty() && !newKfp.equals(oldKfp)) {
                WebClipboardPreferences.setHubLastTsMs(prefs, 0L);
            }
            Context appContext = getApplicationContext();
            U32HubSyncClient.invalidateCryptoCache();
            U32HubSyncClient.stopSse();
            GboardClipboardSnapshotReconciler.ensureInstalled(appContext);
            U32HubSyncClient.pullSinceIfNeededAsync(appContext, false);
            if (GboardWebClipboardCaptureBootstrap.isWindowVisible()) {
                U32HubSyncClient.startSseIfEnabled(appContext);
            }
            if (WebClipboardPreferences.isEnabled(prefs)) {
                WebClipboardTileController.requestTileRefresh(appContext);
            }
            Toast.makeText(this, "Clipboard Sync connected", Toast.LENGTH_SHORT).show();
            launchSyncSettings();
        } catch (IllegalArgumentException invalid) {
            Toast.makeText(
                    this,
                    invalid.getMessage() != null ? invalid.getMessage() : "Invalid pairing link.",
                    Toast.LENGTH_LONG).show();
        } catch (Throwable error) {
            android.util.Log.w("U32HubPairing", "Failed to apply pairing link", error);
            Toast.makeText(this, "Could not complete pairing.", Toast.LENGTH_LONG).show();
        } finally {
            finish();
        }
    }

    private void launchSyncSettings() {
        Intent settingsIntent = new Intent(this, GboardPatchesSettingsActivity.class);
        ArrayList<String> path = new ArrayList<>(2);
        path.add(CLIPBOARD_FEATURE_CLASS);
        path.add(WEB_CLIPBOARD_FEATURE_CLASS);
        settingsIntent.putStringArrayListExtra(
                GboardPatchesSettingsActivity.EXTRA_NAVIGATION_PATH, path);
        settingsIntent.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(settingsIntent);
    }

    private boolean isNightMode() {
        int nightMask = getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK;
        return nightMask == Configuration.UI_MODE_NIGHT_YES;
    }

    private static String trimParam(String val) {
        return val == null ? "" : val.trim();
    }

    private static String resolveDisplayHost(String url) {
        if (url != null && !url.isEmpty()) {
            try {
                String host = URI.create(url).getHost();
                if (host != null && !host.isEmpty()) {
                    return host;
                }
            } catch (IllegalArgumentException ignored) {
            }
        }
        return "this server";
    }
}
