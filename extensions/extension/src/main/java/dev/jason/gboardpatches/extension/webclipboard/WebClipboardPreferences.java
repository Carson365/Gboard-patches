package dev.jason.gboardpatches.extension.webclipboard;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

public final class WebClipboardPreferences {
    public static final String PREF_FILE = "gboard_web_clipboard";
    public static final String PREF_KEY_ENABLED = "pref_web_clipboard_enabled";
    public static final String PREF_KEY_PORT = "pref_web_clipboard_port";
    public static final String PREF_KEY_RUNTIME_ACTIVE = "pref_web_clipboard_runtime_active";
    public static final String PREF_KEY_PAIRING_REQUIRED =
            "pref_web_clipboard_pairing_required";
    public static final String PREF_KEY_PAIRING_CODE = "pref_web_clipboard_pairing_code";
    public static final String PREF_KEY_LOOPBACK_INGRESS_TOKEN =
            "pref_web_clipboard_loopback_ingress_token";
    public static final String PREF_KEY_HUB_ENABLED = "pref_u32_hub_enabled";
    public static final String PREF_KEY_HUB_URL = "pref_u32_hub_url";
    public static final String PREF_KEY_WEB_URL = "pref_u32_web_url";
    public static final String PREF_KEY_PAIRING_STATE = "pref_u32_pairing_state";
    public static final String PREF_KEY_PAIRING_STATE_EXP = "pref_u32_pairing_state_exp";
    public static final String PREF_KEY_HUB_TOKEN = "pref_u32_hub_token";
    public static final String PREF_KEY_HUB_DEVICE = "pref_u32_hub_device";
    public static final String PREF_KEY_HUB_SYNC_SENSITIVE = "pref_u32_hub_sync_sensitive";
    public static final String PREF_KEY_HUB_LAST_TS_MS = "pref_u32_hub_last_ts_ms";
    public static final String PREF_KEY_HUB_E2EE_KEY = "pref_u32_hub_e2ee_key";
    public static final String DEFAULT_HUB_URL = "http://100.73.187.54:4180";
    public static final String DEFAULT_WEB_URL = "https://u32.top";
    private static final long PAIRING_STATE_TTL_MS = 600_000L;

    private static final String ANDROID_KEYSTORE_PROVIDER = "AndroidKeyStore";
    private static final String E2EE_WRAP_KEY_ALIAS = "u32_clip_e2ee_wrap_v1";
    private static final String WRAPPED_KEY_PREFIX_AKS = "aksv1:";
    private static final String WRAPPED_KEY_PREFIX_RAW = "rawv1:";
    private static final byte[] E2EE_WRAP_AAD =
            "u32-clip-pref-e2ee-key-v1".getBytes(StandardCharsets.UTF_8);
    private static volatile boolean forceRealDeviceModeForTests;

    public static final boolean DEFAULT_ENABLED = false;
    public static final int DEFAULT_PORT = 8080;
    public static final boolean DEFAULT_RUNTIME_ACTIVE = false;
    public static final boolean DEFAULT_PAIRING_REQUIRED = true;
    public static final String DEFAULT_PAIRING_CODE = "0000";
    public static final String DEFAULT_LOOPBACK_INGRESS_TOKEN = "";

    private static final int LOOPBACK_INGRESS_TOKEN_BYTES = 32;
    private static final int MIN_LOOPBACK_INGRESS_TOKEN_LENGTH = 32;
    private static final SecureRandom PAIRING_CODE_RANDOM = new SecureRandom();
    private static final SecureRandom LOOPBACK_INGRESS_TOKEN_RANDOM = new SecureRandom();

    private WebClipboardPreferences() {
    }

    public static SharedPreferences preferences(Context context) {
        Context lookupContext = context != null && context.getApplicationContext() != null
                ? context.getApplicationContext()
                : context;
        SharedPreferences preferences = lookupContext.getSharedPreferences(
                PREF_FILE,
                Context.MODE_PRIVATE);
        ensureDefaults(preferences);
        return preferences;
    }

