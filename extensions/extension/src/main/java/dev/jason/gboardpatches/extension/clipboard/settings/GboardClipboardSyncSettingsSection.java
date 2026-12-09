package dev.jason.gboardpatches.extension.clipboard;

import android.content.Context;
import android.content.SharedPreferences;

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
    private static final String HEADER_BADGE = "u32.top";
    private static final String ENTRY_TITLE = "u32.top Hub Sync";
    private static final String HEADER_SUMMARY =
            "Universal clipboard sync across Pixel, Windows & u32.top/clip over Tailscale "
                    + "(Quick Settings Tile Recommended for background SSE).";

    GboardClipboardSyncSettingsSection(Context context) {
    }

    static GboardClipboardSyncSettingsSection forTests() {
        return new GboardClipboardSyncSettingsSection(null);
    }

    String getEntryTitle() {
        return ENTRY_TITLE;
    }

    String getEntrySummary() {
        return "Sync clipboard across Pixel, Windows & u32.top/clip.";
    }

    String getEntrySummary(Context context, SharedPreferences preferences) {
        WebClipboardPreferences.ensureDefaults(preferences);
        boolean hubEnabled = WebClipboardPreferences.isHubEnabled(preferences);
        String hubUrl = WebClipboardPreferences.getHubUrl(preferences);
        String hubToken = WebClipboardPreferences.getHubToken(preferences);
        String e2eeKfp = WebClipboardPreferences.getHubE2eeKeyFingerprint(preferences);
        if (!hubEnabled) {
            return "Off. Sync clipboard with Windows & u32.top/clip.";
        }
        if (hubToken.isEmpty()) {
            return "Enabled, waiting for Device Sync Token.";
        }
        if (e2eeKfp.isEmpty()) {
            return "Enabled, waiting for E2EE Room Key.";
        }
        if (U32HubSyncClient.isSseRunning()) {
            return "Live E2EE SSE connected to " + hubUrl;
        }
        return "E2EE syncing with " + hubUrl;
    }

    GboardPatchesSettingsContract.Screen buildHomeScreen(
            GboardPatchesSettingsContract.FeatureHost host,
            SharedPreferences preferences) {
        Context context = host.getContext();
        WebClipboardPreferences.ensureDefaults(preferences);

        boolean hubEnabled = WebClipboardPreferences.isHubEnabled(preferences);
        boolean bgServiceEnabled = WebClipboardPreferences.isEnabled(preferences);
        String hubUrl = WebClipboardPreferences.getHubUrl(preferences);
        String hubToken = WebClipboardPreferences.getHubToken(preferences);
        String hubDevice = WebClipboardPreferences.getHubDevice(preferences);
        boolean hubSyncSensitive = WebClipboardPreferences.isHubSyncSensitive(preferences);
        boolean hasE2eeKey = WebClipboardPreferences.hasHubE2eeKey(preferences);
        String e2eeKey = WebClipboardPreferences.getHubE2eeKey(preferences);
        String e2eeKfp = WebClipboardPreferences.getHubE2eeKeyFingerprint(preferences);
        boolean keyStoreWrapped = WebClipboardPreferences.isHubE2eeKeyStoreWrapped(preferences);
        String tokenMask = hubToken.isEmpty()
                ? "Not set"
                : (hubToken.length() > 10 ? hubToken.substring(0, 10) + "..." : "Set");
        String e2eeMask;
        String e2eeKfpSummary;
        if (!hasE2eeKey) {
            e2eeMask = "Not set";
            e2eeKfpSummary = "Not configured — sync paused until E2EE key is set";
        } else if (e2eeKfp.isEmpty()) {
            e2eeMask = "Unreadable";
            e2eeKfpSummary = "Keystore unwrap failed — sync paused";
        } else {
            e2eeMask = "Set (" + e2eeKfp.substring(0, 8) + "...)";
            e2eeKfpSummary = keyStoreWrapped ? e2eeKfp + " (AndroidKeyStore)" : e2eeKfp;
        }

        String statusText;
        if (!hubEnabled) {
            statusText = "Disabled";
        } else if (hubToken.isEmpty()) {
            statusText = "Needs Device Sync Token";
        } else if (hasE2eeKey && e2eeKfp.isEmpty()) {
            statusText = "E2EE key error (re-enter key)";
        } else if (e2eeKfp.isEmpty()) {
            statusText = "Needs E2EE Room Key";
        } else if (U32HubSyncClient.isSseRunning()) {
            statusText = "Live E2EE SSE connected (" + hubUrl + ")";
        } else {
            statusText = "Active E2EE v2 (syncs on copy & keyboard open)";
        }

        List<GboardPatchesSettingsContract.Row> syncRows = new ArrayList<>();
        syncRows.add(new GboardPatchesSettingsContract.ToggleRow(
                "Enable u32.top Hub Sync",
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
        syncRows.add(new GboardPatchesSettingsContract.ToggleRow(
                "Background Live SSE Service",
                "Keeps a persistent foreground service & Quick Settings Tile for instant Windows -> Pixel sync when Gboard is closed.",
                true,
                bgServiceEnabled,
                value -> {
                    WebClipboardTileController.applyEnabled(context, value);
                    GboardPatchesSettingsContract.refresh(host);
                }));
        syncRows.add(new GboardPatchesSettingsContract.DetailRow(
                "Sync Status",
                statusText,
                true,
                true));
        syncRows.add(new GboardPatchesSettingsContract.CommandRow(
                "Sync Now",
                "Pull latest item from u32.top/clip immediately.",
                hubEnabled && !hubToken.isEmpty() && !e2eeKfp.isEmpty(),
                () -> U32HubSyncClient.pullSinceIfNeededAsync(context, true)));

        List<GboardPatchesSettingsContract.Row> connectionRows = new ArrayList<>();
        connectionRows.add(new GboardPatchesSettingsContract.SelectorRow(
                "Hub URL",
                hubUrl,
                hubUrl,
                true,
                () -> GboardPatchesSettingsContract.showTextInputDialog(host,
                        "u32.top Hub URL",
                        WebClipboardPreferences.DEFAULT_HUB_URL,
                        hubUrl,
                        value -> {
                            WebClipboardPreferences.setHubUrl(preferences, value);
                            U32HubSyncClient.stopSse();
                            if (GboardWebClipboardCaptureBootstrap.isWindowVisible()) {
                                U32HubSyncClient.startSseIfEnabled(context);
                            }
                            GboardPatchesSettingsContract.refresh(host);
                        })));
        connectionRows.add(new GboardPatchesSettingsContract.SelectorRow(
                "Device Sync Token",
                "Generate on u32.top/clip -> Device Sync Setup",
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
        connectionRows.add(new GboardPatchesSettingsContract.SelectorRow(
                "Device Name",
                hubDevice,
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

        List<GboardPatchesSettingsContract.Row> e2eeRows = new ArrayList<>();
        e2eeRows.add(new GboardPatchesSettingsContract.SelectorRow(
                "E2EE Room Key",
                "Zero-knowledge AES-256-GCM key shared with Windows & u32.top/clip. Hub cannot read clips.",
                e2eeMask,
                true,
                () -> GboardPatchesSettingsContract.showSecretInputDialog(host,
                        "E2EE Room Key",
                        "u32k1_... (leave blank to clear)",
                        e2eeKey,
                        value -> {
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
                        })));
        e2eeRows.add(new GboardPatchesSettingsContract.DetailRow(
                "Key Fingerprint (kfp)",
                e2eeKfpSummary,
                true,
                true));
        e2eeRows.add(new GboardPatchesSettingsContract.CommandRow(
                "Generate New E2EE Room Key",
                "Creates a random 256-bit u32k1_... key locally so you can share it to other devices.",
                true,
                () -> {
                    String generated = U32ClipCrypto.generateRoomKey();
                    WebClipboardPreferences.setHubE2eeKey(preferences, generated);
                    U32HubSyncClient.invalidateCryptoCache();
                    GboardPatchesSettingsContract.refresh(host);
                    GboardPatchesSettingsContract.showSecretInputDialog(host,
                            "New E2EE Room Key",
                            "u32k1_...",
                            generated,
                            value -> {
                                WebClipboardPreferences.setHubE2eeKey(preferences, value);
                                U32HubSyncClient.invalidateCryptoCache();
                                GboardPatchesSettingsContract.refresh(host);
                            });
                }));

        List<GboardPatchesSettingsContract.Row> privacyRows = new ArrayList<>();
        privacyRows.add(new GboardPatchesSettingsContract.ToggleRow(
                "Sync Sensitive Clips (OTP / Passwords)",
                "Off by default: skips Android EXTRA_IS_SENSITIVE and Gboard sensitive rows.",
                true,
                hubSyncSensitive,
                value -> {
                    WebClipboardPreferences.setHubSyncSensitive(preferences, value);
                    GboardPatchesSettingsContract.refresh(host);
                }));

        return new GboardPatchesSettingsContract.Screen(
                ENTRY_TITLE,
                HEADER_BADGE,
                ENTRY_TITLE,
                HEADER_SUMMARY,
                Collections.emptyList(),
                Arrays.asList(
                        new GboardPatchesSettingsContract.Section("u32.top Hub Sync", syncRows),
                        new GboardPatchesSettingsContract.Section("Connection & Identity", connectionRows),
                        new GboardPatchesSettingsContract.Section("End-to-End Encryption", e2eeRows),
                        new GboardPatchesSettingsContract.Section("Privacy", privacyRows)),
                GboardPatchesSettingsContract.RefreshPolicy.liveStatusOnly(1_000L));
    }
}
