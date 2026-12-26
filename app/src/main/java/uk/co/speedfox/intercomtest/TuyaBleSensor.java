package uk.co.speedfox.intercomtest;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.Settings;
import android.util.Log;

import androidx.core.content.ContextCompat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Локальный BLE-клиент Tuya (протокол v3 и канал FD50) для датчика TH05.
 *
 * Ключи (uuid, local_key, sec_key, device_id) берутся только из настроек
 * приложения. Логин-ключ: MD5(local_key + sec_key) для нового формата или
 * MD5(local_key[:6]) для старого. После DEVICE_INFO и PAIR клиент запрашивает
 * статус и разбирает входящие DP, не требуя облака Tuya.
 */
public final class TuyaBleSensor {

    private static final String TAG = "TuyaBleSensor";

    // Коды функций Tuya BLE.
    private static final int CODE_DEVICE_INFO = 0x0000;
    private static final int CODE_PAIR = 0x0001;
    private static final int CODE_DEVICE_STATUS = 0x0003;
    private static final int CODE_RECEIVE_DP = 0x8001;
    private static final int CODE_RECEIVE_TIME_DP = 0x8003;
    private static final int CODE_RECEIVE_SIGN_DP = 0x8004;
    private static final int CODE_RECEIVE_SIGN_TIME_DP = 0x8005;
    private static final int CODE_RECEIVE_DP_V4 = 0x8006;
    private static final int CODE_RECEIVE_TIME_DP_V4 = 0x8007;
    private static final int CODE_RECEIVE_TIME1_REQ = 0x8011;
    private static final int CODE_RECEIVE_TIME2_REQ = 0x8012;