    public static void ensureDefaults(SharedPreferences preferences) {
        if (preferences == null) {
            return;
        }
        SharedPreferences.Editor editor = null;
        if (!preferences.contains(PREF_KEY_ENABLED)) {
            editor = ensureEditor(editor, preferences);
            editor.putBoolean(PREF_KEY_ENABLED, DEFAULT_ENABLED);
        }
        if (!preferences.contains(PREF_KEY_PORT)) {
            editor = ensureEditor(editor, preferences);
            editor.putInt(PREF_KEY_PORT, DEFAULT_PORT);
        }
        if (!preferences.contains(PREF_KEY_RUNTIME_ACTIVE)) {
            editor = ensureEditor(editor, preferences);
            editor.putBoolean(PREF_KEY_RUNTIME_ACTIVE, DEFAULT_RUNTIME_ACTIVE);
        }
        if (!preferences.contains(PREF_KEY_PAIRING_REQUIRED)) {
            editor = ensureEditor(editor, preferences);
            editor.putBoolean(PREF_KEY_PAIRING_REQUIRED, DEFAULT_PAIRING_REQUIRED);
        }

        Object rawPairingCode = preferences.getAll().get(PREF_KEY_PAIRING_CODE);
        String pairingCode = getPairingCode(preferences);
        if (!(rawPairingCode instanceof String)
                && DEFAULT_PAIRING_REQUIRED
                && DEFAULT_PAIRING_CODE.equals(pairingCode)) {
            pairingCode = nextPairingCode();
        }
        if (!(rawPairingCode instanceof String) || !pairingCode.equals(rawPairingCode)) {
            editor = ensureEditor(editor, preferences);
            editor.putString(PREF_KEY_PAIRING_CODE, pairingCode);
        }

        Object rawLoopbackToken = preferences.getAll().get(PREF_KEY_LOOPBACK_INGRESS_TOKEN);
        String loopbackIngressToken =
                rawLoopbackToken instanceof String token && isUsableLoopbackIngressToken(token)
                        ? token
                        : nextLoopbackIngressToken();
        if (!(rawLoopbackToken instanceof String)
                || !loopbackIngressToken.equals(rawLoopbackToken)) {
            editor = ensureEditor(editor, preferences);
            editor.putString(PREF_KEY_LOOPBACK_INGRESS_TOKEN, loopbackIngressToken);
        }

        if (editor != null) {
            editor.commit();
        }
    }

    public static boolean isEnabled(SharedPreferences preferences) {
        ensureDefaults(preferences);
        return readEnabled(preferences);
    }

    public static boolean readEnabled(SharedPreferences preferences) {
        if (preferences == null) {
            return DEFAULT_ENABLED;
        }
        Boolean explicitEnabledState = readExplicitEnabledState(preferences);
        if (explicitEnabledState != null) {
            return explicitEnabledState;
        }
        try {
            return preferences.getBoolean(PREF_KEY_ENABLED, DEFAULT_ENABLED);
        } catch (Throwable ignored) {
            return DEFAULT_ENABLED;
        }
    }

    public static Boolean readExplicitEnabledState(SharedPreferences preferences) {
        if (preferences == null) {
            return null;
        }
        return readBooleanObject(preferences.getAll().get(PREF_KEY_ENABLED));
    }

    public static void setEnabled(SharedPreferences preferences, boolean enabled) {
        if (preferences == null) {
            return;
        }
        preferences.edit()
                .putBoolean(PREF_KEY_ENABLED, enabled)
                .commit();
    }

    public static int getPort(SharedPreferences preferences) {
        ensureDefaults(preferences);
        return readPort(preferences);
    }

    public static int readPort(SharedPreferences preferences) {
        if (preferences == null) {
            return DEFAULT_PORT;
        }
        Object rawValue = preferences.getAll().get(PREF_KEY_PORT);
        return sanitizePort(readIntPreference(rawValue, DEFAULT_PORT));
    }

    public static void setPort(SharedPreferences preferences, int port) {
        if (preferences == null) {
            return;
        }
        preferences.edit().putInt(PREF_KEY_PORT, sanitizePort(port)).commit();
    }

    public static boolean isRuntimeActive(SharedPreferences preferences) {
        ensureDefaults(preferences);
        return readRuntimeActive(preferences);
    }

    public static boolean readRuntimeActive(SharedPreferences preferences) {
        if (preferences == null) {
            return DEFAULT_RUNTIME_ACTIVE;
        }
        Object rawValue = preferences.getAll().get(PREF_KEY_RUNTIME_ACTIVE);
        Boolean value = readBooleanObject(rawValue);
        return value != null ? value.booleanValue() : DEFAULT_RUNTIME_ACTIVE;
    }

