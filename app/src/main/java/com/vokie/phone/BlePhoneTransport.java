package com.vokie.phone;

import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * BLE 通道传输层：持有 GATT Peripheral，把 PC 的 status 写入喂给
 * {@link BlePairingSession}，把认证结果、录音停止等事件回调给 MainActivity。
 *
 * Listener 语义与 WifiPhoneTransport 完全一致，MainActivity 可复用同一套
 * UI 状态机；差异仅在于 BLE 断开后由传输层自动恢复广播等待 PC 重连，
 * 不依赖 MainActivity 的重连退避。
 */
final class BlePhoneTransport implements VokieBlePeripheral.Listener {
    interface Listener {
        void onState(long connectionId, String message, boolean connected, String pcName);
        void onPairingCode(long connectionId, String pairingCode, String pcName);
        void onCredentialRejected(long connectionId, String instanceId);
        void onDeviceForgotten(long connectionId, String instanceId, String pcName);
        void onRecordingStopped(long connectionId, long sessionId, String reason);
    }

    private static final String TAG = "VokiePhoneBle";

    private final Context context;
    private final Listener listener;
    private final PhoneCredentialStore credentials;
    private final VokieBlePeripheral peripheral;
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private final PhoneBleEnvelope.Decoder statusDecoder = new PhoneBleEnvelope.Decoder();
    private final AtomicBoolean active = new AtomicBoolean(false);
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicLong connectionGeneration = new AtomicLong();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    // 握手看门狗：central 接入后迟迟不发起认证（常见于系统蓝牙栈的自动重连
    // 残留链路——central 已连上但对端应用并无会话），会在手机侧留下
    // “已连接”的假象并压制广播。超时未认证即主动驱逐。
    private static final long HANDSHAKE_TIMEOUT_MS = 15_000;
    private long watchdogConnectionId;
    private final Runnable handshakeWatchdog = new Runnable() {
        @Override
        public void run() {
            if (connected.get() || !peripheral.isConnected()) return;
            if (watchdogConnectionId != activeConnectionId) return;
            Log.w(TAG, "handshake watchdog: evicting unauthenticated central id="
                    + watchdogConnectionId);
            listener.onState(activeConnectionId, "已断开未验证连接", false, "");
            peripheral.evictCentral();
        }
    };

    // 连接态 keepalive：macOS central 对空闲链路会拉长连接间隔（省电），
    // PTT 突发开始时要 ~1s 才降回，尾部的 ptt_up 因此被控制器队列丢弃。
    // 每 1.2s 发一个 ping 维持链路热度（PC 端显式忽略 ping）。
    private static final long KEEPALIVE_INTERVAL_MS = 1_200;
    private final Runnable keepAliveRunnable = new Runnable() {
        @Override
        public void run() {
            if (!active.get() || !connected.get()) return;
            enqueueEnvelope(PhoneProtocol.ping());
            mainHandler.postDelayed(this, KEEPALIVE_INTERVAL_MS);
        }
    };

    private void startKeepAlive() {
        mainHandler.removeCallbacks(keepAliveRunnable);
        mainHandler.postDelayed(keepAliveRunnable, KEEPALIVE_INTERVAL_MS);
    }

    private String deviceId = "";
    private String deviceName = "";
    // 握手会话只在 GATT binder 回调线程与 writer 线程之间共享，用锁保护。
    private final Object handshakeLock = new Object();
    private BlePairingSession pairingSession;
    private long activeConnectionId;