    private static final UUID UUID_WRITE_FD50 = UUID.fromString("00000001-0000-1001-8001-00805f9b07d0");
    private static final UUID UUID_NOTIFY_FD50 = UUID.fromString("00000002-0000-1001-8001-00805f9b07d0");
    private static final UUID UUID_WRITE_LEGACY = UUID.fromString("00002b11-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_NOTIFY_LEGACY = UUID.fromString("00002b10-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private static final long POLL_INTERVAL_MS = 10_000;

    private static final int PHASE_IDLE = 0;
    private static final int PHASE_SCANNING = 1;
    private static final int PHASE_CONNECTING = 2;
    private static final int PHASE_DISCOVERING = 3;
    private static final int PHASE_ENABLING_NOTIFY = 4;
    private static final int PHASE_DEVICE_INFO = 5;
    private static final int PHASE_PAIR = 6;
    private static final int PHASE_READY = 7;

    private final Context context;
    private final SensorState state;
    private final String mac;
    private final String uuid;
    private final String deviceId;
    private final String localKey;
    private final String secKey;
    private final String productId;

    // Ключевой материал (не логируется).
    private final byte[] keyMaterial;
    private final byte[] localKey6;
    private final byte[] loginKey;
    private final byte[] classicLoginKey;
    private final int loginFlag;
    private final int sessionFlag;

    private final SecureRandom random = new SecureRandom();

    private volatile boolean running;
    private HandlerThread bleThread;
    private Handler handler;

    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic writeChar;
    private BluetoothGattCharacteristic notifyChar;
    private UUID notifyUuid;
    private boolean fd50;
    private int mtu = 23;
    private int writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
    private int phase = PHASE_IDLE;
    private int deviceProtocolVersion = 2;

    // Нумерация пакетов и ожидание ответа handshake.
    private int nextSeq = 1;
    private int pendingResponseTo = -1;
    private int pendingCode = -1;
    private byte[] sessionKey;
    private byte[] authKey;
    private boolean paired;

    // Сборка уведомлений из фрагментов.
    private final ByteArrayOutputStream inputBuffer = new ByteArrayOutputStream();
    private int inputExpectedLength = -1;
    private int inputExpectedPacket = 0;
    private byte[] lastNotify;

    // Очередь GATT-записей (Android не допускает параллельные операции).
    private final ArrayDeque<byte[]> writeQueue = new ArrayDeque<>();
    private boolean writeInFlight;
    private int writeRetries;
    private Runnable writeTimeoutRunnable;

    private Runnable timeoutRunnable;
    private BluetoothDevice pendingDevice;

    // Попытки handshake DEVICE_INFO: 0 — классические ключи (TH05), 1 — new-security.
    private int diVariant = 0;
    private static final int DI_VARIANTS = 2;
    private boolean diClassic;

    // Активная схема ключей для текущей попытки DEVICE_INFO.
    private byte[] activeKeyMaterial;
    private byte[] activeLoginKey;
    private int activeLoginFlag;
    private int activeSessionFlag;

    public TuyaBleSensor(Context context, AppConfig config, SensorState state) {
        this.context = context.getApplicationContext();
        this.state = state;
        this.mac = normalizeMac(config.tuyaMac());
        this.uuid = config.tuyaUuid();
        this.deviceId = config.tuyaDeviceId();
        this.localKey = config.tuyaLocalKey();
        this.secKey = config.tuyaSecKey();
        this.productId = config.tuyaProductId();

        int prefixLen = Math.min(6, localKey.length());
        this.localKey6 = localKey.substring(0, prefixLen).getBytes(StandardCharsets.UTF_8);
        if (!secKey.isEmpty()) {
            // Новый формат Tuya: MD5(local_key + sec_key), флаги 14/15.
            this.keyMaterial = (localKey + secKey).getBytes(StandardCharsets.UTF_8);
            this.loginFlag = 14;
            this.sessionFlag = 15;
        } else {
            this.keyMaterial = localKey6;
            this.loginFlag = 4;
            this.sessionFlag = 5;
        }
        this.loginKey = md5(keyMaterial);
        this.classicLoginKey = md5(localKey6);
        this.activeKeyMaterial = this.keyMaterial;
        this.activeLoginKey = this.loginKey;
        this.activeLoginFlag = this.loginFlag;
        this.activeSessionFlag = this.sessionFlag;
    }

    public void start() {
        if (running) {
            return;
        }
        if (mac.isEmpty() || uuid.isEmpty() || deviceId.isEmpty() || localKey.isEmpty()) {
            state.setStatus("Датчик: заполните настройки");
            return;
        }
        if (!BluetoothAdapter.checkBluetoothAddress(mac)) {
            state.setStatus("Датчик: неверный MAC-адрес");
            return;
        }
        running = true;
        bleThread = new HandlerThread("tuya-ble");
        bleThread.start();
        handler = new Handler(bleThread.getLooper());
        post(startRunnable);
    }

    public void stop() {
        if (!running) {
            return;
        }
        running = false;
        final Handler h = handler;
        final HandlerThread t = bleThread;
        if (h != null) {
            h.removeCallbacksAndMessages(null);
            h.post(new Runnable() {
                @Override
                public void run() {
                    stopScanInternal();
                    closeGattInternal();
                }
            });
        }
        if (t != null) {
            t.quitSafely();
        }
    }

    private boolean post(Runnable r) {
        Handler h = handler;
        if (!running || h == null) {
            return false;
        }
        return h.post(r);
    }

    private void postDelayed(Runnable r, long delayMs) {
        Handler h = handler;
        if (!running || h == null) {
            return;
        }
        h.removeCallbacks(r);
        h.postDelayed(r, delayMs);
    }

    private final Runnable startRunnable = new Runnable() {
        @Override
        public void run() {
            begin();
        }
    };

    private final Runnable connectRunnable = new Runnable() {
        @Override
        public void run() {
            connectPending();
        }
    };

    private final Runnable scanTimeoutRunnable = new Runnable() {
        @Override
        public void run() {
            if (!running || phase != PHASE_SCANNING) {
                return;
            }
            stopScanInternal();
            state.setStatus("Датчик не найден, ищу снова…");
            scheduleStart(500);
        }
    };

    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            if (phase == PHASE_READY && paired && gatt != null) {
                sendStatusRequest();
            }
            Handler h = handler;
            if (running && h != null) {
                h.postDelayed(this, POLL_INTERVAL_MS);
            }
        }
    };

    // ==== Поиск и подключение ===========================================

    private void scheduleStart(long delayMs) {
        Handler h = handler;
        if (!running || h == null) {
            return;
        }
        h.removeCallbacks(startRunnable);
        h.removeCallbacks(scanTimeoutRunnable);
        h.removeCallbacks(connectRunnable);
        h.postDelayed(startRunnable, delayMs);
    }

    private void begin() {
        if (!running) {
            return;
        }
        if (!hasBlePermission()) {
            state.setStatus("Нужно разрешение Bluetooth/геолокации");
            scheduleStart(3000);
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && !isLocationEnabled()) {
            state.setStatus("Включите геолокацию для поиска BLE");
            scheduleStart(3000);
            return;
        }
        adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) {
            state.setStatus("Bluetooth не поддерживается");
            scheduleStart(30_000);
            return;
        }
        if (!adapter.isEnabled()) {
            state.setStatus("Включите Bluetooth");
            scheduleStart(3000);
            return;
        }
        if (gatt != null) {
            closeGattInternal();
        }
        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) {
            state.setStatus("BLE-сканер недоступен");
            scheduleStart(3000);
            return;
        }
        phase = PHASE_SCANNING;
        state.setStatus("Поиск датчика…");
        try {
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .setReportDelay(0)
                    .build();
            stopScanInternal();
            scanner.startScan(null, settings, scanCallback);
            Handler h = handler;
            if (h != null) {
                h.removeCallbacks(scanTimeoutRunnable);
                h.postDelayed(scanTimeoutRunnable, 12_000);
            }
            Log.d(TAG, "Сканирование BLE запущено (" + mac + ")");
        } catch (SecurityException e) {
            Log.w(TAG, "Нет разрешения на BLE-сканирование", e);
            state.setStatus("Нужно разрешение Bluetooth/геолокации");
            scheduleStart(3000);
        } catch (RuntimeException e) {
            Log.w(TAG, "Не удалось запустить BLE-сканирование", e);
            state.setStatus("Ошибка BLE-сканирования");
            scheduleStart(3000);
        }
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            if (result == null || result.getDevice() == null) {
                return;
            }
            final BluetoothDevice device = result.getDevice();
            final String address = device.getAddress();
            final int rssi = result.getRssi();
            post(new Runnable() {
                @Override
                public void run() {
                    handleScanResult(device, address, rssi);
                }
            });
        }

        @Override
        public void onBatchScanResults(List<ScanResult> results) {
            if (results == null) {
                return;
            }
            for (ScanResult result : results) {
                onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, result);
            }
        }

        @Override
        public void onScanFailed(final int errorCode) {
            post(new Runnable() {
                @Override
                public void run() {
                    Log.w(TAG, "Ошибка BLE-сканирования: " + errorCode);
                    if (!running || phase != PHASE_SCANNING) {
                        return;
                    }
                    stopScanInternal();
                    state.setStatus("Ошибка BLE-поиска: " + errorCode);
                    scheduleStart(3000);
                }
            });
        }
    };

    private void handleScanResult(BluetoothDevice device, String address, int rssi) {
        if (!running || phase != PHASE_SCANNING) {
            return;
        }
        if (address == null || !address.equalsIgnoreCase(mac)) {
            return;
        }
        Log.i(TAG, "Датчик найден: " + address + ", RSSI=" + rssi);
        Handler h = handler;
        if (h != null) {
            h.removeCallbacks(scanTimeoutRunnable);
            h.removeCallbacks(startRunnable);
        }
        stopScanInternal();
        pendingDevice = device;
        phase = PHASE_CONNECTING;
        state.setStatus("Подключение к датчику…");
        if (h != null) {
            h.removeCallbacks(connectRunnable);
            h.postDelayed(connectRunnable, 300);
        }
    }

    private void connectPending() {
        if (!running || phase != PHASE_CONNECTING) {
            return;
        }
        BluetoothDevice device = pendingDevice;
        pendingDevice = null;
        if (device == null) {
            scheduleStart(1000);
            return;
        }
        if (gatt != null) {
            closeGattInternal();
        }
        resetSessionState();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                gatt = device.connectGatt(context, false, gattCallback,
                        BluetoothDevice.TRANSPORT_LE);
            } else {
                gatt = device.connectGatt(context, false, gattCallback);
            }
        } catch (SecurityException e) {
            Log.w(TAG, "Нет разрешения на подключение BLE", e);
            gatt = null;
            state.setStatus("Нужно разрешение Bluetooth/геолокации");
            scheduleStart(3000);
            return;
        } catch (RuntimeException e) {
            Log.w(TAG, "Ошибка connectGatt", e);
            gatt = null;
            state.setStatus("Ошибка подключения BLE");
            scheduleStart(3000);
            return;
        }
        if (gatt == null) {
            state.setStatus("Не удалось подключиться к датчику");
            scheduleStart(2000);
            return;
        }
        armTimeout(15_000, new Runnable() {
            @Override
            public void run() {
                Log.w(TAG, "Таймаут подключения к датчику");
                state.setStatus("Таймаут подключения к датчику");
                reconnect(1500);
            }
        });
    }

    private void resetSessionState() {
        nextSeq = 1;
        pendingResponseTo = -1;
        pendingCode = -1;
        sessionKey = null;
        authKey = null;
        paired = false;
        deviceProtocolVersion = 2;
        diVariant = 0;
        mtu = 23;
        lastNotify = null;
        writeQueue.clear();
        writeInFlight = false;
        writeRetries = 0;
        resetInput();
    }

    // ==== GATT-колбэки ==================================================

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(final BluetoothGatt g, final int status, final int newState) {
            post(new Runnable() {
                @Override
                public void run() {
                    handleConnectionStateChange(g, status, newState);
                }
            });
        }

        @Override
        public void onMtuChanged(final BluetoothGatt g, final int newMtu, final int status) {
            post(new Runnable() {
                @Override
                public void run() {
                    handleMtuChanged(g, newMtu, status);
                }
            });
        }

        @Override
        public void onServicesDiscovered(final BluetoothGatt g, final int status) {
            post(new Runnable() {
                @Override
                public void run() {
                    handleServicesDiscovered(g, status);
                }
            });
        }

        @Override
        public void onDescriptorWrite(final BluetoothGatt g, final BluetoothGattDescriptor d, final int status) {
            final UUID charUuid = d != null && d.getCharacteristic() != null
                    ? d.getCharacteristic().getUuid() : null;
            post(new Runnable() {
                @Override
                public void run() {
                    handleDescriptorWrite(g, charUuid, status);
                }
            });
        }

        @Override
        public void onCharacteristicWrite(final BluetoothGatt g, final BluetoothGattCharacteristic c, final int status) {
            post(new Runnable() {
                @Override
                public void run() {
                    handleCharacteristicWrite(g, status);
                }
            });
        }

        @Override
        public void onCharacteristicChanged(final BluetoothGatt g, final BluetoothGattCharacteristic c) {
            final byte[] value = c != null && c.getValue() != null ? c.getValue().clone() : null;
            final UUID charUuid = c != null ? c.getUuid() : null;
            post(new Runnable() {
                @Override
                public void run() {
                    handleNotification(g, charUuid, value);
                }
            });
        }

        @Override
        public void onCharacteristicChanged(final BluetoothGatt g, final BluetoothGattCharacteristic c, final byte[] value) {
            final byte[] copy = value != null ? value.clone() : null;
            final UUID charUuid = c != null ? c.getUuid() : null;
            post(new Runnable() {
                @Override
                public void run() {
                    handleNotification(g, charUuid, copy);
                }
            });
        }
    };

    private void handleConnectionStateChange(BluetoothGatt g, int status, int newState) {
        if (g != gatt || !running) {
            return;
        }
        if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
            Log.i(TAG, "GATT подключён");
            cancelTimeout();
            phase = PHASE_DISCOVERING;
            state.setStatus("Связь установлена, настройка MTU…");
            boolean requested;
            try {
                requested = g.requestMtu(246);
            } catch (RuntimeException e) {
                requested = false;
            }
            if (requested) {
                armTimeout(3000, new Runnable() {
                    @Override
                    public void run() {
                        Log.w(TAG, "Нет ответа на запрос MTU — продолжаю с 23");
                        if (running && gatt == g) {
                            mtu = 23;
                            discoverServices(g);
                        }
                    }
                });
            } else {
                mtu = 23;
                discoverServices(g);
            }
            return;
        }
        if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
            Log.w(TAG, "GATT отключён: status=" + status + " state=" + newState);
            if (status == BluetoothGatt.GATT_SUCCESS) {
                state.setStatus("Датчик отключился, переподключение…");
            } else {
                state.setStatus("Ошибка BLE (" + status + "), переподключение…");
            }
            reconnect(2000);
        }
    }

    private void handleMtuChanged(BluetoothGatt g, int newMtu, int status) {
        if (g != gatt || !running || phase != PHASE_DISCOVERING) {
            return;
        }
        cancelTimeout();
        if (status == BluetoothGatt.GATT_SUCCESS && newMtu >= 23) {
            mtu = newMtu;
        } else {
            mtu = 23;
        }
        Log.i(TAG, "MTU=" + mtu + " (status=" + status + ")");
        discoverServices(g);
    }

    private void discoverServices(final BluetoothGatt g) {
        if (!running || g != gatt) {
            return;
        }
        phase = PHASE_DISCOVERING;
        boolean started;
        try {
            started = g.discoverServices();
        } catch (RuntimeException e) {
            started = false;
        }
        if (!started) {
            state.setStatus("Не удалось запустить поиск сервисов BLE");
            reconnect(2000);
            return;
        }
        armTimeout(8000, new Runnable() {
            @Override
            public void run() {
                Log.w(TAG, "Таймаут поиска сервисов BLE");
                state.setStatus("Таймаут поиска сервисов BLE");
                reconnect(1500);
            }
        });
    }

    private void handleServicesDiscovered(BluetoothGatt g, int status) {
        if (g != gatt || !running) {
            return;
        }
        cancelTimeout();
        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.w(TAG, "Ошибка обнаружения сервисов: " + status);
            state.setStatus("Ошибка сервисов BLE: " + status);
            reconnect(2000);
            return;
        }
        BluetoothGattCharacteristic writeFd = null;
        BluetoothGattCharacteristic notifyFd = null;
        BluetoothGattCharacteristic writeLegacy = null;
        BluetoothGattCharacteristic notifyLegacy = null;
        List<BluetoothGattService> services = g.getServices();
        if (services != null) {
            for (BluetoothGattService s : services) {
                Log.d(TAG, "Service " + s.getUuid());
                for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                    Log.d(TAG, "  Char " + c.getUuid() + " props=0x"
                            + Integer.toHexString(c.getProperties()));
                    UUID u = c.getUuid();
                    if (UUID_WRITE_FD50.equals(u)) {
                        writeFd = c;
                    } else if (UUID_NOTIFY_FD50.equals(u)) {
                        notifyFd = c;
                    } else if (UUID_WRITE_LEGACY.equals(u)) {
                        writeLegacy = c;
                    } else if (UUID_NOTIFY_LEGACY.equals(u)) {
                        notifyLegacy = c;
                    }
                }
            }
        }
        if (writeFd != null && notifyFd != null) {
            writeChar = writeFd;
            notifyChar = notifyFd;
            notifyUuid = UUID_NOTIFY_FD50;
            fd50 = true;
        } else if (writeLegacy != null && notifyLegacy != null) {
            writeChar = writeLegacy;
            notifyChar = notifyLegacy;
            notifyUuid = UUID_NOTIFY_LEGACY;
            fd50 = false;
        } else {
            Log.w(TAG, "Характеристики Tuya BLE не найдены");
            state.setStatus("Не найдены характеристики датчика");
            reconnect(3000);
            return;
        }
        int props = writeChar.getProperties();
        if ((props & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) {
            writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        } else {
            writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
        }
        Log.i(TAG, "Канал: " + (fd50 ? "FD50" : "legacy")
                + ", mtu=" + mtu + ", writeType=" + (writeType == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE ? "NO_RESPONSE" : "DEFAULT"));

        phase = PHASE_ENABLING_NOTIFY;
        state.setStatus("Включение уведомлений…");
        try {
            boolean notified = g.setCharacteristicNotification(notifyChar, true);
            BluetoothGattDescriptor cccd = notifyChar.getDescriptor(UUID_CCCD);
            if (cccd == null) {
                Log.w(TAG, "CCCD не найден — пробую handshake без записи дескриптора");
                startDeviceInfo();
                return;
            }
            boolean queued;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                queued = g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == 0;
            } else {
                cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                queued = g.writeDescriptor(cccd);
            }
            if (!queued) {
                state.setStatus("Не удалось включить уведомления BLE");
                reconnect(2000);
                return;
            }
            armTimeout(5000, new Runnable() {
                @Override
                public void run() {
                    Log.w(TAG, "Таймаут включения уведомлений BLE");
                    state.setStatus("Таймаут включения уведомлений BLE");
                    reconnect(1500);
                }
            });
        } catch (SecurityException e) {
            Log.w(TAG, "Нет разрешения на настройку BLE", e);
            state.setStatus("Нужно разрешение Bluetooth/геолокации");
            reconnect(3000);
        } catch (RuntimeException e) {
            Log.w(TAG, "Ошибка включения уведомлений", e);
            state.setStatus("Ошибка настройки BLE");
            reconnect(2000);
        }
    }

    private void handleDescriptorWrite(BluetoothGatt g, UUID charUuid, int status) {
        if (g != gatt || !running) {
            return;
        }
        if (notifyUuid != null && charUuid != null && !notifyUuid.equals(charUuid)) {
            return;
        }
        cancelTimeout();
        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.w(TAG, "Ошибка записи CCCD: " + status);
            state.setStatus("Ошибка включения уведомлений BLE");
            reconnect(2000);
            return;
        }
        startDeviceInfo();
    }

    // ==== Handshake: DEVICE_INFO -> PAIR ================================

    private void startDeviceInfo() {
        diVariant = 0;
        sendDeviceInfoVariant();
    }

    private void sendDeviceInfoVariant() {
        if (!running || gatt == null) {
            return;
        }
        // 0: классические ключи (local_key[:6], флаги 4/5) — рабочий вариант TH05;
        // 1: new-security (local_key + sec_key, флаги 14/15) — запасной вариант.
        diClassic = diVariant == 0;
        if (diClassic) {
            activeKeyMaterial = localKey6;
            activeLoginKey = classicLoginKey;
            activeLoginFlag = 4;
            activeSessionFlag = 5;
        } else {
            activeKeyMaterial = keyMaterial;
            activeLoginKey = loginKey;
            activeLoginFlag = loginFlag;
            activeSessionFlag = sessionFlag;
        }
        writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;

        phase = PHASE_DEVICE_INFO;
        state.setStatus("Обмен ключами с датчиком…");
        if (diVariant == 0) {
            nextSeq = 1;
        }
        final int seq = allocateSeq();
        pendingResponseTo = seq;
        pendingCode = CODE_DEVICE_INFO;
        byte[] payload;
        if (fd50) {
            int advertised = Math.max(20, mtu - 3);
            payload = new byte[]{(byte) ((advertised >> 8) & 0xFF), (byte) (advertised & 0xFF)};
        } else {
            payload = new byte[0];
        }
        List<byte[]> packets = buildPackets(seq, CODE_DEVICE_INFO, payload, 0);
        Log.i(TAG, "DEVICE_INFO[" + diVariant + "]: seq=" + seq + " пакетов=" + packets.size()
                + " classic=" + diClassic + " payloadLen=" + payload.length);
        final int attempt = diVariant;
        armTimeout(2500, new Runnable() {
            @Override
            public void run() {
                if (pendingCode == CODE_DEVICE_INFO && attempt == diVariant) {
                    Log.w(TAG, "Таймаут DEVICE_INFO[" + attempt + "]");
                    pendingCode = -1;
                    pendingResponseTo = -1;
                    if (diVariant + 1 < DI_VARIANTS && gatt != null && phase == PHASE_DEVICE_INFO) {
                        diVariant++;
                        sendDeviceInfoVariant();
                    } else {
                        state.setStatus("Датчик не ответил на запрос ключей");
                        reconnect(2000);
                    }
                }
            }
        });
        enqueuePackets(packets);
    }

    private void handleDeviceInfo(byte[] data) {
        cancelTimeout();
        pendingResponseTo = -1;
        pendingCode = -1;
        if (data.length < 46) {
            Log.w(TAG, "Короткий DEVICE_INFO: " + data.length);
            state.setStatus("Короткий ответ DEVICE_INFO");
            reconnect(2000);
            return;
        }
        deviceProtocolVersion = data[2] & 0xFF;
        if (deviceProtocolVersion <= 0 || deviceProtocolVersion > 0x0F) {
            deviceProtocolVersion = 2;
        }
        byte[] srand = Arrays.copyOfRange(data, 6, 12);
        byte[] material = new byte[activeKeyMaterial.length + srand.length];
        System.arraycopy(activeKeyMaterial, 0, material, 0, activeKeyMaterial.length);
        System.arraycopy(srand, 0, material, activeKeyMaterial.length, srand.length);
        sessionKey = md5(material);
        authKey = Arrays.copyOfRange(data, 14, 46);
        Log.i(TAG, "DEVICE_INFO: ver=" + (data[0] & 0xFF) + "." + (data[1] & 0xFF)
                + " proto=" + (data[2] & 0xFF) + "." + (data[3] & 0xFF)
                + " flags=0x" + Integer.toHexString(data[4] & 0xFF)
                + " bound=" + (data[5] != 0)
                + " hw=" + (data[12] & 0xFF) + "." + (data[13] & 0xFF)
                + " len=" + data.length);
        startPair();
    }

    private byte[] buildPairingRequest() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            // UUID: 16 байт, при необходимости дополняется 0xFF.
            byte[] uuidBytes = new byte[16];
            Arrays.fill(uuidBytes, (byte) 0xFF);
            byte[] uuidRaw = uuid.getBytes(StandardCharsets.UTF_8);
            System.arraycopy(uuidRaw, 0, uuidBytes, 0, Math.min(uuidBytes.length, uuidRaw.length));
            out.write(uuidBytes);
            out.write(localKey6);
            // device_id: 22 байта с нулевым дополнением.
            byte[] devIdBytes = new byte[22];
            byte[] devIdRaw = deviceId.getBytes(StandardCharsets.UTF_8);
            System.arraycopy(devIdRaw, 0, devIdBytes, 0, Math.min(devIdBytes.length, devIdRaw.length));
            out.write(devIdBytes);
            out.write(0); // без подписи
            out.write(1);
            if (!diClassic) {
                out.write(localKey.getBytes(StandardCharsets.UTF_8));
                out.write(secKey.getBytes(StandardCharsets.UTF_8));
                out.write(new byte[4]);
            }
        } catch (IOException ignored) {
            // ByteArrayOutputStream не бросает IOException
        }
        return out.toByteArray();
    }

    private void startPair() {
        phase = PHASE_PAIR;
        state.setStatus("Сопряжение с датчиком…");
        final int seq = allocateSeq();
        pendingResponseTo = seq;
        pendingCode = CODE_PAIR;
        List<byte[]> packets = buildPackets(seq, CODE_PAIR, buildPairingRequest(), 0);
        armTimeout(5000, new Runnable() {
            @Override
            public void run() {
                if (pendingCode == CODE_PAIR) {
                    Log.w(TAG, "Таймаут PAIR");
                    pendingCode = -1;
                    pendingResponseTo = -1;
                    state.setStatus("Датчик не ответил на сопряжение");
                    reconnect(2000);
                }
            }
        });
        enqueuePackets(packets);
    }

    private void handlePair(byte[] data) {
        cancelTimeout();
        pendingResponseTo = -1;
        pendingCode = -1;
        int result = data.length > 0 ? (data[0] & 0xFF) : -1;
        Log.i(TAG, "PAIR result=" + result);
        if (result == 0 || result == 2) {
            paired = true;
            phase = PHASE_READY;
            state.setStatus("Датчик на связи");
            // Сразу запрашиваем снимок DP, затем опрашиваем периодически.
            sendStatusRequest();
            Handler h = handler;
            if (h != null) {
                h.removeCallbacks(pollRunnable);
                h.postDelayed(pollRunnable, POLL_INTERVAL_MS);
            }
        } else {
            state.setStatus("Сопряжение отклонено: " + result);
            reconnect(3000);
        }
    }

    private void sendStatusRequest() {
        if (!running || gatt == null || sessionKey == null || !paired) {
            return;
        }
        int seq = allocateSeq();
        List<byte[]> packets = buildPackets(seq, CODE_DEVICE_STATUS, new byte[0], 0);
        enqueuePackets(packets);
    }

    // ==== Входящие уведомления ==========================================

    private void handleNotification(BluetoothGatt g, UUID charUuid, byte[] value) {
        if (g != gatt || value == null || !running) {
            return;
        }
        if (notifyUuid != null && charUuid != null && !notifyUuid.equals(charUuid)) {
            return;
        }
        if (lastNotify != null && Arrays.equals(lastNotify, value)) {
            return;
        }
        lastNotify = value;
        int[] first = unpackInt(value, 0);
        if (first == null) {
            resetInput();
            return;
        }
        int packetNum = first[0];
        int pos = first[1];
        if (packetNum == 0) {
            inputBuffer.reset();
            inputExpectedLength = -1;
            inputExpectedPacket = 0;
        }
        if (packetNum != inputExpectedPacket) {
            Log.w(TAG, "Фрагмент BLE " + packetNum + " != ожидаемого " + inputExpectedPacket);
            resetInput();
            return;
        }
        if (packetNum == 0) {
            int[] lr = unpackInt(value, pos);
            if (lr == null) {
                resetInput();
                return;
            }
            inputExpectedLength = lr[0];
            pos = lr[1];
            if (pos >= value.length) {
                resetInput();
                return;
            }
            pos += 1; // байт версии протокола
        }
        if (pos > value.length) {
            resetInput();
            return;
        }
        inputBuffer.write(value, pos, value.length - pos);
        inputExpectedPacket++;
        if (inputExpectedLength < 0 || inputBuffer.size() > inputExpectedLength) {
            Log.w(TAG, "Неожиданная длина BLE-уведомления: " + inputBuffer.size()
                    + " / " + inputExpectedLength);
            resetInput();
            return;
        }
        if (inputBuffer.size() == inputExpectedLength) {
            byte[] frame = inputBuffer.toByteArray();
            resetInput();
            parseEncrypted(frame);
        }
    }

    private void resetInput() {
        inputBuffer.reset();
        inputExpectedLength = -1;
        inputExpectedPacket = 0;
    }

    private void parseEncrypted(byte[] frame) {
        if (frame.length < 33) {
            return;
        }
        int securityFlag = frame[0] & 0xFF;
        byte[] key;
        if (securityFlag == 1) {
            key = authKey;
        } else if (securityFlag == 4) {
            key = classicLoginKey;
        } else if (securityFlag == 14) {
            key = loginKey;
        } else if (securityFlag == 5 || securityFlag == 15) {
            key = sessionKey;
        } else {
            Log.w(TAG, "Неизвестный security flag: " + securityFlag);
            return;
        }
        if (key == null) {
            Log.w(TAG, "Нет ключа для security flag " + securityFlag);
            return;
        }
        int encLen = frame.length - 17;
        if (encLen <= 0 || encLen % 16 != 0) {
            Log.w(TAG, "Некорректная длина шифрованного пакета: " + encLen);
            return;
        }
        byte[] raw;
        try {
            Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new IvParameterSpec(Arrays.copyOfRange(frame, 1, 17)));
            raw = cipher.doFinal(frame, 17, encLen);
        } catch (Exception e) {
            Log.w(TAG, "Ошибка расшифровки BLE-пакета: " + e.getMessage());
            return;
        }
        if (raw.length < 14) {
            return;
        }
        int seq = readIntBE(raw, 0);
        int responseTo = readIntBE(raw, 4);
        int code = readUShortBE(raw, 8);
        int length = readUShortBE(raw, 10);
        int dataEnd = 12 + length;
        if (dataEnd + 2 > raw.length) {
            Log.w(TAG, "Пакет обрезан: len=" + length + " raw=" + raw.length);
            return;
        }
        int crc = readUShortBE(raw, dataEnd);
        int calc = crc16(raw, 0, dataEnd);
        if (calc != crc) {
            Log.w(TAG, "CRC не совпал: calc=0x" + Integer.toHexString(calc)
                    + " got=0x" + Integer.toHexString(crc));
            return;
        }
        byte[] data = Arrays.copyOfRange(raw, 12, dataEnd);
        handleFrame(seq, responseTo, code, data);
    }

    private void handleFrame(int seq, int responseTo, int code, byte[] data) {
        Log.d(TAG, "RX seq=" + seq + " resp=" + responseTo + " code=0x"
                + Integer.toHexString(code) + " len=" + data.length);
        switch (code) {
            case CODE_DEVICE_INFO:
                if (pendingCode == CODE_DEVICE_INFO && responseTo == pendingResponseTo) {
                    handleDeviceInfo(data);
                } else {
                    Log.w(TAG, "Неожиданный ответ DEVICE_INFO");
                }
                break;
            case CODE_PAIR:
                if (pendingCode == CODE_PAIR && responseTo == pendingResponseTo) {
                    handlePair(data);
                } else {
                    Log.w(TAG, "Неожиданный ответ PAIR");
                }
                break;
            case CODE_DEVICE_STATUS:
                if (data.length >= 1) {
                    Log.d(TAG, "DEVICE_STATUS result=" + (data[0] & 0xFF));
                }
                break;
            case CODE_RECEIVE_DP:
                parseDatapointsV3(data, 0);
                sendResponse(code, new byte[0], seq);
                break;
            case CODE_RECEIVE_TIME_DP: {
                int start = skipTimestamp(data, 0);
                if (start >= 0) {
                    parseDatapointsV3(data, start);
                } else {
                    Log.w(TAG, "Некорректный timestamp в TIME_DP");
                }
                sendResponse(code, new byte[0], seq);
                break;
            }
            case CODE_RECEIVE_SIGN_DP: {
                if (data.length >= 3) {
                    parseDatapointsV3(data, 3);
                    sendResponse(code, new byte[]{data[0], data[1], data[2], 0}, seq);
                } else {
                    sendResponse(code, new byte[0], seq);
                }
                break;
            }
            case CODE_RECEIVE_SIGN_TIME_DP: {
                if (data.length >= 3) {
                    int start = skipTimestamp(data, 3);
                    if (start >= 0) {
                        parseDatapointsV3(data, start);
                    } else {
                        Log.w(TAG, "Некорректный timestamp в SIGN_TIME_DP");
                    }
                    sendResponse(code, new byte[]{data[0], data[1], data[2], 0}, seq);
                } else {
                    sendResponse(code, new byte[0], seq);
                }
                break;
            }
            case CODE_RECEIVE_DP_V4:
                parseDatapointsV4(code, data, seq, false);
                break;
            case CODE_RECEIVE_TIME_DP_V4:
                parseDatapointsV4(code, data, seq, true);
                break;
            case CODE_RECEIVE_TIME1_REQ:
                sendTime1(seq);
                break;
            case CODE_RECEIVE_TIME2_REQ:
                sendTime2(seq);
                break;
            default:
                Log.w(TAG, "Неизвестный код пакета: 0x" + Integer.toHexString(code));
                break;
        }
    }

    private void sendResponse(int code, byte[] data, int responseTo) {
        if (!running || gatt == null || sessionKey == null) {
            return;
        }
        int seq = allocateSeq();
        enqueuePackets(buildPackets(seq, code, data, responseTo));
    }

    private void sendTime1(int responseTo) {
        if (sessionKey == null) {
            return;
        }
        long now = System.currentTimeMillis();
        byte[] ascii = Long.toString(now).getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(ascii, 0, ascii.length);
        int tzUnits = TimeZone.getDefault().getOffset(now) / 1000 / 36;
        writeShortBE(out, tzUnits);
        sendResponse(CODE_RECEIVE_TIME1_REQ, out.toByteArray(), responseTo);
    }

    private void sendTime2(int responseTo) {
        if (sessionKey == null) {
            return;
        }
        Calendar cal = Calendar.getInstance();
        int weekdayMon0 = (cal.get(Calendar.DAY_OF_WEEK) + 5) % 7;
        int tzUnits = TimeZone.getDefault().getOffset(cal.getTimeInMillis()) / 1000 / 36;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(cal.get(Calendar.YEAR) % 100);
        out.write(cal.get(Calendar.MONTH) + 1);
        out.write(cal.get(Calendar.DAY_OF_MONTH));
        out.write(cal.get(Calendar.HOUR_OF_DAY));
        out.write(cal.get(Calendar.MINUTE));
        out.write(cal.get(Calendar.SECOND));
        out.write(weekdayMon0);
        writeShortBE(out, tzUnits);
        sendResponse(CODE_RECEIVE_TIME2_REQ, out.toByteArray(), responseTo);
    }

    private static int skipTimestamp(byte[] data, int pos) {
        if (pos >= data.length) {
            return -1;
        }
        int type = data[pos] & 0xFF;
        pos++;
        if (type == 0) {
            return pos + 13 <= data.length ? pos + 13 : -1;
        }
        if (type == 1) {
            return pos + 4 <= data.length ? pos + 4 : -1;
        }
        return -1;
    }

    // ==== Разбор DP =====================================================

    private void parseDatapointsV3(byte[] data, int start) {
        int pos = start;
        while (data.length - pos >= 4) {
            int id = data[pos] & 0xFF;
            int type = data[pos + 1] & 0xFF;
            int len = data[pos + 2] & 0xFF;
            pos += 3;
            if (pos + len > data.length) {
                Log.w(TAG, "DP v3 обрезан: id=" + id + " len=" + len);
                return;
            }
            byte[] raw = Arrays.copyOfRange(data, pos, pos + len);
            pos += len;
            Object value;
            String typeName;
            switch (type) {
                case 0:
                    typeName = "RAW";
                    value = raw;
                    break;
                case 1:
                    typeName = "BOOL";
                    value = intFromBytes(raw) != 0;
                    break;
                case 2:
                    typeName = "VALUE";
                    value = intFromBytes(raw);
                    break;
                case 3:
                    typeName = "STRING";
                    value = new String(raw, StandardCharsets.UTF_8);
                    break;
                case 4:
                    typeName = "ENUM";
                    value = intFromBytes(raw);
                    break;
                case 5:
                    typeName = "BITMAP";
                    value = raw;
                    break;
                default:
                    Log.w(TAG, "DP v3 неизвестный тип " + type + " id=" + id);
                    continue;
            }
            Log.i(TAG, "DP v3 id=" + id + " type=" + typeName + " value=" + logValue(value));
            state.updateDp(id, value);
        }
    }

    private void parseDatapointsV4(int code, byte[] data, int frameSeq, boolean timed) {
        if (data.length < 7) {
            Log.w(TAG, "DP v4 слишком короткий: " + data.length);
            return;
        }
        int version = data[0] & 0xFF;
        int sn = readIntBE(data, 1);
        int bType = data[5] & 0xFF;
        int type = bType & 0x0F;
        boolean needAck = (bType & 0x80) == 0;
        int flag = data[6] & 0xFF;
        int pos = 7;
        if (timed) {
            if (pos >= data.length) {
                return;
            }
            int timeType = data[pos] & 0xFF;
            if (timeType == 0) {
                pos += 14; // тип + 13 ASCII-цифр
            } else if (timeType == 1) {
                pos += 5;  // тип + 4 байта
            } else {
                Log.w(TAG, "DP v4 неизвестный тип времени: " + timeType);
                return;
            }
        }
        boolean any = false;
        while (data.length - pos >= 4) {
            int id = data[pos] & 0xFF;
            int dpType = data[pos + 1] & 0xFF;
            int len = ((data[pos + 2] & 0xFF) << 8) | (data[pos + 3] & 0xFF);
            pos += 4;
            if (pos + len > data.length) {
                Log.w(TAG, "DP v4 обрезан: id=" + id + " len=" + len + " осталось=" + (data.length - pos));
                break;
            }
            byte[] raw = Arrays.copyOfRange(data, pos, pos + len);
            pos += len;
            Object value;
            String typeName;
            switch (dpType) {
                case 0:
                    typeName = "RAW";
                    value = raw;
                    break;
                case 1:
                    typeName = "BOOL";
                    value = intFromBytes(raw) != 0;
                    break;
                case 2:
                    typeName = "VALUE";
                    value = intFromBytes(raw);
                    break;
                case 3:
                    typeName = "STRING";
                    value = new String(raw, StandardCharsets.UTF_8);
                    break;
                case 4:
                    typeName = "ENUM";
                    value = intFromBytes(raw);
                    break;
                case 5:
                    typeName = "BITMAP";
                    value = raw;
                    break;
                default:
                    Log.w(TAG, "DP v4 неизвестный тип " + dpType + " id=" + id);
                    continue;
            }
            any = true;
            Log.d(TAG, "DP v4 id=" + id + " type=" + typeName + " value=" + logValue(value));
            state.updateDp(id, value);
        }
        if (!any) {
            Log.w(TAG, "DP v4 не распознан: " + hex(data));
        }
        if (needAck) {
            ByteArrayOutputStream ack = new ByteArrayOutputStream();
            ack.write(version);
            writeIntBE(ack, sn);
            ack.write(bType);
            ack.write(flag);
            ack.write(0); // успех
            sendResponse(code, ack.toByteArray(), frameSeq);
        }
    }

    // ==== Очередь GATT-записей ==========================================

    private void enqueuePackets(List<byte[]> packets) {
        if (!running || packets == null || packets.isEmpty()) {
            return;
        }
        writeQueue.addAll(packets);
        pumpWrites();
    }

    private void pumpWrites() {
        if (!running || gatt == null || writeChar == null || writeInFlight) {
            return;
        }
        final byte[] chunk = writeQueue.peekFirst();
        if (chunk == null) {
            return;
        }
        boolean ok = writeChunk(chunk);
        if (ok) {
            writeInFlight = true;
            writeRetries = 0;
            armWriteTimeout();
            return;
        }
        writeRetries++;
        if (writeRetries > 50) {
            writeRetries = 0;
            Log.w(TAG, "GATT-запись отклоняется слишком много раз");
            state.setStatus("Ошибка записи BLE");
            reconnect(1500);
            return;
        }
        Handler h = handler;
        if (h != null) {
            h.postDelayed(new Runnable() {
                @Override
                public void run() {
                    pumpWrites();
                }
            }, 50);
        }
    }

    private void armWriteTimeout() {
        cancelWriteTimeout();
        Runnable r = new Runnable() {
            @Override
            public void run() {
                writeTimeoutRunnable = null;
                if (!running) {
                    return;
                }
                if (writeInFlight) {
                    Log.w(TAG, "Таймаут GATT-записи");
                    writeInFlight = false;
                    state.setStatus("Таймаут записи BLE");
                    reconnect(1500);
                }
            }
        };
        writeTimeoutRunnable = r;
        Handler h = handler;
        if (h != null) {
            h.postDelayed(r, 4000);
        }
    }

    private void cancelWriteTimeout() {
        Runnable r = writeTimeoutRunnable;
        writeTimeoutRunnable = null;
        Handler h = handler;
        if (r != null && h != null) {
            h.removeCallbacks(r);
        }
    }

    private void handleCharacteristicWrite(BluetoothGatt g, int status) {
        if (g != gatt || !running) {
            return;
        }
        cancelWriteTimeout();
        writeInFlight = false;
        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.w(TAG, "Ошибка GATT-записи: " + status);
            writeQueue.clear();
            state.setStatus("Ошибка записи BLE (" + status + ")");
            reconnect(1500);
            return;
        }
        writeQueue.pollFirst();
        pumpWrites();
    }

    @SuppressWarnings("deprecation")
    private boolean writeChunk(byte[] data) {
        BluetoothGatt g = gatt;
        BluetoothGattCharacteristic c = writeChar;
        if (g == null || c == null) {
            return false;
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                return g.writeCharacteristic(c, data, writeType) == 0;
            }
            c.setWriteType(writeType);
            c.setValue(data);
            return g.writeCharacteristic(c);
        } catch (SecurityException e) {
            Log.w(TAG, "Нет разрешения на запись BLE", e);
            return false;
        } catch (RuntimeException e) {
            Log.w(TAG, "Ошибка записи BLE", e);
            return false;
        }
    }

    // ==== Таймауты и переподключение ====================================

    private void armTimeout(long ms, Runnable action) {
        cancelTimeout();
        final Runnable actionRef = action;
        Runnable r = new Runnable() {
            @Override
            public void run() {
                timeoutRunnable = null;
                if (running) {
                    actionRef.run();
                }
            }
        };
        timeoutRunnable = r;
        Handler h = handler;
        if (h != null) {
            h.postDelayed(r, ms);
        }
    }

    private void cancelTimeout() {
        Runnable r = timeoutRunnable;
        timeoutRunnable = null;
        Handler h = handler;
        if (r != null && h != null) {
            h.removeCallbacks(r);
        }
    }

    private void reconnect(long delayMs) {
        if (!running) {
            return;
        }
        cancelTimeout();
        cancelWriteTimeout();
        Handler h = handler;
        if (h != null) {
            h.removeCallbacks(scanTimeoutRunnable);
            h.removeCallbacks(connectRunnable);
            h.removeCallbacks(pollRunnable);
            h.removeCallbacks(startRunnable);
        }
        stopScanInternal();
        closeGattInternal();
        phase = PHASE_IDLE;
        if (h != null) {
            h.postDelayed(startRunnable, Math.max(0, delayMs));
        }
    }

    private void closeGattInternal() {
        cancelTimeout();
        cancelWriteTimeout();
        writeQueue.clear();
        writeInFlight = false;
        writeRetries = 0;
        resetInput();
        lastNotify = null;
        pendingDevice = null;
        pendingResponseTo = -1;
        pendingCode = -1;
        sessionKey = null;
        authKey = null;
        paired = false;
        deviceProtocolVersion = 2;
        mtu = 23;
        notifyUuid = null;
        fd50 = false;
        writeChar = null;
        notifyChar = null;
        BluetoothGatt old = gatt;
        gatt = null;
        if (old != null) {
            try {
                old.disconnect();
            } catch (RuntimeException ignored) {
                // связь уже потеряна
            }
            try {
                old.close();
            } catch (RuntimeException ignored) {
                // закрытие уже недоступно
            }
        }
    }

    private void stopScanInternal() {
        BluetoothLeScanner sc = scanner;
        if (sc != null) {
            try {
                sc.stopScan(scanCallback);
            } catch (RuntimeException ignored) {
                // сканер уже остановлен
            }
        }
    }

    private boolean hasBlePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN)
                    == PackageManager.PERMISSION_GRANTED
                    && ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private boolean isLocationEnabled() {
        try {
            LocationManager lm = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && lm != null) {
                return lm.isLocationEnabled();
            }
            int mode = Settings.Secure.getInt(context.getContentResolver(),
                    Settings.Secure.LOCATION_MODE, Settings.Secure.LOCATION_MODE_OFF);
            return mode != Settings.Secure.LOCATION_MODE_OFF;
        } catch (RuntimeException e) {
            return true;
        }
    }

    // ==== Сборка и разбор пакетов Tuya BLE ==============================

    private int allocateSeq() {
        int seq = nextSeq;
        nextSeq++;
        if (nextSeq <= 0) {
            nextSeq = 1;
        }
        return seq;
    }

    private List<byte[]> buildPackets(int seq, int code, byte[] data, int responseTo) {
        byte[] key;
        int securityFlag;
        if (code == CODE_DEVICE_INFO) {
            key = activeLoginKey;
            securityFlag = activeLoginFlag;
        } else {
            key = sessionKey;
            securityFlag = activeSessionFlag;
        }
        if (key == null) {
            Log.w(TAG, "Нет ключа для отправки пакета 0x" + Integer.toHexString(code));
            return Collections.emptyList();
        }
        byte[] iv = new byte[16];
        random.nextBytes(iv);
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        writeIntBE(raw, seq);
        writeIntBE(raw, responseTo);
        writeShortBE(raw, code);
        writeShortBE(raw, data.length);
        raw.write(data, 0, data.length);
        int crc = crc16(raw.toByteArray(), 0, raw.size());
        writeShortBE(raw, crc);
        while (raw.size() % 16 != 0) {
            raw.write(0);
        }
        byte[] plain = raw.toByteArray();
        byte[] cipherBytes;
        try {
            Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            cipherBytes = cipher.doFinal(plain);
        } catch (Exception e) {
            Log.w(TAG, "Ошибка шифрования BLE-пакета: " + e.getMessage());
            return Collections.emptyList();
        }
        byte[] encrypted = new byte[1 + 16 + cipherBytes.length];
        encrypted[0] = (byte) securityFlag;
        System.arraycopy(iv, 0, encrypted, 1, 16);
        System.arraycopy(cipherBytes, 0, encrypted, 17, cipherBytes.length);

        int proto = 2;
        int chunkMtu = 20;
        if (fd50 && mtu > 23) {
            // FD50-устройства (TH05) принимают пакет целиком после обмена MTU.
            chunkMtu = Math.max(20, mtu - 3);
        }
        List<byte[]> packets = new ArrayList<>();
        int pos = 0;
        int packetNum = 0;
        while (pos < encrypted.length) {
            ByteArrayOutputStream packet = new ByteArrayOutputStream();
            writeLeb128(packet, packetNum);
            if (packetNum == 0) {
                writeLeb128(packet, encrypted.length);
                packet.write((proto & 0x0F) << 4);
            }
            int room = chunkMtu - packet.size();
            if (room <= 0) {
                Log.w(TAG, "Слишком маленький MTU для пакета: chunkMtu=" + chunkMtu);
                return Collections.emptyList();
            }
            int take = Math.min(room, encrypted.length - pos);
            packet.write(encrypted, pos, take);
            packets.add(packet.toByteArray());
            pos += take;
            packetNum++;
        }
        return packets;
    }

    private static void writeIntBE(ByteArrayOutputStream out, int value) {
        out.write((value >>> 24) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static void writeShortBE(ByteArrayOutputStream out, int value) {
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static int readIntBE(byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 24)
                | ((data[offset + 1] & 0xFF) << 16)
                | ((data[offset + 2] & 0xFF) << 8)
                | (data[offset + 3] & 0xFF);
    }

    private static int readUShortBE(byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
    }

    private static void writeLeb128(ByteArrayOutputStream out, int value) {
        int v = value;
        while (true) {
            int b = v & 0x7F;
            v >>>= 7;
            if (v != 0) {
                b |= 0x80;
            }
            out.write(b);
            if (v == 0) {
                break;
            }
        }
    }

    /** Возвращает {value, newPos} или null при ошибке. */
    private static int[] unpackInt(byte[] data, int start) {
        int result = 0;
        int offset = 0;
        while (offset < 5) {
            int pos = start + offset;
            if (pos >= data.length) {
                return null;
            }
            int b = data[pos] & 0xFF;
            result |= (b & 0x7F) << (offset * 7);
            offset++;
            if ((b & 0x80) == 0) {
                break;
            }
        }
        if (offset > 4) {
            return null;
        }
        return new int[]{result, start + offset};
    }

    private static int crc16(byte[] data, int offset, int length) {
        int crc = 0xFFFF;
        for (int i = offset; i < offset + length; i++) {
            crc ^= data[i] & 0xFF;
            for (int bit = 0; bit < 8; bit++) {
                int tmp = crc & 1;
                crc >>>= 1;
                if (tmp != 0) {
                    crc ^= 0xA001;
                }
            }
        }
        return crc & 0xFFFF;
    }

    private static byte[] md5(byte[] data) {
        try {
            return MessageDigest.getInstance("MD5").digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long intFromBytes(byte[] raw) {
        long value = 0;
        for (byte b : raw) {
            value = (value << 8) | (b & 0xFF);
        }
        if (raw.length > 0 && raw.length < 8 && (raw[0] & 0x80) != 0) {
            value |= (-1L) << (raw.length * 8);
        }
        return value;
    }

    private static String normalizeMac(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim().toUpperCase(Locale.US)
                .replace("-", ":")
                .replace(" ", "");
        if (s.matches("[0-9A-F]{12}")) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 12; i += 2) {
                if (i > 0) {
                    sb.append(':');
                }
                sb.append(s, i, i + 2);
            }
            return sb.toString();
        }
        return s;
    }

    private static String logValue(Object value) {
        if (value instanceof byte[]) {
            return hex((byte[]) value);
        }
        return String.valueOf(value);
    }

    private static String hex(byte[] bytes) {
        if (bytes == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        }
        return sb.toString();
    }
}