    public static void setRuntimeActive(SharedPreferences preferences, boolean runtimeActive) {
        if (preferences == null) {
            return;
        }
        preferences.edit().putBoolean(PREF_KEY_RUNTIME_ACTIVE, runtimeActive).commit();
    }

    public static boolean isPairingRequired(SharedPreferences preferences) {
        ensureDefaults(preferences);
        if (preferences == null) {
            return DEFAULT_PAIRING_REQUIRED;
        }
        Object rawValue = preferences.getAll().get(PREF_KEY_PAIRING_REQUIRED);
        Boolean value = readBooleanObject(rawValue);
        return value != null ? value.booleanValue() : DEFAULT_PAIRING_REQUIRED;
    }

    public static void setPairingRequired(SharedPreferences preferences, boolean required) {
        if (preferences == null) {
            return;
        }
        preferences.edit().putBoolean(PREF_KEY_PAIRING_REQUIRED, required).commit();
    }

    public static String getPairingCode(SharedPreferences preferences) {
        if (preferences == null) {
            return DEFAULT_PAIRING_CODE;
        }
        Object rawValue = preferences.getAll().get(PREF_KEY_PAIRING_CODE);
        String rawCode = rawValue instanceof String ? (String) rawValue : DEFAULT_PAIRING_CODE;
        return sanitizePairingCode(rawCode);
    }

    public static void setPairingCode(SharedPreferences preferences, String code) {
        if (preferences == null) {
            return;
        }
        preferences.edit().putString(PREF_KEY_PAIRING_CODE, sanitizePairingCode(code)).commit();
    }

    public static String regeneratePairingCode(SharedPreferences preferences) {
        String nextCode = nextPairingCode();
        setPairingCode(preferences, nextCode);
        return nextCode;
    }

    public static String getLoopbackIngressToken(SharedPreferences preferences) {
        if (preferences == null) {
            return DEFAULT_LOOPBACK_INGRESS_TOKEN;
        }
        Object rawToken = preferences.getAll().get(PREF_KEY_LOOPBACK_INGRESS_TOKEN);
        if (rawToken instanceof String token && isUsableLoopbackIngressToken(token)) {
            return token;
        }
        return DEFAULT_LOOPBACK_INGRESS_TOKEN;
    }

    public static void setLoopbackIngressToken(SharedPreferences preferences, String token) {
        if (preferences == null) {
            return;
        }
        String sanitized = isUsableLoopbackIngressToken(token)
                ? token
                : nextLoopbackIngressToken();
        preferences.edit().putString(PREF_KEY_LOOPBACK_INGRESS_TOKEN, sanitized).commit();
    }

    public static int sanitizePort(int port) {
        return port >= 1 && port <= 65535 ? port : DEFAULT_PORT;
    }

    public static String sanitizePairingCode(String code) {
        if (code == null) {
            return DEFAULT_PAIRING_CODE;
        }
        StringBuilder digits = new StringBuilder();
        for (int index = 0; index < code.length(); index++) {
            char current = code.charAt(index);
            if (current >= '0' && current <= '9') {
                digits.append(current);
            }
        }
        if (digits.length() == 0) {
            return DEFAULT_PAIRING_CODE;
        }
        while (digits.length() < 4) {
            digits.insert(0, '0');
        }
        if (digits.length() > 4) {
            return digits.substring(digits.length() - 4);
        }
        return digits.toString();
    }

    public static boolean isHubEnabled(SharedPreferences preferences) {
        if (preferences == null) return false;
        Boolean b = readBooleanObject(preferences.getAll().get(PREF_KEY_HUB_ENABLED));
        return b != null ? b.booleanValue() : false;
    }

    public static void setHubEnabled(SharedPreferences preferences, boolean enabled) {
        if (preferences != null) preferences.edit().putBoolean(PREF_KEY_HUB_ENABLED, enabled).commit();
    }

