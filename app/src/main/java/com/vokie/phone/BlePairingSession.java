package com.vokie.phone;

import org.json.JSONObject;

/**
 * BLE 通道的配对/认证握手状态机（纯逻辑，无 Android 依赖，可单测）。
 *
 * 与 Wi-Fi v2（sas-p256-v2）协议一致，仅传输适配不同：手机无法在 GATT
 * 连接建立前得知对面是哪台 PC，因此由 PC 先写 pc_hello 表明身份，手机再发
 * 带 targetInstanceId 的 hello，其余密码学与 Wi-Fi 完全相同。
 *
 * 输入事件由 BlePhoneTransport 喂入；输出动作用返回值交给传输层执行。
 */
final class BlePairingSession {
    /**
     * 握手输出动作。
     * type=hello/pairing_ready/auth_proof 时 message 为待发送的 v2 JSON；
     * type=paired/trusted 时握手完成，token 为应保存/已验证的凭据；
     * type=failed 时 reason 为失败原因（transport 已断开）。
     */
    static final class Action {
        static final int SEND = 1;
        static final int PAIRED = 2;
        static final int TRUSTED = 3;
        static final int FAILED = 4;

        final int kind;
        final String message;
        final byte[] token;
        final String reason;

        private Action(int kind, String message, byte[] token, String reason) {
            this.kind = kind;
            this.message = message;
            this.token = token;
            this.reason = reason;
        }

        static Action send(String message) {
            return new Action(SEND, message, null, null);
        }

        static Action paired(byte[] token) {
            return new Action(PAIRED, null, token, null);
        }

        static Action trusted() {
            return new Action(TRUSTED, null, null, null);
        }

        static Action failed(String reason) {
            return new Action(FAILED, null, null, reason);
        }
    }

    private final String deviceId;
    private final String deviceName;
    private final String appVersion;
    private final PhonePairingCrypto.ClientKeys clientKeys;
    private final byte[] storedToken;

    private String instanceId = "";
    private String pcName = "";
    private byte[] candidateToken;
    private byte[] sharedSecret;
    private byte[] context;
    private boolean finished;

    BlePairingSession(
            String deviceId,
            String deviceName,
            String appVersion,
            PhonePairingCrypto.ClientKeys clientKeys,
            byte[] storedToken) {
        this.deviceId = deviceId;
        this.deviceName = deviceName;
        this.appVersion = appVersion;
        this.clientKeys = clientKeys;
        this.storedToken = storedToken;
        this.candidateToken = storedToken;
    }

    String instanceId() {
        return instanceId;
    }

    String pcName() {
        return pcName;
    }

    boolean isFinished() {
        return finished;
    }

    /** PC 写入 pc_hello 后调用；返回待发送的 hello JSON。 */
    Action onPcHello(JSONObject message) throws Exception {
        instanceId = message.optString("instanceId", "");
        pcName = message.optString("pcName", "");
        if (instanceId.isEmpty()) {
            return Action.failed("invalid_pc_hello");
        }
        JSONObject hello = new JSONObject()
                .put("v", 2)
                .put("type", "hello")
                .put("deviceId", deviceId)
                .put("deviceName", deviceName)
                .put("platform", "android")
                .put("appVersion", appVersion)
                .put("targetInstanceId", instanceId)
                .put("clientPublicKey", clientKeys.publicKeyBase64)
                .put("hasCredential", storedToken != null);
        return Action.send(hello.toString());
    }

    /** PC 写入 server_hello/auth_ok/auth_error 等状态消息后调用。 */
    Action onStatusMessage(JSONObject message) throws Exception {
        String type = message.optString("type");
        if ("server_hello".equals(type)) {
            return onServerHello(message);
        }
        if ("auth_ok".equals(type)) {
            return onAuthOk(message);
        }
        if ("auth_error".equals(type)) {
            String reason = message.optString("reason");
            if ("credential_rejected".equals(reason)) {
                return Action.failed("credential_rejected");
            }
            if ("pairing_rejected".equals(reason)) {
                return Action.failed("pairing_rejected");
            }
            if ("approval_busy".equals(reason)) {
                return Action.failed("approval_busy");
            }
            return Action.failed("auth_failed");
        }
        // 其余状态消息（recording_stopped / forget_device_ok 等）由传输层处理。
        return null;
    }

    /** 配对验证码，仅在 server_hello(mode=pairing) 之后有效。 */
    String pairingCode() {
        if (sharedSecret == null || context == null) return "";
        try {
            return PhonePairingCrypto.pairingCode(sharedSecret, context);
        } catch (Exception error) {
            return "";
        }
    }

    private Action onServerHello(JSONObject message) throws Exception {
        String serverInstanceId = message.optString("instanceId", "");
        if (!instanceId.equals(serverInstanceId)) {
            return Action.failed("instance_mismatch");
        }
        String pairingId = message.optString("pairingId", "");
        String serverPublicKey = message.optString("serverPublicKey", "");
        if (pairingId.isEmpty() || serverPublicKey.isEmpty()) {
            return Action.failed("invalid_server_hello");
        }
        pcName = message.optString("pcName", pcName);
        sharedSecret = PhonePairingCrypto.deriveSharedSecret(
                clientKeys, serverPublicKey);
        context = PhonePairingCrypto.context(
                instanceId, deviceId, pairingId,
                clientKeys.publicKeyBase64, serverPublicKey);
        String mode = message.optString("mode");
        if ("trusted".equals(mode)) {
            if (candidateToken == null) {
                return Action.failed("credential_missing");
            }
            JSONObject proof = new JSONObject()
                    .put("v", 2)
                    .put("type", "auth_proof")
                    .put("proof", PhonePairingCrypto.authProof(candidateToken, context));
            return Action.send(proof.toString());
        }
        if ("pairing".equals(mode)) {
            // PC 端没有本机 token（可能是 PC 侧“忘记”过），清除本地过期凭据。
            candidateToken = PhonePairingCrypto.deviceToken(sharedSecret, pairingId, context);
            JSONObject ready = new JSONObject()
                    .put("v", 2)
                    .put("type", "pairing_ready")
                    .put("proof", PhonePairingCrypto.pairingReadyProof(sharedSecret, context));
            return Action.send(ready.toString());
        }
        return Action.failed("protocol_incompatible");
    }

    private Action onAuthOk(JSONObject message) throws Exception {
        if (candidateToken == null || context == null) return Action.failed("unexpected_auth_ok");
        String expected = PhonePairingCrypto.authOkProof(candidateToken, context);
        if (!PhonePairingCrypto.proofMatches(expected, message.optString("proof"))) {
            return Action.failed("auth_proof_mismatch");
        }
        finished = true;
        if ("paired".equals(message.optString("mode"))) {
            return Action.paired(candidateToken);
        }
        return Action.trusted();
    }

    /** 供测试与传输层取回候选 token（配对模式下等于即将保存的新 token）。 */
    byte[] candidateToken() {
        return candidateToken;
    }
}
