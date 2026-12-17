import pl.morpheconnect.companion.PlaybackTiming;

public final class PlaybackTimingTest {
    private static void expect(long expected,long actual) {
        if(expected!=actual)throw new AssertionError("Expected "+expected+" got "+actual);
    }
    private static void fade(float expected,float actual) {
        if(Math.abs(expected-actual)>0.0001f)throw new AssertionError("Fade "+actual);
    }
    public static void main(String[] args) {
        expect(-1,PlaybackTiming.remaining(0,0,1,1000,100000,1));
        expect(30000,PlaybackTiming.remaining(60000,200000,1,30000,190000,1));
        expect(30000,PlaybackTiming.remaining(60000,200000,1,30000,900000,1));
        expect(0,PlaybackTiming.remaining(60000,200000,1,90000,100000,1));
        expect(10000,PlaybackTiming.remaining(60000,200000,1,1000,190000,2));
        expect(0,PlaybackTiming.remaining(60000,200000,1,1000,250000,2));
        expect(10000,PlaybackTiming.remaining(60000,200000,-1,1000,190000,-1));
        fade(1f,PlaybackTiming.fade(60000,30000));
        fade(1f,PlaybackTiming.fade(30000,30000));
        fade(0.5f,PlaybackTiming.fade(15000,30000));
        fade(0f,PlaybackTiming.fade(0,30000));
        fade(0f,PlaybackTiming.fade(-1000,30000));
        fade(1f,PlaybackTiming.fade(0,0));
        System.out.println("PlaybackTiming: 13 assertions OK");
    }
}
