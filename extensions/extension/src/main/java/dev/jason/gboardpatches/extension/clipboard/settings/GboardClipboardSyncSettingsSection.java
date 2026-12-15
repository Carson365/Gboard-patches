package dev.jason.gboardpatches.extension.clipboard;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import dev.jason.gboardpatches.extension.settings.GboardPatchesSettingsContract;
import dev.jason.gboardpatches.extension.webclipboard.GboardClipboardSnapshotReconciler;
import dev.jason.gboardpatches.extension.webclipboard.GboardWebClipboardCaptureBootstrap;
import dev.jason.gboardpatches.extension.webclipboard.U32ClipCrypto;
import dev.jason.gboardpatches.extension.webclipboard.U32HubSyncClient;
import dev.jason.gboardpatches.extension.webclipboard.WebClipboardPreferences;
import dev.jason.gboardpatches.extension.webclipboard.WebClipboardTileController;

final class GboardClipboardSyncSettingsSection {
    private static final String HEADER_BADGE = "Sync";
    private static final String ENTRY_TITLE = "Clipboard Sync";
    private static final String HEADER_SUMMARY =
            "Sync clipboard across your phone, computer, and the web.";

    GboardClipboardSyncSettingsSection(Context context) {
    }

    static GboardClipboardSyncSettingsSection forTests() {
        return new GboardClipboardSyncSettingsSection(null);
    }

    String getEntryTitle() {
        return ENTRY_TITLE;
    }

    String getEntrySummary() {
        return "Sync clipboard across phone, computer, and the web.";
    }

    String getEntrySummary(Context context, SharedPreferences preferences) {
        WebClipboardPreferences.ensureDefaults(preferences);
        boolean hubEnabled = WebClipboardPreferences.isHubEnabled(preferences);
        String hubToken = WebClipboardPreferences.getHubToken(preferences);
        String e2eeKfp = WebClipboardPreferences.getHubE2eeKeyFingerprint(preferences);
        if (!hubEnabled) {
            return "Off";
        }
        if (hubToken.isEmpty() || e2eeKfp.isEmpty()) {
            return "Setup needed";
        }
        if (U32HubSyncClient.isSseRunning()) {
            return "Connected";
        }
        return "Ready";
    }