    BlePhoneTransport(Context context, Listener listener, PhoneCredentialStore credentials) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.credentials = credentials;
        this.peripheral = new VokieBlePeripheral(this.context, this);
    }

    /** 开启蓝牙通道：GATT Server + 广播。需要 BLUETOOTH_ADVERTISE/CONNECT 权限。 */
    void start(String deviceId, String deviceName) {
        this.deviceId = deviceId;
        this.deviceName = deviceName;
        active.set(true);
        if (peripheral.start()) {
            Log.i(TAG, "BLE channel started deviceId=" + deviceId);
        }
    }

    boolean isAdvertising() {
        return active.get() && peripheral.isAdvertising();
    }

    boolean isConnected() {
        return connected.get();
    }

    boolean isActive() {
        return active.get();
    }

    boolean isCurrentConnection(long connectionId) {
        return connectionGeneration.get() == connectionId;
    }

    String targetInstanceId() {
        synchronized (handshakeLock) {
            return pairingSession == null ? "" : pairingSession.instanceId();
        }
    }

    String targetPcName() {
        synchronized (handshakeLock) {
            return pairingSession == null ? "" : pairingSession.pcName();
        }
    }

    int maxNotificationBytes() {
        return peripheral.maxNotificationBytes();
    }

    /** 发送 v1 控制消息（ptt_down 等，单条 JSON 走信封分片）。 */
    void sendControl(byte[] value) {
        enqueueEnvelope(value);
    }

    /**
     * 会话关键消息的可靠发送：ptt_up 在音频突发尾部落入控制器队列时
     * 会被静默丢弃（真机复现 100%）。消息按 sessionId 幂等（PC 端会话
     * 结束后重复收到为 no-op），因此用间隔重发保证送达。
     */
    void sendControlReliably(byte[] value) {
        sendControl(value);
        long connectionId = activeConnectionId;
        for (long delayMs : PTT_UP_RETRY_DELAYS_MS) {
            mainHandler.postDelayed(() -> {
                if (isCurrentConnection(connectionId) && connected.get()) {
                    sendControl(value);
                }
            }, delayMs);
        }
    }

    private static final long[] PTT_UP_RETRY_DELAYS_MS = {250, 700, 1500, 3000};

    void sendAudio(byte[] value) {
        if (!connected.get()) return;
        long connectionId = connectionGeneration.get();
        // 节流已下沉到 VokieBlePeripheral 的 onNotificationSent 驱动管线：
        // 发出一条、收到栈确认再发下一条，帧率跟随真实无线容量，
        // 松手时尾帧+ptt_up 不再被控制器队列静默丢弃。
        writer.execute(() -> {
            if (!isCurrentConnection(connectionId) || !connected.get()) return;
            if (!peripheral.sendAudio(value)) {
                Log.w(TAG, "audio notify dropped bytes=" + value.length);
            }
        });
    }

    void openVokie() {
        sendV2Json("{\"v\":2,\"type\":\"open_vokie\"}");
    }

    void forgetCurrentDevice() {
        sendV2Json("{\"v\":2,\"type\":\"forget_device\"}");
    }

    /** 关闭蓝牙通道：断开 central 并停止广播（UI 可重新 start）。 */
    void close() {
        connectionGeneration.incrementAndGet();
        active.set(false);
        connected.set(false);
        synchronized (handshakeLock) {
            pairingSession = null;
        }
        statusDecoder.reset();
        peripheral.stop();
    }

    void destroy() {
        close();
        writer.shutdownNow();
    }

    private void sendV2Json(String json) {
        enqueueEnvelope(json.getBytes(StandardCharsets.UTF_8));
    }

    /** 把握手动作中的 JSON 消息通过 control 特征发出去（信封分片）。 */
    private void sendActionMessage(BlePairingSession.Action action) {
        if (action.message == null) return;
        byte[] payload = action.message.getBytes(StandardCharsets.UTF_8);
        for (byte[] fragment : PhoneBleEnvelope.encode(payload, peripheral.maxNotificationBytes())) {
            if (!peripheral.sendControl(fragment)) {
                Log.w(TAG, "handshake notify dropped bytes=" + fragment.length);
            }
        }
    }

    private void enqueueEnvelope(byte[] payload) {
        if (!connected.get()) return;
        long connectionId = connectionGeneration.get();
        writer.execute(() -> {
            if (!isCurrentConnection(connectionId) || !connected.get()) return;
            for (byte[] fragment : PhoneBleEnvelope.encode(payload, peripheral.maxNotificationBytes())) {
                if (!peripheral.sendControl(fragment)) {
                    Log.w(TAG, "control notify dropped bytes=" + fragment.length);
                }
            }
        });
    }

    // ---- VokieBlePeripheral.Listener ----

    @Override
    public void onState(String state, boolean advertising) {
        long connectionId = connectionGeneration.get();
        if (advertising && !connected.get()) {
            listener.onState(connectionId, state, false, "");
        }
    }

    @Override
    public void onCentralConnected(BluetoothDevice central) {
        long connectionId = connectionGeneration.incrementAndGet();
        activeConnectionId = connectionId;
        connected.set(false);
        statusDecoder.reset();
        synchronized (handshakeLock) {
            pairingSession = null;
        }
        listener.onState(connectionId, "正在验证连接", false, "");
        Log.i(TAG, "central connected id=" + connectionId);
        mainHandler.removeCallbacks(handshakeWatchdog);
        watchdogConnectionId = connectionId;
        mainHandler.postDelayed(handshakeWatchdog, HANDSHAKE_TIMEOUT_MS);
    }

    @Override
    public void onCentralDisconnected(BluetoothDevice central) {
        mainHandler.removeCallbacks(handshakeWatchdog);
        mainHandler.removeCallbacks(keepAliveRunnable);
        long connectionId = activeConnectionId;
        boolean wasConnected = connected.getAndSet(false);
        synchronized (handshakeLock) {
            pairingSession = null;
        }
        statusDecoder.reset();
        if (!isCurrentConnection(connectionId)) return;
        if (wasConnected) {
            // PC 主动断开或走远：保持广播，等 PC 回来重连。
            listener.onState(connectionId, "蓝牙已断开，等待电脑重连", false,
                    lastPcName);
        } else if (active.get()) {
            listener.onState(connectionId, "等待电脑连接", false, "");
        }
        Log.i(TAG, "central disconnected wasConnected=" + wasConnected);
    }

    private String lastPcName = "";

    @Override
    public void onStatusFragment(byte[] value) {
        long connectionId = activeConnectionId;
        byte[] message;
        try {
            message = statusDecoder.push(value);
        } catch (IllegalArgumentException error) {
            Log.w(TAG, "invalid status fragment: " + error.getMessage());
            statusDecoder.reset();
            return;
        }
        if (message == null || !isCurrentConnection(connectionId)) return;
        handleStatusMessage(connectionId, message);
    }

    @Override
    public void onSubscriptionChanged(java.util.UUID characteristic, boolean subscribed) {
        Log.i(TAG, "subscription uuid=" + characteristic + " subscribed=" + subscribed);
    }

    private void handleStatusMessage(long connectionId, byte[] message) {
        try {
            JSONObject json = new JSONObject(new String(message, StandardCharsets.UTF_8));
            String type = json.optString("type");
            if ("pc_hello".equals(type)) {
                handlePcHello(connectionId, json);
                return;
            }
            if ("recording_stopped".equals(type)) {
                listener.onRecordingStopped(
                        connectionId,
                        json.optLong("sessionId", -1L),
                        json.optString("reason", "pc_stopped"));
                return;
            }
            if ("forget_device_ok".equals(type)) {
                String instanceId;
                synchronized (handshakeLock) {
                    instanceId = pairingSession == null ? "" : pairingSession.instanceId();
                }
                if (!instanceId.isEmpty()) {
                    credentials.removeToken(instanceId);
                    credentials.clearSelectedInstanceId();
                    credentials.clearLastDevice(instanceId);
                }
                connected.set(false);
                listener.onDeviceForgotten(connectionId, instanceId, lastPcName);
                peripheral.stop();
                return;
            }
            handleHandshakeMessage(connectionId, json);
        } catch (Exception error) {
            Log.e(TAG, "status message handling failed", error);
        }
    }

    private void handlePcHello(long connectionId, JSONObject json) {
        try {
            String instanceId = json.optString("instanceId", "");
            if (instanceId.isEmpty()) {
                failHandshake(connectionId, "invalid_pc_hello");
                return;
            }
            // 收到 pc_hello 即证明对端应用有真实会话（配对码对比可能远超
            // 15s），解除握手看门狗，不再驱逐。
            mainHandler.removeCallbacks(handshakeWatchdog);
            BlePairingSession.Action action;
            synchronized (handshakeLock) {
                // 在得知 PC 身份后一次性创建会话：是否声明 hasCredential 取决于
                // 本机是否存有该 PC 的 token。
                pairingSession = new BlePairingSession(
                        deviceId,
                        deviceName,
                        BuildConfig.VERSION_NAME,
                        PhonePairingCrypto.createClientKeys(),
                        credentials.getToken(instanceId));
                action = pairingSession.onPcHello(json);
            }
            if (action == null) return;
            if (action.kind == BlePairingSession.Action.FAILED) {
                failHandshake(connectionId, action.reason);
                return;
            }
            sendActionMessage(action);
            Log.i(TAG, "hello sent instanceId=" + instanceId);
        } catch (Exception error) {
            Log.e(TAG, "pc_hello handling failed", error);
            failHandshake(connectionId, "pc_hello_failed");
        }
    }

    private void handleHandshakeMessage(long connectionId, JSONObject json) {
        try {
            String instanceId;
            BlePairingSession.Action action;
            synchronized (handshakeLock) {
                if (pairingSession == null) return;
                instanceId = pairingSession.instanceId();
                action = pairingSession.onStatusMessage(json);
            }
            if (action == null) return;
            switch (action.kind) {
                case BlePairingSession.Action.SEND:
                    sendActionMessage(action);
                    if ("pairing_ready".equals(new JSONObject(action.message).optString("type"))) {
                        String code;
                        synchronized (handshakeLock) {
                            code = pairingSession == null ? "" : pairingSession.pairingCode();
                        }
                        lastPcName = currentPcName();
                        listener.onPairingCode(connectionId, code, lastPcName);
                    }
                    break;
                case BlePairingSession.Action.PAIRED:
                    completeAuthentication(connectionId, instanceId, action.token, true);
                    break;
                case BlePairingSession.Action.TRUSTED:
                    completeAuthentication(connectionId, instanceId, null, false);
                    break;
                case BlePairingSession.Action.FAILED:
                default:
                    failHandshake(connectionId, action.reason);
                    break;
            }
        } catch (Exception error) {
            Log.e(TAG, "handshake message failed", error);
            failHandshake(connectionId, "handshake_failed");
        }
    }

    private void completeAuthentication(
            long connectionId, String instanceId, byte[] newToken, boolean paired) {
        try {
            if (paired && newToken != null) {
                credentials.saveToken(instanceId, currentPcName(), newToken);
            }
            credentials.setSelectedInstanceId(instanceId);
            connected.set(true);
            mainHandler.removeCallbacks(handshakeWatchdog);
            startKeepAlive();
            lastPcName = currentPcName();
            listener.onState(connectionId, "已连接", true, lastPcName);
            Log.i(TAG, "authenticated instanceId=" + instanceId + " paired=" + paired);
        } catch (Exception error) {
            Log.e(TAG, "save credentials failed", error);
        }
    }

    private void failHandshake(long connectionId, String reason) {
        Log.w(TAG, "handshake failed reason=" + reason);
        String instanceId;
        synchronized (handshakeLock) {
            instanceId = pairingSession == null ? "" : pairingSession.instanceId();
        }
        if ("credential_rejected".equals(reason) && !instanceId.isEmpty()) {
            credentials.removeToken(instanceId);
            listener.onCredentialRejected(connectionId, instanceId);
        }
        connected.set(false);
        listener.onState(connectionId, handshakeFailureMessage(reason), false, lastPcName);
        peripheral.stop();
        // 断开后自动恢复广播，PC 侧重新扫描即可重试。
        if (active.get()) {
            writer.execute(() -> {
                if (active.get()) peripheral.start();
            });
        }
    }

    private String currentPcName() {
        synchronized (handshakeLock) {
            return pairingSession == null ? lastPcName : pairingSession.pcName();
        }
    }

    private static String handshakeFailureMessage(String reason) {
        if ("credential_rejected".equals(reason)) return "配对信息已更新，正在重新验证";
        if ("pairing_rejected".equals(reason)) return "电脑拒绝了连接请求";
        if ("approval_busy".equals(reason)) return "另一台手机正在等待电脑确认";
        if ("instance_mismatch".equals(reason)) return "连接的 Vokie 身份不匹配";
        if ("credential_missing".equals(reason)) return "配对信息已失效，请重新连接";
        return "连接验证失败，请重试";
    }
}
