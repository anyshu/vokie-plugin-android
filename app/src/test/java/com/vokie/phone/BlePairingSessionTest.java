package com.vokie.phone;

import static org.junit.Assert.*;

import org.json.JSONObject;
import org.junit.Test;

/** BLE 握手状态机与 PC 端 phoneBleCentralService 的行为对齐验证。 */
public class BlePairingSessionTest {
    private static final String INSTANCE_ID = "pc-instance-1";
    private static final String DEVICE_ID = "phone-device-1";

    /** 测试内模拟 PC 侧：独立的 EC 密钥对 + 相同的密码学原语。 */
    private static final class FakePc {
        final PhonePairingCrypto.ClientKeys keys;
        final String pairingId = "pairing-1";
        final String publicKeyBase64;

        FakePc() throws Exception {
            keys = PhonePairingCrypto.createClientKeys();
            publicKeyBase64 = keys.publicKeyBase64;
        }

        byte[] sharedSecret(String clientPublicKeyBase64) throws Exception {
            return PhonePairingCrypto.deriveSharedSecret(keys, clientPublicKeyBase64);
        }

        byte[] context(String clientPublicKeyBase64) throws Exception {
            return PhonePairingCrypto.context(
                    INSTANCE_ID, DEVICE_ID, pairingId,
                    clientPublicKeyBase64, publicKeyBase64);
        }

        JSONObject serverHello(String mode, String clientPublicKeyBase64) throws Exception {
            return new JSONObject()
                    .put("v", 2)
                    .put("type", "server_hello")
                    .put("mode", mode)
                    .put("instanceId", INSTANCE_ID)
                    .put("pcName", "Test PC")
                    .put("pairingId", pairingId)
                    .put("serverPublicKey", publicKeyBase64);
        }
    }

    @Test
    public void completesPairingFlowWithMatchingCodeAndToken() throws Exception {
        FakePc pc = new FakePc();
        BlePairingSession session = new BlePairingSession(
                DEVICE_ID, "Pixel 8", "0.4.0",
                PhonePairingCrypto.createClientKeys(), null);

        BlePairingSession.Action hello = session.onPcHello(new JSONObject()
                .put("v", 2).put("type", "pc_hello")
                .put("instanceId", INSTANCE_ID).put("pcName", "Test PC"));
        assertEquals(BlePairingSession.Action.SEND, hello.kind);
        JSONObject helloJson = new JSONObject(hello.message);
        assertEquals("hello", helloJson.optString("type"));
        assertEquals(INSTANCE_ID, helloJson.optString("targetInstanceId"));
        assertFalse(helloJson.optBoolean("hasCredential"));
        String clientPublicKey = helloJson.optString("clientPublicKey");

        BlePairingSession.Action ready = session.onStatusMessage(
                pc.serverHello("pairing", clientPublicKey));
        assertEquals(BlePairingSession.Action.SEND, ready.kind);
        JSONObject readyJson = new JSONObject(ready.message);
        assertEquals("pairing_ready", readyJson.optString("type"));

        byte[] secret = pc.sharedSecret(clientPublicKey);
        byte[] context = pc.context(clientPublicKey);
        // 两端推导出同一个 6 位验证码与同一个 token。
        assertEquals(
                PhonePairingCrypto.pairingCode(secret, context),
                session.pairingCode());
        assertTrue(session.pairingCode().matches("\\d{6}"));
        assertEquals(
                PhonePairingCrypto.pairingReadyProof(secret, context),
                readyJson.optString("proof"));

        byte[] token = PhonePairingCrypto.deviceToken(secret, pc.pairingId, context);
        BlePairingSession.Action done = session.onStatusMessage(new JSONObject()
                .put("v", 2).put("type", "auth_ok").put("mode", "paired")
                .put("proof", PhonePairingCrypto.authOkProof(token, context)));
        assertEquals(BlePairingSession.Action.PAIRED, done.kind);
        assertArrayEquals(token, done.token);
        assertTrue(session.isFinished());
        assertEquals("Test PC", session.pcName());
    }

