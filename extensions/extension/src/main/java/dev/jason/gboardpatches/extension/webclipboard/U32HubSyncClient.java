package dev.jason.gboardpatches.extension.webclipboard;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import dev.jason.gboardpatches.extension.clipboard.GboardClipboardRuntime;

public final class U32HubSyncClient {
    private static final String TAG = "GboardWebClipboard";
    private static final String EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE";
    private static final long ECHO_WINDOW_MS = 5_000L;
    private static final long MIN_PULL_INTERVAL_MS = 2_500L;
    static final long SSE_CLOSE_GRACE_MS = 7_000L;
    private static final int MAX_HUB_SOURCE_LENGTH = 48;
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS = 8_000;
    private static final int MAX_ERROR_BODY_BYTES = 512;
    private static final int MAX_ERROR_BODY_LOG_CHARS = 256;

    private static final ExecutorService IO_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "U32ClipHubIO");
        t.setDaemon(true);
        return t;
    });
    private static final ScheduledExecutorService SSE_STOP_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "U32ClipHubSseGrace");
                t.setDaemon(true);
                return t;
            });
    private static final WebClipboardEchoSuppressor ECHO_SUPPRESSOR =
            new WebClipboardEchoSuppressor(ECHO_WINDOW_MS);
    private static final ClipboardHubDedupeTracker DEDUPE_TRACKER = new ClipboardHubDedupeTracker();
    private static final ConcurrentHashMap<String, Long> SELF_SUPPRESSED_SHAS =
            new ConcurrentHashMap<>();
    private static final Object PUSH_LOCK = new Object();
    private static final Object PENDING_DELETE_LOCK = new Object();
    private static final AtomicLong LAST_PULL_AT_MS = new AtomicLong(0L);
    private static final AtomicBoolean SSE_RUNNING = new AtomicBoolean(false);
    /** Window for delete→insert replace-edit coalescing. */
    private static final long PENDING_DELETE_EDIT_WINDOW_MS = 1_200L;
    private static volatile String lastPushedSha = "";
    private static volatile long lastPushedAtMs = 0L;
    private static volatile String pendingDeletedText = "";
    private static volatile long pendingDeletedUntilMs = 0L;
    private static volatile long lastKnownServerTsMs = 0L;
    private static volatile long lastClearedServerTsMs = 0L;
    private static volatile Thread sseThread;
    private static volatile HttpURLConnection activeSseConn;
    private static volatile boolean sseConnectedHealthy;
    private static volatile boolean sseConnecting;
    private static ScheduledFuture<?> pendingSseStop;
    private static long sseStopGeneration;
    private static volatile String cachedRoomKey = "";
    private static volatile U32ClipCrypto cachedCrypto;

    private U32HubSyncClient() {
    }

    public static void invalidateCryptoCache() {
        cachedRoomKey = "";
        cachedCrypto = null;
    }

    static U32ClipCrypto getCrypto(SharedPreferences prefs) {
        String raw = WebClipboardPreferences.getHubE2eeKey(prefs);
        if (raw == null || raw.isEmpty()) {
            cachedRoomKey = "";
            cachedCrypto = null;
            return null;
        }
        U32ClipCrypto existing = cachedCrypto;
        if (existing != null && raw.equals(cachedRoomKey)) {
            return existing;
        }
        try {
            U32ClipCrypto created = U32ClipCrypto.fromRoomKey(raw);
            cachedRoomKey = raw;
            cachedCrypto = created;
            return created;
        } catch (Throwable t) {
            logWarn("u32 invalid E2EE room key", t);
            return null;
        }
    }

    public static boolean isSensitiveClip(ClipData clipData) {
        if (clipData == null) {
            return false;
        }
        try {
            ClipDescription desc = clipData.getDescription();
            if (desc == null) {
                return false;
            }
            PersistableBundle extras = desc.getExtras();
            if (extras != null && extras.getBoolean(EXTRA_IS_SENSITIVE, false)) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public static boolean shouldSkipClip(Context context, ClipData clipData) {
        if (!isSensitiveClip(clipData)) {
            return false;
        }
        if (context == null) {
            return true;
        }
        SharedPreferences prefs = WebClipboardPreferences.preferences(context);
        return !WebClipboardPreferences.isHubSyncSensitive(prefs);
    }

    public static boolean isSensitiveSyncAllowed(Context context) {
        if (context == null) {
            return false;
        }
        SharedPreferences prefs = WebClipboardPreferences.preferences(context);
        return WebClipboardPreferences.isHubSyncSensitive(prefs);
    }

    public static String getLastSyncedSha() {
        return lastPushedSha;
    }

    public static boolean isConfigured(Context context) {
        if (context == null) {
            return false;
        }
        SharedPreferences prefs = WebClipboardPreferences.preferences(context);
        String hubUrl = WebClipboardPreferences.getHubUrl(prefs);
        return WebClipboardPreferences.isHubEnabled(prefs)
                && !WebClipboardPreferences.getHubToken(prefs).isEmpty()
                && WebClipboardPreferences.isSecureOrTailscaleUrl(hubUrl)
                && getCrypto(prefs) != null;
    }

    static String normalizeSource(String source) {
        if (source == null) {
            return "";
        }
        String trimmed = source.trim();
        if (trimmed.length() <= MAX_HUB_SOURCE_LENGTH) {
            return trimmed;
        }
        return trimmed.substring(0, MAX_HUB_SOURCE_LENGTH);
    }

    static boolean isSameSourceDevice(String localDevice, String remoteSource) {
        String localNorm = normalizeSource(localDevice);
        String remoteNorm = normalizeSource(remoteSource);
        return !localNorm.isEmpty() && localNorm.equals(remoteNorm);
    }

    static void markSelfSuppressedSha(String sha) {
        if (sha == null || sha.isEmpty()) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        for (Map.Entry<String, Long> entry : SELF_SUPPRESSED_SHAS.entrySet()) {
            Long until = entry.getValue();
            if (until == null || now >= until) {
                SELF_SUPPRESSED_SHAS.remove(entry.getKey(), until);
            }
        }
        SELF_SUPPRESSED_SHAS.put(sha, now + ECHO_WINDOW_MS);
    }

    public static boolean shouldSuppressLocalUpdate(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        String sha = sha256Hex(text);
        Long until = SELF_SUPPRESSED_SHAS.get(sha);
        return until != null && SystemClock.elapsedRealtime() < until;
    }

    public static boolean shouldSuppressLocalDelete(String text) {
        return shouldSuppressLocalUpdate(text);
    }

    public static void markPrimaryClipUpdate(String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        String sha = sha256Hex(text);
        synchronized (PUSH_LOCK) {
            long now = SystemClock.elapsedRealtime();
            ECHO_SUPPRESSOR.markWebApplied(text, now);
            DEDUPE_TRACKER.remember(text, now);
            lastPushedSha = sha;
            lastPushedAtMs = now;
        }
    }

    /** Remember a local Gboard clipboard delete so a near-term insert can be treated as an edit. */
    public static void rememberLocalDelete(String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        synchronized (PENDING_DELETE_LOCK) {
            pendingDeletedText = text;
            pendingDeletedUntilMs = now + PENDING_DELETE_EDIT_WINDOW_MS;
        }
        DEDUPE_TRACKER.remember(text, now);
    }

    /**
     * If a local delete just happened, consume it and return the deleted text so the caller can
     * push an edit instead of a new hub entry.
     */
    public static String consumePendingDeletedTextForEdit(String newText) {
        if (newText == null || newText.isEmpty()) {
            return null;
        }
        synchronized (PENDING_DELETE_LOCK) {
            long now = SystemClock.elapsedRealtime();
            String old = pendingDeletedText;
            if (old == null || old.isEmpty()) {
                return null;
            }
            if (now > pendingDeletedUntilMs) {
                return null;
            }
            if (old.equals(newText)) {
                pendingDeletedText = "";
                pendingDeletedUntilMs = 0L;
                return null;
            }
            if (!looksLikeTextEdit(old, newText)) {
                return null;
            }
            pendingDeletedText = "";
            pendingDeletedUntilMs = 0L;
            return old;
        }
    }

    static boolean looksLikeTextEdit(String oldText, String newText) {
        if (oldText == null || newText == null || oldText.isEmpty() || newText.isEmpty()) {
            return false;
        }
        if (oldText.contains(newText) || newText.contains(oldText)) {
            return true;
        }
        int max = Math.max(oldText.length(), newText.length());
        int min = Math.min(oldText.length(), newText.length());
        if (min * 2 < max) {
            return false;
        }
        int sharedPrefix = 0;
        int limit = Math.min(oldText.length(), newText.length());
        while (sharedPrefix < limit
                && oldText.charAt(sharedPrefix) == newText.charAt(sharedPrefix)) {
            sharedPrefix++;
        }
        int sharedSuffix = 0;
        while (sharedSuffix < limit - sharedPrefix
                && oldText.charAt(oldText.length() - 1 - sharedSuffix)
                == newText.charAt(newText.length() - 1 - sharedSuffix)) {
            sharedSuffix++;
        }
        return (sharedPrefix + sharedSuffix) * 2 >= min;
    }

    public static boolean shouldSuppressDuplicateOrExtract(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        return DEDUPE_TRACKER.shouldSuppressPush(text, SystemClock.elapsedRealtime());
    }

    static boolean isSyncCredentialSecret(String text) {
        if (text == null) {
            return false;
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        if (trimmed.regionMatches(true, 0, "u32clip://pair?", 0, "u32clip://pair?".length())) {
            return true;
        }
        if (trimmed.length() >= 26 && (trimmed.startsWith("u32k1_") || trimmed.startsWith("clip_"))) {
            for (int i = 0; i < trimmed.length(); i++) {
                if (Character.isWhitespace(trimmed.charAt(i))) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    public static void pushEditAsync(Context context, String oldText, String newText) {
        if (context == null || newText == null || newText.isEmpty()
                || oldText == null || oldText.isEmpty()) {
            return;
        }
        if (isSyncCredentialSecret(newText) || isSyncCredentialSecret(oldText)) {
            return;
        }
        Context app = appCtx(context);
        if (!isConfigured(app) || shouldSuppressLocalUpdate(newText)) {
            return;
        }
        String sha = sha256Hex(newText);
        String oldSha = sha256Hex(oldText);
        if (sha.equals(oldSha)) {
            return;
        }
        synchronized (PUSH_LOCK) {
            long now = SystemClock.elapsedRealtime();
            ECHO_SUPPRESSOR.markWebApplied(newText, now);
            DEDUPE_TRACKER.remember(oldText, now);
            DEDUPE_TRACKER.remember(newText, now);
            lastPushedSha = sha;
            lastPushedAtMs = now;
        }

        IO_EXECUTOR.execute(() -> {
            try {
                SharedPreferences prefs = WebClipboardPreferences.preferences(app);
                String hubUrl = WebClipboardPreferences.getHubUrl(prefs);
                String token = WebClipboardPreferences.getHubToken(prefs);
                String device = normalizeSource(WebClipboardPreferences.getHubDevice(prefs));
                if (!WebClipboardPreferences.isHubEnabled(prefs) || token.isEmpty() || hubUrl.isEmpty()) {
                    return;
                }
                U32ClipCrypto crypto = getCrypto(prefs);
                if (crypto == null) {
                    logWarn("u32 pushEdit aborted: E2EE key missing or unreadable", null);
                    return;
                }
                JSONObject payload = new JSONObject();
                String clientId = UUID.randomUUID().toString();
                String normOld = U32ClipCrypto.normalizeNewlines(oldText);
                String normNew = U32ClipCrypto.normalizeNewlines(newText);
                payload.put("client_id", clientId);
                payload.put("kfp", crypto.getKfp());
                payload.put("kind", "text");
                payload.put("old_tag", crypto.dedupeTagText(normOld));
                payload.put("dedupe_tag", crypto.dedupeTagText(normNew));
                payload.put("sender_tag", crypto.senderTag(device));
                payload.put("ct", crypto.encryptClipPayload(
                        clientId, "text", normNew, "", device, "", "", "", "", 0));
                String resp = httpRequest(hubUrl + "/clip/api/edit", "POST", token,
                        "application/json; charset=utf-8",
                        payload.toString().getBytes(StandardCharsets.UTF_8), null, null);
                if (resp != null) {
                    JSONObject item = new JSONObject(resp).optJSONObject("item");
                    if (item != null) {
                        long tsMs = item.optLong("ts_ms", 0L);
                        if (tsMs > 0L) {
                            updateLastTs(prefs, tsMs);
                        }
                    }
                }
            } catch (Throwable t) {
                logWarn("u32 pushEdit failed", t);
            }
        });
    }

    public static void pushTextAsync(Context context, String text) {
        if (context == null || text == null || text.isEmpty() || isSyncCredentialSecret(text)) {
            return;
        }
        Context app = appCtx(context);
        if (!isConfigured(app)) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (ECHO_SUPPRESSOR.shouldSuppressClipboardEvent(text, now)) {
            return;
        }
        if (DEDUPE_TRACKER.shouldSuppressPush(text, now)) {
            return;
        }
        String sha = sha256Hex(text);
        synchronized (PUSH_LOCK) {
            now = SystemClock.elapsedRealtime();
            if (sha.equals(lastPushedSha) && (now - lastPushedAtMs) < 1_500L) {
                return;
            }
            DEDUPE_TRACKER.remember(text, now);
            lastPushedSha = sha;
            lastPushedAtMs = now;
        }

        IO_EXECUTOR.execute(() -> {
            try {
                SharedPreferences prefs = WebClipboardPreferences.preferences(app);
                String hubUrl = WebClipboardPreferences.getHubUrl(prefs);
                String token = WebClipboardPreferences.getHubToken(prefs);
                String device = normalizeSource(WebClipboardPreferences.getHubDevice(prefs));
                if (!WebClipboardPreferences.isHubEnabled(prefs) || token.isEmpty() || hubUrl.isEmpty()) {
                    return;
                }
                U32ClipCrypto crypto = getCrypto(prefs);
                if (crypto == null) {
                    logWarn("u32 pushText aborted: E2EE key missing or unreadable", null);
                    return;
                }
                JSONObject payload = new JSONObject();
                String clientId = UUID.randomUUID().toString();
                String normText = U32ClipCrypto.normalizeNewlines(text);
                payload.put("client_id", clientId);
                payload.put("kfp", crypto.getKfp());
                payload.put("kind", "text");
                payload.put("dedupe_tag", crypto.dedupeTagText(normText));
                payload.put("sender_tag", crypto.senderTag(device));
                payload.put("ct", crypto.encryptClipPayload(
                        clientId, "text", normText, "", device, "", "", "", "", 0));
                payload.put("media_file", "");
                String resp = httpRequest(hubUrl + "/clip/api/push", "POST", token,
                        "application/json; charset=utf-8",
                        payload.toString().getBytes(StandardCharsets.UTF_8), null, null);
                if (resp != null) {
                    JSONObject item = new JSONObject(resp).optJSONObject("item");
                    if (item != null) {
                        long tsMs = item.optLong("ts_ms", 0L);
                        if (tsMs > 0L) {
                            updateLastTs(prefs, tsMs);
                        }
                    }
                }
            } catch (Throwable t) {
                logWarn("u32 pushText failed", t);
            }
        });
    }

    public static void pushDeleteAsync(Context context, String text) {
        if (context == null || text == null || text.isEmpty()) {
            return;
        }
        Context app = appCtx(context);
        if (!isConfigured(app) || shouldSuppressLocalDelete(text)) {
            return;
        }
        String sha = sha256Hex(text);
        IO_EXECUTOR.execute(() -> {
            try {
                SharedPreferences prefs = WebClipboardPreferences.preferences(app);
                String hubUrl = WebClipboardPreferences.getHubUrl(prefs);
                String token = WebClipboardPreferences.getHubToken(prefs);
                String device = normalizeSource(WebClipboardPreferences.getHubDevice(prefs));
                if (!WebClipboardPreferences.isHubEnabled(prefs) || token.isEmpty() || hubUrl.isEmpty()) {
                    return;
                }
                U32ClipCrypto crypto = getCrypto(prefs);
                if (crypto == null) {
                    logWarn("u32 pushDelete aborted: E2EE key missing or unreadable", null);
                    return;
                }
                JSONObject payload = new JSONObject();
                String normText = U32ClipCrypto.normalizeNewlines(text);
                payload.put("dedupe_tag", crypto.dedupeTagText(normText));
                payload.put("sender_tag", crypto.senderTag(device));
                String resp = httpRequest(hubUrl + "/clip/api/delete", "POST", token,
                        "application/json; charset=utf-8",
                        payload.toString().getBytes(StandardCharsets.UTF_8), null, null);
                if (resp != null) {
                    JSONObject json = new JSONObject(resp);
                    long tsMs = json.optLong("ts_ms", 0L);
                    if (tsMs <= 0L) {
                        JSONObject item = json.optJSONObject("item");
                        if (item != null) {
                            tsMs = item.optLong("ts_ms", 0L);
                        }
                    }
                    if (tsMs > 0L) {
                        updateLastTs(prefs, tsMs);
                    }
                }
            } catch (Throwable t) {
                logWarn("u32 pushDelete failed", t);
            }
        });
    }

    public static void pushImageAsync(Context context, byte[] bytes, String mimeType, String fileName) {
        if (context == null || bytes == null || bytes.length == 0) {
            return;
        }
        Context app = appCtx(context);
        if (!isConfigured(app)) {
            return;
        }
        String sha = WebClipboardMediaStore.sha256Hex(bytes);
        long now = SystemClock.elapsedRealtime();
        if (sha.equals(lastPushedSha) && (now - lastPushedAtMs) < 5_000L) {
            return;
        }
        lastPushedSha = sha;
        lastPushedAtMs = now;

        IO_EXECUTOR.execute(() -> {
            try {
                SharedPreferences prefs = WebClipboardPreferences.preferences(app);
                String hubUrl = WebClipboardPreferences.getHubUrl(prefs);
                String token = WebClipboardPreferences.getHubToken(prefs);
                String device = normalizeSource(WebClipboardPreferences.getHubDevice(prefs));
                if (!WebClipboardPreferences.isHubEnabled(prefs) || token.isEmpty() || hubUrl.isEmpty()) {
                    return;
                }
                U32ClipCrypto crypto = getCrypto(prefs);
                if (crypto == null) {
                    logWarn("u32 pushImage aborted: E2EE key missing or unreadable", null);
                    return;
                }
                String ct = mimeType != null && !mimeType.isBlank() ? mimeType : "image/png";
                String cleanLabel = fileName != null && !fileName.isBlank()
                        ? fileName
                        : "android-clip.png";
                String clientId = UUID.randomUUID().toString();
                String mediaId = UUID.randomUUID().toString();
                U32ClipCrypto.EncryptedMediaBlob mediaBlob =
                        crypto.encryptMediaBlob(clientId, mediaId, bytes);
                String mediaResp = httpRequest(hubUrl + "/clip/api/media", "POST", token,
                        "application/octet-stream", mediaBlob.cipherAndTag, null, null);
                if (mediaResp == null) {
                    return;
                }
                String mediaFile = new JSONObject(mediaResp).optString("media_file", "");
                if (mediaFile.isEmpty()) {
                    logWarn("u32 pushImage missing media_file in /clip/api/media response", null);
                    return;
                }
                JSONObject payload = new JSONObject();
                payload.put("client_id", clientId);
                payload.put("kfp", crypto.getKfp());
                payload.put("kind", "image");
                payload.put("dedupe_tag", crypto.dedupeTagImage(bytes));
                payload.put("sender_tag", crypto.senderTag(device));
                payload.put("ct", crypto.encryptClipPayload(
                        clientId, "image", "", cleanLabel, device, ct,
                        mediaId, mediaBlob.mediaKeyB64, mediaBlob.mediaIvB64, bytes.length));
                payload.put("media_file", mediaFile);
                String resp = httpRequest(hubUrl + "/clip/api/push", "POST", token,
                        "application/json; charset=utf-8",
                        payload.toString().getBytes(StandardCharsets.UTF_8), null, null);
                if (resp != null) {
                    JSONObject item = new JSONObject(resp).optJSONObject("item");
                    if (item != null) {
                        long tsMs = item.optLong("ts_ms", 0L);
                        if (tsMs > 0L) {
                            updateLastTs(prefs, tsMs);
                        }
                    }
                }
            } catch (Throwable t) {
                logWarn("u32 pushImage failed", t);
            }
        });
    }

    public static void pullSinceIfNeededAsync(Context context, boolean force) {
        syncOnKeyboardOpenAsync(context, force, force, null);
    }

    public static void syncOnKeyboardOpenAsync(Context context, Runnable backfillIfNoPull) {
        syncOnKeyboardOpenAsync(context, false, true, backfillIfNoPull);
    }

    private static void syncOnKeyboardOpenAsync(
            Context context, boolean force, boolean bypassThrottle, Runnable backfillIfNoPull) {
        if (context == null) {
            return;
        }
        Context app = appCtx(context);
        if (!isConfigured(app)) {
            if (force) {
                toast(app, "u32.top Hub Sync is not configured.");
            }
            return;
        }
        long now = SystemClock.elapsedRealtime();
        long prev = LAST_PULL_AT_MS.get();
        if (!bypassThrottle && (now - prev) < MIN_PULL_INTERVAL_MS) {
            return;
        }
        if (!bypassThrottle && !LAST_PULL_AT_MS.compareAndSet(prev, now)) {
            return;
        }
        if (bypassThrottle) {
            LAST_PULL_AT_MS.set(now);
        }

        IO_EXECUTOR.execute(() -> {
            boolean pulled = pullSinceBlocking(app, force);
            if (!pulled && backfillIfNoPull != null) {
                try {
                    backfillIfNoPull.run();
                } catch (Throwable t) {
                    logWarn("u32 foreground backfill failed", t);
                }
            }
        });
    }

    static boolean pullSinceBlocking(Context app, boolean force) {
        try {
            SharedPreferences prefs = WebClipboardPreferences.preferences(app);
            if (getCrypto(prefs) == null) {
                logWarn("u32 pullSince aborted: E2EE key missing or unreadable", null);
                if (force) {
                    toast(app, "Clipboard Sync requires an encryption key.");
                }
                return false;
            }
            String hubUrl = WebClipboardPreferences.getHubUrl(prefs);
            String token = WebClipboardPreferences.getHubToken(prefs);
            String device = WebClipboardPreferences.getHubDevice(prefs);
            long sinceTs = WebClipboardPreferences.getHubLastTsMs(prefs);
            String resp = httpRequest(
                    hubUrl + "/clip/api/since?ts=" + sinceTs + "&limit=5&include_pinned=0",
                    "GET", token, null, null, null, null);
            if (resp == null) {
                if (force) {
                    toast(app, "Clipboard sync server unreachable.");
                }
                return false;
            }
            JSONObject json = new JSONObject(resp);
            long serverTs = json.optLong("server_ts_ms", 0L);
            JSONArray items = json.optJSONArray("items");
            boolean applied = applySinceBatch(app, device, prefs, items);
            if (items != null && items.length() > 0) {
                JSONObject newest = items.optJSONObject(items.length() - 1);
                if (newest != null && newest.optLong("ts_ms", 0L) > serverTs) {
                    serverTs = newest.optLong("ts_ms", 0L);
                }
            }
            if (serverTs > sinceTs) {
                updateLastTs(prefs, serverTs);
            }
            if (force) {
                toast(app, applied ? "Clipboard synced" : "Clipboard up to date");
            }
            return applied;
        } catch (Throwable t) {
            logWarn("u32 pullSince failed", t);
            if (force) {
                toast(app, "Clipboard sync failed");
            }
            return false;
        }
    }

    static boolean isClearItem(JSONObject item) {
        if (item == null) {
            return false;
        }
        String kind = item.optString("kind", "");
        String event = item.optString("event", "");
        return "clear".equalsIgnoreCase(kind) || "clear".equalsIgnoreCase(event);
    }

    private static final class ResolvedInboundItem {
        final JSONObject raw;
        final long tsMs;
        final boolean isClear;
        final boolean isDelete;
        final boolean isEdit;
        final boolean ownSource;
        final String kind;
        final String text;
        final String dedupeTag;
        final String replacedTag;
        final U32ClipCrypto.DecryptedClip dec;

        ResolvedInboundItem(
                JSONObject raw,
                long tsMs,
                boolean isClear,
                boolean isDelete,
                boolean isEdit,
                boolean ownSource,
                String kind,
                String text,
                String dedupeTag,
                String replacedTag,
                U32ClipCrypto.DecryptedClip dec) {
            this.raw = raw;
            this.tsMs = tsMs;
            this.isClear = isClear;
            this.isDelete = isDelete;
            this.isEdit = isEdit;
            this.ownSource = ownSource;
            this.kind = kind;
            this.text = text;
            this.dedupeTag = dedupeTag;
            this.replacedTag = replacedTag;
            this.dec = dec;
        }
    }

    private static ResolvedInboundItem resolveInboundItem(
            JSONObject item, String device, U32ClipCrypto crypto) {
        if (item == null) {
            return null;
        }
        if (crypto == null) {
            logWarn("u32 skipping inbound item: E2EE key missing or unreadable", null);
            return null;
        }
        long tsMs = item.optLong("ts_ms", 0L);
        String senderTag = item.optString("sender_tag", "");
        boolean ownSource = !senderTag.isEmpty() && crypto.senderTag(device).equals(senderTag);

        if (isClearItem(item)) {
            if (senderTag.isEmpty()) {
                logWarn("u32 skipping clear: missing sender_tag", null);
                return null;
            }
            return new ResolvedInboundItem(
                    item, tsMs, true, false, false, ownSource,
                    "clear", "", "", "", null);
        }
        String rawKind = item.optString("kind", "text");
        if (item.optBoolean("deleted", false)
                || "delete".equalsIgnoreCase(rawKind)
                || "deleted".equalsIgnoreCase(rawKind)) {
            String dedupeTag = item.optString("dedupe_tag", "");
            if (dedupeTag.isEmpty() || senderTag.isEmpty()) {
                logWarn("u32 skipping delete: missing dedupe_tag or sender_tag", null);
                return null;
            }
            return new ResolvedInboundItem(
                    item, tsMs, false, true, false, ownSource,
                    "delete", "", dedupeTag, "", null);
        }
        U32ClipCrypto.DecryptedClip dec = crypto.decryptClipPayload(item);
        if (dec == null) {
            logWarn("u32 skipping clip: missing E2EE fields or decryption failed", null);
            return null;
        }
        boolean own = ownSource || isSameSourceDevice(device, dec.source);
        String replacedTag = item.optString("replaced_tag", "");
        boolean isEdit = item.optBoolean("_is_edit", false) || !replacedTag.isEmpty();
        return new ResolvedInboundItem(
                item, tsMs, false, false, isEdit, own,
                dec.kind, dec.text, "", replacedTag, dec);
    }

    static boolean applySinceBatch(
            Context app, String device, SharedPreferences prefs, JSONArray items) {
        if (items == null || items.length() == 0) {
            return false;
        }
        U32ClipCrypto crypto = getCrypto(prefs);
        if (crypto == null) {
            logWarn("u32 applySinceBatch aborted: E2EE key missing or unreadable", null);
            return false;
        }
        ResolvedInboundItem[] resolvedItems = new ResolvedInboundItem[items.length()];
        int lastTextIdx = -1;
        int lastClearIdx = -1;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) {
                continue;
            }
            long tsMs = item.optLong("ts_ms", 0L);
            if (tsMs > 0L) {
                updateLastTs(prefs, tsMs);
            }
            ResolvedInboundItem resolved = resolveInboundItem(item, device, crypto);
            resolvedItems[i] = resolved;
            if (resolved == null || resolved.ownSource) {
                continue;
            }
            if (resolved.isClear) {
                lastClearIdx = i;
                lastTextIdx = -1;
                continue;
            }
            if (resolved.isDelete || resolved.isEdit) {
                continue;
            }
            if ("text".equals(resolved.kind) && !resolved.text.isEmpty()) {
                lastTextIdx = i;
            }
        }

        boolean applied = false;
        for (int i = 0; i < resolvedItems.length; i++) {
            ResolvedInboundItem resolved = resolvedItems[i];
            if (resolved == null || resolved.ownSource) {
                continue;
            }
            if (resolved.isClear) {
                if (applyInboundClearResolved(app, resolved)) {
                    applied = true;
                }
                continue;
            }
            if (resolved.isDelete) {
                applyInboundDeleteResolved(app, resolved, crypto);
                continue;
            }
            if (i < lastClearIdx) {
                continue;
            }
            if (!"text".equals(resolved.kind) || resolved.text.isEmpty()) {
                continue;
            }
            int updatedRows = 0;
            if (!resolved.replacedTag.isEmpty()) {
                updatedRows = updateLocalGboardClipIfPresent(
                        app, resolved.replacedTag, resolved.text, crypto);
            }
            DEDUPE_TRACKER.remember(resolved.text, SystemClock.elapsedRealtime());
            if (updatedRows > 0) {
                // Local row updated in-place; skip setPrimaryClip to avoid a duplicate row.
                applied = true;
            } else if (i == lastTextIdx) {
                applyInboundText(app, resolved.text);
                applied = true;
            } else {
                if (insertLocalGboardClipIfAbsent(app, resolved.text, resolved.tsMs)) {
                    applied = true;
                }
            }
        }
        return applied;
    }

    public static boolean isSseRunning() {
        return SSE_RUNNING.get();
    }

    public static synchronized void onKeyboardShown(Context context, Runnable backfillIfNoReplay) {
        cancelScheduledSseStopLocked();
        if (context == null) {
            return;
        }
        Context app = appCtx(context);
        if (!isConfigured(app)) {
            return;
        }
        Thread current = sseThread;
        if (SSE_RUNNING.get() && current != null && current.isAlive()
                && (sseConnectedHealthy || sseConnecting)) {
            if (sseConnectedHealthy) {
                syncOnKeyboardOpenAsync(app, false, false, backfillIfNoReplay);
            }
            return;
        }
        if (SSE_RUNNING.get()) {
            stopSseLocked();
        }
        startSseLocked(app, backfillIfNoReplay);
    }

    public static synchronized void onKeyboardHidden() {
        scheduleSseStopLocked(SSE_CLOSE_GRACE_MS);
    }

    static synchronized void scheduleSseStopForTests(long delayMs) {
        scheduleSseStopLocked(delayMs);
    }

    static synchronized boolean hasPendingSseStopForTests() {
        return pendingSseStop != null && !pendingSseStop.isDone();
    }

    static long getLastKnownServerTsMsForTests() {
        return lastKnownServerTsMs;
    }

    public static synchronized void startSseIfEnabled(Context context) {
        cancelScheduledSseStopLocked();
        if (context == null) {
            return;
        }
        Context app = appCtx(context);
        if (!isConfigured(app) || SSE_RUNNING.get()) {
            return;
        }
        startSseLocked(app, null);
    }

    private static void startSseLocked(Context app, Runnable backfillIfNoReplay) {
        SSE_RUNNING.set(true);
        sseConnecting = true;
        sseConnectedHealthy = false;
        Thread t = new Thread(() -> runSseLoop(app, backfillIfNoReplay), "U32ClipHubSSE");
        t.setDaemon(true);
        sseThread = t;
        t.start();
    }

    private static void scheduleSseStopLocked(long delayMs) {
        cancelScheduledSseStopLocked();
        if (!SSE_RUNNING.get()) {
            return;
        }
        final long gen = sseStopGeneration;
        pendingSseStop = SSE_STOP_SCHEDULER.schedule(() -> {
            synchronized (U32HubSyncClient.class) {
                if (gen != sseStopGeneration) {
                    return;
                }
                pendingSseStop = null;
                stopSseLocked();
            }
        }, Math.max(0L, delayMs), TimeUnit.MILLISECONDS);
    }

    private static void cancelScheduledSseStopLocked() {
        sseStopGeneration++;
        ScheduledFuture<?> pending = pendingSseStop;
        pendingSseStop = null;
        if (pending != null) {
            pending.cancel(false);
        }
    }

    public static synchronized void stopSse() {
        cancelScheduledSseStopLocked();
        stopSseLocked();
    }

    private static void stopSseLocked() {
        SSE_RUNNING.set(false);
        sseConnecting = false;
        sseConnectedHealthy = false;
        HttpURLConnection c = activeSseConn;
        activeSseConn = null;
        if (c != null) {
            try {
                c.disconnect();
            } catch (Throwable ignored) {
            }
        }
        Thread t = sseThread;
        sseThread = null;
        if (t != null) {
            t.interrupt();
        }
    }

    private static void runSseLoop(Context app, Runnable backfillIfNoReplay) {
        long backoffMs = 2_000L;
        Runnable pendingNoReplayBackfill = backfillIfNoReplay;
        while (SSE_RUNNING.get()) {
            HttpURLConnection conn = null;
            List<JSONObject> replayBatch = new ArrayList<>();
            try {
                SharedPreferences prefs = WebClipboardPreferences.preferences(app);
                String hubUrl = WebClipboardPreferences.getHubUrl(prefs);
                String token = WebClipboardPreferences.getHubToken(prefs);
                String device = WebClipboardPreferences.getHubDevice(prefs);
                if (!WebClipboardPreferences.isHubEnabled(prefs)
                        || token.isEmpty()
                        || !WebClipboardPreferences.isSecureOrTailscaleUrl(hubUrl)
                        || getCrypto(prefs) == null) {
                    break;
                }
                long cursorTs = Math.max(
                        lastKnownServerTsMs, WebClipboardPreferences.getHubLastTsMs(prefs));
                String eventsUrl = hubUrl + "/clip/api/events?since=" + cursorTs + "&compact=1";
                sseConnecting = true;
                sseConnectedHealthy = false;
                conn = (HttpURLConnection) new URL(eventsUrl).openConnection();
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(30_000);
                conn.setRequestProperty("Authorization", "Bearer " + token);
                conn.setRequestProperty("Accept", "text/event-stream");
                if (cursorTs > 0L) {
                    conn.setRequestProperty("Last-Event-ID", Long.toString(cursorTs));
                }
                activeSseConn = conn;
                int code = conn.getResponseCode();
                if (code != 200) {
                    logWarn("u32 SSE /clip/api/events -> " + code, null);
                    throw new IllegalStateException("SSE HTTP " + code);
                }
                sseConnecting = false;
                sseConnectedHealthy = true;
                backoffMs = 2_000L;
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String evType = "message";
                    String evId = null;
                    StringBuilder dataBuf = new StringBuilder();
                    int remainingReplayEvents = 0;
                    String line;
                    while (SSE_RUNNING.get() && (line = reader.readLine()) != null) {
                        if (line.startsWith(":")) {
                            continue;
                        }
                        if (line.isEmpty()) {
                            long evIdTs = 0L;
                            if (evId != null && !evId.isEmpty()) {
                                try {
                                    evIdTs = Long.parseLong(evId);
                                    if (evIdTs > 0L) {
                                        updateLastTs(prefs, evIdTs);
                                    }
                                } catch (NumberFormatException ignored) {
                                }
                            }
                            if (dataBuf.length() > 0) {
                                JSONObject item = new JSONObject(dataBuf.toString());
                                if ("ready".equals(evType)) {
                                    long serverTs = item.optLong("server_ts_ms", 0L);
                                    if (serverTs > 0L) {
                                        updateLastTs(prefs, serverTs);
                                    }
                                    int replayCount = Math.max(0, item.optInt("replay_count", 0));
                                    if (replayCount > 0) {
                                        remainingReplayEvents = replayCount;
                                        replayBatch.clear();
                                        pendingNoReplayBackfill = null;
                                    } else if (pendingNoReplayBackfill != null) {
                                        Runnable cb = pendingNoReplayBackfill;
                                        pendingNoReplayBackfill = null;
                                        try {
                                            cb.run();
                                        } catch (Throwable ignored) {
                                        }
                                    }
                                } else if ("chip_sync".equals(evType)) {
                                    handleChipSyncEvent(app, device, prefs, item, hubUrl, token);
                                } else if ("clear".equals(evType)
                                        || "delete".equals(evType)
                                        || "clip_delete".equals(evType)
                                        || "clip".equals(evType)
                                        || "edit".equals(evType)) {
                                    if ("clear".equals(evType) || isClearItem(item)) {
                                        if (!isClearItem(item)) {
                                            item.put("kind", "clear");
                                        }
                                        if (item.optLong("ts_ms", 0L) <= 0L && evIdTs > 0L) {
                                            item.put("ts_ms", evIdTs);
                                        }
                                    } else if (("delete".equals(evType) || "clip_delete".equals(evType))
                                            && !item.optBoolean("deleted", false)) {
                                        item.put("deleted", true);
                                    } else if ("edit".equals(evType)) {
                                        item.put("_is_edit", true);
                                    }
                                    if (remainingReplayEvents > 0) {
                                        replayBatch.add(item);
                                        remainingReplayEvents--;
                                        if (remainingReplayEvents == 0 && !replayBatch.isEmpty()) {
                                            applySinceBatch(
                                                    app, device, prefs, new JSONArray(replayBatch));
                                            replayBatch.clear();
                                        }
                                    } else if ("clear".equals(evType) || isClearItem(item)) {
                                        applyInboundClear(app, device, prefs, item);
                                    } else if ("delete".equals(evType)
                                            || "clip_delete".equals(evType)) {
                                        applyInboundDelete(app, device, prefs, item);
                                    } else {
                                        applyInboundClipItem(
                                                app, device, prefs, item, !"edit".equals(evType));
                                    }
                                }
                            }
                            dataBuf.setLength(0);
                            evType = "message";
                            evId = null;
                        } else if (line.startsWith("id:")) {
                            evId = line.substring(3).trim();
                        } else if (line.startsWith("event:")) {
                            evType = line.substring(6).trim();
                        } else if (line.startsWith("data:")) {
                            if (dataBuf.length() > 0) {
                                dataBuf.append('\n');
                            }
                            dataBuf.append(line.substring(5).trim());
                        }
                    }
                    if (!replayBatch.isEmpty()) {
                        applySinceBatch(app, device, prefs, new JSONArray(replayBatch));
                        replayBatch.clear();
                    }
                }
            } catch (Throwable ignored) {
                if (!replayBatch.isEmpty()) {
                    try {
                        SharedPreferences prefs = WebClipboardPreferences.preferences(app);
                        String device = WebClipboardPreferences.getHubDevice(prefs);
                        applySinceBatch(app, device, prefs, new JSONArray(replayBatch));
                    } catch (Throwable ignoredFlush) {
                    }
                    replayBatch.clear();
                }
                sseConnecting = false;
                sseConnectedHealthy = false;
                if (!SSE_RUNNING.get()) {
                    break;
                }
                try {
                    Thread.sleep(backoffMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                backoffMs = Math.min(backoffMs * 2L, 30_000L);
            } finally {
                sseConnecting = false;
                sseConnectedHealthy = false;
                if (conn != null) {
                    try {
                        conn.disconnect();
                    } catch (Throwable ignored) {
                    }
                }
                if (activeSseConn == conn) {
                    activeSseConn = null;
                }
            }
        }
        SSE_RUNNING.set(false);
    }

    static String applyInboundClipItem(
            Context app,
            String device,
            SharedPreferences prefs,
            JSONObject item,
            boolean setAsPrimary) {
        if (item == null) {
            return null;
        }
        U32ClipCrypto crypto = getCrypto(prefs);
        if (crypto == null) {
            logWarn("u32 applyInboundClipItem aborted: E2EE key missing or unreadable", null);
            return null;
        }
        long tsMs = item.optLong("ts_ms", 0L);
        if (tsMs > 0L) {
            updateLastTs(prefs, tsMs);
        }
        ResolvedInboundItem resolved = resolveInboundItem(item, device, crypto);
        if (resolved == null || resolved.ownSource) {
            return null;
        }
        if (resolved.isClear) {
            applyInboundClearResolved(app, resolved);
            return null;
        }
        if (resolved.isDelete) {
            applyInboundDeleteResolved(app, resolved, crypto);
            return null;
        }
        if (!"text".equals(resolved.kind) || resolved.text.isEmpty()) {
            return null;
        }
        int updatedRows = 0;
        if (!resolved.replacedTag.isEmpty()) {
            updatedRows = updateLocalGboardClipIfPresent(
                    app, resolved.replacedTag, resolved.text, crypto);
        }
        DEDUPE_TRACKER.remember(resolved.text, SystemClock.elapsedRealtime());
        if (setAsPrimary && updatedRows == 0) {
            applyInboundText(app, resolved.text);
        }
        return resolved.text;
    }

    static boolean applyInboundClear(
            Context app,
            String device,
            SharedPreferences prefs,
            JSONObject item) {
        if (item == null) {
            return false;
        }
        U32ClipCrypto crypto = getCrypto(prefs);
        if (crypto == null) {
            logWarn("u32 applyInboundClear aborted: E2EE key missing or unreadable", null);
            return false;
        }
        long tsMs = item.optLong("ts_ms", 0L);
        if (tsMs > 0L) {
            updateLastTs(prefs, tsMs);
        }
        ResolvedInboundItem resolved = resolveInboundItem(item, device, crypto);
        if (resolved == null || resolved.ownSource) {
            return false;
        }
        return applyInboundClearResolved(app, resolved);
    }

    private static boolean applyInboundClearResolved(
            Context app, ResolvedInboundItem resolved) {
        if (resolved.tsMs > lastClearedServerTsMs) {
            lastClearedServerTsMs = resolved.tsMs;
        }
        return clearLocalUnpinnedGboardClips(app, resolved.tsMs) > 0;
    }

    static void applyInboundDelete(
            Context app,
            String device,
            SharedPreferences prefs,
            JSONObject item) {
        if (item == null) {
            return;
        }
        U32ClipCrypto crypto = getCrypto(prefs);
        if (crypto == null) {
            logWarn("u32 applyInboundDelete aborted: E2EE key missing or unreadable", null);
            return;
        }
        long tsMs = item.optLong("ts_ms", 0L);
        if (tsMs > 0L) {
            updateLastTs(prefs, tsMs);
        }
        ResolvedInboundItem resolved = resolveInboundItem(item, device, crypto);
        if (resolved == null || resolved.ownSource) {
            return;
        }
        applyInboundDeleteResolved(app, resolved, crypto);
    }

    private static void applyInboundDeleteResolved(
            Context app, ResolvedInboundItem resolved, U32ClipCrypto crypto) {
        if (resolved.tsMs > 0L && resolved.tsMs <= lastClearedServerTsMs
                && !resolved.raw.optBoolean("pinned", false)) {
            return;
        }
        if (crypto == null || resolved.dedupeTag.isEmpty()) {
            return;
        }
        deleteLocalGboardClipsMatching(app, resolved.dedupeTag, crypto);
    }

    private static boolean insertLocalGboardClipIfAbsent(
            Context app, String text, long tsMs) {
        if (app == null || text == null || text.isEmpty()) {
            return false;
        }
        try {
            Uri collectionUri = GboardClipboardSnapshotReconciler.clipboardCollectionUri(app);
            try (Cursor cursor = app.getContentResolver().query(
                    collectionUri, new String[]{"_id", "text"}, null, null, null)) {
                if (cursor != null) {
                    int textCol = cursor.getColumnIndex("text");
                    if (textCol >= 0) {
                        while (cursor.moveToNext()) {
                            if (text.equals(cursor.getString(textCol))) {
                                return false;
                            }
                        }
                    }
                }
            }
            String sha = sha256Hex(text);
            markSelfSuppressedSha(sha);
            DEDUPE_TRACKER.remember(text, SystemClock.elapsedRealtime());
            long rowTs = tsMs > 0L ? tsMs : System.currentTimeMillis();
            long rowId = ClipboardSyncService.nextMonotonicClipTimestampMs(rowTs);
            ContentValues cv = new ContentValues();
            cv.put("_id", rowId);
            cv.put("text", text);
            cv.put("html_text", "");
            cv.put("timestamp", rowTs);
            cv.put("item_type", 0);
            cv.put("entity_type", 0);
            cv.put("sensitive", 0);
            Uri inserted = app.getContentResolver().insert(collectionUri, cv);
            long storedId = rowId;
            if (inserted != null) {
                try {
                    storedId = ContentUris.parseId(inserted);
                } catch (NumberFormatException ignored) {
                }
            }
            GboardClipboardSnapshotReconciler.applyInsertFromHook(storedId, text, false);
            notifyLocalClipboardUiRefresh();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean handleChipSyncEvent(
            Context app,
            String device,
            SharedPreferences prefs,
            JSONObject item,
            String hubUrl,
            String token) {
        if (app == null || item == null) {
            return false;
        }
        U32ClipCrypto crypto = getCrypto(prefs);
        if (crypto == null) {
            logWarn("u32 skipping chip_sync: E2EE key missing or unreadable", null);
            return false;
        }
        ResolvedInboundItem resolved = resolveInboundItem(item, device, crypto);
        if (resolved == null || resolved.isClear || resolved.isDelete || resolved.dec == null) {
            return false;
        }
        long syncTsMs = item.optLong("sync_ts_ms", 0L);
        long chipTsMs = syncTsMs > 0L
                ? syncTsMs
                : (resolved.tsMs > 0L ? resolved.tsMs : System.currentTimeMillis());
        if ("text".equals(resolved.kind) && !resolved.text.isEmpty()) {
            upsertOrBumpLocalGboardText(app, resolved.text, chipTsMs);
            GboardNativePasteChipBridge.pushTextChip(app, resolved.text, chipTsMs);
            return true;
        }
        if ("image".equals(resolved.kind)) {
            return applyInboundImageChipSync(
                    app, item, resolved.dec, hubUrl, token, chipTsMs);
        }
        return false;
    }

    private static void upsertOrBumpLocalGboardText(Context app, String text, long tsMs) {
        if (app == null || text == null || text.isEmpty()) {
            return;
        }
        try {
            Uri collectionUri = GboardClipboardSnapshotReconciler.clipboardCollectionUri(app);
            long existingId = -1L;
            try (Cursor cursor = app.getContentResolver().query(
                    collectionUri, new String[]{"_id", "text"}, null, null, null)) {
                if (cursor != null) {
                    int idCol = cursor.getColumnIndex("_id");
                    int textCol = cursor.getColumnIndex("text");
                    if (idCol >= 0 && textCol >= 0) {
                        while (cursor.moveToNext()) {
                            if (text.equals(cursor.getString(textCol))) {
                                existingId = cursor.getLong(idCol);
                                break;
                            }
                        }
                    }
                }
            }
            if (existingId != -1L) {
                long rowTs = tsMs > 0L ? tsMs : System.currentTimeMillis();
                markSelfSuppressedSha(sha256Hex(text));
                DEDUPE_TRACKER.remember(text, SystemClock.elapsedRealtime());
                ContentValues cv = new ContentValues();
                cv.put("text", text);
                cv.put("timestamp", rowTs);
                app.getContentResolver().update(
                        ContentUris.withAppendedId(collectionUri, existingId), cv, null, null);
                GboardClipboardSnapshotReconciler.applyUpdateFromHook(existingId, text, null);
                notifyLocalClipboardUiRefresh();
                return;
            }
        } catch (Throwable ignored) {
        }
        insertLocalGboardClipIfAbsent(app, text, tsMs);
    }

    private static boolean applyInboundImageChipSync(
            Context app,
            JSONObject item,
            U32ClipCrypto.DecryptedClip dec,
            String hubUrl,
            String token,
            long chipTsMs) {
        if (app == null || dec == null || hubUrl == null || hubUrl.trim().isEmpty()) {
            return false;
        }
        if (dec.mediaKeyB64 == null || dec.mediaKeyB64.isEmpty()
                || dec.mediaIvB64 == null || dec.mediaIvB64.isEmpty()) {
            return false;
        }
        String mediaPath = item.optString("image_url", "").trim();
        if (mediaPath.isEmpty()) {
            String mediaFile = item.optString("media_file", "").trim();
            if (!mediaFile.isEmpty()) {
                mediaPath = "/clip/media/" + mediaFile;
            }
        }
        if (mediaPath.isEmpty() && dec.mediaId != null && !dec.mediaId.trim().isEmpty()) {
            String id = dec.mediaId.trim();
            mediaPath = id.startsWith("/") ? id : "/clip/media/" + id;
        }
        if (mediaPath.isEmpty()) {
            return false;
        }
        String fullUrl;
        if (mediaPath.startsWith("http://") || mediaPath.startsWith("https://")) {
            fullUrl = mediaPath;
        } else {
            String cleanHub = hubUrl.trim().replaceAll("/+$", "");
            fullUrl = cleanHub + (mediaPath.startsWith("/") ? mediaPath : "/" + mediaPath);
        }
        try {
            byte[] cipherBytes = httpGetBytes(
                    fullUrl, token, WebClipboardMediaStore.MAX_IMAGE_BYTES + 1024);
            if (cipherBytes == null || cipherBytes.length == 0) {
                return false;
            }
            byte[] imageBytes = U32ClipCrypto.decryptMediaBlob(
                    dec.clientId, dec.mediaId, dec.mediaKeyB64, dec.mediaIvB64, cipherBytes);
            if (imageBytes == null || imageBytes.length == 0
                    || imageBytes.length > WebClipboardMediaStore.MAX_IMAGE_BYTES) {
                return false;
            }
            String resolvedMime = WebClipboardMediaStore.detectMimeType(imageBytes, dec.mime);
            if (resolvedMime == null) {
                return false;
            }
            long clipId = ClipboardSyncService.nextMonotonicClipTimestampMs(chipTsMs);
            File targetFile = ClipboardSyncService.writeIncomingImageFile(
                    app, imageBytes, resolvedMime, clipId);
            Uri contentUri = ClipboardSyncService.buildIncomingImageFileProviderUri(
                    app, targetFile);
            ClipboardSyncService.insertImageIntoClipboardHistoryBestEffort(
                    app, contentUri, clipId);
            notifyLocalClipboardUiRefresh();
            GboardNativePasteChipBridge.pushImageChip(app, contentUri, resolvedMime, chipTsMs);
            return true;
        } catch (Throwable t) {
            logWarn("u32 applyInboundImageChipSync failed", t);
            return false;
        }
    }

    private static int clearLocalUnpinnedGboardClips(Context app, long clearTsMs) {
        if (app == null) {
            return 0;
        }
        try {
            Uri collectionUri = GboardClipboardSnapshotReconciler.clipboardCollectionUri(app);
            List<Long> matchingIds = new ArrayList<>();
            try (Cursor cursor = app.getContentResolver().query(
                    collectionUri,
                    new String[]{"_id", "text", "item_type", "timestamp"},
                    null,
                    null,
                    null)) {
                if (cursor != null) {
                    int idCol = cursor.getColumnIndex("_id");
                    int textCol = cursor.getColumnIndex("text");
                    int itemTypeCol = cursor.getColumnIndex("item_type");
                    int tsCol = cursor.getColumnIndex("timestamp");
                    if (idCol >= 0) {
                        while (cursor.moveToNext()) {
                            int itemType = (itemTypeCol >= 0 && !cursor.isNull(itemTypeCol))
                                    ? cursor.getInt(itemTypeCol)
                                    : 0;
                            if ((itemType & 1) != 0 || (itemType & 2) != 0) {
                                continue;
                            }
                            if (clearTsMs > 0L && tsCol >= 0 && !cursor.isNull(tsCol)) {
                                long rowTs = cursor.getLong(tsCol);
                                if (rowTs > clearTsMs) {
                                    continue;
                                }
                            }
                            matchingIds.add(cursor.getLong(idCol));
                            String rowText = textCol >= 0 ? cursor.getString(textCol) : null;
                            if (rowText != null && !rowText.isEmpty()) {
                                markSelfSuppressedSha(sha256Hex(rowText));
                                DEDUPE_TRACKER.remember(rowText, SystemClock.elapsedRealtime());
                            }
                        }
                    }
                }
            }
            int deleted = 0;
            for (Long id : matchingIds) {
                deleted += app.getContentResolver().delete(
                        ContentUris.withAppendedId(collectionUri, id), null, null);
            }
            if (deleted > 0) {
                GboardClipboardSnapshotReconciler.applyDeletesFromHook(matchingIds);
                notifyLocalClipboardUiRefresh();
            }
            return deleted;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static int deleteLocalGboardClipsMatching(
            Context app, String dedupeTag, U32ClipCrypto crypto) {
        if (app == null || crypto == null || dedupeTag == null || dedupeTag.isEmpty()) {
            return 0;
        }
        try {
            Uri collectionUri = GboardClipboardSnapshotReconciler.clipboardCollectionUri(app);
            List<Long> matchingIds = new ArrayList<>();
            long now = SystemClock.elapsedRealtime();
            try (Cursor cursor = app.getContentResolver().query(
                    collectionUri, new String[]{"_id", "text"}, null, null, null)) {
                if (cursor != null) {
                    int idCol = cursor.getColumnIndex("_id");
                    int textCol = cursor.getColumnIndex("text");
                    if (idCol >= 0 && textCol >= 0) {
                        while (cursor.moveToNext()) {
                            String rowText = cursor.getString(textCol);
                            if (rowText == null || rowText.isEmpty()) {
                                continue;
                            }
                            if (dedupeTag.equals(crypto.dedupeTagText(rowText))) {
                                matchingIds.add(cursor.getLong(idCol));
                                markSelfSuppressedSha(sha256Hex(rowText));
                                DEDUPE_TRACKER.remember(rowText, now);
                            }
                        }
                    }
                }
            }
            int deleted = 0;
            for (Long id : matchingIds) {
                deleted += app.getContentResolver().delete(
                        ContentUris.withAppendedId(collectionUri, id), null, null);
            }
            if (deleted > 0) {
                GboardClipboardSnapshotReconciler.applyDeletesFromHook(matchingIds);
                notifyLocalClipboardUiRefresh();
            }
            return deleted;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static int updateLocalGboardClipIfPresent(
            Context app,
            String replacedTag,
            String newText,
            U32ClipCrypto crypto) {
        if (app == null || crypto == null
                || replacedTag == null || replacedTag.isEmpty()
                || newText == null || newText.isEmpty()) {
            return 0;
        }
        try {
            Uri collectionUri = GboardClipboardSnapshotReconciler.clipboardCollectionUri(app);
            List<Long> matchingIds = new ArrayList<>();
            try (Cursor cursor = app.getContentResolver().query(
                    collectionUri, new String[]{"_id", "text"}, null, null, null)) {
                if (cursor != null) {
                    int idCol = cursor.getColumnIndex("_id");
                    int textCol = cursor.getColumnIndex("text");
                    if (idCol >= 0 && textCol >= 0) {
                        while (cursor.moveToNext()) {
                            String rowText = cursor.getString(textCol);
                            if (rowText == null) {
                                continue;
                            }
                            if (replacedTag.equals(crypto.dedupeTagText(rowText))) {
                                matchingIds.add(cursor.getLong(idCol));
                                markSelfSuppressedSha(sha256Hex(rowText));
                            }
                        }
                    }
                }
            }
            if (matchingIds.isEmpty()) {
                return 0;
            }
            markSelfSuppressedSha(sha256Hex(newText));
            ContentValues cv = new ContentValues();
            cv.put("text", newText);
            int updated = 0;
            for (Long id : matchingIds) {
                int rows = app.getContentResolver().update(
                        ContentUris.withAppendedId(collectionUri, id), cv, null, null);
                if (rows > 0) {
                    updated += rows;
                    GboardClipboardSnapshotReconciler.applyUpdateFromHook(id, newText, null);
                }
            }
            if (updated > 0) {
                notifyLocalClipboardUiRefresh();
            }
            return updated;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static void notifyLocalClipboardUiRefresh() {
        try {
            GboardClipboardRuntime.reloadVisibleAdapterIfAttached();
        } catch (Throwable ignored) {
            // Best effort; clipboard runtime may not be active in unit tests.
        }
    }

    private static void applyInboundText(Context app, String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        String sha = sha256Hex(text);
        synchronized (PUSH_LOCK) {
            long now = SystemClock.elapsedRealtime();
            if (sha.equals(lastPushedSha) && (now - lastPushedAtMs) < ECHO_WINDOW_MS) {
                return;
            }
            ECHO_SUPPRESSOR.markWebApplied(text, now);
            lastPushedSha = sha;
            lastPushedAtMs = now;
        }

        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                ClipboardManager cm = app.getSystemService(ClipboardManager.class);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText(
                            ClipboardSyncIngressContract.WEB_CLIPBOARD_LABEL, text));
                }
            } catch (Throwable t) {
                logWarn("u32 applyInboundText failed", t);
            }
        });
    }

    public static String claimPairingCode(String hubUrl, String pairCode, String deviceName) throws Exception {
        if (hubUrl == null || hubUrl.trim().isEmpty()) {
            throw new IllegalArgumentException("Sync hub address is missing.");
        }
        if (pairCode == null || pairCode.trim().isEmpty()) {
            throw new IllegalArgumentException("Pairing code is missing.");
        }
        String cleanHub = hubUrl.trim().replaceAll("/+$", "");
        JSONObject req = new JSONObject();
        req.put("pair_code", pairCode.trim());
        req.put("device_name", deviceName == null ? "" : deviceName.trim());
        String resp = httpRequest(
                cleanHub + "/clip/api/pair/claim",
                "POST",
                null,
                "application/json; charset=utf-8",
                req.toString().getBytes(StandardCharsets.UTF_8),
                null,
                null);
        if (resp == null || resp.isEmpty()) {
            throw new IllegalStateException("Pairing link expired or server unreachable.");
        }
        JSONObject json = new JSONObject(resp);
        String token = json.optString("token", "").trim();
        if (token.isEmpty()) {
            throw new IllegalStateException("Server did not return a device token.");
        }
        return token;
    }

    static String httpRequest(String urlStr, String method, String token,
            String contentType, byte[] body, String sourceHeader, String fileNameHeader) throws Exception {
        if (!WebClipboardPreferences.isSecureOrTailscaleUrl(urlStr)) {
            throw new IllegalArgumentException("Blocked insecure non-Tailscale sync URL.");
        }
        URL url = new URL(urlStr);
        String path = url.getPath();
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        if (token != null && !token.isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + token);
        }
        conn.setRequestProperty("User-Agent", "Gboard-u32-sync/1.0");
        if (sourceHeader != null) {
            conn.setRequestProperty("X-Clip-Source", normalizeSource(sourceHeader));
        }
        if (fileNameHeader != null) {
            conn.setRequestProperty("X-File-Name", fileNameHeader);
        }
        if (body != null) {
            conn.setDoOutput(true);
            if (contentType != null) {
                conn.setRequestProperty("Content-Type", contentType);
            }
            conn.setFixedLengthStreamingMode(body.length);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body);
            }
        }
        boolean keepConnection = false;
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                String errBody = readTruncatedErrorBody(conn);
                logWarn("u32 HTTP " + method + " " + path + " -> " + code
                        + (errBody.isEmpty() ? "" : " body=" + errBody), null);
                return null;
            }
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    baos.write(buf, 0, n);
                }
                keepConnection = true;
                return baos.toString(StandardCharsets.UTF_8.name());
            }
        } finally {
            if (!keepConnection) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    static byte[] httpGetBytes(String urlStr, String token, int maxBytes) throws Exception {
        if (!WebClipboardPreferences.isSecureOrTailscaleUrl(urlStr)) {
            throw new IllegalArgumentException("Blocked insecure non-Tailscale sync URL.");
        }
        URL url = new URL(urlStr);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        if (token != null && !token.isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + token);
        }
        conn.setRequestProperty("User-Agent", "Gboard-u32-sync/1.0");
        boolean keepConnection = false;
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                String errBody = readTruncatedErrorBody(conn);
                logWarn("u32 HTTP GET " + url.getPath() + " -> " + code
                        + (errBody.isEmpty() ? "" : " body=" + errBody), null);
                return null;
            }
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int total = 0;
                int n;
                while ((n = in.read(buf)) >= 0) {
                    total += n;
                    if (total > maxBytes) {
                        logWarn("u32 HTTP GET " + url.getPath() + " exceeded maxBytes=" + maxBytes, null);
                        return null;
                    }
                    baos.write(buf, 0, n);
                }
                keepConnection = true;
                return baos.toByteArray();
            }
        } finally {
            if (!keepConnection) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String readTruncatedErrorBody(HttpURLConnection conn) {
        try (InputStream err = conn.getErrorStream()) {
            if (err == null) {
                return "";
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[256];
            int total = 0;
            int n;
            while (total < MAX_ERROR_BODY_BYTES
                    && (n = err.read(buf, 0, Math.min(buf.length, MAX_ERROR_BODY_BYTES - total))) >= 0) {
                baos.write(buf, 0, n);
                total += n;
            }
            String text = baos.toString(StandardCharsets.UTF_8.name())
                    .replace('\r', ' ')
                    .replace('\n', ' ')
                    .trim();
            if (text.length() > MAX_ERROR_BODY_LOG_CHARS) {
                return text.substring(0, MAX_ERROR_BODY_LOG_CHARS) + "...";
            }
            return text;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static void updateLastTs(SharedPreferences prefs, long tsMs) {
        if (tsMs <= 0L) {
            return;
        }
        if (tsMs > lastKnownServerTsMs) {
            lastKnownServerTsMs = tsMs;
        }
        if (prefs == null) {
            return;
        }
        long cur = WebClipboardPreferences.getHubLastTsMs(prefs);
        if (tsMs > cur) {
            WebClipboardPreferences.setHubLastTsMs(prefs, tsMs);
        }
    }

    private static void toast(Context app, String msg) {
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                Toast.makeText(app, msg, Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {
            }
        });
    }

    private static Context appCtx(Context c) {
        return c.getApplicationContext() != null ? c.getApplicationContext() : c;
    }

    private static void logWarn(String msg, Throwable t) {
        try {
            Log.w(TAG, msg, t);
        } catch (Throwable ignored) {
        }
    }

    static void clearForTests() {
        stopSse();
        invalidateCryptoCache();
        lastKnownServerTsMs = 0L;
        lastClearedServerTsMs = 0L;
        SELF_SUPPRESSED_SHAS.clear();
        ECHO_SUPPRESSOR.clearWebApplied();
        DEDUPE_TRACKER.clear();
        LAST_PULL_AT_MS.set(0L);
        synchronized (PUSH_LOCK) {
            lastPushedSha = "";
            lastPushedAtMs = 0L;
        }
        synchronized (PENDING_DELETE_LOCK) {
            pendingDeletedText = "";
            pendingDeletedUntilMs = 0L;
        }
        GboardNativePasteChipBridge.resetForTests();
    }

    static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder(bytes.length * 2);
            for (byte current : bytes) {
                builder.append(Character.forDigit((current >> 4) & 0xF, 16));
                builder.append(Character.forDigit(current & 0xF, 16));
            }
            return builder.toString();
        } catch (Throwable t) {
            return Integer.toHexString(value.hashCode());
        }
    }
}