    GboardPatchesSettingsContract.Screen buildHomeScreen(
            GboardPatchesSettingsContract.FeatureHost host,
            SharedPreferences preferences) {
        Context context = host.getContext();
        WebClipboardPreferences.ensureDefaults(preferences);

        boolean hubEnabled = WebClipboardPreferences.isHubEnabled(preferences);
        boolean bgServiceEnabled = WebClipboardPreferences.isEnabled(preferences);
        String webUrl = WebClipboardPreferences.getWebUrl(preferences);
        String hubToken = WebClipboardPreferences.getHubToken(preferences);
        String hubDevice = WebClipboardPreferences.getHubDevice(preferences);
        boolean hasE2eeKey = WebClipboardPreferences.hasHubE2eeKey(preferences);
        String e2eeKfp = WebClipboardPreferences.getHubE2eeKeyFingerprint(preferences);
        boolean paired = !hubToken.isEmpty() && !e2eeKfp.isEmpty();

        List<GboardPatchesSettingsContract.StatusBlock> statusBlocks = new ArrayList<>();
        if (hubEnabled) {
            if (!paired) {
                String warnDetail = hasE2eeKey && e2eeKfp.isEmpty()
                        ? "Recovery key unreadable — tap Connect Server to re-link."
                        : "Tap Connect Server to sign in and link this keyboard.";
                statusBlocks.add(new GboardPatchesSettingsContract.StatusBlock(
                        "Not connected",
                        warnDetail,
                        GboardPatchesSettingsContract.StatusTone.WARNING));
            } else {
                String stateTitle = U32HubSyncClient.isSseRunning()
                        ? "Connected"
                        : "Ready to sync";
                String stateDetail = U32HubSyncClient.isSseRunning()
                        ? shortHost(webUrl) + " · " + hubDevice
                        : "Syncs on copy & keyboard open · " + shortHost(webUrl);
                statusBlocks.add(new GboardPatchesSettingsContract.StatusBlock(
                        stateTitle,
                        stateDetail,
                        GboardPatchesSettingsContract.StatusTone.INFO));
            }
        }

        List<GboardPatchesSettingsContract.Row> rows = new ArrayList<>();
        rows.add(new GboardPatchesSettingsContract.ToggleRow(
                "Enable Clipboard Sync",
                "",
                true,
                hubEnabled,
                value -> {
                    WebClipboardPreferences.setHubEnabled(preferences, value);
                    if (value) {
                        GboardClipboardSnapshotReconciler.ensureInstalled(context);
                        U32HubSyncClient.pullSinceIfNeededAsync(context, false);
                        if (GboardWebClipboardCaptureBootstrap.isWindowVisible()) {
                            U32HubSyncClient.startSseIfEnabled(context);
                        }
                        if (bgServiceEnabled) {
                            WebClipboardTileController.applyEnabled(context, true);
                        }
                    } else {
                        U32HubSyncClient.stopSse();
                        if (bgServiceEnabled) {
                            WebClipboardTileController.applyEnabled(context, false);
                        }
                    }
                    GboardPatchesSettingsContract.refresh(host);
                }));

        if (!paired) {
            rows.add(new GboardPatchesSettingsContract.CommandRow(
                    "Connect Server",
                    "Sign in in your browser to link automatically.",
                    true,
                    () -> launchBrowserConnect(host, preferences)));
        } else {
            rows.add(new GboardPatchesSettingsContract.CommandRow(
                    "Open Web Clipboard",
                    shortHost(webUrl),
                    true,
                    () -> openWebClipboard(host, preferences)));
            if (hubEnabled) {
                rows.add(new GboardPatchesSettingsContract.CommandRow(
                        "Sync Now",
                        "Refresh latest clips",
                        true,
                        () -> U32HubSyncClient.pullSinceIfNeededAsync(context, true)));
                rows.add(new GboardPatchesSettingsContract.ToggleRow(
                        "Background Live Sync",
                        "Keep Quick Settings Tile active when Gboard is closed.",
                        true,
                        bgServiceEnabled,
                        value -> {
                            WebClipboardTileController.applyEnabled(context, value);
                            GboardPatchesSettingsContract.refresh(host);
                        }));
            }
        }

        String connSummary = paired
                ? shortHost(webUrl) + " · " + hubDevice
                : "Server URL, manual setup & privacy";
        ConnectionSettingsFeature connectionFeature = new ConnectionSettingsFeature(preferences);
        rows.add(new GboardPatchesSettingsContract.NavigationRow(
                "Connection & Security",
                connSummary,
                true,
                () -> GboardPatchesSettingsContract.openFeature(host, connectionFeature)));

        return new GboardPatchesSettingsContract.Screen(
                ENTRY_TITLE,
                HEADER_BADGE,
                ENTRY_TITLE,
                HEADER_SUMMARY,
                statusBlocks,
                Collections.singletonList(new GboardPatchesSettingsContract.Section(null, rows)),
                GboardPatchesSettingsContract.RefreshPolicy.liveStatusOnly(1_000L),
                GboardPatchesSettingsContract.PanelStyle.FLAT);
    }

