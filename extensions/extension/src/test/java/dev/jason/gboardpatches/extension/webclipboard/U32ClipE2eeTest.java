package dev.jason.gboardpatches.extension.webclipboard;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.shadows.ShadowLooper;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public final class U32ClipE2eeTest {
    // Canonical cross-platform vectors from e2ee-v2-vectors.json
    private static final String VECTOR_ROOT_KEY =
            "u32k1_EBESExQVFhcYGRobHB0eHyAhIiMkJSYnKCkqKywtLi8";
    private static final String VECTOR_KFP = "105610e68a3e0739";

    private BinaryTestHttpServer server;

    @Before
    public void setUp() {
        U32HubSyncClient.clearForTests();
        GboardWebClipboardCaptureBootstrap.clearClipTextCacheForTests();
        GboardClipboardSnapshotReconciler.setQueryOverrideForTests(null);
        GboardWebClipboardEditSyncTest.InMemoryClipProvider.activeInstance = null;
        Context app = RuntimeEnvironment.getApplication();
        WebClipboardPreferences.preferences(app).edit().clear().commit();
    }

    @After
    public void tearDown() {
        WebClipboardPreferences.setForceRealDeviceModeForTests(false);
        U32HubSyncClient.clearForTests();
        if (server != null) {
            server.close();
            server = null;
        }
    }

    @Test
    public void crossPlatformVectorsMatchByteForByte() throws Exception {
        U32ClipCrypto crypto = U32ClipCrypto.fromRoomKey(VECTOR_ROOT_KEY);
        assertEquals(VECTOR_KFP, crypto.getKfp());

        // text_push vector
        String rawText = "Line 1\r\nLine 2 \uD83D\uDD12";
        String normText = "Line 1\nLine 2 \uD83D\uDD12";
        String winSource = "Windows (DESKTOP-TEST)";
        String cid1 = "11111111-2222-4333-8444-555555555555";
        assertEquals(
                "2409360be1b81a52bdae2f297f31a54baca27c9566b770be5c8c15ee09fc7017",
                crypto.dedupeTagText(rawText));
        assertEquals("99b6791d3fcc0087", crypto.senderTag(winSource));
        String expectedTextCt =
                "AAECAwQFBgcICQoLrjjSVQYSjMGnP4LJUmKkkJ4S1oBPxK2SQszrXnrthtBrx8cx_h1W6CsSCXsaWDL4"
                        + "P-2wUnwH1cS-bI_NAyHjS49jgmCwgLm66Hzly4wvov68wIyLGR-fsPtpAJBXcK-0Y-2xCIz"
                        + "GAXA-GNutH3RqyPygGfw8QYhu6bWgeDFk27B5jAZlU2CNRn1XpUwbfttpMUeT40r6LMnnDG"
                        + "u0tNXV0kU5NVmAmmN520nE7usNtptfbosRuQ1-orO55b0m6TD4njq6xhUOa4agUQyJ_8smK"
                        + "Akf48L1yI5ytt76caV1s0EGzBAoF74SLXY";
        String actualTextCt = crypto.encryptClipPayloadWithIv(
                cid1, "text", rawText, "Test Note", winSource, "", "", "", "", 0,
                hexToBytes("000102030405060708090a0b"));
        assertEquals(expectedTextCt, actualTextCt);

        JSONObject env1 = new JSONObject()
                .put("client_id", cid1)
                .put("kfp", VECTOR_KFP)
                .put("kind", "text")
                .put("ct", expectedTextCt);
        U32ClipCrypto.DecryptedClip dec1 = crypto.decryptClipPayload(env1);
        assertNotNull(dec1);
        assertEquals(normText, dec1.text);
        assertEquals("Test Note", dec1.label);
        assertEquals(winSource, dec1.source);

        // text_edit vector
        String editText = "Line 1\nLine 2 \uD83D\uDD12 edited";
        String pixelSource = "Pixel (Pixel 9 Pro XL)";
        assertEquals(
                "eb4d82ef12e3c43ea6ca5b1750a743f12e057c11a6de287bc1c57add454225f3",
                crypto.dedupeTagText(editText));
        assertEquals("1ed144fcad155504", crypto.senderTag(pixelSource));
        String expectedEditCt =
                "EBESExQVFhcYGRob1E61IYXMJsYWjNO7RVMdQU3ArXgekv21-TKrry7TSeTEj73CRMgPizhIu05rrkHN"
                        + "wDFhnZPiIy6n4Ww9veweNyOi-NUTHGbJUcBCu1u7ot_GAriMuwHyP9jDP1tFmnC13uZoije"
                        + "V3M7rK6b7-Jx0RB-YkGpebZhOyDRHvzKXHjFgirLd7DU_9wytGyRXrTVz6erQmAFjrKC07M"
                        + "E5wkz7PKeC4n-LEeNyLOy2ooOQa6LQF3exoti5-1exNsiIHkRAojIJq4b94_z3PRmwUS3tA"
                        + "cnTnLsMw-hGO6dR_snaw3C24BRe2OlrJVHAeA7pABi8";
        String actualEditCt = crypto.encryptClipPayloadWithIv(
                cid1, "text", editText, "Test Note", pixelSource, "", "", "", "", 0,
                hexToBytes("101112131415161718191a1b"));
        assertEquals(expectedEditCt, actualEditCt);

        // source_truncation vector
        assertEquals(
                "10186b9f6ab2e1f8",
                crypto.senderTag("  XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX  "));

        // image_push vector
        byte[] png = Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");
        String cidImg = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";
        String mid = "99999999-8888-4777-8666-555555555555";
        assertEquals(
                "f957b491987de754f909ef43e9e3b55d9ad369e6a509cba9a870b8768139ad0d",
                crypto.dedupeTagImage(png));
        U32ClipCrypto.EncryptedMediaBlob blob = crypto.encryptMediaBlobWithKeyAndIv(
                cidImg, mid, png,
                hexToBytes("404142434445464748494a4b4c4d4e4f505152535455565758595a5b5c5d5e5f"),
                hexToBytes("a0a1a2a3a4a5a6a7a8a9aaab"));
        assertEquals(
                "Xt9IeO_hhid5b0HzwPR0pO8X9cbsb4Us6tjumul3YvRYl3JDyxlg4Lwicv06FCjJ40kGZ8zh8XbacJ3lOJub1Cnb2pKgxE-1Gy53m0JUKMkJQ8DF",
                Base64.getUrlEncoder().withoutPadding().encodeToString(blob.cipherAndTag));
        String expectedImgCt =
                "ICEiIyQlJicoKSormDzGxvqM30KMLhmOlSCEAn0llGgAOSt-HTnaDDIJMl6XcZ49JHRKSaqoYXDOj8MG"
                        + "xNjFulaMCxf7fdCqiOG4XeWZkPSFUv0ptxAxPNLIOdBuccwaM3hBw00LjFqIlky7k1znNfA"
                        + "d0IxVEZQVG0-unmTqbZ7K_zkRss6THAVdoRP4TjNjlLJjFULStiDQtBjXrAIUoHFwdoFtBL"
                        + "Gnw4vz6TT-MydzJ1USwj-lGrcyf_HU0pEYdKnsdvHyAxc9I4KFEibZVRaO402CSWcooHxL8"
                        + "IRt_vZSUXUgvp94GtTAtBFvetBSAi8BYgNkrYk96kinb5rjaFNAa-iuQoWvSmAkQEXOsxOA"
                        + "9c-2VUcCN6bgVhyknhV2wxFz-QS0_feL3qS6miGPTGD7aZx6LuAUmtKwRUTK8kg3kGk6HV0"
                        + "twxGVgg";
        String actualImgCt = crypto.encryptClipPayloadWithIv(
                cidImg, "image", "", "tiny.png", winSource, "image/png",
                mid, blob.mediaKeyB64, blob.mediaIvB64, png.length,
                hexToBytes("202122232425262728292a2b"));
        assertEquals(expectedImgCt, actualImgCt);
        assertArrayEquals(png, U32ClipCrypto.decryptMediaBlob(
                cidImg, mid, blob.mediaKeyB64, blob.mediaIvB64, blob.cipherAndTag));
    }

    @Test
    public void decryptFailsClosedOnWrongKeyTamperedAadOrTamperedCiphertext() throws Exception {
        U32ClipCrypto crypto = U32ClipCrypto.fromRoomKey(VECTOR_ROOT_KEY);
        U32ClipCrypto otherCrypto = U32ClipCrypto.fromRoomKey(U32ClipCrypto.generateRoomKey());

        String ct = crypto.encryptClipPayload(
                "cid-1", "text", "secret text", "", "Windows", "", "", "", "", 0);
        JSONObject validEnv = new JSONObject()
                .put("client_id", "cid-1")
                .put("kfp", crypto.getKfp())
                .put("kind", "text")
                .put("ct", ct);

        assertNull(otherCrypto.decryptClipPayload(validEnv));
        assertNull(crypto.decryptClipPayload(new JSONObject(validEnv.toString())
                .put("client_id", "cid-tampered")));
        assertNull(crypto.decryptClipPayload(new JSONObject(validEnv.toString())
                .put("kfp", "0000000000000000")));
        // Flip a middle Base64 character so decoded ciphertext bytes always change
        // (trailing alphabet variants can be padding-bit-equivalent).
        int flipAt = Math.max(1, ct.length() / 2);
        char flipped = ct.charAt(flipAt) == 'A' ? 'B' : 'A';
        String tamperedCt = ct.substring(0, flipAt) + flipped + ct.substring(flipAt + 1);
        assertNull(crypto.decryptClipPayload(new JSONObject(validEnv.toString())
                .put("ct", tamperedCt)));
        // Missing kfp must also fail closed under the unversioned E2EE wire.
        JSONObject missingKfp = new JSONObject(validEnv.toString());
        missingKfp.remove("kfp");
        assertNull(crypto.decryptClipPayload(missingKfp));
    }

    @Test
    public void preferencesKeyStoreWrapHelperAndValidationWork() throws Exception {
        SecretKey aesKey = new SecretKeySpec(new byte[32], "AES");
        String wrapped = WebClipboardPreferences.wrapWithSecretKey(aesKey, VECTOR_ROOT_KEY);
        assertTrue(wrapped.startsWith("aksv1:"));
        assertFalse(wrapped.contains(VECTOR_ROOT_KEY));
        assertEquals(VECTOR_ROOT_KEY, WebClipboardPreferences.unwrapWithSecretKey(aesKey, wrapped));

        SecretKey wrongKey = new SecretKeySpec(hexToBytes(
                "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"), "AES");
        boolean threw = false;
        try {
            WebClipboardPreferences.unwrapWithSecretKey(wrongKey, wrapped);
        } catch (Exception expected) {
            threw = true;
        }
        assertTrue(threw);

        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = WebClipboardPreferences.preferences(app);
        try {
            WebClipboardPreferences.setHubE2eeKey(prefs, "not-a-valid-key");
            fail("Expected invalid key rejection");
        } catch (IllegalArgumentException expected) {
            // Expected inline validation error.
        }
        WebClipboardPreferences.setHubE2eeKey(prefs, VECTOR_ROOT_KEY);
        assertTrue(WebClipboardPreferences.hasHubE2eeKey(prefs));
        assertEquals(VECTOR_ROOT_KEY, WebClipboardPreferences.getHubE2eeKey(prefs));
        assertEquals(VECTOR_KFP, WebClipboardPreferences.getHubE2eeKeyFingerprint(prefs));
    }

    @Test
    public void unreadableKeyFailsClosedAndNeverDowngradesToV1Plaintext() throws Exception {
        List<String> requests = new CopyOnWriteArrayList<>();
        server = new BinaryTestHttpServer();
        server.route("/clip/api/push", (req, out) -> {
            requests.add(req.bodyText());
            sendJson(out, 200, "{\"item\":{\"ts_ms\":1000}}");
        });
        server.start();

        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = configureHub(app, "http://127.0.0.1:" + server.port(), null);
        // Simulate an unreadable AndroidKeyStore-wrapped value in preferences.
        prefs.edit().putString(WebClipboardPreferences.PREF_KEY_HUB_E2EE_KEY, "aksv1:bad:bad").commit();
        assertTrue(WebClipboardPreferences.hasHubE2eeKey(prefs));
        assertEquals("", WebClipboardPreferences.getHubE2eeKey(prefs));

        U32HubSyncClient.pushTextAsync(app, "must-not-leak-plaintext");
        Thread.sleep(250);
        assertTrue("Expected zero requests when E2EE key cannot be unwrapped", requests.isEmpty());
    }

    @Test
    public void syncCredentialSecretsNeverPushToHub() throws Exception {
        List<String> requests = new CopyOnWriteArrayList<>();
        server = new BinaryTestHttpServer();
        server.route("/clip/api/push", (req, out) -> {
            requests.add(req.bodyText());
            sendJson(out, 200, "{\"item\":{\"ts_ms\":1000}}");
        });
        server.route("/clip/api/edit", (req, out) -> {
            requests.add(req.bodyText());
            sendJson(out, 200, "{\"item\":{\"ts_ms\":1001}}");
        });
        server.start();

        Context app = RuntimeEnvironment.getApplication();
        configureHub(app, "http://127.0.0.1:" + server.port(), VECTOR_ROOT_KEY);

        assertTrue(U32HubSyncClient.isSyncCredentialSecret(VECTOR_ROOT_KEY));
        assertTrue(U32HubSyncClient.isSyncCredentialSecret("clip_0123456789abcdef0123456789abcdef"));
        assertTrue(U32HubSyncClient.isSyncCredentialSecret("u32clip://pair?hub=https://u32.top&token=clip_123"));
        assertFalse(U32HubSyncClient.isSyncCredentialSecret("hello world"));
        assertFalse(U32HubSyncClient.isSyncCredentialSecret("u32k1_short"));

        U32HubSyncClient.pushTextAsync(app, VECTOR_ROOT_KEY);
        U32HubSyncClient.pushTextAsync(app, "clip_0123456789abcdef0123456789abcdef");
        U32HubSyncClient.pushTextAsync(app, "u32clip://pair?hub=https://u32.top&token=clip_123");
        U32HubSyncClient.pushEditAsync(app, "old normal", VECTOR_ROOT_KEY);
        Thread.sleep(250);
        assertTrue("Expected zero requests for sync credential secrets", requests.isEmpty());
    }

    @Test
    public void claimPairingCodeExchangesOneTimeCodeWithoutAuthHeader() throws Exception {
        List<String> bodies = new CopyOnWriteArrayList<>();
        server = new BinaryTestHttpServer();
        server.route("/clip/api/pair/claim", (req, out) -> {
            bodies.add(req.bodyText());
            sendJson(out, 200, "{\"ok\":true,\"token\":\"clip_claimed_tok_123\",\"device_name\":\"Pixel\"}");
        });
        server.start();

        String token = U32HubSyncClient.claimPairingCode(
                "http://127.0.0.1:" + server.port(), "u32p_test_code", "Pixel");
        assertEquals("clip_claimed_tok_123", token);
        assertEquals(1, bodies.size());
        JSONObject sent = new JSONObject(bodies.get(0));
        assertEquals("u32p_test_code", sent.getString("pair_code"));
        assertEquals("Pixel", sent.getString("device_name"));
    }

    @Test
    public void outboundTextEditDeleteAndImageUseWireV2WithZeroPlaintext() throws Exception {
        List<String> pushBodies = new CopyOnWriteArrayList<>();
        List<String> editBodies = new CopyOnWriteArrayList<>();
        List<String> deleteBodies = new CopyOnWriteArrayList<>();
        List<byte[]> mediaUploads = new CopyOnWriteArrayList<>();
        List<Map<String, String>> mediaHeaders = new CopyOnWriteArrayList<>();

        CountDownLatch pushLatch = new CountDownLatch(2);
        CountDownLatch editLatch = new CountDownLatch(1);
        CountDownLatch deleteLatch = new CountDownLatch(1);

        server = new BinaryTestHttpServer();
        server.route("/clip/api/push", (req, out) -> {
            pushBodies.add(req.bodyText());
            sendJson(out, 200, "{\"item\":{\"ts_ms\":2000}}");
            pushLatch.countDown();
        });
        server.route("/clip/api/edit", (req, out) -> {
            editBodies.add(req.bodyText());
            sendJson(out, 200, "{\"item\":{\"ts_ms\":2100}}");
            editLatch.countDown();
        });
        server.route("/clip/api/delete", (req, out) -> {
            deleteBodies.add(req.bodyText());
            sendJson(out, 200, "{\"ts_ms\":2200}");
            deleteLatch.countDown();
        });
        server.route("/clip/api/media", (req, out) -> {
            mediaUploads.add(req.bodyBytes);
            mediaHeaders.add(req.headers);
            sendJson(out, 200, "{\"media_file\":\"test-media-id.enc\"}");
        });
        server.start();

        Context app = RuntimeEnvironment.getApplication();
        configureHub(app, "http://127.0.0.1:" + server.port(), VECTOR_ROOT_KEY);
        U32ClipCrypto crypto = U32ClipCrypto.fromRoomKey(VECTOR_ROOT_KEY);

        // 1. Text push
        U32HubSyncClient.pushTextAsync(app, "hello e2ee\r\nworld");
        // 2. Image push
        byte[] png = new byte[]{(byte) 0x89, 'P', 'N', 'G', 1, 2, 3, 4};
        U32HubSyncClient.pushImageAsync(app, png, "image/png", "snap.png");
        assertTrue(pushLatch.await(5, TimeUnit.SECONDS));

        // 3. Edit push
        U32HubSyncClient.pushEditAsync(app, "before edit", "after edit");
        assertTrue(editLatch.await(5, TimeUnit.SECONDS));

        // 4. Delete push
        U32HubSyncClient.pushDeleteAsync(app, "gone item");
        assertTrue(deleteLatch.await(5, TimeUnit.SECONDS));

        // Verify text & image /clip/api/push envelopes (unversioned E2EE wire)
        assertEquals(2, pushBodies.size());
        JSONObject textPush = new JSONObject(pushBodies.get(0));
        assertFalse(textPush.has("v"));
        assertFalse(textPush.has("enc_v"));
        assertEquals(VECTOR_KFP, textPush.getString("kfp"));
        assertEquals("text", textPush.getString("kind"));
        assertFalse(textPush.has("text"));
        assertFalse(textPush.has("source"));
        assertFalse(textPush.has("sha256"));
        assertEquals(crypto.dedupeTagText("hello e2ee\nworld"), textPush.getString("dedupe_tag"));
        assertEquals(crypto.senderTag("Pixel-Test"), textPush.getString("sender_tag"));
        U32ClipCrypto.DecryptedClip decText = crypto.decryptClipPayload(textPush);
        assertNotNull(decText);
        assertEquals("hello e2ee\nworld", decText.text);

        assertEquals(1, mediaUploads.size());
        assertEquals("application/octet-stream", mediaHeaders.get(0).get("content-type"));
        assertNull(mediaHeaders.get(0).get("x-clip-source"));
        assertNull(mediaHeaders.get(0).get("x-file-name"));

        JSONObject imgPush = new JSONObject(pushBodies.get(1));
        assertFalse(imgPush.has("v"));
        assertFalse(imgPush.has("enc_v"));
        assertEquals("image", imgPush.getString("kind"));
        assertEquals("test-media-id.enc", imgPush.getString("media_file"));
        assertEquals(crypto.dedupeTagImage(png), imgPush.getString("dedupe_tag"));
        U32ClipCrypto.DecryptedClip decImg = crypto.decryptClipPayload(imgPush);
        assertNotNull(decImg);
        assertEquals("image/png", decImg.mime);
        assertEquals("snap.png", decImg.label);
        assertEquals(png.length, decImg.mediaSize);
        byte[] decryptedPng = U32ClipCrypto.decryptMediaBlob(
                decImg.clientId, decImg.mediaId, decImg.mediaKeyB64, decImg.mediaIvB64,
                mediaUploads.get(0));
        assertArrayEquals(png, decryptedPng);

        // Verify edit envelope
        JSONObject editReq = new JSONObject(editBodies.get(0));
        assertFalse(editReq.has("v"));
        assertFalse(editReq.has("enc_v"));
        assertFalse(editReq.has("text"));
        assertFalse(editReq.has("old_text"));
        assertFalse(editReq.has("source"));
        assertEquals(crypto.dedupeTagText("before edit"), editReq.getString("old_tag"));
        assertEquals(crypto.dedupeTagText("after edit"), editReq.getString("dedupe_tag"));
        U32ClipCrypto.DecryptedClip decEdit = crypto.decryptClipPayload(editReq);
        assertNotNull(decEdit);
        assertEquals("after edit", decEdit.text);

        // Verify delete tombstone
        JSONObject delReq = new JSONObject(deleteBodies.get(0));
        assertFalse(delReq.has("v"));
        assertFalse(delReq.has("enc_v"));
        assertFalse(delReq.has("text"));
        assertFalse(delReq.has("sha256"));
        assertFalse(delReq.has("source"));
        assertEquals(crypto.dedupeTagText("gone item"), delReq.getString("dedupe_tag"));
        assertEquals(crypto.senderTag("Pixel-Test"), delReq.getString("sender_tag"));
    }

    @Test
    public void inboundE2eeReplayEditDeleteClearAndEchoSuppressionWorkEndToEnd() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = configureHub(app, "http://127.0.0.1:9", VECTOR_ROOT_KEY);
        U32ClipCrypto crypto = U32ClipCrypto.fromRoomKey(VECTOR_ROOT_KEY);

        GboardWebClipboardEditSyncTest.InMemoryClipProvider provider =
                Robolectric.buildContentProvider(
                        GboardWebClipboardEditSyncTest.InMemoryClipProvider.class)
                        .create(app.getPackageName() + ".clipboard_content")
                        .get();
        provider.putRow(101L, "old row\nline2", 0, 100L);
        provider.putRow(102L, "delete me", 0, 110L);

        // Own clip should be suppressed via sender_tag
        JSONObject ownEnv = new JSONObject()
                .put("ts_ms", 500L)
                .put("client_id", "cid-own")
                .put("kfp", crypto.getKfp())
                .put("kind", "text")
                .put("sender_tag", crypto.senderTag("Pixel-Test"))
                .put("ct", crypto.encryptClipPayload(
                        "cid-own", "text", "own echo", "", "Pixel-Test", "", "", "", "", 0));
        assertNull(U32HubSyncClient.applyInboundClipItem(app, "Pixel-Test", prefs, ownEnv, true));

        // Remote edit via replaced_tag updates row 101 in-place
        JSONObject remoteEdit = new JSONObject()
                .put("ts_ms", 600L)
                .put("client_id", "cid-edit")
                .put("kfp", crypto.getKfp())
                .put("kind", "text")
                .put("sender_tag", crypto.senderTag("Windows-PC"))
                .put("replaced_tag", crypto.dedupeTagText("old row\nline2"))
                .put("ct", crypto.encryptClipPayload(
                        "cid-edit", "text", "new row\nline2", "", "Windows-PC", "", "", "", "", 0));

        // Remote delete via dedupe_tag deletes row 102
        JSONObject remoteDelete = new JSONObject()
                .put("ts_ms", 700L)
                .put("kind", "delete")
                .put("deleted", true)
                .put("sender_tag", crypto.senderTag("Windows-PC"))
                .put("dedupe_tag", crypto.dedupeTagText("delete me"));

        // Remote new primary text clip
        JSONObject remoteNew = new JSONObject()
                .put("ts_ms", 800L)
                .put("client_id", "cid-new")
                .put("kfp", crypto.getKfp())
                .put("kind", "text")
                .put("sender_tag", crypto.senderTag("Windows-PC"))
                .put("ct", crypto.encryptClipPayload(
                        "cid-new", "text", "brand new primary", "", "Windows-PC", "", "", "", "", 0));

        // Undecryptable envelope from wrong key must be skipped safely without crashing
        U32ClipCrypto wrongCrypto = U32ClipCrypto.fromRoomKey(U32ClipCrypto.generateRoomKey());
        JSONObject wrongKeyEnv = new JSONObject()
                .put("ts_ms", 850L)
                .put("client_id", "cid-bad")
                .put("kfp", wrongCrypto.getKfp())
                .put("kind", "text")
                .put("sender_tag", wrongCrypto.senderTag("Other-PC"))
                .put("ct", wrongCrypto.encryptClipPayload(
                        "cid-bad", "text", "unreadable", "", "Other-PC", "", "", "", "", 0));

        JSONArray batch = new JSONArray()
                .put(remoteEdit)
                .put(remoteDelete)
                .put(remoteNew)
                .put(wrongKeyEnv);
        assertTrue(U32HubSyncClient.applySinceBatch(app, "Pixel-Test", prefs, batch));
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks();

        assertEquals("new row\nline2", provider.rows.get(101L));
        assertNull(provider.rows.get(102L));
        assertTrue(U32HubSyncClient.shouldSuppressLocalUpdate("new row\nline2"));
        assertTrue(U32HubSyncClient.shouldSuppressLocalDelete("delete me"));

        ClipboardManager cm = app.getSystemService(ClipboardManager.class);
        assertNotNull(cm.getPrimaryClip());
        assertEquals("brand new primary", cm.getPrimaryClip().getItemAt(0).getText().toString());
        assertEquals(850L, WebClipboardPreferences.getHubLastTsMs(prefs));

        // Remote clear via sender_tag clears remaining unpinned row 101
        JSONObject remoteClear = new JSONObject()
                .put("ts_ms", 900L)
                .put("kind", "clear")
                .put("sender_tag", crypto.senderTag("Windows-PC"));
        assertTrue(U32HubSyncClient.applyInboundClear(app, "Pixel-Test", prefs, remoteClear));
        assertNull(provider.rows.get(101L));
    }

    @Test
    public void missingE2eeKeyFailsClosedForAllOutboundAndInboundOperations() throws Exception {
        List<String> requests = new CopyOnWriteArrayList<>();
        server = new BinaryTestHttpServer();
        server.route("/clip/api/push", (req, out) -> {
            requests.add("push:" + req.bodyText());
            sendJson(out, 200, "{\"item\":{\"ts_ms\":1000}}");
        });
        server.route("/clip/api/edit", (req, out) -> {
            requests.add("edit:" + req.bodyText());
            sendJson(out, 200, "{\"item\":{\"ts_ms\":1001}}");
        });
        server.route("/clip/api/delete", (req, out) -> {
            requests.add("delete:" + req.bodyText());
            sendJson(out, 200, "{\"ts_ms\":1002}");
        });
        server.route("/clip/api/media", (req, out) -> {
            requests.add("media");
            sendJson(out, 200, "{\"media_file\":\"x.enc\"}");
        });
        server.route("/clip/api/since", (req, out) -> {
            requests.add("since");
            sendJson(out, 200, "{\"server_ts_ms\":1003,\"items\":[]}");
        });
        server.start();

        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = configureHub(app, "http://127.0.0.1:" + server.port(), null);
        assertFalse(U32HubSyncClient.isConfigured(app));

        U32HubSyncClient.pushTextAsync(app, "must-not-send-text");
        U32HubSyncClient.pushEditAsync(app, "old-text", "new-text");
        U32HubSyncClient.pushDeleteAsync(app, "deleted-text");
        U32HubSyncClient.pushImageAsync(app, new byte[]{1, 2, 3, 4}, "image/png", "img.png");
        assertFalse(U32HubSyncClient.pullSinceBlocking(app, false));
        Thread.sleep(250);
        assertTrue("Expected zero HTTP requests without E2EE key", requests.isEmpty());

        U32ClipCrypto crypto = U32ClipCrypto.fromRoomKey(VECTOR_ROOT_KEY);
        JSONObject e2eeItem = new JSONObject()
                .put("ts_ms", 100L)
                .put("client_id", "cid-e2ee")
                .put("kfp", crypto.getKfp())
                .put("kind", "text")
                .put("sender_tag", crypto.senderTag("Windows-PC"))
                .put("ct", crypto.encryptClipPayload(
                        "cid-e2ee", "text", "hidden e2ee", "", "Windows-PC", "", "", "", "", 0));
        JSONObject plaintextItem = new JSONObject()
                .put("ts_ms", 200L)
                .put("kind", "text")
                .put("source", "Windows-PC")
                .put("text", "legacy plaintext clip");

        assertFalse(U32HubSyncClient.applySinceBatch(
                app, "Pixel-Test", prefs, new JSONArray().put(e2eeItem).put(plaintextItem)));
        assertNull(U32HubSyncClient.applyInboundClipItem(
                app, "Pixel-Test", prefs, plaintextItem, true));
        assertFalse(U32HubSyncClient.applyInboundClear(
                app, "Pixel-Test", prefs, new JSONObject().put("kind", "clear").put("ts_ms", 300L)));
        U32HubSyncClient.applyInboundDelete(
                app,
                "Pixel-Test",
                prefs,
                new JSONObject()
                        .put("kind", "delete")
                        .put("deleted", true)
                        .put("text", "legacy")
                        .put("ts_ms", 400L));
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks();

        ClipboardManager cm = app.getSystemService(ClipboardManager.class);
        assertNull(cm.getPrimaryClip());
        assertEquals(0L, WebClipboardPreferences.getHubLastTsMs(prefs));
    }

    @Test
    public void plaintextAndLegacyPayloadsAreStrictlyRejectedAndE2eeEnvelopesAreAccepted()
            throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = configureHub(app, "http://127.0.0.1:9", VECTOR_ROOT_KEY);
        U32ClipCrypto crypto = U32ClipCrypto.fromRoomKey(VECTOR_ROOT_KEY);

        GboardWebClipboardEditSyncTest.InMemoryClipProvider provider =
                Robolectric.buildContentProvider(
                        GboardWebClipboardEditSyncTest.InMemoryClipProvider.class)
                        .create(app.getPackageName() + ".clipboard_content")
                        .get();
        provider.putRow(201L, "keep-me", 0, 100L);

        // Plaintext / legacy clips, edits, deletes, and clears without E2EE fields must
        // all be rejected. Wire version integers (v / enc_v) are ignored entirely.
        JSONObject legacyClip = new JSONObject()
                .put("v", 1)
                .put("ts_ms", 200L)
                .put("kind", "text")
                .put("source", "Windows-PC")
                .put("text", "legacy plaintext clip");
        JSONObject plaintextClip = new JSONObject()
                .put("ts_ms", 210L)
                .put("kind", "text")
                .put("source", "Windows-PC")
                .put("text", "plaintext clip");
        JSONObject legacyEdit = new JSONObject()
                .put("v", 1)
                .put("ts_ms", 220L)
                .put("kind", "text")
                .put("source", "Windows-PC")
                .put("replaced_sha256", U32HubSyncClient.sha256Hex("keep-me"))
                .put("text", "legacy hijacked edit");
        JSONObject legacyDelete = new JSONObject()
                .put("v", 1)
                .put("ts_ms", 230L)
                .put("kind", "delete")
                .put("deleted", true)
                .put("source", "Windows-PC")
                .put("sha256", U32HubSyncClient.sha256Hex("keep-me"))
                .put("text", "keep-me");
        JSONObject legacyClear = new JSONObject()
                .put("v", 1)
                .put("ts_ms", 240L)
                .put("kind", "clear")
                .put("source", "Windows-PC");
        JSONObject plaintextClear = new JSONObject()
                .put("ts_ms", 250L)
                .put("kind", "clear")
                .put("source", "Windows-PC");

        assertFalse(U32HubSyncClient.applySinceBatch(
                app,
                "Pixel-Test",
                prefs,
                new JSONArray()
                        .put(legacyClip)
                        .put(plaintextClip)
                        .put(legacyEdit)
                        .put(legacyDelete)
                        .put(legacyClear)
                        .put(plaintextClear)));
        assertNull(U32HubSyncClient.applyInboundClipItem(
                app, "Pixel-Test", prefs, legacyClip, true));
        assertNull(U32HubSyncClient.applyInboundClipItem(
                app, "Pixel-Test", prefs, plaintextClip, true));
        assertFalse(U32HubSyncClient.applyInboundClear(app, "Pixel-Test", prefs, legacyClear));
        assertFalse(U32HubSyncClient.applyInboundClear(app, "Pixel-Test", prefs, plaintextClear));
        U32HubSyncClient.applyInboundDelete(app, "Pixel-Test", prefs, legacyDelete);
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks();

        assertEquals("keep-me", provider.rows.get(201L));
        ClipboardManager cm = app.getSystemService(ClipboardManager.class);
        assertNull(cm.getPrimaryClip());

        // Valid E2EE envelope without any wire version field must be accepted.
        JSONObject e2eeClip = new JSONObject()
                .put("ts_ms", 300L)
                .put("client_id", "cid-e2ee")
                .put("kfp", crypto.getKfp())
                .put("kind", "text")
                .put("sender_tag", crypto.senderTag("Windows-PC"))
                .put("ct", crypto.encryptClipPayload(
                        "cid-e2ee", "text", "accepted e2ee", "", "Windows-PC", "", "", "", "", 0));
        assertEquals("accepted e2ee",
                U32HubSyncClient.applyInboundClipItem(app, "Pixel-Test", prefs, e2eeClip, true));
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
        assertEquals("accepted e2ee", cm.getPrimaryClip().getItemAt(0).getText().toString());
    }

    @Test
    public void realDeviceKeyStorePolicyRejectsRawFallbackAndUnwrappedKeys() {
        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = WebClipboardPreferences.preferences(app);
        WebClipboardPreferences.setForceRealDeviceModeForTests(true);

        boolean threw = false;
        try {
            WebClipboardPreferences.setHubE2eeKey(prefs, VECTOR_ROOT_KEY);
        } catch (IllegalStateException expected) {
            threw = true;
        }
        assertTrue("Expected real device mode without AndroidKeyStore to fail closed", threw);
        assertFalse(WebClipboardPreferences.hasHubE2eeKey(prefs));

        assertEquals("", WebClipboardPreferences.unwrapStoredHubE2eeKey("rawv1:" + VECTOR_ROOT_KEY));
        assertEquals("", WebClipboardPreferences.unwrapStoredHubE2eeKey(VECTOR_ROOT_KEY));

        prefs.edit().putString(
                WebClipboardPreferences.PREF_KEY_HUB_E2EE_KEY, "rawv1:" + VECTOR_ROOT_KEY).commit();
        assertEquals("", WebClipboardPreferences.getHubE2eeKey(prefs));

        prefs.edit().putString(
                WebClipboardPreferences.PREF_KEY_HUB_E2EE_KEY, VECTOR_ROOT_KEY).commit();
        assertEquals("", WebClipboardPreferences.getHubE2eeKey(prefs));
    }

    @Test
    public void chipSyncTextDeliversNativeChipAndHistoryWithoutChangingPrimaryClipboard()
            throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = configureHub(app, "http://127.0.0.1:9", VECTOR_ROOT_KEY);
        U32ClipCrypto crypto = U32ClipCrypto.fromRoomKey(VECTOR_ROOT_KEY);

        GboardWebClipboardEditSyncTest.InMemoryClipProvider provider =
                Robolectric.buildContentProvider(
                        GboardWebClipboardEditSyncTest.InMemoryClipProvider.class)
                        .create(app.getPackageName() + ".clipboard_content")
                        .get();
        provider.putRow(50L, "already-in-history", 0, 100L);

        ClipboardManager cm = app.getSystemService(ClipboardManager.class);
        cm.setPrimaryClip(ClipData.newPlainText("existing", "existing-system-clip"));

        List<String> dispatchedTexts = new ArrayList<>();
        List<Uri> dispatchedUris = new ArrayList<>();
        List<Long> dispatchedTs = new ArrayList<>();
        GboardNativePasteChipBridge.setChipSinkForTests((text, imageUri, mimeType, tsMs) -> {
            dispatchedTexts.add(text);
            dispatchedUris.add(imageUri);
            dispatchedTs.add(tsMs);
        });

        // Explicit chip_sync must bypass ownSource suppression so re-syncing own clips works.
        JSONObject ownSourceChipSync = new JSONObject()
                .put("ts_ms", 1200L)
                .put("sync_ts_ms", 3333L)
                .put("client_id", "cid-chip-own")
                .put("kfp", crypto.getKfp())
                .put("kind", "text")
                .put("sender_tag", crypto.senderTag("Pixel-Test"))
                .put("ct", crypto.encryptClipPayload(
                        "cid-chip-own", "text", "synced chip text", "", "Pixel-Test", "", "", "", "", 0));

        assertTrue(U32HubSyncClient.handleChipSyncEvent(
                app, "Pixel-Test", prefs, ownSourceChipSync, "http://127.0.0.1:9", "tok"));

        // Second sync for already-present row bumps existing row instead of duplicating it.
        JSONObject existingBumpSync = new JSONObject()
                .put("ts_ms", 100L)
                .put("sync_ts_ms", 4444L)
                .put("client_id", "cid-chip-existing")
                .put("kfp", crypto.getKfp())
                .put("kind", "text")
                .put("sender_tag", crypto.senderTag("Windows-PC"))
                .put("ct", crypto.encryptClipPayload(
                        "cid-chip-existing", "text", "already-in-history", "", "Windows-PC", "", "", "", "", 0));
        assertTrue(U32HubSyncClient.handleChipSyncEvent(
                app, "Pixel-Test", prefs, existingBumpSync, "http://127.0.0.1:9", "tok"));
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks();

        assertEquals(Arrays.asList("synced chip text", "already-in-history"), dispatchedTexts);
        assertEquals(Arrays.asList((Uri) null, (Uri) null), dispatchedUris);
        assertEquals(Arrays.asList(3333L, 4444L), dispatchedTs);
        assertEquals(2, provider.rows.size());
        assertEquals("already-in-history", provider.rows.get(50L));
        assertTrue(provider.rows.containsValue("synced chip text"));
        assertNotNull(cm.getPrimaryClip());
        assertEquals("existing-system-clip", cm.getPrimaryClip().getItemAt(0).getText().toString());
    }

    @Test
    public void chipSyncEncryptedImageViaSseDownloadsDecryptsAndDispatchesNativeChipWithoutClipboard()
            throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        GboardWebClipboardEditSyncTest.InMemoryClipProvider provider =
                Robolectric.buildContentProvider(
                        GboardWebClipboardEditSyncTest.InMemoryClipProvider.class)
                        .create(app.getPackageName() + ".clipboard_content")
                        .get();

        ClipboardManager cm = app.getSystemService(ClipboardManager.class);
        cm.setPrimaryClip(ClipData.newPlainText("existing", "keep-system-clipboard"));

        U32ClipCrypto crypto = U32ClipCrypto.fromRoomKey(VECTOR_ROOT_KEY);
        byte[] png = new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4};
        String cid = "cid-img-chip";
        String mediaId = "chip-img-1.enc";
        U32ClipCrypto.EncryptedMediaBlob encMedia = crypto.encryptMediaBlob(cid, mediaId, png);
        JSONObject imgEvent = new JSONObject()
                .put("id", 77)
                .put("ts_ms", 2000L)
                .put("sync_ts_ms", 5555L)
                .put("client_id", cid)
                .put("kfp", crypto.getKfp())
                .put("kind", "image")
                .put("media_file", mediaId)
                .put("image_url", "/clip/media/" + mediaId)
                .put("sender_tag", crypto.senderTag("Windows-PC"))
                .put("ct", crypto.encryptClipPayload(
                        cid,
                        "image",
                        "",
                        "snap.png",
                        "Windows-PC",
                        "image/png",
                        mediaId,
                        encMedia.mediaKeyB64,
                        encMedia.mediaIvB64,
                        png.length));

        CountDownLatch chipLatch = new CountDownLatch(1);
        List<String> dispatchedTexts = new CopyOnWriteArrayList<>();
        List<Uri> dispatchedUris = new CopyOnWriteArrayList<>();
        List<String> dispatchedMimes = new CopyOnWriteArrayList<>();
        List<Long> dispatchedTs = new CopyOnWriteArrayList<>();
        GboardNativePasteChipBridge.setChipSinkForTests((text, imageUri, mimeType, tsMs) -> {
            dispatchedTexts.add(text);
            dispatchedUris.add(imageUri);
            dispatchedMimes.add(mimeType);
            dispatchedTs.add(tsMs);
            chipLatch.countDown();
        });

        List<String> mediaAuthHeaders = new CopyOnWriteArrayList<>();
        server = new BinaryTestHttpServer();
        server.route("/clip/media/" + mediaId, (req, out) -> {
            mediaAuthHeaders.add(req.headers.get("authorization"));
            sendBytes(out, 200, "application/octet-stream", encMedia.cipherAndTag);
        });
        server.route("/clip/api/events", (req, out) -> {
            String sse = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: text/event-stream\r\n"
                    + "Connection: close\r\n\r\n"
                    + "id: 2000\n"
                    + "event: ready\n"
                    + "data: {\"server_ts_ms\":2500,\"replay_count\":0}\n\n"
                    + "id: 5555\n"
                    + "event: chip_sync\n"
                    + "data: " + imgEvent.toString() + "\n\n";
            out.write(sse.getBytes(StandardCharsets.UTF_8));
            out.flush();
        });
        server.start();

        configureHub(app, "http://127.0.0.1:" + server.port(), VECTOR_ROOT_KEY);
        U32HubSyncClient.startSseIfEnabled(app);
        assertTrue(chipLatch.await(5, TimeUnit.SECONDS));
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks();

        assertEquals(Arrays.asList("Bearer clip_test_token"), mediaAuthHeaders);
        assertEquals(1, dispatchedUris.size());
        assertNull(dispatchedTexts.get(0));
        Uri chipUri = dispatchedUris.get(0);
        assertNotNull(chipUri);
        assertTrue(chipUri.toString().contains("/clipboard_image/" + ClipboardSyncService.INCOMING_IMAGE_PREFIX));
        assertEquals("image/png", dispatchedMimes.get(0));
        assertEquals(5555L, dispatchedTs.get(0).longValue());

        File savedFile = new File(new File(app.getFilesDir(), "clipboard_image"), chipUri.getLastPathSegment());
        assertTrue(savedFile.isFile());
        assertArrayEquals(png, Files.readAllBytes(savedFile.toPath()));
        assertEquals(1, provider.rows.size());
        assertEquals("keep-system-clipboard", cm.getPrimaryClip().getItemAt(0).getText().toString());
        Files.deleteIfExists(savedFile.toPath());
    }

    private static SharedPreferences configureHub(Context app, String hubUrl, String e2eeKey) {
        SharedPreferences prefs = WebClipboardPreferences.preferences(app);
        WebClipboardPreferences.setHubUrl(prefs, hubUrl);
        WebClipboardPreferences.setHubToken(prefs, "clip_test_token");
        WebClipboardPreferences.setHubDevice(prefs, "Pixel-Test");
        WebClipboardPreferences.setHubEnabled(prefs, true);
        if (e2eeKey != null) {
            WebClipboardPreferences.setHubE2eeKey(prefs, e2eeKey);
        }
        return prefs;
    }

    private static byte[] hexToBytes(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }

    private static void sendJson(OutputStream out, int code, String body) throws IOException {
        sendBytes(out, code, "application/json", body.getBytes(StandardCharsets.UTF_8));
    }

    private static void sendBytes(OutputStream out, int code, String contentType, byte[] bytes)
            throws IOException {
        String headers = "HTTP/1.1 " + code + " OK\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.US_ASCII));
        out.write(bytes);
        out.flush();
    }

    private interface RouteHandler {
        void handle(HttpRequest req, OutputStream out) throws IOException;
    }

    private static final class HttpRequest {
        final Map<String, String> headers;
        final byte[] bodyBytes;

        HttpRequest(Map<String, String> headers, byte[] bodyBytes) {
            this.headers = headers;
            this.bodyBytes = bodyBytes;
        }

        String bodyText() {
            return new String(bodyBytes, StandardCharsets.UTF_8);
        }
    }

    private static final class BinaryTestHttpServer implements Closeable {
        private final Map<String, RouteHandler> routes = new LinkedHashMap<>();
        private ServerSocket socket;
        private volatile boolean running;

        void route(String path, RouteHandler handler) {
            routes.put(path, handler);
        }

        void start() throws IOException {
            socket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            running = true;
            Thread t = new Thread(() -> {
                while (running) {
                    try {
                        Socket s = socket.accept();
                        handleClient(s);
                    } catch (IOException ignored) {
                        break;
                    }
                }
            }, "BinaryTestHttpServer");
            t.setDaemon(true);
            t.start();
        }

        int port() {
            return socket.getLocalPort();
        }

        private void handleClient(Socket s) {
            try (s) {
                BufferedInputStream rawIn = new BufferedInputStream(s.getInputStream());
                String headerBlock = readHeaders(rawIn);
                String[] lines = headerBlock.split("\r\n");
                if (lines.length == 0) {
                    return;
                }
                String[] reqLine = lines[0].split(" ");
                String fullTarget = reqLine.length >= 2 ? reqLine[1] : "/";
                int qIdx = fullTarget.indexOf('?');
                String path = qIdx >= 0 ? fullTarget.substring(0, qIdx) : fullTarget;
                Map<String, String> headers = new LinkedHashMap<>();
                int contentLength = 0;
                for (int i = 1; i < lines.length; i++) {
                    int colon = lines[i].indexOf(':');
                    if (colon > 0) {
                        String name = lines[i].substring(0, colon).trim().toLowerCase(Locale.US);
                        String value = lines[i].substring(colon + 1).trim();
                        headers.put(name, value);
                        if ("content-length".equals(name)) {
                            contentLength = Integer.parseInt(value);
                        }
                    }
                }
                byte[] body = new byte[contentLength];
                int off = 0;
                while (off < contentLength) {
                    int n = rawIn.read(body, off, contentLength - off);
                    if (n < 0) {
                        break;
                    }
                    off += n;
                }
                RouteHandler handler = routes.get(path);
                if (handler != null) {
                    handler.handle(new HttpRequest(headers, Arrays.copyOf(body, off)),
                            s.getOutputStream());
                } else {
                    sendJson(s.getOutputStream(), 404, "{\"error\":\"not found\"}");
                }
            } catch (Throwable ignored) {
            }
        }

        private static String readHeaders(InputStream in) throws IOException {
            StringBuilder sb = new StringBuilder();
            int prev3 = -1;
            int prev2 = -1;
            int prev1 = -1;
            int b;
            while ((b = in.read()) != -1) {
                sb.append((char) b);
                if (prev3 == '\r' && prev2 == '\n' && prev1 == '\r' && b == '\n') {
                    break;
                }
                prev3 = prev2;
                prev2 = prev1;
                prev1 = b;
            }
            return sb.toString();
        }

        @Override
        public void close() {
            running = false;
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
        }
    }
}
