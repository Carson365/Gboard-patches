package dev.jason.gboardpatches.extension.webclipboard;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * End-to-end encryption primitives for u32.top Universal Clipboard Sync (wire format v2).
 *
 * <p>Uses only built-in Java / Android API 26+ cryptography primitives (HKDF-SHA256,
 * HMAC-SHA256, AES-256-GCM, {@link Base64#getUrlEncoder()}).
 */
public final class U32ClipCrypto {
    public static final int ENVELOPE_VERSION = 2;
    public static final String KEY_PREFIX = "u32k1_";
    public static final int MASTER_KEY_BYTES = 32;
    public static final int IV_BYTES = 12;
    public static final int GCM_TAG_BYTES = 16;
    public static final int GCM_TAG_BITS = 128;
    public static final int KFP_BYTES = 8;
    public static final int SENDER_TAG_BYTES = 8;

    private static final byte[] HKDF_SALT = "u32-clip-v2".getBytes(StandardCharsets.UTF_8);
    private static final byte[] HKDF_INFO_ENC = "enc".getBytes(StandardCharsets.UTF_8);
    private static final byte[] HKDF_INFO_MAC = "mac".getBytes(StandardCharsets.UTF_8);
    private static final byte[] KFP_MESSAGE =
            "u32-clip-v2-fingerprint".getBytes(StandardCharsets.UTF_8);
    private static final byte[] TEXT_TAG_PREFIX = "text:".getBytes(StandardCharsets.UTF_8);
    private static final byte[] IMAGE_TAG_PREFIX = "image:".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SRC_TAG_PREFIX = "src:".getBytes(StandardCharsets.UTF_8);
    private static final int MAX_SOURCE_LENGTH = 48;

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Base64.Encoder B64_URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_URL_DECODER = Base64.getUrlDecoder();

    private final byte[] encKeyBytes;
    private final byte[] macKeyBytes;
    private final String kfp;

    private U32ClipCrypto(byte[] encKeyBytes, byte[] macKeyBytes, String kfp) {
        this.encKeyBytes = encKeyBytes;
        this.macKeyBytes = macKeyBytes;
        this.kfp = kfp;
    }

    public static final class DecryptedClip {
        public final String clientId;
        public final String kind;
        public final String text;
        public final String label;
        public final String source;
        public final String mime;
        public final String mediaId;
        public final String mediaKeyB64;
        public final String mediaIvB64;
        public final int mediaSize;

        DecryptedClip(
                String clientId,
                String kind,
                String text,
                String label,
                String source,
                String mime,
                String mediaId,
                String mediaKeyB64,
                String mediaIvB64,
                int mediaSize) {
            this.clientId = clientId;
            this.kind = kind;
            this.text = text;
            this.label = label;
            this.source = source;
            this.mime = mime;
            this.mediaId = mediaId;
            this.mediaKeyB64 = mediaKeyB64;
            this.mediaIvB64 = mediaIvB64;
            this.mediaSize = mediaSize;
        }
    }

    public static final class EncryptedMediaBlob {
        public final String mediaKeyB64;
        public final String mediaIvB64;
        public final byte[] cipherAndTag;

        EncryptedMediaBlob(String mediaKeyB64, String mediaIvB64, byte[] cipherAndTag) {
            this.mediaKeyB64 = mediaKeyB64;
            this.mediaIvB64 = mediaIvB64;
            this.cipherAndTag = cipherAndTag;
        }
    }

    public static String generateRoomKey() {
        byte[] raw = new byte[MASTER_KEY_BYTES];
        SECURE_RANDOM.nextBytes(raw);
        return encodeRoomKey(raw);
    }

    public static String encodeRoomKey(byte[] masterBytes) {
        if (masterBytes == null || masterBytes.length != MASTER_KEY_BYTES) {
            throw new IllegalArgumentException("E2EE key must be 32 bytes.");
        }
        return KEY_PREFIX + B64_URL_ENCODER.encodeToString(masterBytes);
    }

    public static byte[] decodeRoomKey(String rawKey) {
        if (rawKey == null) {
            throw new IllegalArgumentException("E2EE key is required.");
        }
        String trimmed = rawKey.trim();
        if (!trimmed.startsWith(KEY_PREFIX)) {
            throw new IllegalArgumentException("E2EE key must start with " + KEY_PREFIX);
        }
        String b64 = trimmed.substring(KEY_PREFIX.length());
        if (b64.isEmpty() || b64.indexOf('=') >= 0) {
            throw new IllegalArgumentException("Invalid E2EE key encoding.");
        }
        byte[] decoded;
        try {
            decoded = B64_URL_DECODER.decode(b64);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid base64url E2EE key.", e);
        }
        if (decoded.length != MASTER_KEY_BYTES) {
            throw new IllegalArgumentException("E2EE key must decode to 32 bytes.");
        }
        // Enforce canonical unpadded base64url representation.
        if (!B64_URL_ENCODER.encodeToString(decoded).equals(b64)) {
            throw new IllegalArgumentException("Non-canonical E2EE key encoding.");
        }
        return decoded;
    }

    public static boolean isValidRoomKey(String rawKey) {
        try {
            decodeRoomKey(rawKey);
            return true;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    public static U32ClipCrypto fromRoomKey(String rawKey) {
        return fromMasterBytes(decodeRoomKey(rawKey));
    }

    public static U32ClipCrypto fromMasterBytes(byte[] masterBytes) {
        if (masterBytes == null || masterBytes.length != MASTER_KEY_BYTES) {
            throw new IllegalArgumentException("Master key must be 32 bytes.");
        }
        byte[] prk = hkdfExtract(HKDF_SALT, masterBytes);
        byte[] enc = hkdfExpand(prk, HKDF_INFO_ENC, MASTER_KEY_BYTES);
        byte[] mac = hkdfExpand(prk, HKDF_INFO_MAC, MASTER_KEY_BYTES);
        byte[] kfpBytes = hmacSha256Raw(mac, KFP_MESSAGE);
        String kfp = toLowerHex(kfpBytes, KFP_BYTES);
        return new U32ClipCrypto(enc, mac, kfp);
    }

    public String getKfp() {
        return kfp;
    }

    public static String normalizeNewlines(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\r\n", "\n").replace("\r", "\n");
    }

    static String normalizeSource(String source) {
        if (source == null) {
            return "";
        }
        String trimmed = source.trim();
        return trimmed.length() <= MAX_SOURCE_LENGTH
                ? trimmed
                : trimmed.substring(0, MAX_SOURCE_LENGTH);
    }

    public String dedupeTagText(String text) {
        String norm = normalizeNewlines(text);
        byte[] normBytes = norm.getBytes(StandardCharsets.UTF_8);
        byte[] msg = new byte[TEXT_TAG_PREFIX.length + normBytes.length];
        System.arraycopy(TEXT_TAG_PREFIX, 0, msg, 0, TEXT_TAG_PREFIX.length);
        System.arraycopy(normBytes, 0, msg, TEXT_TAG_PREFIX.length, normBytes.length);
        return toLowerHex(hmacSha256Raw(macKeyBytes, msg), 32);
    }

    public String dedupeTagImage(byte[] rawBytes) {
        byte[] safe = rawBytes == null ? new byte[0] : rawBytes;
        byte[] msg = new byte[IMAGE_TAG_PREFIX.length + safe.length];
        System.arraycopy(IMAGE_TAG_PREFIX, 0, msg, 0, IMAGE_TAG_PREFIX.length);
        System.arraycopy(safe, 0, msg, IMAGE_TAG_PREFIX.length, safe.length);
        return toLowerHex(hmacSha256Raw(macKeyBytes, msg), 32);
    }

    public String senderTag(String source) {
        String normSrc = normalizeSource(source);
        byte[] srcBytes = normSrc.getBytes(StandardCharsets.UTF_8);
        byte[] msg = new byte[SRC_TAG_PREFIX.length + srcBytes.length];
        System.arraycopy(SRC_TAG_PREFIX, 0, msg, 0, SRC_TAG_PREFIX.length);
        System.arraycopy(srcBytes, 0, msg, SRC_TAG_PREFIX.length, srcBytes.length);
        return toLowerHex(hmacSha256Raw(macKeyBytes, msg), SENDER_TAG_BYTES);
    }

    public static byte[] clipAad(String clientId, String kind, String kfp) {
        String safeCid = clientId == null ? "" : clientId;
        String safeKind = kind == null ? "" : kind;
        String safeKfp = kfp == null ? "" : kfp;
        return ("u32-clip|v=2|cid=" + safeCid + "|kind=" + safeKind + "|kfp=" + safeKfp)
                .getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] mediaAad(String clientId, String mediaId) {
        String safeCid = clientId == null ? "" : clientId;
        String safeMid = mediaId == null ? "" : mediaId;
        return ("u32-media|v=2|cid=" + safeCid + "|mid=" + safeMid)
                .getBytes(StandardCharsets.UTF_8);
    }

    public String encryptClipPayload(
            String clientId,
            String kind,
            String text,
            String label,
            String source,
            String mime,
            String mediaId,
            String mediaKeyB64,
            String mediaIvB64,
            int mediaSize) throws Exception {
        byte[] iv = new byte[IV_BYTES];
        SECURE_RANDOM.nextBytes(iv);
        return encryptClipPayloadWithIv(
                clientId, kind, text, label, source, mime, mediaId, mediaKeyB64, mediaIvB64,
                mediaSize, iv);
    }

    String encryptClipPayloadWithIv(
            String clientId,
            String kind,
            String text,
            String label,
            String source,
            String mime,
            String mediaId,
            String mediaKeyB64,
            String mediaIvB64,
            int mediaSize,
            byte[] iv12) throws Exception {
        if (iv12 == null || iv12.length != IV_BYTES) {
            throw new IllegalArgumentException("IV must be 12 bytes.");
        }
        String safeCid = clientId == null ? "" : clientId;
        String safeKind = (kind == null || kind.isEmpty()) ? "text" : kind;
        String normText = "text".equals(safeKind) ? normalizeNewlines(text) : "";
        String innerJson = buildInnerClipJson(
                safeCid,
                safeKind,
                normText,
                label == null ? "" : label,
                normalizeSource(source),
                mime == null ? "" : mime,
                mediaId == null ? "" : mediaId,
                mediaKeyB64 == null ? "" : mediaKeyB64,
                mediaIvB64 == null ? "" : mediaIvB64,
                mediaSize);

        byte[] pt = innerJson.getBytes(StandardCharsets.UTF_8);
        byte[] aad = clipAad(safeCid, safeKind, kfp);
        byte[] ctAndTag = aesGcmEncrypt(encKeyBytes, iv12, pt, aad);
        byte[] combined = new byte[IV_BYTES + ctAndTag.length];
        System.arraycopy(iv12, 0, combined, 0, IV_BYTES);
        System.arraycopy(ctAndTag, 0, combined, IV_BYTES, ctAndTag.length);
        return B64_URL_ENCODER.encodeToString(combined);
    }

    public static int envelopeVersion(JSONObject envelope) {
        if (envelope == null) {
            return 0;
        }
        return envelope.has("enc_v") ? envelope.optInt("enc_v", 0) : envelope.optInt("v", 0);
    }

    public DecryptedClip decryptClipPayload(JSONObject envelope) {
        if (envelope == null || envelopeVersion(envelope) != ENVELOPE_VERSION) {
            return null;
        }
        String envKfp = envelope.optString("kfp", "");
        if (!envKfp.isEmpty() && !kfp.equals(envKfp)) {
            return null;
        }
        String clientId = envelope.optString("client_id", "");
        String kind = envelope.optString("kind", "text");
        String ctB64 = envelope.optString("ct", "");
        if (clientId.isEmpty() || kind.isEmpty() || ctB64.isEmpty()) {
            return null;
        }
        try {
            byte[] combined = B64_URL_DECODER.decode(ctB64);
            if (combined.length < IV_BYTES + GCM_TAG_BYTES) {
                return null;
            }
            byte[] iv = Arrays.copyOfRange(combined, 0, IV_BYTES);
            byte[] ctAndTag = Arrays.copyOfRange(combined, IV_BYTES, combined.length);
            String effectiveKfp = envKfp.isEmpty() ? kfp : envKfp;
            byte[] pt = aesGcmDecrypt(encKeyBytes, iv, ctAndTag, clipAad(clientId, kind, effectiveKfp));
            JSONObject inner = new JSONObject(new String(pt, StandardCharsets.UTF_8));
            String innerCid = inner.optString("client_id", clientId);
            if (!clientId.equals(innerCid)) {
                return null;
            }
            String innerKind = inner.optString("kind", kind);
            if (!kind.equals(innerKind)) {
                return null;
            }
            return new DecryptedClip(
                    clientId,
                    innerKind,
                    inner.optString("text", ""),
                    inner.optString("label", ""),
                    inner.optString("source", ""),
                    inner.optString("mime", ""),
                    inner.optString("media_id", ""),
                    inner.optString("media_key", ""),
                    inner.optString("media_iv", ""),
                    inner.optInt("media_size", 0));
        } catch (Throwable ignored) {
            return null;
        }
    }

    public EncryptedMediaBlob encryptMediaBlob(String clientId, String mediaId, byte[] rawBytes)
            throws Exception {
        byte[] dek = new byte[MASTER_KEY_BYTES];
        byte[] iv = new byte[IV_BYTES];
        SECURE_RANDOM.nextBytes(dek);
        SECURE_RANDOM.nextBytes(iv);
        return encryptMediaBlobWithKeyAndIv(clientId, mediaId, rawBytes, dek, iv);
    }

    EncryptedMediaBlob encryptMediaBlobWithKeyAndIv(
            String clientId, String mediaId, byte[] rawBytes, byte[] dek32, byte[] iv12)
            throws Exception {
        if (dek32 == null || dek32.length != MASTER_KEY_BYTES) {
            throw new IllegalArgumentException("Media DEK must be 32 bytes.");
        }
        if (iv12 == null || iv12.length != IV_BYTES) {
            throw new IllegalArgumentException("Media IV must be 12 bytes.");
        }
        byte[] safePlain = rawBytes == null ? new byte[0] : rawBytes;
        byte[] cipherAndTag = aesGcmEncrypt(dek32, iv12, safePlain, mediaAad(clientId, mediaId));
        return new EncryptedMediaBlob(
                B64_URL_ENCODER.encodeToString(dek32),
                B64_URL_ENCODER.encodeToString(iv12),
                cipherAndTag);
    }

    public static byte[] decryptMediaBlob(
            String clientId,
            String mediaId,
            String mediaKeyB64,
            String mediaIvB64,
            byte[] cipherAndTag) {
        if (mediaKeyB64 == null || mediaIvB64 == null || cipherAndTag == null
                || cipherAndTag.length < GCM_TAG_BYTES) {
            return null;
        }
        try {
            byte[] dek = B64_URL_DECODER.decode(mediaKeyB64);
            byte[] iv = B64_URL_DECODER.decode(mediaIvB64);
            if (dek.length != MASTER_KEY_BYTES || iv.length != IV_BYTES) {
                return null;
            }
            return aesGcmDecrypt(dek, iv, cipherAndTag, mediaAad(clientId, mediaId));
        } catch (Throwable ignored) {
            return null;
        }
    }

    static byte[] aesGcmEncrypt(byte[] key32, byte[] iv12, byte[] plaintext, byte[] aad)
            throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(
                Cipher.ENCRYPT_MODE,
                new SecretKeySpec(key32, "AES"),
                new GCMParameterSpec(GCM_TAG_BITS, iv12));
        if (aad != null && aad.length > 0) {
            cipher.updateAAD(aad);
        }
        return cipher.doFinal(plaintext);
    }

    static byte[] aesGcmDecrypt(byte[] key32, byte[] iv12, byte[] cipherAndTag, byte[] aad)
            throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(
                Cipher.DECRYPT_MODE,
                new SecretKeySpec(key32, "AES"),
                new GCMParameterSpec(GCM_TAG_BITS, iv12));
        if (aad != null && aad.length > 0) {
            cipher.updateAAD(aad);
        }
        return cipher.doFinal(cipherAndTag);
    }

    static byte[] hkdfExtract(byte[] salt, byte[] ikm) {
        return hmacSha256Raw(salt, ikm);
    }

    static byte[] hkdfExpand(byte[] prk, byte[] info, int outLen) {
        if (outLen <= 0 || outLen > 255 * 32) {
            throw new IllegalArgumentException("Invalid HKDF length: " + outLen);
        }
        byte[] okm = new byte[outLen];
        byte[] tPrev = new byte[0];
        int offset = 0;
        int counter = 1;
        while (offset < outLen) {
            byte[] input = new byte[tPrev.length + info.length + 1];
            System.arraycopy(tPrev, 0, input, 0, tPrev.length);
            System.arraycopy(info, 0, input, tPrev.length, info.length);
            input[input.length - 1] = (byte) counter;
            tPrev = hmacSha256Raw(prk, input);
            int toCopy = Math.min(tPrev.length, outLen - offset);
            System.arraycopy(tPrev, 0, okm, offset, toCopy);
            offset += toCopy;
            counter++;
        }
        return okm;
    }

    static byte[] hmacSha256Raw(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    static String buildInnerClipJson(
            String clientId,
            String kind,
            String text,
            String label,
            String source,
            String mime,
            String mediaId,
            String mediaKey,
            String mediaIv,
            int mediaSize) {
        StringBuilder sb = new StringBuilder(192);
        sb.append('{');
        appendJsonStringField(sb, "client_id", clientId, true);
        appendJsonStringField(sb, "kind", kind, true);
        appendJsonStringField(sb, "text", text, true);
        appendJsonStringField(sb, "label", label, true);
        appendJsonStringField(sb, "source", source, true);
        appendJsonStringField(sb, "mime", mime, true);
        appendJsonStringField(sb, "media_id", mediaId, true);
        appendJsonStringField(sb, "media_key", mediaKey, true);
        appendJsonStringField(sb, "media_iv", mediaIv, true);
        sb.append("\"media_size\":").append(mediaSize);
        sb.append('}');
        return sb.toString();
    }

    private static void appendJsonStringField(
            StringBuilder sb, String key, String value, boolean trailingComma) {
        sb.append('"').append(key).append("\":");
        appendJsonString(sb, value);
        if (trailingComma) {
            sb.append(',');
        }
    }

    private static void appendJsonString(StringBuilder sb, String value) {
        sb.append('"');
        if (value != null) {
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                switch (c) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\b' -> sb.append("\\b");
                    case '\f' -> sb.append("\\f");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    case '\t' -> sb.append("\\t");
                    default -> {
                        if (c < 0x20) {
                            sb.append(String.format(java.util.Locale.US, "\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                    }
                }
            }
        }
        sb.append('"');
    }

    static String toLowerHex(byte[] bytes, int maxBytes) {
        int len = Math.min(bytes.length, maxBytes);
        StringBuilder sb = new StringBuilder(len * 2);
        for (int i = 0; i < len; i++) {
            int b = bytes[i] & 0xFF;
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
