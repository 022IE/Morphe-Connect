import pl.morpheconnect.companion.DeviceRolePolicy;

public final class DeviceRolePolicyTest {
    private static void expect(boolean expected, String manufacturer, String model, String device) {
        if (DeviceRolePolicy.isHost(manufacturer, model, device) != expected)
            throw new AssertionError("Wrong role: " + manufacturer + "/" + model + "/" + device);
    }
    public static void main(String[] args) {
        expect(true, "samsung", "SM-N910C", "treltexx");
        expect(true, " Samsung ", " sm-n910c ", "trelte");
        expect(true, "samsung", "Galaxy Note 4", "treltexx");
        expect(false, "Xiaomi", "Redmi Note 9 Pro", "joyeuse");
        expect(false, "Xiaomi", "Redmi Note 15 Pro", "unknown");
        expect(false, "samsung", "SM-S918B", "dm3q");
        expect(false, "samsung", "SM-N910F", "trlte");
        expect(false, "unknown", "SM-N910C", "treltexx");
        expect(false, null, null, null);
        expect(false, "samsung", "unknown", "unknown");
        System.out.println("DeviceRolePolicy: 10 assertions OK");
    }
}
