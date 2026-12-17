import pl.morpheconnect.companion.SmartVolumeMath;

public class SmartVolumeTest {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
    public static void main(String[] args) {
        check(!SmartVolumeMath.valid(-9600,-9000),"silence rejected");
        check(!SmartVolumeMath.valid(-1200,100),"overload rejected");
        check(SmartVolumeMath.valid(-1800,-200),"valid signal");
        check(SmartVolumeMath.median(new int[]{-1500,-1200,-1300,-5000,-1400,-1100,-1000})==-1300,"median rejects outlier");
        float reduced=SmartVolumeMath.adjust(1f,-2200,-1200);
        check(reduced<1f && reduced>0.70f,"bounded reduction");
        check(SmartVolumeMath.adjust(1f,-1200,-2200)==1f,"never amplifies above unity");
        check(SmartVolumeMath.adjust(.25f,-3000,-1000)==.25f,"attenuation floor");
        check(SmartVolumeMath.adjust(.5f,-1500,-1600)==.5f,"deadband");
        check(SmartVolumeMath.adjust(.5f,-1000,-2200)>.5f,"slow recovery");
        check(SmartVolumeMath.clamp(Double.NaN)==1f,"invalid gain fallback");
        System.out.println("SmartVolume math: 9 assertions passed");
    }
}
