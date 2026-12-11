package uk.co.speedfox.intercomtest;

/**
 * Последний снимок с панели, подготовленный сервисом к моменту показа экрана
 * звонка. Сервис и активность живут в одном процессе, поэтому JPEG можно
 * передать без записи на диск и без задержки на повторный HTTP-запрос.
 */
final class CallSnapshot {

    private static volatile byte[] jpeg;
    private static volatile long takenAt;

    private CallSnapshot() {
    }

    static void put(byte[] data) {
        if (data == null || data.length == 0) {
            return;
        }
        jpeg = data;
        takenAt = System.currentTimeMillis();
    }

    /** Снимок не старше maxAgeMs или null. */
    static byte[] fresh(long maxAgeMs) {
        byte[] data = jpeg;
        long at = takenAt;
        if (data == null || at == 0 || System.currentTimeMillis() - at > maxAgeMs) {
            return null;
        }
        return data;
    }

    static void clear() {
        jpeg = null;
        takenAt = 0;
    }
}
