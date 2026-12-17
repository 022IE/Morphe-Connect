package pl.morpheconnect.companion;

import java.util.Arrays;

/** Pure bounded attenuation controller. RMS and peak are millibels (100 mB = 1 dB). */
public final class SmartVolumeMath {
    private SmartVolumeMath() {}
    public static boolean valid(int rms, int peak) {
        return rms >= -5500 && rms <= -50 && peak >= rms && peak <= 0;
    }
    public static float clamp(double gain) {
        return (float) Math.max(0.25, Math.min(1.0, Double.isFinite(gain) ? gain : 1.0));
    }
    public static int median(int[] input) {
        int[] values = input.clone();
        Arrays.sort(values);
        return values[values.length / 2];
    }
    public static float adjust(float current, int target, int measured) {
        int error = target - measured;
        if (Math.abs(error) <= 150) return clamp(current);
        // Reduce quickly (at most 3 dB per interval); recover slowly (at most 1 dB).
        int step = Math.max(-300, Math.min(100, error));
        return clamp(current * Math.pow(10.0, step / 2000.0));
    }
}
