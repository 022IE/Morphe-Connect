import pl.morpheconnect.companion.VolumeSchedule;
public class VolumeScheduleTest {
    static void check(boolean b){if(!b)throw new AssertionError();}
    public static void main(String[] args) {
        int[][] periods={{22*60,6*60,25},{5*60,9*60,50},{12*60,13*60,0}};
        check(VolumeSchedule.percent(23*60,periods)==25);
        check(VolumeSchedule.percent(0,periods)==25);
        check(VolumeSchedule.percent(5*60,periods)==25);
        check(VolumeSchedule.percent(6*60,periods)==50);
        check(VolumeSchedule.percent(9*60,periods)==100);
        check(VolumeSchedule.percent(12*60,periods)==0);
        check(VolumeSchedule.percent(13*60,periods)==100);
        check(VolumeSchedule.index(0,15,25)==3);
        check(VolumeSchedule.index(1,15,25)==4);
        System.out.println("VolumeSchedule: 9 tests passed");
    }
}
