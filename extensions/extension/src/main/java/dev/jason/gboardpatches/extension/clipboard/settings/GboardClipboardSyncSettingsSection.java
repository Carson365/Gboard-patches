package dev.jason.gboardpatches.extension.clipboard;

import android.content.ClipData;
import android.content.ClipboardManager;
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
            "Encrypted clipboard sync with Windows & u32.top/clip over Tailscale "
                    + "(Quick Settings Tile Recommended for background live sync).";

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
            return "Off. Tap to pair with u32.top/clip.";
        }
        if (hubToken.isEmpty() || e2eeKfp.isEmpty()) {
            return "Setup incomplete — paste pairing bundle from u32.top/clip.";
        }
        if (U32HubSyncClient.isSseRunning()) {
            return "Live E2EE connected · kfp " + shortKfp(e2eeKfp);
        }
        return "Active E2EE (" + hubUrl + ")";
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
        if (!hasE2eeKey) {
            e2eeMask = "Not set";
        } else if (e2eeKfp.isEmpty()) {
            e2eeMask = "Keystore error — re-enter";
        } else {
            e2eeMask = "Set · kfp " + shortKfp(e2eeKfp) + (keyStoreWrapped ? " (Hardware)" : "");
        }

        String statusText;
        if (hubToken.isEmpty()) {
            statusText = "Needs pairing bundle or device token";
        } else if (hasE2eeKey && e2eeKfp.isEmpty()) {
            statusText = "E2EE key unreadable — paste Room Key again";
        } else if (e2eeKfp.isEmpty()) {
            statusText = "Needs E2EE Room Key";
        } else if (U32HubSyncClient.isSseRunning()) {
            statusText = "Live SSE connected · kfp " + e2eeKfp;
        } else {
            statusText = "Active E2EE (on copy & keyboard open) · kfp " + e2eeKfp;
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
        syncRows.add(new GboardPatchesSettingsContract.CommandRow(
                "Paste Pairing Setup",
                "Copy the setup bundle from u32.top/clip -> Setup, then tap here to configure everything at once.",
                true,
                () -> {
                    String prefill = peekClipboardPairingCandidate(context);
                    GboardPatchesSettingsContract.showTextInputDialog(host,
                            "Paste Pairing Setup",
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
                                            invalid.getMessage() != null ? invalid.getMessage() : "Invalid pairing data.");
                                }
                            });
                }));
        if (hubEnabled) {
            syncRows.add(new GboardPatchesSettingsContract.DetailRow(
                    "Sync Status",
                    statusText,
                    true,
                    true));
            syncRows.add(new GboardPatchesSettingsContract.CommandRow(
                    "Sync Now",
                    "Pull latest clips from " + hubUrl + " immediately.",
                    !hubToken.isEmpty() && !e2eeKfp.isEmpty(),
                    () -> U32HubSyncClient.pullSinceIfNeededAsync(context, true)));
            syncRows.add(new GboardPatchesSettingsContract.ToggleRow(
                    "Background Live SSE",
                    "Keeps a persistent service & Quick Settings Tile active when Gboard is closed.",
                    true,
                    bgServiceEnabled,
                    value -> {
                        WebClipboardTileController.applyEnabled(context, value);
                        GboardPatchesSettingsContract.refresh(host);
                    }));
        }

        List<GboardPatchesSettingsContract.Row> advancedRows = new ArrayList<>();
        advancedRows.add(new GboardPatchesSettingsContract.SelectorRow(
                "E2EE Room Key",
                "Shared u32k1_ key across Pixel, Windows & u32.top/clip.",
                e2eeMask,
                true,
                () -> GboardPatchesSettingsContract.showSecretInputDialog(host,
                        "E2EE Room Key",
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
                                        host, "Invalid Room Key (must be u32k1_...).");
                            }
                        })));
        advancedRows.add(new GboardPatchesSettingsContract.SelectorRow(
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
        advancedRows.add(new GboardPatchesSettingsContract.SelectorRow(
                "Device Sync Token",
                "Generated on u32.top/clip -> Setup.",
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
        advancedRows.add(new GboardPatchesSettingsContract.SelectorRow(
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
        advancedRows.add(new GboardPatchesSettingsContract.CommandRow(
                "Generate New E2EE Room Key",
                "Creates and saves a fresh 256-bit u32k1_... key locally to share with other devices.",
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
                                try {
                                    WebClipboardPreferences.setHubE2eeKey(preferences, value);
                                    U32HubSyncClient.invalidateCryptoCache();
                                    GboardPatchesSettingsContract.refresh(host);
                                } catch (IllegalArgumentException invalidKey) {
                                    GboardPatchesSettingsContract.showMessage(
                                            host, "Invalid Room Key (must be u32k1_...).");
                                }
                            });
                }));
        advancedRows.add(new GboardPatchesSettingsContract.ToggleRow(
                "Sync Sensitive Clips",
                "Off by default: skips Android sensitive/OTP/password entries.",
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
                        new GboardPatchesSettingsContract.Section("Sync", syncRows),
                        new GboardPatchesSettingsContract.Section("Encryption & Connection", advancedRows)),
                GboardPatchesSettingsContract.RefreshPolicy.liveStatusOnly(1_000L));
    }

    private static String shortKfp(String kfp) {
        if (kfp == null || kfp.isEmpty()) {
            return "";
        }
        return kfp.length() > 8 ? kfp.substring(0, 8) + "..." : kfp;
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
