package uk.co.speedfox.intercomtest;

/**
 * Аудиокодеки, которые реально встречаются в ISAPI TwoWayAudio у Hikvision/HiWatch.
 */
public enum AudioCodec {
    AUTO("auto", "Авто"),
    G711U("g711u", "G.711 μ-law"),
    G711A("g711a", "G.711 A-law"),
    PCM16("pcm", "PCM 16 бит / 8 кГц");

    private final String setting;
    private final String displayName;

    AudioCodec(String setting, String displayName) {
        this.setting = setting;
        this.displayName = displayName;
    }

    public String getSetting() {
        return setting;
    }

    public String getDisplayName() {
        return displayName;
    }

    public static AudioCodec fromSetting(String value) {
        if (value == null) {
            return AUTO;
        }
        String v = value.trim().toLowerCase();
        for (AudioCodec c : values()) {
            if (c.setting.equals(v)) {
                return c;
            }
        }
        return AUTO;
    }

    /**
     * Разбирает значение audioCompressionType из ISAPI. Если кодек неизвестен,
     * возвращает null: вызывающий код решает, использовать ли G.711U как fallback.
     */
    public static AudioCodec fromIsapi(String value) {
        if (value == null) {
            return null;
        }
        String v = value.trim().toLowerCase();
        if (v.contains("ulaw") || v.contains("u-law") || v.contains("g.711u") || v.contains("g711u")) {
            return G711U;
        }
        if (v.contains("alaw") || v.contains("a-law") || v.contains("g.711a") || v.contains("g711a")) {
            return G711A;
        }
        if (v.contains("pcm")) {
            return PCM16;
        }
        return null;
    }
}
