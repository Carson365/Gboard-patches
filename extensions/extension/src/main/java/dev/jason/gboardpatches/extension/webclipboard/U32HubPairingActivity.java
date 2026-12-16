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
        String incomingToken = trimParam(data.getQueryParameter("token"));
        if (incomingToken.isEmpty()) {
            incomingToken = trimParam(data.getQueryParameter("tok"));
        }
        String incomingPairCode = trimParam(data.getQueryParameter("pair_code"));
        String incomingKey = trimParam(data.getQueryParameter("key"));
        if (incomingKey.isEmpty()) {
            incomingKey = trimParam(data.getQueryParameter("e2ee"));
        }
        String incomingKfp = "";
        if (!incomingKey.isEmpty()) {
            try {
                incomingKfp = U32ClipCrypto.fromRoomKey(incomingKey).getKfp();
            } catch (IllegalArgumentException invalid) {
                Toast.makeText(
                        this,
                        invalid.getMessage() != null ? invalid.getMessage() : "Invalid pairing key.",
                        Toast.LENGTH_LONG).show();
                finish();
                return;
            }
        }
        String existingKfp = WebClipboardPreferences.getHubE2eeKeyFingerprint(prefs);
        boolean sameHub = hub.isEmpty() || hub.equals(WebClipboardPreferences.getHubUrl(prefs));
        boolean sameToken = !incomingToken.isEmpty()
                && incomingToken.equals(WebClipboardPreferences.getHubToken(prefs));
        boolean sameKey = !incomingKfp.isEmpty() && incomingKfp.equals(existingKfp);
        if (sameHub && sameToken && sameKey) {
            Toast.makeText(this, "Clipboard Sync connected", Toast.LENGTH_SHORT).show();
            launchSyncSettings();
            finish();
            return;
        }

        if (WebClipboardPreferences.validateAndConsumePairingState(prefs, state)) {
            if (!incomingPairCode.isEmpty() && incomingToken.isEmpty()) {
                claimAndApply(prefs, data, hub, incomingPairCode, null);
            } else {
                applyNow(prefs, rawUri);
            }
            return;
        }

        String targetHost = resolveDisplayHost(!web.isEmpty() ? web : hub);
        boolean switchesKey = !existingKfp.isEmpty()
                && !incomingKfp.isEmpty()
                && !existingKfp.equals(incomingKfp);
        String dialogTitle = switchesKey ? "Switch Sync Key?" : "Connect Clipboard Sync?";
        String dialogMessage = switchesKey
                ? "Replace Gboard's clipboard key with the key from "
                        + targetHost + "? Only clips using the new key will sync."
                : "Link Gboard clipboard sync with " + targetHost + "?";
        String positiveLabel = switchesKey ? "Switch & Sync" : "Connect";

        int themeRes = isNightMode()
                ? android.R.style.Theme_DeviceDefault_Dialog_Alert
                : android.R.style.Theme_DeviceDefault_Light_Dialog_Alert;
        AlertDialog dialog = new AlertDialog.Builder(this, themeRes)
                .setTitle(dialogTitle)
                .setMessage(dialogMessage)
                .setPositiveButton(positiveLabel, null)
                .setNegativeButton(android.R.string.cancel, (d, which) -> finish())
                .setOnCancelListener(d -> finish())
                .create();
        final String finalToken = incomingToken;
        dialog.setOnShowListener(ignored -> {
            android.widget.Button pos = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            if (pos == null) {
                return;
            }
            pos.setOnClickListener(view -> {
                if (!incomingPairCode.isEmpty() && finalToken.isEmpty()) {
                    pos.setEnabled(false);
                    pos.setText("Connecting...");
                    android.widget.Button neg = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
                    if (neg != null) {
                        neg.setEnabled(false);
                    }
                    dialog.setCancelable(false);
                    claimAndApply(prefs, data, hub, incomingPairCode, dialog);
                } else {
                    dialog.dismiss();
                    applyNow(prefs, rawUri);
                }
            });
        });
        dialog.show();
    }

    private void claimAndApply(SharedPreferences prefs, Uri data, String incomingHub,
            String pairCode, AlertDialog activeDialog) {
        String claimHub = !incomingHub.isEmpty()
                ? incomingHub
                : WebClipboardPreferences.getHubUrl(prefs);
        String deviceName = WebClipboardPreferences.getHubDevice(prefs);
        java.util.concurrent.ExecutorService executor =
                java.util.concurrent.Executors.newSingleThreadExecutor();
        executor.execute(() -> {
            try {
                String claimedToken = U32HubSyncClient.claimPairingCode(
                        claimHub, pairCode, deviceName);
                String resolvedUri = data.buildUpon()
                        .appendQueryParameter("token", claimedToken)
                        .build()
                        .toString();
                runOnUiThread(() -> {
                    if (activeDialog != null && activeDialog.isShowing()) {
                        activeDialog.dismiss();
                    }
                    applyNow(prefs, resolvedUri);
                });
            } catch (Throwable error) {
                android.util.Log.w("U32HubPairing", "Failed to claim pairing code", error);
                runOnUiThread(() -> {
                    if (activeDialog != null && activeDialog.isShowing()) {
                        activeDialog.dismiss();
                    }
                    Toast.makeText(
                            this,
                            "Pairing link expired or unreachable — try again.",
                            Toast.LENGTH_LONG).show();
                    finish();
                });
            } finally {
                executor.shutdown();
            }
        });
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