    GboardPatchesSettingsContract.Screen buildConnectionScreen(
            GboardPatchesSettingsContract.FeatureHost host,
            SharedPreferences preferences) {
        Context context = host.getContext();
        WebClipboardPreferences.ensureDefaults(preferences);

        boolean hubEnabled = WebClipboardPreferences.isHubEnabled(preferences);
        String webUrl = WebClipboardPreferences.getWebUrl(preferences);
        String hubUrl = WebClipboardPreferences.getHubUrl(preferences);
        String hubToken = WebClipboardPreferences.getHubToken(preferences);
        String hubDevice = WebClipboardPreferences.getHubDevice(preferences);
        boolean hubSyncSensitive = WebClipboardPreferences.isHubSyncSensitive(preferences);
        boolean hasE2eeKey = WebClipboardPreferences.hasHubE2eeKey(preferences);
        String e2eeKey = WebClipboardPreferences.getHubE2eeKey(preferences);
        String e2eeKfp = WebClipboardPreferences.getHubE2eeKeyFingerprint(preferences);

        String tokenMask = hubToken.isEmpty()
                ? "Not set"
                : (hubToken.length() > 10 ? hubToken.substring(0, 10) + "..." : "Set");
        String e2eeMask;
        if (!hasE2eeKey) {
            e2eeMask = "Not set";
        } else if (e2eeKfp.isEmpty()) {
            e2eeMask = "Unreadable";
        } else {
            e2eeMask = "Set";
        }

        List<GboardPatchesSettingsContract.Row> connRows = new ArrayList<>();
        connRows.add(new GboardPatchesSettingsContract.CommandRow(
                "Connect Server",
                "Sign in in your browser to link automatically.",
                true,
                () -> launchBrowserConnect(host, preferences)));
        connRows.add(new GboardPatchesSettingsContract.SelectorRow(
                "Server Web Address",
                "",
                webUrl,
                true,
                () -> GboardPatchesSettingsContract.showTextInputDialog(host,
                        "Server Web Address",
                        WebClipboardPreferences.DEFAULT_WEB_URL,
                        webUrl,
                        value -> {
                            try {
                                WebClipboardPreferences.setWebUrl(preferences, value);
                                GboardPatchesSettingsContract.refresh(host);
                            } catch (IllegalArgumentException invalid) {
                                GboardPatchesSettingsContract.showMessage(host,
                                        invalid.getMessage() != null
                                                ? invalid.getMessage()
                                                : "Use an https:// URL.");
                            }
                        })));
        connRows.add(new GboardPatchesSettingsContract.SelectorRow(
                "Sync Hub Address",
                "",
                hubUrl,
                true,
                () -> GboardPatchesSettingsContract.showTextInputDialog(host,
                        "Sync Hub Address",
                        WebClipboardPreferences.DEFAULT_HUB_URL,
                        hubUrl,
                        value -> {
                            try {
                                WebClipboardPreferences.setHubUrl(preferences, value);
                                U32HubSyncClient.stopSse();
                                if (GboardWebClipboardCaptureBootstrap.isWindowVisible()) {
                                    U32HubSyncClient.startSseIfEnabled(context);
                                }
                                GboardPatchesSettingsContract.refresh(host);
                            } catch (IllegalArgumentException invalid) {
                                GboardPatchesSettingsContract.showMessage(host,
                                        invalid.getMessage() != null
                                                ? invalid.getMessage()
                                                : "Use an https:// or Tailscale URL.");
                            }
                        })));
        connRows.add(new GboardPatchesSettingsContract.SelectorRow(
                "Device Name",
                "",
                hubDevice,
                true,
                () -> GboardPatchesSettingsContract.showTextInputDialog(host,
                        "Device Name",
                        "Pixel 9 Pro XL",
                        hubDevice,
                        value -> {
                            WebClipboardPreferences.setHubDevice(preferences, value);
                            GboardPatchesSettingsContract.refresh(host);
                        })));
        connRows.add(new GboardPatchesSettingsContract.ToggleRow(
                "Sync Sensitive Clips",
                "Off by default: skips passwords and OTP codes.",
                true,
                hubSyncSensitive,
                value -> {
                    WebClipboardPreferences.setHubSyncSensitive(preferences, value);
                    GboardPatchesSettingsContract.refresh(host);
                }));

        List<GboardPatchesSettingsContract.Row> manualRows = new ArrayList<>();
        manualRows.add(pastePairingRow(host, context, preferences));
        manualRows.add(new GboardPatchesSettingsContract.SelectorRow(
                "Device Sync Token",
                "",
                tokenMask,
                true,
                () -> GboardPatchesSettingsContract.showTextInputDialog(host,
                        "Device Sync Token",
                        "clip_...",
                        hubToken,
                        value -> {
                            WebClipboardPreferences.setHubToken(preferences, value);
                            U32HubSyncClient.stopSse();
                            if (GboardWebClipboardCaptureBootstrap.isWindowVisible()) {
                                U32HubSyncClient.startSseIfEnabled(context);
                            }
                            GboardPatchesSettingsContract.refresh(host);
                        })));
        manualRows.add(new GboardPatchesSettingsContract.SelectorRow(
                "Recovery Encryption Key",
                "",
                e2eeMask,
                true,
                () -> GboardPatchesSettingsContract.showSecretInputDialog(host,
                        "Recovery Encryption Key",
                        "u32k1_... (leave blank to clear)",
                        e2eeKey,
                        value -> {
                            try {
                                WebClipboardPreferences.setHubE2eeKey(preferences, value);
                                U32HubSyncClient.invalidateCryptoCache();
                                if (!WebClipboardPreferences.getHubE2eeKey(preferences).isEmpty()) {
                                    if (hubEnabled && !hubToken.isEmpty()) {
                                        U32HubSyncClient.pullSinceIfNeededAsync(context, true);
                                        if (GboardWebClipboardCaptureBootstrap.isWindowVisible()) {
                                            U32HubSyncClient.startSseIfEnabled(context);
                                        }
                                    }
                                } else {
                                    U32HubSyncClient.stopSse();
                                }
                                GboardPatchesSettingsContract.refresh(host);
                            } catch (IllegalArgumentException invalidKey) {
                                GboardPatchesSettingsContract.showMessage(
                                        host, "Invalid Recovery Key (must be u32k1_...).");
                            }
                        })));
        manualRows.add(new GboardPatchesSettingsContract.CommandRow(
                "Generate New Recovery Key",
                "Replaces the local recovery key to share manually.",
                true,
                () -> {
                    String generated = U32ClipCrypto.generateRoomKey();
                    WebClipboardPreferences.setHubE2eeKey(preferences, generated);
                    U32HubSyncClient.invalidateCryptoCache();
                    GboardPatchesSettingsContract.refresh(host);
                    GboardPatchesSettingsContract.showSecretInputDialog(host,
                            "New Recovery Encryption Key",
                            "u32k1_...",
                            generated,
                            value -> {
                                try {
                                    WebClipboardPreferences.setHubE2eeKey(preferences, value);
                                    U32HubSyncClient.invalidateCryptoCache();
                                    GboardPatchesSettingsContract.refresh(host);
                                } catch (IllegalArgumentException invalidKey) {
                                    GboardPatchesSettingsContract.showMessage(
                                            host, "Invalid Recovery Key (must be u32k1_...).");
                                }
                            });
                }));

        return new GboardPatchesSettingsContract.Screen(
                "Connection & Security",
                HEADER_BADGE,
                "Connection & Security",
                "",
                Collections.emptyList(),
                Arrays.asList(
                        new GboardPatchesSettingsContract.Section("Connection", connRows),
                        new GboardPatchesSettingsContract.Section("Manual & Recovery", manualRows)),
                GboardPatchesSettingsContract.RefreshPolicy.none(),
                GboardPatchesSettingsContract.PanelStyle.FLAT);
    }

