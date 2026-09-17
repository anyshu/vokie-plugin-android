package com.vokie.phone;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 手机侧 BLE GATT Peripheral：广播 Vokie Phone 服务，接受 PC（BLE Central）
 * 的连接，并把 PC 的 status 写入和 CCCD 订阅事件交给 BlePhoneTransport 处理。
 *
 * 特征方向：
 * - control/audio：手机 notify → PC（音频沿用 0x5041 分帧，控制走信封分片）
 * - status：PC write → 手机（v2 认证/状态消息，走信封分片，支持 long write）
 * - config：PC read（设备能力声明，codec=adpcm）
 */
final class VokieBlePeripheral {
    interface Listener {
        void onState(String state, boolean advertising);
        void onCentralConnected(BluetoothDevice central);
        void onCentralDisconnected(BluetoothDevice central);
        /** status 特征写入的一个信封分片（可能是一次 long write 的片段）。 */
        void onStatusFragment(byte[] value);
        /** control/audio 特征的 CCCD 订阅状态变化。 */
        void onSubscriptionChanged(UUID characteristic, boolean subscribed);
    }

    static final UUID SERVICE_UUID = UUID.fromString("7b5a1000-766f-6b69-652d-70686f6e6531");
    static final UUID CONTROL_UUID = UUID.fromString("7b5a1001-766f-6b69-652d-70686f6e6531");
    static final UUID AUDIO_UUID = UUID.fromString("7b5a1002-766f-6b69-652d-70686f6e6531");
    static final UUID STATUS_UUID = UUID.fromString("7b5a1003-766f-6b69-652d-70686f6e6531");
    static final UUID CONFIG_UUID = UUID.fromString("7b5a1004-766f-6b69-652d-70686f6e6531");
    private static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    // 部分 ROM 会在数分钟后静默停止 legacy 广播（无回调），且 Android 广播地址
    // （RPA）会周期轮换；未连接时定时重启广播作为兜底（90s，覆盖 2 分钟内被掐的情况）。
    private static final long RE_ADVERTISE_INTERVAL_MS = 90_000;

    private final Context context;
    private final Listener listener;
    private final Handler advertiseHandler = new Handler(Looper.getMainLooper());
    private final Runnable reAdvertiseRunnable = new Runnable() {
        @Override
        public void run() {
            // 部分 ROM 静默停止广播后，仅重启广播会留下“可被发现但不可连接”
            // 的坏状态（栈内 AdvertiseManager 有 DeadObjectException 先例）；
            // 看门狗直接完整重建 GATT Server + 广播，回到已验证可连接的初始态。
            if (central == null && server != null) {
                Log.i("VokieBlePeripheral", "BLE watchdog: restarting server");
                stop();
                advertiseHandler.postDelayed(() -> {
                    if (server == null) start();
                }, 250);
            }
            advertiseHandler.postDelayed(this, RE_ADVERTISE_INTERVAL_MS);
        }
    };

    /**
     * legacy 可连接广播被 central 连接消费后，多数 ROM 不会自动恢复广播；
     * 断开（含握手看门狗驱逐）后尽快重建 Server + 广播，让 PC 重连不用
     * 等 90s 兜底看门狗。与看门狗同一套已验证的重建路径；delay 窗口内
     * 若已有新 central 接入则跳过，避免打断正常连接。
     */
    private void restartServerSoon(long delayMs) {
        advertiseHandler.postDelayed(() -> {
            if (central == null && server != null) {
                Log.i("VokieBlePeripheral", "BLE restart after central disconnect");
                stop();
                advertiseHandler.postDelayed(() -> {
                    if (server == null && central == null) start();
                }, 250);
            }
        }, delayMs);
    }

    private BluetoothGattServer server;
    private BluetoothLeAdvertiser advertiser;
    private BluetoothDevice central;
    private BluetoothGattCharacteristic control;
    private BluetoothGattCharacteristic audio;
    private int mtu = 23;
    private boolean serviceReady;
    private boolean advertisingPending;
    private final ByteArrayOutputStream preparedStatus = new ByteArrayOutputStream();
    private final ConcurrentHashMap<UUID, Boolean> subscriptions = new ConcurrentHashMap<>();

