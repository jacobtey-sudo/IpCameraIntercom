package uk.co.speedfox.intercomtest;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Настройки приложения. Пароль и адрес панели не зашиты в код, а хранятся
 * в SharedPreferences и задаются на экране настроек.
 */
public final class AppConfig {

    private static final String PREFS = "intercom_settings";

    public static final String DEFAULT_HOST = "192.168.1.9";
    public static final String DEFAULT_USER = "admin";
    public static final String DEFAULT_PASSWORD = "changeme";
    public static final int DEFAULT_ISAPI_PORT = 80;
    public static final int DEFAULT_RTSP_PORT = 554;
    public static final String DEFAULT_RTSP_PATH = "/Streaming/Channels/101";
    public static final int DEFAULT_TRIGGER_PORT = 8090;
    public static final int DEFAULT_PULSE_MS = 600;
    public static final int DEFAULT_MJPEG_PORT = 8091;

    private final SharedPreferences prefs;

    public AppConfig(Context context) {
        prefs = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // --- Панель ---------------------------------------------------------

    public String host() {
        String v = prefs.getString("host", DEFAULT_HOST);
        if (v == null) {
            v = DEFAULT_HOST;
        }
        v = v.trim().replaceFirst("(?i)^https?://", "");
        int slash = v.indexOf('/');
        if (slash > 0) {
            v = v.substring(0, slash);
        }
        return v.isEmpty() ? DEFAULT_HOST : v;
    }

    public void setHost(String value) {
        prefs.edit().putString("host", clean(value, DEFAULT_HOST)).apply();
    }

    public int isapiPort() {
        return parseInt(prefs.getString("isapi_port", String.valueOf(DEFAULT_ISAPI_PORT)), DEFAULT_ISAPI_PORT);
    }

    public void setIsapiPort(int value) {
        if (value <= 0 || value > 65535) {
            value = DEFAULT_ISAPI_PORT;
        }
        prefs.edit().putString("isapi_port", String.valueOf(value)).apply();
    }

    public int rtspPort() {
        return parseInt(prefs.getString("rtsp_port", String.valueOf(DEFAULT_RTSP_PORT)), DEFAULT_RTSP_PORT);
    }

    public void setRtspPort(int value) {
        prefs.edit().putString("rtsp_port", String.valueOf(value)).apply();
    }

    public String rtspPath() {
        String v = prefs.getString("rtsp_path", DEFAULT_RTSP_PATH);
        if (v == null || v.trim().isEmpty()) {
            v = DEFAULT_RTSP_PATH;
        }
        v = v.trim();
        return v.startsWith("/") ? v : "/" + v;
    }

    public void setRtspPath(String value) {
        prefs.edit().putString("rtsp_path", clean(value, DEFAULT_RTSP_PATH)).apply();
    }

    /** Номер канала ISAPI для снимка из пути RTSP: /Streaming/Channels/101 -> 101. */
    public int snapshotChannel() {
        String path = rtspPath();
        int slash = path.lastIndexOf('/');
        String tail = slash >= 0 ? path.substring(slash + 1) : path;
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < tail.length(); i++) {
            char c = tail.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
            }
        }
        if (digits.length() >= 3) {
            try {
                return Integer.parseInt(digits.toString());
            } catch (NumberFormatException ignored) {
                // ниже вернём основной канал
            }
        }
        return 101;
    }

    public String user() {
        String v = prefs.getString("user", DEFAULT_USER);
        return v == null ? DEFAULT_USER : v.trim();
    }

    public void setUser(String value) {
        prefs.edit().putString("user", clean(value, DEFAULT_USER)).apply();
    }

    public String password() {
        return prefs.getString("password", DEFAULT_PASSWORD);
    }

    public void setPassword(String value) {
        prefs.edit().putString("password", value == null ? "" : value).apply();
    }

    // --- Двусторонний звук ---------------------------------------------

    /** Пустая строка означает автоопределение канала через ISAPI. */
    public String audioChannel() {
        String v = prefs.getString("audio_channel", "");
        return v == null ? "" : v.trim();
    }

    public void setAudioChannel(String value) {
        prefs.edit().putString("audio_channel", value == null ? "" : value.trim()).apply();
    }

    public AudioCodec audioCodec() {
        return AudioCodec.fromSetting(prefs.getString("audio_codec", AudioCodec.AUTO.getSetting()));
    }

    public void setAudioCodec(AudioCodec codec) {
        prefs.edit().putString("audio_codec", codec.getSetting()).apply();
    }

    // --- Замок ----------------------------------------------------------

    public UnlockMode unlockMode() {
        return UnlockMode.fromSetting(prefs.getString("unlock_mode", UnlockMode.IO_TRIGGER.getSetting()));
    }

    public void setUnlockMode(UnlockMode mode) {
        prefs.edit().putString("unlock_mode", mode.getSetting()).apply();
    }

    public int outputId() {
        return parseInt(prefs.getString("output_id", "1"), 1);
    }

    public void setOutputId(int value) {
        prefs.edit().putString("output_id", String.valueOf(value)).apply();
    }

    public int pulseMs() {
        return parseInt(prefs.getString("pulse_ms", String.valueOf(DEFAULT_PULSE_MS)), DEFAULT_PULSE_MS);
    }

    public void setPulseMs(int value) {
        prefs.edit().putString("pulse_ms", String.valueOf(Math.max(100, Math.min(5000, value)))).apply();
    }

    // --- HTTP-триггер ---------------------------------------------------

    public boolean triggerEnabled() {
        return prefs.getBoolean("trigger_enabled", true);
    }

    public void setTriggerEnabled(boolean value) {
        prefs.edit().putBoolean("trigger_enabled", value).apply();
    }

    public int triggerPort() {
        return parseInt(prefs.getString("trigger_port", String.valueOf(DEFAULT_TRIGGER_PORT)), DEFAULT_TRIGGER_PORT);
    }

    public void setTriggerPort(int value) {
        prefs.edit().putString("trigger_port", String.valueOf(value)).apply();
    }

    /** Необязательный токен: /ring?token=... или заголовок X-Token. */
    public String triggerToken() {
        String v = prefs.getString("trigger_token", "");
        return v == null ? "" : v.trim();
    }

    public void setTriggerToken(String value) {
        prefs.edit().putString("trigger_token", value == null ? "" : value.trim()).apply();
    }

    // --- Поведение ------------------------------------------------------

    public boolean alertStreamEnabled() {
        return prefs.getBoolean("alert_stream", true);
    }

    public void setAlertStreamEnabled(boolean value) {
        prefs.edit().putBoolean("alert_stream", value).apply();
    }

    public boolean autoAnswer() {
        return prefs.getBoolean("auto_answer", false);
    }

    public void setAutoAnswer(boolean value) {
        prefs.edit().putBoolean("auto_answer", value).apply();
    }

    public boolean kiosk() {
        return prefs.getBoolean("kiosk", false);
    }

    public void setKiosk(boolean value) {
        prefs.edit().putBoolean("kiosk", value).apply();
    }

    public boolean startOnBoot() {
        return prefs.getBoolean("start_on_boot", true);
    }

    public void setStartOnBoot(boolean value) {
        prefs.edit().putBoolean("start_on_boot", value).apply();
    }

    // --- Фоновый режим / видеостена ------------------------------------

    /** true — домофон висит в фоне и выходит на экран только на звонок. */
    public boolean backgroundMode() {
        return prefs.getBoolean("background_mode", true);
    }

    public void setBackgroundMode(boolean value) {
        prefs.edit().putBoolean("background_mode", value).apply();
    }

    public boolean fullDuplex() {
        return prefs.getBoolean("full_duplex", false);
    }

    public void setFullDuplex(boolean value) {
        prefs.edit().putBoolean("full_duplex", value).apply();
    }

    public boolean panelNoiseReduce() {
        return prefs.getBoolean("panel_noise_reduce", true);
    }

    public void setPanelNoiseReduce(boolean value) {
        prefs.edit().putBoolean("panel_noise_reduce", value).apply();
    }

    /** Открывать приложение видеостены после загрузки планшета. */
    public boolean wallOnBoot() {
        return prefs.getBoolean("wall_on_boot", true);
    }

    public void setWallOnBoot(boolean value) {
        prefs.edit().putBoolean("wall_on_boot", value).apply();
    }

    /** Пакет приложения видеостены (tinyCam по умолчанию). */
    public String wallPackage() {
        String v = prefs.getString("wall_package", "com.alexvas.dvr");
        if (v == null || v.trim().isEmpty()) {
            return "com.alexvas.dvr";
        }
        return v.trim();
    }

    public void setWallPackage(String value) {
        prefs.edit().putString("wall_package",
                value == null || value.trim().isEmpty() ? "com.alexvas.dvr" : value.trim()).apply();
    }

    /** URI своей мелодии на вызов. Пусто — системный рингтон по умолчанию. */
    public String ringtoneUri() {
        String v = prefs.getString("ringtone_uri", "");
        return v == null ? "" : v.trim();
    }

    public void setRingtoneUri(String value) {
        prefs.edit().putString("ringtone_uri", value == null ? "" : value.trim()).apply();
    }

    // --- Датчик Tuya BLE (TH05) -----------------------------------------
    // Ключи устройства не зашиты в код: задаются в настройках и хранятся
    // в SharedPreferences приложения.

    public boolean tuyaEnabled() {
        return prefs.getBoolean("tuya_enabled", false);
    }

    public void setTuyaEnabled(boolean value) {
        prefs.edit().putBoolean("tuya_enabled", value).apply();
    }

    public String tuyaMac() {
        return clean(prefs.getString("tuya_mac", ""), "");
    }

    public void setTuyaMac(String value) {
        prefs.edit().putString("tuya_mac", clean(value, "")).apply();
    }

    public String tuyaUuid() {
        return clean(prefs.getString("tuya_uuid", ""), "");
    }

    public void setTuyaUuid(String value) {
        prefs.edit().putString("tuya_uuid", clean(value, "")).apply();
    }

    public String tuyaLocalKey() {
        return clean(prefs.getString("tuya_local_key", ""), "");
    }

    public void setTuyaLocalKey(String value) {
        prefs.edit().putString("tuya_local_key", clean(value, "")).apply();
    }

    public String tuyaSecKey() {
        return clean(prefs.getString("tuya_sec_key", ""), "");
    }

    public void setTuyaSecKey(String value) {
        prefs.edit().putString("tuya_sec_key", clean(value, "")).apply();
    }

    public String tuyaDeviceId() {
        return clean(prefs.getString("tuya_device_id", ""), "");
    }

    public void setTuyaDeviceId(String value) {
        prefs.edit().putString("tuya_device_id", clean(value, "")).apply();
    }

    public String tuyaProductId() {
        return clean(prefs.getString("tuya_product_id", ""), "");
    }

    public void setTuyaProductId(String value) {
        prefs.edit().putString("tuya_product_id", clean(value, "")).apply();
    }

    public boolean tuyaConfigured() {
        return !tuyaMac().isEmpty() && !tuyaUuid().isEmpty()
                && !tuyaLocalKey().isEmpty() && !tuyaDeviceId().isEmpty();
    }

    public int mjpegPort() {
        int port = parseInt(prefs.getString("mjpeg_port", String.valueOf(DEFAULT_MJPEG_PORT)), DEFAULT_MJPEG_PORT);
        return (port >= 1024 && port <= 65535) ? port : DEFAULT_MJPEG_PORT;
    }

    public void setMjpegPort(int value) {
        if (value < 1024 || value > 65535) {
            value = DEFAULT_MJPEG_PORT;
        }
        prefs.edit().putString("mjpeg_port", String.valueOf(value)).apply();
    }

    // --- Производные ----------------------------------------------------

    /** Полный RTSP-URL без учётных данных (их библиотека передаёт отдельно). */
    public String rtspUrl() {
        return "rtsp://" + host() + ":" + rtspPort() + rtspPath();
    }

    private static String clean(String value, String def) {
        if (value == null || value.trim().isEmpty()) {
            return def;
        }
        return value.trim();
    }

    private static int parseInt(String value, int def) {
        if (value == null) {
            return def;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }
}