    private void launchBrowserConnect(
            GboardPatchesSettingsContract.FeatureHost host,
            SharedPreferences preferences) {
        String webUrl = WebClipboardPreferences.getWebUrl(preferences);
        if (!WebClipboardPreferences.isSecureOrTailscaleUrl(webUrl)) {
            GboardPatchesSettingsContract.showMessage(
                    host, "Only https:// or Tailscale/localhost http:// URLs are allowed.");
            return;
        }
        String state = WebClipboardPreferences.issuePairingState(preferences);
        String device = urlEncode(WebClipboardPreferences.getHubDevice(preferences));
        String connectUrl = webUrl + "/clip?pair=gboard&device=" + device + "&state=" + state;
        GboardPatchesSettingsContract.openExternalUrl(host, connectUrl);
    }

    private void openWebClipboard(
            GboardPatchesSettingsContract.FeatureHost host,
            SharedPreferences preferences) {
        String webUrl = WebClipboardPreferences.getWebUrl(preferences);
        if (!WebClipboardPreferences.isSecureOrTailscaleUrl(webUrl)) {
            GboardPatchesSettingsContract.showMessage(
                    host, "Only https:// or Tailscale/localhost http:// URLs are allowed.");
            return;
        }
        GboardPatchesSettingsContract.openExternalUrl(host, webUrl + "/clip");
    }