    VokieBlePeripheral(Context context, Listener listener) {
        this.context = context;
        this.listener = listener;
    }

    @SuppressLint("MissingPermission")
    boolean start() {
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            listener.onState("请先打开蓝牙", false);
            return false;
        }
        if (!adapter.isMultipleAdvertisementSupported() || adapter.getBluetoothLeAdvertiser() == null) {
            listener.onState("当前运行环境不支持 BLE 外围设备", false);
            return false;
        }
        if (server == null) {
            server = manager.openGattServer(context, callback);
            if (server == null) {
                listener.onState("无法启动 GATT Server", false);
                return false;
            }
            BluetoothGattService service = new BluetoothGattService(
                    SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY);
            control = notifying(CONTROL_UUID);
            audio = notifying(AUDIO_UUID);
            BluetoothGattCharacteristic status = new BluetoothGattCharacteristic(
                    STATUS_UUID,
                    BluetoothGattCharacteristic.PROPERTY_WRITE,
                    BluetoothGattCharacteristic.PERMISSION_WRITE);
            BluetoothGattCharacteristic config = new BluetoothGattCharacteristic(
                    CONFIG_UUID,
                    BluetoothGattCharacteristic.PROPERTY_READ,
                    BluetoothGattCharacteristic.PERMISSION_READ);
            config.setValue(PhoneProtocol.config(
                    detectPlatform(), "adpcm", BuildConfig.VERSION_NAME));
            service.addCharacteristic(control);
            service.addCharacteristic(audio);
            service.addCharacteristic(status);
            service.addCharacteristic(config);
            serviceReady = false;
            advertisingPending = true;
            server.addService(service);
        }
        if (advertiser == null && serviceReady) {
            advertiser = adapter.getBluetoothLeAdvertiser();
            startAdvertising(adapter);
            advertiseHandler.removeCallbacks(reAdvertiseRunnable);
            advertiseHandler.postDelayed(reAdvertiseRunnable, RE_ADVERTISE_INTERVAL_MS);
        } else if (advertiser == null) {
            // addService is asynchronous. The callback starts advertising after
            // the vendor GATT stack has committed the database.
            advertisingPending = true;
        }
        listener.onState("等待电脑连接", true);
        return true;
    }

    @SuppressLint("MissingPermission")
    private void startAdvertising(BluetoothAdapter adapter) {
        AdvertiseSettings settings = new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setConnectable(true)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .build();
        // Web Bluetooth 的 service 过滤在部分 macOS/Windows 栈只检查主广播包。
        // OPPO 部分 ROM 对 scan response 的组合不稳定；128 位 UUID 已接近
        // legacy 广播上限，所以主包只放服务 UUID，确保不会触发 DATA_TOO_LARGE。
        // 设备名称由 GATT/系统缓存补全，PC 侧没有名称时使用默认标签。
        AdvertiseData data = new AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .addServiceUuid(new ParcelUuid(SERVICE_UUID))
                .build();
        adapter.setName("Vokie Phone");
        advertiser.startAdvertising(settings, data, null, advertiseCallback);
    }

    @SuppressLint("MissingPermission")
    void stop() {
        advertiseHandler.removeCallbacks(reAdvertiseRunnable);
        if (advertiser != null) advertiser.stopAdvertising(advertiseCallback);
        advertiser = null;
        serviceReady = false;
        advertisingPending = false;
        synchronized (notifyLock) {
            notifyQueue.clear();
            notifyInFlight = false;
        }
        notifyHandler.removeCallbacks(notifyStallFallback);
        if (central != null && server != null) {
            try {
                server.cancelConnection(central);
            } catch (RuntimeException error) {
                Log.w("VokieBlePeripheral", "cancelConnection failed", error);
            }
        }
        if (server != null) server.close();
        server = null;
        central = null;
        mtu = 23;
        subscriptions.clear();
        synchronized (preparedStatus) {
            preparedStatus.reset();
        }
    }

    boolean isConnected() {
        return central != null;
    }

    /**
     * 主动断开当前 central（握手看门狗驱逐未认证链路用）。
     * 断开回调仍走 onConnectionStateChange 的正常路径。
     */
    @SuppressLint("MissingPermission")
    void evictCentral() {
        synchronized (this) {
            if (central == null || server == null) return;
            try {
                server.cancelConnection(central);
            } catch (RuntimeException error) {
                Log.w("VokieBlePeripheral", "evict cancelConnection failed", error);
            }
        }
    }

    boolean isAdvertising() {
        return advertiser != null;
    }

    /** 单个 GATT 通知可携带的最大字节数。 */
    int maxNotificationBytes() {
        return Math.max(20, mtu - 3);
    }

    @SuppressLint("MissingPermission")
    boolean sendControl(byte[] value) {
        return enqueueNotify(CONTROL_UUID, control, value);
    }

    @SuppressLint("MissingPermission")
    boolean sendAudio(byte[] value) {
        return enqueueNotify(AUDIO_UUID, audio, value);
    }

    /**
     * 回调驱动的通知发送管线（API 33+）。
     *
     * notifyCharacteristicChanged 只表示“进入本地队列”，控制器 TX 队列
     * 满时会静默丢包（真机复现：松手时尾帧 + ptt_up 100% 丢失）。
     * 这里串行化所有通知：发出一条后等 onNotificationSent 确认再发
     * 下一条；无确认的栈由 20ms 兜底定时器推进，等价于旧节流。
     */
    private static final class PendingNotify {
        final UUID uuid;
        final BluetoothGattCharacteristic characteristic;
        final byte[] value;

        PendingNotify(UUID uuid, BluetoothGattCharacteristic characteristic, byte[] value) {
            this.uuid = uuid;
            this.characteristic = characteristic;
            this.value = value;
        }
    }

    private static final int NOTIFY_QUEUE_LIMIT = 128;
    private static final long NOTIFY_STALL_MS = 20;
    private final Object notifyLock = new Object();
    private final ArrayDeque<PendingNotify> notifyQueue = new ArrayDeque<>();
    private boolean notifyInFlight = false;
    private long droppedNotifies = 0;
    private final Handler notifyHandler = new Handler(Looper.getMainLooper());
    private final Runnable notifyStallFallback = new Runnable() {
        @Override
        public void run() {
            drainNotifyQueue("stall");
        }
    };

    private boolean enqueueNotify(
            UUID uuid, BluetoothGattCharacteristic characteristic, byte[] value) {
        if (characteristic == null) return false;
        if (!Boolean.TRUE.equals(subscriptions.get(uuid))) {
            Log.w("VokieBlePeripheral", "notify skipped, CCCD not subscribed uuid=" + uuid);
            return false;
        }
        boolean accepted = false;
        synchronized (notifyLock) {
            if (server != null && central != null) {
                while (notifyQueue.size() >= NOTIFY_QUEUE_LIMIT) {
                    notifyQueue.pollFirst();
                    droppedNotifies += 1;
                }
                notifyQueue.addLast(new PendingNotify(uuid, characteristic, value));
                accepted = true;
            }
        }
        if (droppedNotifies > 0) {
            Log.w("VokieBlePeripheral", "notify queue overflow, dropped total=" + droppedNotifies);
        }
        if (accepted) drainNotifyQueue("enqueue");
        return accepted;
    }

    private void drainNotifyQueue(String reason) {
        PendingNotify next;
        BluetoothGattServer serverRef;
        BluetoothDevice centralRef;
        synchronized (notifyLock) {
            if (notifyInFlight || notifyQueue.isEmpty()) return;
            serverRef = server;
            centralRef = central;
            if (serverRef == null || centralRef == null) {
                notifyQueue.clear();
                return;
            }
            next = notifyQueue.pollFirst();
            notifyInFlight = true;
        }
        notifyHandler.removeCallbacks(notifyStallFallback);
        boolean queuedOk;
        if (Build.VERSION.SDK_INT >= 33) {
            queuedOk = serverRef.notifyCharacteristicChanged(
                    centralRef, next.characteristic, false, next.value)
                    == BluetoothGatt.GATT_SUCCESS;
        } else {
            next.characteristic.setValue(next.value);
            queuedOk = serverRef.notifyCharacteristicChanged(
                    centralRef, next.characteristic, false);
        }
        if (!queuedOk) {
            droppedNotifies += 1;
            Log.w("VokieBlePeripheral",
                    "notify rejected reason=" + reason + " uuid=" + next.uuid
                            + " bytes=" + next.value.length
                            + " totalDropped=" + droppedNotifies);
            synchronized (notifyLock) {
                notifyInFlight = false;
            }
            drainNotifyQueue("after-reject");
            return;
        }
        notifyHandler.postDelayed(notifyStallFallback, NOTIFY_STALL_MS);
    }

    private BluetoothGattCharacteristic notifying(UUID uuid) {
        BluetoothGattCharacteristic characteristic = new BluetoothGattCharacteristic(
                uuid,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ);
        BluetoothGattDescriptor descriptor = new BluetoothGattDescriptor(
                CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE);
        characteristic.addDescriptor(descriptor);
        return characteristic;
    }

    private final AdvertiseCallback advertiseCallback = new AdvertiseCallback() {
        @Override
        public void onStartSuccess(AdvertiseSettings settingsInEffect) {
            Log.i("VokieBlePeripheral", "BLE advertising started");
        }

        @Override
        public void onStartFailure(int errorCode) {
            advertiser = null;
            Log.e("VokieBlePeripheral", "BLE advertising failed error=" + errorCode);
            listener.onState("蓝牙广播启动失败：" + errorCode, false);
        }
    };

    private final BluetoothGattServerCallback callback = new BluetoothGattServerCallback() {
        @Override
        @SuppressLint("MissingPermission")
        public void onConnectionStateChange(BluetoothDevice device, int status, int newState) {
            BluetoothDevice previous;
            if (newState == BluetoothGatt.STATE_CONNECTED) {
                synchronized (VokieBlePeripheral.this) {
                    if (central != null && !central.equals(device)) {
                        // 只接受一个 central：新连接顶替旧连接。
                        try {
                            server.cancelConnection(central);
                        } catch (RuntimeException ignored) {
                        }
                    }
                    previous = central;
                    central = device;
                    mtu = 23;
                    subscriptions.clear();
                }
                synchronized (preparedStatus) {
                    preparedStatus.reset();
                }
                if (previous != null && !previous.equals(device)) {
                    listener.onCentralDisconnected(previous);
                }
                listener.onCentralConnected(device);
            } else if (central != null && central.equals(device)) {
                synchronized (VokieBlePeripheral.this) {
                    central = null;
                    mtu = 23;
                    subscriptions.clear();
                }
                synchronized (notifyLock) {
                    notifyQueue.clear();
                    notifyInFlight = false;
                }
                notifyHandler.removeCallbacks(notifyStallFallback);
                synchronized (preparedStatus) {
                    preparedStatus.reset();
                }
                listener.onCentralDisconnected(device);
                listener.onState("等待电脑连接", advertiser != null);
                // 广播已被连接消费且不会自动恢复：尽快重建，让 PC 能立即重连
                // （否则要等 90s 兜底看门狗）。
                restartServerSoon(1_000);
            }
        }

        @Override
        public void onServiceAdded(int status, BluetoothGattService service) {
            if (!SERVICE_UUID.equals(service.getUuid())) return;
            if (status != BluetoothGatt.GATT_SUCCESS) {
                advertisingPending = false;
                Log.e("VokieBlePeripheral", "GATT service add failed status=" + status);
                listener.onState("无法注册 BLE 服务：" + status, false);
                return;
            }
            serviceReady = true;
            if (!advertisingPending || advertiser != null) return;
            BluetoothManager manager = context.getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
            BluetoothLeAdvertiser nextAdvertiser = adapter == null
                    ? null : adapter.getBluetoothLeAdvertiser();
            if (nextAdvertiser == null) {
                Log.e("VokieBlePeripheral", "BLE advertiser unavailable after GATT service add");
                listener.onState("当前运行环境不支持 BLE 广播", false);
                return;
            }
            advertiser = nextAdvertiser;
            advertisingPending = false;
            startAdvertising(adapter);
            advertiseHandler.removeCallbacks(reAdvertiseRunnable);
            advertiseHandler.postDelayed(reAdvertiseRunnable, RE_ADVERTISE_INTERVAL_MS);
        }

        @Override
        public void onMtuChanged(BluetoothDevice device, int value) {
            synchronized (VokieBlePeripheral.this) {
                if (central != null && central.equals(device)) {
                    mtu = Math.max(23, Math.min(517, value));
                    listener.onState("电脑已连接 · MTU " + mtu, true);
                }
            }
        }

        @Override
        public void onNotificationSent(BluetoothDevice device, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w("VokieBlePeripheral", "notification sent status=" + status);
            }
            notifyHandler.removeCallbacks(notifyStallFallback);
            synchronized (notifyLock) {
                notifyInFlight = false;
            }
            drainNotifyQueue("sent");
        }

        @Override
        @SuppressLint("MissingPermission")
        public void onCharacteristicReadRequest(
                BluetoothDevice device,
                int requestId,
                int offset,
                BluetoothGattCharacteristic characteristic
        ) {
            byte[] value = characteristic.getValue();
            if (value == null || offset > value.length) {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null);
                return;
            }
            byte[] slice = new byte[value.length - offset];
            System.arraycopy(value, offset, slice, 0, slice.length);
            server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice);
        }

        @Override
        @SuppressLint("MissingPermission")
        public void onCharacteristicWriteRequest(
                BluetoothDevice device,
                int requestId,
                BluetoothGattCharacteristic characteristic,
                boolean preparedWrite,
                boolean responseNeeded,
                int offset,
                byte[] value
        ) {
            if (!STATUS_UUID.equals(characteristic.getUuid())) {
                // 未预期的写入一律应答，但不处理。
                if (responseNeeded) {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
                }
                return;
            }
            if (central != null && !central.equals(device)) {
                if (responseNeeded) {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null);
                }
                return;
            }
            if (preparedWrite) {
                // Long write 的 prepared 片段：累积，等 execute 时一次性上抛。
                synchronized (preparedStatus) {
                    preparedStatus.write(value, offset, value.length);
                }
                if (responseNeeded) {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
                }
                return;
            }
            if (responseNeeded) {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
            }
            if (offset == 0) {
                listener.onStatusFragment(value);
            } else {
                synchronized (preparedStatus) {
                    preparedStatus.write(value, offset, value.length);
                }
            }
        }

        @Override
        @SuppressLint("MissingPermission")
        public void onExecuteWrite(BluetoothDevice device, int requestId, boolean execute) {
            if (execute) {
                byte[] assembled;
                synchronized (preparedStatus) {
                    assembled = preparedStatus.toByteArray();
                    preparedStatus.reset();
                }
                if (assembled.length > 0) {
                    listener.onStatusFragment(assembled);
                }
            } else {
                synchronized (preparedStatus) {
                    preparedStatus.reset();
                }
            }
            server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null);
        }

        @Override
        @SuppressLint("MissingPermission")
        public void onDescriptorWriteRequest(
                BluetoothDevice device,
                int requestId,
                BluetoothGattDescriptor descriptor,
                boolean preparedWrite,
                boolean responseNeeded,
                int offset,
                byte[] value
        ) {
            descriptor.setValue(value);
            if (responseNeeded) {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
            }
            if (CCCD_UUID.equals(descriptor.getUuid()) && descriptor.getCharacteristic() != null) {
                UUID characteristicUuid = descriptor.getCharacteristic().getUuid();
                boolean subscribed = value != null && value.length > 0 &&
                        (value[0] & 0x03) != 0;
                subscriptions.put(characteristicUuid, subscribed);
                listener.onSubscriptionChanged(characteristicUuid, subscribed);
            }
        }
    };

    private static String detectPlatform() {
        String text = (Build.MANUFACTURER + " " + Build.DISPLAY + " " + Build.VERSION.INCREMENTAL)
                .toLowerCase();
        return text.contains("harmony") || text.contains("hongmeng") ? "harmonyos" : "android";
    }
}
