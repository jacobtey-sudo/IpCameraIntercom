package uk.co.speedfox.intercomtest;

import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Потокобезопасное состояние датчика TH05: последние показания, статус BLE
 * и сырые DP — общее для BLE-клиента, MJPEG-плитки и /status.
 */
public final class SensorState {

    public static final class Snapshot {
        public final boolean hasTemperature;
        public final float temperatureC;
        public final boolean hasHumidity;
        public final int humidity;
        public final boolean hasBattery;
        public final int battery;
        public final String status;
        public final long updatedAtMs;
        public final long changedAtMs;
        public final Map<Integer, String> rawDps;

        Snapshot(boolean hasTemperature, float temperatureC,
                 boolean hasHumidity, int humidity,
                 boolean hasBattery, int battery,
                 String status, long updatedAtMs, long changedAtMs,
                 Map<Integer, String> rawDps) {
            this.hasTemperature = hasTemperature;
            this.temperatureC = temperatureC;
            this.hasHumidity = hasHumidity;
            this.humidity = humidity;
            this.hasBattery = hasBattery;
            this.battery = battery;
            this.status = status;
            this.updatedAtMs = updatedAtMs;
            this.changedAtMs = changedAtMs;
            this.rawDps = rawDps;
        }
    }

    private boolean hasTemperature;
    private float temperatureC;
    private boolean hasHumidity;
    private int humidity;
    private boolean hasBattery;
    private int battery;
    private String status = "Датчик выключен";
    private long updatedAtMs;
    private long changedAtMs;
    private final LinkedHashMap<Integer, String> rawDps = new LinkedHashMap<>();

    public synchronized void setStatus(String value) {
        status = (value == null || value.trim().isEmpty()) ? "—" : value.trim();
    }

    /** Обновляет сырой DP и, для известных ID, показания датчика. */
    public synchronized void updateDp(int id, Object value) {
        rawDps.put(id, formatValue(value));
        if (!(value instanceof Number)) {
            return;
        }
        long n = ((Number) value).longValue();
        long now = System.currentTimeMillis();
        boolean reading = false;
        boolean changed = false;
        switch (id) {
            case 1:
                // TH05: температура в десятых долях градуса Цельсия.
                float newTemp = n / 10.0f;
                if (!hasTemperature || temperatureC != newTemp) {
                    changed = true;
                }
                temperatureC = newTemp;
                hasTemperature = true;
                reading = true;
                break;
            case 2:
                int newHum = (int) n;
                if (!hasHumidity || humidity != newHum) {
                    changed = true;
                }
                humidity = newHum;
                hasHumidity = true;
                reading = true;
                break;
            case 4:
                int newBat = (int) n;
                if (!hasBattery || battery != newBat) {
                    changed = true;
                }
                battery = newBat;
                hasBattery = true;
                break;
            default:
                break;
        }
        if (reading) {
            updatedAtMs = now;
        }
        if (changed) {
            changedAtMs = now;
        }
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(hasTemperature, temperatureC,
                hasHumidity, humidity,
                hasBattery, battery,
                status, updatedAtMs, changedAtMs,
                Collections.unmodifiableMap(new LinkedHashMap<>(rawDps)));
    }

    /** Текст для /status и кнопки «Проверить датчик» в настройках. */
    public synchronized String statusText() {
        StringBuilder sb = new StringBuilder();
        sb.append("Температура: ");
        if (hasTemperature) {
            sb.append(String.format(Locale.US, "%.1f °C", temperatureC));
        } else {
            sb.append("—");
        }
        sb.append('\n');
        sb.append("Влажность: ");
        if (hasHumidity) {
            sb.append(humidity).append(" %");
        } else {
            sb.append("—");
        }
        sb.append('\n');
        if (hasBattery) {
            sb.append("Батарея: ").append(battery).append(" %\n");
        }
        sb.append("Данные: ");
        sb.append(updatedAtMs > 0 ? formatDateTime(updatedAtMs) : "ещё не получены");
        sb.append('\n');
        sb.append("BLE: ").append(status).append('\n');
        if (!rawDps.isEmpty()) {
            sb.append("DP: ").append(rawDps).append('\n');
        }
        return sb.toString();
    }

    public static String formatTime(long ms) {
        return new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date(ms));
    }

    public static String formatDateTime(long ms) {
        return new SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault()).format(new Date(ms));
    }

    private static String formatValue(Object value) {
        if (value instanceof byte[]) {
            byte[] bytes = (byte[]) value;
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                sb.append(String.format(Locale.US, "%02x", b & 0xFF));
            }
            return sb.toString();
        }
        return String.valueOf(value);
    }
}