    private GboardPatchesSettingsContract.CommandRow pastePairingRow(
            GboardPatchesSettingsContract.FeatureHost host,
            Context context,
            SharedPreferences preferences) {
        return new GboardPatchesSettingsContract.CommandRow(
                "Paste Setup Link",
                "Import u32clip://pair?..., JSON, or u32k1_ key from clipboard.",
                true,
                () -> {
                    String prefill = peekClipboardPairingCandidate(context);
                    GboardPatchesSettingsContract.showTextInputDialog(host,
                            "Paste Setup Link",
                            "u32clip://pair?..., JSON, u32k1_..., or clip_...",
                            prefill,
                            value -> {
                                try {
                                    WebClipboardPreferences.PairingResult result =
                                            WebClipboardPreferences.applyPairingBundle(preferences, value);
                                    U32HubSyncClient.invalidateCryptoCache();
                                    GboardClipboardSnapshotReconciler.ensureInstalled(context);
                                    U32HubSyncClient.stopSse();
                                    if (!WebClipboardPreferences.getHubToken(preferences).isEmpty()
                                            && !WebClipboardPreferences.getHubE2eeKey(preferences).isEmpty()) {
                                        U32HubSyncClient.pullSinceIfNeededAsync(context, true);
                                        if (GboardWebClipboardCaptureBootstrap.isWindowVisible()) {
                                            U32HubSyncClient.startSseIfEnabled(context);
                                        }
                                    }
                                    GboardPatchesSettingsContract.refresh(host);
                                    GboardPatchesSettingsContract.showMessage(host, result.summary);
                                } catch (IllegalArgumentException invalid) {
                                    GboardPatchesSettingsContract.showMessage(
                                            host,
                                            invalid.getMessage() != null ? invalid.getMessage() : "Invalid setup link.");
                                }
                            });
                });
    }

    private final class ConnectionSettingsFeature implements GboardPatchesSettingsContract.Feature {
        private final SharedPreferences explicitPreferences;

        ConnectionSettingsFeature(SharedPreferences explicitPreferences) {
            this.explicitPreferences = explicitPreferences;
        }

        @Override
        public String getEntryTitle() {
            return "Connection & Security";
        }

        @Override
        public String getEntrySummary() {
            return "Server URL, manual setup & privacy.";
        }

        @Override
        public GboardPatchesSettingsContract.Screen buildScreen(
                GboardPatchesSettingsContract.FeatureHost host) {
            SharedPreferences prefs = explicitPreferences != null
                    ? explicitPreferences
                    : WebClipboardPreferences.preferences(host.getContext());
            return buildConnectionScreen(host, prefs);
        }
    }

    private static String shortHost(String url) {
        if (url == null || url.isEmpty()) {
            return "";
        }
        String s = url.replaceFirst("^https?://", "");
        int slash = s.indexOf('/');
        return slash >= 0 ? s.substring(0, slash) : s;
    }

    private static String urlEncode(String val) {
        try {
            return URLEncoder.encode(val == null ? "" : val, StandardCharsets.UTF_8.name());
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String peekClipboardPairingCandidate(Context context) {
        if (context == null) {
            return "";
        }
        try {
            ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) {
                return "";
            }
            ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) {
                return "";
            }
            CharSequence seq = clip.getItemAt(0).coerceToText(context);
            if (seq == null) {
                return "";
            }
            String text = seq.toString().trim();
            if (text.startsWith("u32clip://")
                    || text.startsWith("u32k1_")
                    || text.startsWith("clip_")
                    || (text.startsWith("{") && text.contains("u32k1_"))) {
                return text;
            }
        } catch (Throwable ignored) {
            // Clipboard may be restricted outside foreground focus.
        }
        return "";
    }
}