    public static boolean isSecureOrTailscaleUrl(String rawUrl) {
        if (rawUrl == null) return false;
        String s = rawUrl.trim();
        if (s.isEmpty()) return false;
        try {
            URI uri = URI.create(s);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || host.isEmpty() || uri.getRawUserInfo() != null) {
                return false;
            }
            String lowerHost = host.toLowerCase(Locale.US);
            if (lowerHost.startsWith("[") && lowerHost.endsWith("]")) {
                lowerHost = lowerHost.substring(1, lowerHost.length() - 1);
            }
            while (lowerHost.endsWith(".")) {
                lowerHost = lowerHost.substring(0, lowerHost.length() - 1);
            }
            if (lowerHost.isEmpty()) return false;
            if ("https".equalsIgnoreCase(scheme)) return true;
            if (!"http".equalsIgnoreCase(scheme)) return false;
            if ("localhost".equals(lowerHost) || lowerHost.endsWith(".ts.net")) return true;
            if ("::1".equals(lowerHost) || "0:0:0:0:0:0:0:1".equals(lowerHost)
                    || lowerHost.startsWith("fd7a:115c:a1e0:")) {
                return true;
            }
            String[] octets = lowerHost.split("\\.", -1);
            if (octets.length == 4) {
                int[] vals = new int[4];
                for (int i = 0; i < 4; i++) {
                    if (octets[i].isEmpty() || octets[i].length() > 3) return false;
                    int v = Integer.parseInt(octets[i]);
                    if (v < 0 || v > 255) return false;
                    vals[i] = v;
                }
                return vals[0] == 127 || (vals[0] == 100 && vals[1] >= 64 && vals[1] <= 127);
            }
            return false;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static String stripTrailingSlashes(String url) {
        String s = url == null ? "" : url.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    public static String getHubUrl(SharedPreferences preferences) {
        if (preferences == null) return DEFAULT_HUB_URL;
        Object raw = preferences.getAll().get(PREF_KEY_HUB_URL);
        String s = stripTrailingSlashes(raw instanceof String ? (String) raw : DEFAULT_HUB_URL);
        return s.isEmpty() ? DEFAULT_HUB_URL : s;
    }

    public static void setHubUrl(SharedPreferences preferences, String url) {
        if (preferences == null) return;
        String s = stripTrailingSlashes(url);
        if (s.isEmpty()) {
            preferences.edit().putString(PREF_KEY_HUB_URL, DEFAULT_HUB_URL).commit();
            return;
        }
        if (!isSecureOrTailscaleUrl(s)) {
            throw new IllegalArgumentException(
                    "Only https:// or Tailscale/localhost http:// URLs are allowed.");
        }
        preferences.edit().putString(PREF_KEY_HUB_URL, s).commit();
    }

    public static String getWebUrl(SharedPreferences preferences) {
        if (preferences == null) return DEFAULT_WEB_URL;
        Object raw = preferences.getAll().get(PREF_KEY_WEB_URL);
        String s = stripTrailingSlashes(raw instanceof String ? (String) raw : DEFAULT_WEB_URL);
        return s.isEmpty() ? DEFAULT_WEB_URL : s;
    }

    public static void setWebUrl(SharedPreferences preferences, String url) {
        if (preferences == null) return;
        String s = stripTrailingSlashes(url);
        if (s.isEmpty()) {
            preferences.edit().putString(PREF_KEY_WEB_URL, DEFAULT_WEB_URL).commit();
            return;
        }
        if (!s.contains("://")) {
            s = "https://" + s;
        }
        if (!isSecureOrTailscaleUrl(s)) {
            throw new IllegalArgumentException(
                    "Only https:// or Tailscale/localhost http:// URLs are allowed.");
        }
        preferences.edit().putString(PREF_KEY_WEB_URL, s).commit();
    }

    public static String issuePairingState(SharedPreferences preferences) {
        byte[] raw = new byte[24];
        LOOPBACK_INGRESS_TOKEN_RANDOM.nextBytes(raw);
        String state = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        if (preferences != null) {
            preferences.edit()
                    .putString(PREF_KEY_PAIRING_STATE, state)
                    .putLong(PREF_KEY_PAIRING_STATE_EXP, System.currentTimeMillis() + PAIRING_STATE_TTL_MS)
                    .commit();
        }
        return state;
    }

    public static boolean validateAndConsumePairingState(SharedPreferences preferences, String incomingState) {
        if (preferences == null) return false;
        String expected = "";
        long exp = 0L;
        Object rawState = preferences.getAll().get(PREF_KEY_PAIRING_STATE);
        if (rawState instanceof String s) expected = s;
        Object rawExp = preferences.getAll().get(PREF_KEY_PAIRING_STATE_EXP);
        if (rawExp instanceof Number n) exp = n.longValue();
        preferences.edit().remove(PREF_KEY_PAIRING_STATE).remove(PREF_KEY_PAIRING_STATE_EXP).commit();
        if (expected.isEmpty() || incomingState == null || incomingState.isEmpty()) return false;
        if (System.currentTimeMillis() > exp) return false;
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                incomingState.getBytes(StandardCharsets.UTF_8));
    }

    public static String getHubToken(SharedPreferences preferences) {
        if (preferences == null) return "";
        Object raw = preferences.getAll().get(PREF_KEY_HUB_TOKEN);
        return raw instanceof String ? ((String) raw).trim() : "";
    }

    public static void setHubToken(SharedPreferences preferences, String token) {
        if (preferences == null) return;
        String clean = token == null ? "" : token.trim();
        SharedPreferences.Editor ed = preferences.edit().putString(PREF_KEY_HUB_TOKEN, clean);
        if (!clean.isEmpty()) ed.putBoolean(PREF_KEY_HUB_ENABLED, true);
        ed.commit();
    }

    public static String getHubDevice(SharedPreferences preferences) {
        String def = (android.os.Build.MODEL != null && !android.os.Build.MODEL.isBlank() ? "Pixel (" + android.os.Build.MODEL + ")" : "Android");
        if (preferences == null) return def;
        Object raw = preferences.getAll().get(PREF_KEY_HUB_DEVICE);
        String s = raw instanceof String ? ((String) raw).trim() : "";
        return s.isEmpty() ? def : s;
    }

    public static void setHubDevice(SharedPreferences preferences, String device) {
        if (preferences == null) return;
        String clean = device == null ? "" : device.trim();
        preferences.edit().putString(PREF_KEY_HUB_DEVICE, clean.isEmpty() ? (android.os.Build.MODEL != null && !android.os.Build.MODEL.isBlank() ? "Pixel (" + android.os.Build.MODEL + ")" : "Android") : clean).commit();
    }

    public static boolean isHubSyncSensitive(SharedPreferences preferences) {
        if (preferences == null) return false;
        Boolean b = readBooleanObject(preferences.getAll().get(PREF_KEY_HUB_SYNC_SENSITIVE));
        return b != null ? b.booleanValue() : false;
    }

    public static void setHubSyncSensitive(SharedPreferences preferences, boolean syncSensitive) {
        if (preferences != null) preferences.edit().putBoolean(PREF_KEY_HUB_SYNC_SENSITIVE, syncSensitive).commit();
    }

    public static final class PairingResult {
        public final int updatedFields;
        public final String summary;

        PairingResult(int updatedFields, String summary) {
            this.updatedFields = updatedFields;
            this.summary = summary;
        }
    }

    public static PairingResult applyPairingBundle(SharedPreferences preferences, String rawInput) {
        if (preferences == null) {
            throw new IllegalArgumentException("Settings storage is unavailable.");
        }
        String trimmed = rawInput == null ? "" : rawInput.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Paste a pairing link, u32k1_ key, or clip_ token.");
        }
        String parsedHub = "";
        String parsedWeb = "";
        String parsedToken = "";
        String parsedKey = "";
        String parsedDevice = "";

        if (trimmed.regionMatches(true, 0, "u32clip://", 0, "u32clip://".length())) {
            int qIdx = trimmed.indexOf('?');
            if (qIdx < 0 || qIdx >= trimmed.length() - 1) {
                throw new IllegalArgumentException("Pairing URI has no parameters.");
            }
            String query = trimmed.substring(qIdx + 1);
            for (String part : query.split("&")) {
                if (part.isEmpty()) continue;
                int eq = part.indexOf('=');
                String k = urlDecodeUtf8(eq >= 0 ? part.substring(0, eq) : part);
                String v = eq >= 0 ? urlDecodeUtf8(part.substring(eq + 1)) : "";
                if ("hub".equalsIgnoreCase(k) || "url".equalsIgnoreCase(k)) {
                    parsedHub = v.trim();
                } else if ("web".equalsIgnoreCase(k) || "web_url".equalsIgnoreCase(k)) {
                    parsedWeb = v.trim();
                } else if ("token".equalsIgnoreCase(k) || "tok".equalsIgnoreCase(k)) {
                    parsedToken = v.trim();
                } else if ("key".equalsIgnoreCase(k) || "e2ee".equalsIgnoreCase(k)) {
                    parsedKey = v.trim();
                } else if ("device".equalsIgnoreCase(k) || "dev".equalsIgnoreCase(k)) {
                    parsedDevice = v.trim();
                }
            }
        } else if (trimmed.startsWith("{")) {
            try {
                org.json.JSONObject obj = new org.json.JSONObject(trimmed);
                parsedHub = obj.optString("hub", obj.optString("url", "")).trim();
                parsedWeb = obj.optString("web", obj.optString("web_url", "")).trim();
                parsedToken = obj.optString("token", obj.optString("tok", "")).trim();
                parsedKey = obj.optString("key", obj.optString("room_key", "")).trim();
                parsedDevice = obj.optString("device", obj.optString("device_name", "")).trim();
            } catch (org.json.JSONException invalidJson) {
                throw new IllegalArgumentException("Invalid JSON pairing payload.", invalidJson);
            }
        } else if (trimmed.startsWith("u32k1_")) {
            parsedKey = trimmed;
        } else if (trimmed.startsWith("clip_")) {
            parsedToken = trimmed;
        } else if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            parsedHub = trimmed;
        } else {
            throw new IllegalArgumentException("Unrecognized format. Paste u32clip://pair?..., JSON, u32k1_..., or clip_....");
        }

