package dev.jason.gboardpatches.extension.webclipboard;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.content.SharedPreferences;
import android.os.Build;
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
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public final class U32HubSyncClient {
    private static final String TAG = "GboardWebClipboard";
    private static final String EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE";
    private static final long ECHO_WINDOW_MS = 5_000L;
    private static final long MIN_PULL_INTERVAL_MS = 2_500L;
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS = 8_000;

    private static final ExecutorService IO_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "U32ClipHubIO");
        t.setDaemon(true);
        return t;
    });
    private static final WebClipboardEchoSuppressor ECHO_SUPPRESSOR =
            new WebClipboardEchoSuppressor(ECHO_WINDOW_MS);
    private static final Object PUSH_LOCK = new Object();
    private static final AtomicLong LAST_PULL_AT_MS = new AtomicLong(0L);
    private static final AtomicBoolean SSE_RUNNING = new AtomicBoolean(false);
    private static volatile String lastPushedSha = "";
    private static volatile long lastPushedAtMs = 0L;
    private static volatile String selfUpdatingSha = "";
    private static volatile long selfUpdatingUntilMs = 0L;
    private static volatile Thread sseThread;
    private static volatile HttpURLConnection activeSseConn;

    private U32HubSyncClient() {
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
        return WebClipboardPreferences.isHubEnabled(prefs)
                && !WebClipboardPreferences.getHubToken(prefs).isEmpty()
                && !WebClipboardPreferences.getHubUrl(prefs).isEmpty();
    }

    public static boolean shouldSuppressLocalUpdate(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        String sha = sha256Hex(text);
        return sha.equals(selfUpdatingSha)
                && SystemClock.elapsedRealtime() < selfUpdatingUntilMs;
    }

    public static void markPrimaryClipUpdate(String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        String sha = sha256Hex(text);
        synchronized (PUSH_LOCK) {
            long now = SystemClock.elapsedRealtime();
            ECHO_SUPPRESSOR.markWebApplied(text, now);
            lastPushedSha = sha;
            lastPushedAtMs = now;
        }
    }

    public static void pushEditAsync(Context context, String oldText, String newText) {
        if (context == null || newText == null || newText.isEmpty()) {
            return;
        }
        Context app = appCtx(context);
        if (!isConfigured(app) || shouldSuppressLocalUpdate(newText)) {
            return;
        }
        String sha = sha256Hex(newText);
        String oldSha = (oldText != null && !oldText.isEmpty()) ? sha256Hex(oldText) : "";
        if (sha.equals(oldSha)) {
            return;
        }
        synchronized (PUSH_LOCK) {
            long now = SystemClock.elapsedRealtime();
            if (sha.equals(lastPushedSha) && (now - lastPushedAtMs) < 1_500L) {
                return;
            }
            lastPushedSha = sha;
            lastPushedAtMs = now;
        }

        IO_EXECUTOR.execute(() -> {
            try {
                SharedPreferences prefs = WebClipboardPreferences.preferences(app);
                String hubUrl = WebClipboardPreferences.getHubUrl(prefs);
                String token = WebClipboardPreferences.getHubToken(prefs);
                String device = WebClipboardPreferences.getHubDevice(prefs);
                if (!WebClipboardPreferences.isHubEnabled(prefs) || token.isEmpty() || hubUrl.isEmpty()) {
                    return;
                }
                JSONObject payload = new JSONObject();
                payload.put("text", newText);
                payload.put("old_sha256", oldSha);
                payload.put("source", device);
                payload.put("sha256", sha);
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
        if (context == null || text == null || text.isEmpty()) {
            return;
        }
        Context app = appCtx(context);
        if (!isConfigured(app)) {
            return;
        }
        if (ECHO_SUPPRESSOR.shouldSuppressClipboardEvent(text, SystemClock.elapsedRealtime())) {
            return;
        }
        String sha = sha256Hex(text);
        synchronized (PUSH_LOCK) {
            long now = SystemClock.elapsedRealtime();
            if (sha.equals(lastPushedSha) && (now - lastPushedAtMs) < 1_500L) {
                return;
            }
            lastPushedSha = sha;
            lastPushedAtMs = now;
        }

        IO_EXECUTOR.execute(() -> {
            try {
                SharedPreferences prefs = WebClipboardPreferences.preferences(app);
                String hubUrl = WebClipboardPreferences.getHubUrl(prefs);
                String token = WebClipboardPreferences.getHubToken(prefs);
                String device = WebClipboardPreferences.getHubDevice(prefs);
                if (!WebClipboardPreferences.isHubEnabled(prefs) || token.isEmpty() || hubUrl.isEmpty()) {
                    return;
                }
                JSONObject payload = new JSONObject();
                payload.put("text", text);
                payload.put("source", device);
                payload.put("sha256", sha);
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
                String device = WebClipboardPreferences.getHubDevice(prefs);
                if (!WebClipboardPreferences.isHubEnabled(prefs) || token.isEmpty() || hubUrl.isEmpty()) {
                    return;
                }
                String ct = mimeType != null && !mimeType.isBlank() ? mimeType : "image/png";
                String resp = httpRequest(hubUrl + "/clip/api/push-image", "POST", token,
                        ct, bytes, device, fileName != null ? fileName : "android-clip.png");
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
        syncOnKeyboardOpenAsync(context, force, null);
    }

    public static void syncOnKeyboardOpenAsync(Context context, Runnable backfillIfNoPull) {
        syncOnKeyboardOpenAsync(context, false, backfillIfNoPull);
    }

    private static void syncOnKeyboardOpenAsync(
            Context context, boolean force, Runnable backfillIfNoPull) {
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
        if (!force && (now - prev) < MIN_PULL_INTERVAL_MS) {
            return;
        }
        if (!force && !LAST_PULL_AT_MS.compareAndSet(prev, now)) {
            return;
        }
        if (force) {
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

    private static boolean pullSinceBlocking(Context app, boolean force) {
        try {
            SharedPreferences prefs = WebClipboardPreferences.preferences(app);
            String hubUrl = WebClipboardPreferences.getHubUrl(prefs);
            String token = WebClipboardPreferences.getHubToken(prefs);
            String device = WebClipboardPreferences.getHubDevice(prefs);
            long sinceTs = WebClipboardPreferences.getHubLastTsMs(prefs);
            String resp = httpRequest(
                    hubUrl + "/clip/api/since?ts=" + sinceTs + "&limit=5&include_pinned=0",
                    "GET", token, null, null, null, null);
            if (resp == null) {
                if (force) {
                    toast(app, "u32.top Hub unreachable.");
                }
                return false;
            }
            JSONObject json = new JSONObject(resp);
            long serverTs = json.optLong("server_ts_ms", 0L);
            JSONArray items = json.optJSONArray("items");
            boolean applied = false;
            if (items != null && items.length() > 0) {
                String lastInboundText = null;
                for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.optJSONObject(i);
                    if (item == null) {
                        continue;
                    }
                    String txt = applyInboundClipItem(app, device, prefs, item, false);
                    if (txt != null) {
                        lastInboundText = txt;
                    }
                }
                if (lastInboundText != null) {
                    applyInboundText(app, lastInboundText);
                    applied = true;
                }
                JSONObject newest = items.optJSONObject(items.length() - 1);
                if (newest != null && newest.optLong("ts_ms", 0L) > serverTs) {
                    serverTs = newest.optLong("ts_ms", 0L);
                }
            }
            if (serverTs > sinceTs) {
                updateLastTs(prefs, serverTs);
            }
            if (force) {
                toast(app, applied ? "Synced latest clip from u32.top" : "u32.top clipboard up to date");
            }
            return applied;
        } catch (Throwable t) {
            logWarn("u32 pullSince failed", t);
            if (force) {
                toast(app, "u32.top sync failed");
            }
            return false;
        }
    }

    public static boolean isSseRunning() {
        return SSE_RUNNING.get();
    }

    public static synchronized void startSseIfEnabled(Context context) {
        if (context == null) {
            return;
        }
        Context app = appCtx(context);
        if (!isConfigured(app) || SSE_RUNNING.get()) {
            return;
        }
        SSE_RUNNING.set(true);
        Thread t = new Thread(() -> runSseLoop(app), "U32ClipHubSSE");
        t.setDaemon(true);
        sseThread = t;
        t.start();
    }

    public static synchronized void stopSse() {
        SSE_RUNNING.set(false);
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

    private static void runSseLoop(Context app) {
        long backoffMs = 2_000L;
        while (SSE_RUNNING.get()) {
            HttpURLConnection conn = null;
            try {
                SharedPreferences prefs = WebClipboardPreferences.preferences(app);
                String hubUrl = WebClipboardPreferences.getHubUrl(prefs);
                String token = WebClipboardPreferences.getHubToken(prefs);
                String device = WebClipboardPreferences.getHubDevice(prefs);
                if (!WebClipboardPreferences.isHubEnabled(prefs) || token.isEmpty() || hubUrl.isEmpty()) {
                    break;
                }
                conn = (HttpURLConnection) new URL(hubUrl + "/clip/api/events").openConnection();
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(30_000);
                conn.setRequestProperty("Authorization", "Bearer " + token);
                conn.setRequestProperty("Accept", "text/event-stream");
                activeSseConn = conn;
                if (conn.getResponseCode() != 200) {
                    throw new IllegalStateException("SSE HTTP " + conn.getResponseCode());
                }
                backoffMs = 2_000L;
                pullSinceIfNeededAsync(app, false);
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String evType = "message";
                    StringBuilder dataBuf = new StringBuilder();
                    String line;
                    while (SSE_RUNNING.get() && (line = reader.readLine()) != null) {
                        if (line.startsWith(":")) {
                            continue;
                        }
                        if (line.isEmpty()) {
                            if (dataBuf.length() > 0 && "clip".equals(evType)) {
                                JSONObject item = new JSONObject(dataBuf.toString());
                                applyInboundClipItem(app, device, prefs, item, true);
                            }
                            dataBuf.setLength(0);
                            evType = "message";
                        } else if (line.startsWith("event:")) {
                            evType = line.substring(6).trim();
                        } else if (line.startsWith("data:")) {
                            if (dataBuf.length() > 0) {
                                dataBuf.append('\n');
                            }
                            dataBuf.append(line.substring(5).trim());
                        }
                    }
                }
            } catch (Throwable ignored) {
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

    private static String applyInboundClipItem(
            Context app,
            String device,
            SharedPreferences prefs,
            JSONObject item,
            boolean setAsPrimary) {
        if (item == null) {
            return null;
        }
        long tsMs = item.optLong("ts_ms", 0L);
        if (tsMs > 0L) {
            updateLastTs(prefs, tsMs);
        }
        if (device.equals(item.optString("source"))
                || !"text".equals(item.optString("kind", "text"))) {
            return null;
        }
        String txt = item.optString("text", "");
        if (txt.isEmpty()) {
            return null;
        }
        String replacedSha = item.optString("replaced_sha256", "");
        if (!replacedSha.isEmpty()) {
            updateLocalGboardClipIfPresent(app, replacedSha, txt);
        }
        if (setAsPrimary) {
            applyInboundText(app, txt);
        }
        return txt;
    }

    private static void updateLocalGboardClipIfPresent(
            Context app, String replacedSha, String newText) {
        if (app == null || replacedSha == null || replacedSha.isEmpty()
                || newText == null || newText.isEmpty()) {
            return;
        }
        try {
            Uri collectionUri = new Uri.Builder()
                    .scheme("content")
                    .authority(app.getPackageName() + ".clipboard_content")
                    .path("clips")
                    .build();
            List<Long> matchingIds = new ArrayList<>();
            try (Cursor cursor = app.getContentResolver().query(
                    collectionUri, new String[]{"_id", "text"}, null, null, null)) {
                if (cursor != null) {
                    int idCol = cursor.getColumnIndex("_id");
                    int textCol = cursor.getColumnIndex("text");
                    if (idCol >= 0 && textCol >= 0) {
                        while (cursor.moveToNext()) {
                            String rowText = cursor.getString(textCol);
                            if (rowText != null && replacedSha.equals(sha256Hex(rowText))) {
                                matchingIds.add(cursor.getLong(idCol));
                            }
                        }
                    }
                }
            }
            if (!matchingIds.isEmpty()) {
                selfUpdatingSha = sha256Hex(newText);
                selfUpdatingUntilMs = SystemClock.elapsedRealtime() + ECHO_WINDOW_MS;
                ContentValues cv = new ContentValues();
                cv.put("text", newText);
                for (Long id : matchingIds) {
                    app.getContentResolver().update(
                            ContentUris.withAppendedId(collectionUri, id), cv, null, null);
                }
            }
        } catch (Throwable ignored) {
            // Best effort; Android primary clipboard update still delivers the edit.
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

    private static String httpRequest(String urlStr, String method, String token,
            String contentType, byte[] body, String sourceHeader, String fileNameHeader) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestProperty("Authorization", "Bearer " + token);
        conn.setRequestProperty("User-Agent", "Gboard-u32-sync/1.0");
        if (sourceHeader != null) {
            conn.setRequestProperty("X-Clip-Source", sourceHeader);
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
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                return null;
            }
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    baos.write(buf, 0, n);
                }
                return baos.toString(StandardCharsets.UTF_8.name());
            }
        } finally {
            conn.disconnect();
        }
    }

    private static void updateLastTs(SharedPreferences prefs, long tsMs) {
        if (prefs == null || tsMs <= 0L) {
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

    private static String sha256Hex(String value) {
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
