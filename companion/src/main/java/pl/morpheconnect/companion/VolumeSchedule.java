package pl.morpheconnect.companion;

/** Pure minute-of-day schedule, independent of Android; overlaps take the lowest cap. */
public final class VolumeSchedule {
    private VolumeSchedule() {}
    public static boolean active(int minute, int start, int end) {
        if (minute < 0 || minute >= 1440 || start < 0 || start >= 1440 || end < 0 || end >= 1440) return false;
        if (start == end) return true;
        return start < end ? minute >= start && minute < end : minute >= start || minute < end;
    }
    public static int percent(int minute, int[][] periods) {
        int cap = 100;
        for (int[] p : periods) if (p.length == 3 && p[2] >= 0 && p[2] <= 100 && active(minute,p[0],p[1]))
            cap = Math.min(cap,p[2]);
        return cap;
    }
    public static int index(int min, int max, int percent) {
        return min + (max-min)*Math.max(0,Math.min(100,percent))/100;
    }
}