        if (!parsedHub.isEmpty() && !isSecureOrTailscaleUrl(parsedHub)) {
            throw new IllegalArgumentException(
                    "Only https:// or Tailscale/localhost http:// URLs are allowed for sync.");
        }
        if (!parsedWeb.isEmpty() && !isSecureOrTailscaleUrl(parsedWeb)) {
            throw new IllegalArgumentException(
                    "Only https:// or Tailscale/localhost http:// URLs are allowed for web.");
        }
        if (!parsedKey.isEmpty()) {
            // Validate key before mutating any preference.
            U32ClipCrypto.decodeRoomKey(parsedKey);
        }

        int updated = 0;
        java.util.List<String> parts = new java.util.ArrayList<>();
        if (!parsedHub.isEmpty()) {
            setHubUrl(preferences, parsedHub);
            updated++;
            parts.add("Hub");
        }
        if (!parsedWeb.isEmpty()) {
            setWebUrl(preferences, parsedWeb);
            updated++;
            parts.add("Web");
        }
        if (!parsedToken.isEmpty()) {
            setHubToken(preferences, parsedToken);
            updated++;
            parts.add("Token");
        }
        if (!parsedKey.isEmpty()) {
            setHubE2eeKey(preferences, parsedKey);
            updated++;
            parts.add("Room Key");
        }
        if (!parsedDevice.isEmpty()) {
            setHubDevice(preferences, parsedDevice);
            updated++;
            parts.add("Device");
        }
        if (updated == 0) {
            throw new IllegalArgumentException("No pairing fields found in input.");
        }
        if (!parsedToken.isEmpty() || !parsedKey.isEmpty()) {
            setHubEnabled(preferences, true);
        }
        return new PairingResult(updated, "Configured: " + String.join(", ", parts));
    }

    private static String urlDecodeUtf8(String value) {
        try {
            return java.net.URLDecoder.decode(value, StandardCharsets.UTF_8.name());
        } catch (Throwable ignored) {
            return value;
        }
    }

    public static long getHubLastTsMs(SharedPreferences preferences) {
        if (preferences == null) return 0L;
        Object raw = preferences.getAll().get(PREF_KEY_HUB_LAST_TS_MS);
        if (raw instanceof Number n) return n.longValue();
        if (raw instanceof String s) {
            try { return Long.parseLong(s); } catch (NumberFormatException ignored) {}
        }
        return 0L;
    }

    public static void setHubLastTsMs(SharedPreferences preferences, long tsMs) {
        if (preferences != null) preferences.edit().putLong(PREF_KEY_HUB_LAST_TS_MS, tsMs).commit();
    }

    public static boolean hasHubE2eeKey(SharedPreferences preferences) {
        if (preferences == null) return false;
        Object raw = preferences.getAll().get(PREF_KEY_HUB_E2EE_KEY);
        return raw instanceof String s && !s.trim().isEmpty();
    }

    public static boolean isHubE2eeKeyStoreWrapped(SharedPreferences preferences) {
        if (preferences == null) return false;
        Object raw = preferences.getAll().get(PREF_KEY_HUB_E2EE_KEY);
        return raw instanceof String s && s.trim().startsWith(WRAPPED_KEY_PREFIX_AKS);
    }

    public static String getHubE2eeKey(SharedPreferences preferences) {
        if (preferences == null) return "";
        Object raw = preferences.getAll().get(PREF_KEY_HUB_E2EE_KEY);
        if (!(raw instanceof String stored)) {
            return "";
        }
        return unwrapStoredHubE2eeKey(stored);
    }

    public static String getHubE2eeKeyFingerprint(SharedPreferences preferences) {
        String key = getHubE2eeKey(preferences);
        if (key.isEmpty()) {
            return "";
        }
        try {
            return U32ClipCrypto.fromRoomKey(key).getKfp();
        } catch (IllegalArgumentException ignored) {
            return "";
        }
    }

    public static void setHubE2eeKey(SharedPreferences preferences, String rawKey) {
        if (preferences == null) return;
        String clean = rawKey == null ? "" : rawKey.trim();
        if (clean.isEmpty()) {
            preferences.edit().remove(PREF_KEY_HUB_E2EE_KEY).commit();
            return;
        }
        // Validate and canonicalize before storing.
        byte[] masterBytes = U32ClipCrypto.decodeRoomKey(clean);
        String canonical = U32ClipCrypto.encodeRoomKey(masterBytes);
        String encoded = wrapHubE2eeKey(canonical);
        preferences.edit().putString(PREF_KEY_HUB_E2EE_KEY, encoded).commit();
    }

    static void setForceRealDeviceModeForTests(boolean forceRealDevice) {
        forceRealDeviceModeForTests = forceRealDevice;
    }

    static boolean isUnitTestRuntime() {
        if (forceRealDeviceModeForTests) {
            return false;
        }
        String fingerprint = android.os.Build.FINGERPRINT;
        if ("robolectric".equalsIgnoreCase(fingerprint)) {
            return true;
        }
        String vmName = System.getProperty("java.vm.name", "");
        String runtimeName = System.getProperty("java.runtime.name", "");
        boolean isAndroidRuntime = "Dalvik".equalsIgnoreCase(vmName)
                || runtimeName.toLowerCase(Locale.US).contains("android");
        return !isAndroidRuntime && (fingerprint == null || fingerprint.isEmpty());
    }

    static String wrapHubE2eeKey(String canonicalRoomKey) {
        Throwable keyStoreError = null;
        try {
            SecretKey wrapKey = getOrCreateKeyStoreWrapKey();
            if (wrapKey != null) {
                return wrapWithSecretKey(wrapKey, canonicalRoomKey);
            }
        } catch (Throwable t) {
            keyStoreError = t;
        }
        if (isUnitTestRuntime()) {
            return WRAPPED_KEY_PREFIX_RAW + canonicalRoomKey;
        }
        throw new IllegalStateException(
                "AndroidKeyStore is required to store the E2EE room key securely.",
                keyStoreError);
    }

    static String unwrapStoredHubE2eeKey(String stored) {
        if (stored == null) {
            return "";
        }
        String trimmed = stored.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        if (trimmed.startsWith(WRAPPED_KEY_PREFIX_AKS)) {
            try {
                SecretKey wrapKey = loadExistingKeyStoreWrapKey();
                if (wrapKey == null) {
                    return "";
                }
                return unwrapWithSecretKey(wrapKey, trimmed);
            } catch (Throwable ignored) {
                return "";
            }
        }
        if (!isUnitTestRuntime()) {
            // Never accept unwrapped/raw keys on real Android hardware; fail closed.
            return "";
        }
        if (trimmed.startsWith(WRAPPED_KEY_PREFIX_RAW)) {
            String candidate = trimmed.substring(WRAPPED_KEY_PREFIX_RAW.length()).trim();
            return U32ClipCrypto.isValidRoomKey(candidate) ? candidate : "";
        }
        return U32ClipCrypto.isValidRoomKey(trimmed) ? trimmed : "";
    }

    static String wrapWithSecretKey(SecretKey wrapKey, String canonicalRoomKey) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, wrapKey);
        cipher.updateAAD(E2EE_WRAP_AAD);
        byte[] iv = cipher.getIV();
        byte[] ctAndTag = cipher.doFinal(canonicalRoomKey.getBytes(StandardCharsets.UTF_8));
        Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
        return WRAPPED_KEY_PREFIX_AKS + enc.encodeToString(iv) + ":" + enc.encodeToString(ctAndTag);
    }

    static String unwrapWithSecretKey(SecretKey wrapKey, String wrappedValue) throws Exception {
        String payload = wrappedValue.substring(WRAPPED_KEY_PREFIX_AKS.length());
        int sep = payload.indexOf(':');
        if (sep <= 0 || sep >= payload.length() - 1) {
            return "";
        }
        Base64.Decoder dec = Base64.getUrlDecoder();
        byte[] iv = dec.decode(payload.substring(0, sep));
        byte[] ctAndTag = dec.decode(payload.substring(sep + 1));
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, wrapKey, new GCMParameterSpec(128, iv));
        cipher.updateAAD(E2EE_WRAP_AAD);
        byte[] pt = cipher.doFinal(ctAndTag);
        String candidate = new String(pt, StandardCharsets.UTF_8).trim();
        return U32ClipCrypto.isValidRoomKey(candidate) ? candidate : "";
    }

    private static SecretKey loadExistingKeyStoreWrapKey() throws Exception {
        KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER);
        ks.load(null);
        return (SecretKey) ks.getKey(E2EE_WRAP_KEY_ALIAS, null);
    }

    private static SecretKey getOrCreateKeyStoreWrapKey() throws Exception {
        KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER);
        ks.load(null);
        SecretKey existing = (SecretKey) ks.getKey(E2EE_WRAP_KEY_ALIAS, null);
        if (existing != null) {
            return existing;
        }
        KeyGenerator kg = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE_PROVIDER);
        kg.init(new KeyGenParameterSpec.Builder(
                E2EE_WRAP_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return kg.generateKey();
    }

    private static SharedPreferences.Editor ensureEditor(SharedPreferences.Editor editor,
            SharedPreferences preferences) {
        return editor != null ? editor : preferences.edit();
    }

    private static Boolean readBooleanObject(Object rawValue) {
        if (rawValue instanceof Boolean booleanValue) {
            return booleanValue;
        }
        if (rawValue instanceof String stringValue) {
            return Boolean.parseBoolean(stringValue);
        }
        return null;
    }

    private static int readIntPreference(Object rawValue, int defaultValue) {
        if (rawValue instanceof Number number) {
            return number.intValue();
        }
        if (rawValue instanceof String stringValue) {
            try {
                return Integer.parseInt(stringValue);
            } catch (NumberFormatException ignored) {
                return defaultValue;
            }
        }
        return defaultValue;
    }

    private static String nextPairingCode() {
        return String.format(Locale.US, "%04d", PAIRING_CODE_RANDOM.nextInt(10_000));
    }

    private static String nextLoopbackIngressToken() {
        byte[] bytes = new byte[LOOPBACK_INGRESS_TOKEN_BYTES];
        LOOPBACK_INGRESS_TOKEN_RANDOM.nextBytes(bytes);
        StringBuilder builder = new StringBuilder(LOOPBACK_INGRESS_TOKEN_BYTES * 2);
        for (byte current : bytes) {
            builder.append(Character.forDigit((current >> 4) & 0xF, 16));
            builder.append(Character.forDigit(current & 0xF, 16));
        }
        return builder.toString();
    }

    private static boolean isUsableLoopbackIngressToken(String token) {
        if (token == null || token.length() < MIN_LOOPBACK_INGRESS_TOKEN_LENGTH) {
            return false;
        }
        for (int index = 0; index < token.length(); index++) {
            char current = token.charAt(index);
            if (current <= ' ' || current == '\u007f') {
                return false;
            }
        }
        return true;
    }
}
