package pl.morpheconnect.companion;

/** Pure timing math. Elapsed time is authoritative within a boot. */
public final class PlaybackTiming {
    private PlaybackTiming() {}
    public static long remaining(long elapsedDeadline,long wallDeadline,int storedBoot,
            long elapsedNow,long wallNow,int bootNow) {
        if(wallDeadline<=0)return -1;
        long remaining = storedBoot>=0 && storedBoot==bootNow
            ? elapsedDeadline-elapsedNow : wallDeadline-wallNow;
        return Math.max(0,remaining);
    }
    public static float fade(long remaining,long window) {
        if(window<=0)return 1f;
        return Math.max(0f,Math.min(1f,(float)remaining/window));
    }
}
