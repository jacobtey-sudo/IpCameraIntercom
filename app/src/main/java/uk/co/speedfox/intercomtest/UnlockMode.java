package uk.co.speedfox.intercomtest;

/**
 * Способы открытия замка. У DS-I114W чаще всего работает реле (IO trigger),
 * у полноценных вызывных панелей — команда RemoteControl/door.
 */
public enum UnlockMode {
    IO_TRIGGER("io", "Реле панели (IO trigger)"),
    REMOTE_DOOR("remote", "Команда двери (RemoteControl)"),
    BOTH("both", "Реле, затем команда двери"),
    NONE("none", "Не открывать");

    private final String setting;
    private final String displayName;

    UnlockMode(String setting, String displayName) {
        this.setting = setting;
        this.displayName = displayName;
    }

    public String getSetting() {
        return setting;
    }

    public String getDisplayName() {
        return displayName;
    }

    public static UnlockMode fromSetting(String value) {
        if (value != null) {
            String v = value.trim().toLowerCase();
            for (UnlockMode m : values()) {
                if (m.setting.equals(v)) {
                    return m;
                }
            }
        }
        return IO_TRIGGER;
    }
}