    @Test
    public void reconnectsWithStoredTokenWithoutNewPairing() throws Exception {
        FakePc pc = new FakePc();
        byte[] storedToken = new byte[32];
        for (int i = 0; i < storedToken.length; i++) storedToken[i] = (byte) i;
        BlePairingSession session = new BlePairingSession(
                DEVICE_ID, "Pixel 8", "0.4.0",
                PhonePairingCrypto.createClientKeys(), storedToken);

        BlePairingSession.Action hello = session.onPcHello(new JSONObject()
                .put("v", 2).put("type", "pc_hello")
                .put("instanceId", INSTANCE_ID).put("pcName", "Test PC"));
        assertTrue(new JSONObject(hello.message).optBoolean("hasCredential"));
        String clientPublicKey = new JSONObject(hello.message).optString("clientPublicKey");

        byte[] context = pc.context(clientPublicKey);
        BlePairingSession.Action proof = session.onStatusMessage(
                pc.serverHello("trusted", clientPublicKey));
        assertEquals(BlePairingSession.Action.SEND, proof.kind);
        JSONObject proofJson = new JSONObject(proof.message);
        assertEquals("auth_proof", proofJson.optString("type"));
        assertEquals(
                PhonePairingCrypto.authProof(storedToken, context),
                proofJson.optString("proof"));

        BlePairingSession.Action done = session.onStatusMessage(new JSONObject()
                .put("v", 2).put("type", "auth_ok").put("mode", "trusted")
                .put("proof", PhonePairingCrypto.authOkProof(storedToken, context)));
        assertEquals(BlePairingSession.Action.TRUSTED, done.kind);
    }

    @Test
    public void rejectsAuthOkWithWrongProof() throws Exception {
        FakePc pc = new FakePc();
        BlePairingSession session = new BlePairingSession(
                DEVICE_ID, "Pixel 8", "0.4.0",
                PhonePairingCrypto.createClientKeys(), null);
        BlePairingSession.Action hello = session.onPcHello(new JSONObject()
                .put("v", 2).put("type", "pc_hello").put("instanceId", INSTANCE_ID));
        String clientPublicKey = new JSONObject(hello.message).optString("clientPublicKey");
        session.onStatusMessage(pc.serverHello("pairing", clientPublicKey));
        BlePairingSession.Action done = session.onStatusMessage(new JSONObject()
                .put("v", 2).put("type", "auth_ok").put("mode", "paired")
                .put("proof", PhonePairingCrypto.authOkProof(
                        new byte[32], pc.context(clientPublicKey))));
        assertEquals(BlePairingSession.Action.FAILED, done.kind);
        assertEquals("auth_proof_mismatch", done.reason);
    }

    @Test
    public void rejectsServerHelloFromDifferentInstance() throws Exception {
        FakePc pc = new FakePc();
        BlePairingSession session = new BlePairingSession(
                DEVICE_ID, "Pixel 8", "0.4.0",
                PhonePairingCrypto.createClientKeys(), null);
        BlePairingSession.Action hello = session.onPcHello(new JSONObject()
                .put("v", 2).put("type", "pc_hello")
                .put("instanceId", INSTANCE_ID).put("pcName", "Test PC"));
        String clientPublicKey = new JSONObject(hello.message).optString("clientPublicKey");
        JSONObject other = pc.serverHello("pairing", clientPublicKey)
                .put("instanceId", "another-pc");
        BlePairingSession.Action result = session.onStatusMessage(other);
        assertEquals(BlePairingSession.Action.FAILED, result.kind);
        assertEquals("instance_mismatch", result.reason);
    }

    @Test
    public void mapsAuthErrorReasons() throws Exception {
        BlePairingSession session = new BlePairingSession(
                DEVICE_ID, "Pixel 8", "0.4.0",
                PhonePairingCrypto.createClientKeys(), null);
        assertEquals(BlePairingSession.Action.FAILED,
                session.onStatusMessage(new JSONObject()
                        .put("v", 2).put("type", "auth_error")
                        .put("reason", "credential_rejected")).kind);
        assertEquals("credential_rejected",
                session.onStatusMessage(new JSONObject()
                        .put("v", 2).put("type", "auth_error")
                        .put("reason", "credential_rejected")).reason);
    }

    @Test
    public void ignoresNonHandshakeStatusMessages() throws Exception {
        BlePairingSession session = new BlePairingSession(
                DEVICE_ID, "Pixel 8", "0.4.0",
                PhonePairingCrypto.createClientKeys(), null);
        assertNull(session.onStatusMessage(new JSONObject()
                .put("v", 2).put("type", "recording_stopped")
                .put("sessionId", 7).put("reason", "pc_stopped")));
    }
}
