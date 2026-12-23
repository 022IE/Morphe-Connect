package pl.morpheconnect.companion;

import java.util.Locale;

/** The dedicated receiver is the Samsung Galaxy Note 4 SM-N910C.
 *  Unknown hardware deliberately defaults to a controller. */
public final class DeviceRolePolicy {
    private DeviceRolePolicy() {}
    private static String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }
    public static boolean isHost(String manufacturer, String model, String device) {
        if (!"samsung".equals(normalize(manufacturer))) return false;
        String m = normalize(model);
        String d = normalize(device);
        return "sm-n910c".equals(m)
            || (("galaxy note 4".equals(m) || m.isEmpty()) &&
                ("treltexx".equals(d) || "trelte".equals(d)));
    }
}
