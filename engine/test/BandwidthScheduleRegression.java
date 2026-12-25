import lt.Config;
import java.time.LocalTime;

/** Daily and overnight bandwidth-window boundary checks. */
public final class BandwidthScheduleRegression {
    public static void main(String[] args) {
        check(Config.isWithinDailyWindow(LocalTime.of(22, 0), LocalTime.of(22, 0), LocalTime.of(7, 0)), "overnight start is inclusive");
        check(Config.isWithinDailyWindow(LocalTime.of(2, 0), LocalTime.of(22, 0), LocalTime.of(7, 0)), "overnight middle is active");
        check(!Config.isWithinDailyWindow(LocalTime.of(7, 0), LocalTime.of(22, 0), LocalTime.of(7, 0)), "overnight end is exclusive");
        check(!Config.isWithinDailyWindow(LocalTime.of(12, 0), LocalTime.of(22, 0), LocalTime.of(7, 0)), "daytime outside overnight window");
        check(Config.isWithinDailyWindow(LocalTime.of(10, 0), LocalTime.of(9, 0), LocalTime.of(17, 0)), "same-day window active");
        check(!Config.isWithinDailyWindow(LocalTime.of(17, 0), LocalTime.of(9, 0), LocalTime.of(17, 0)), "same-day end is exclusive");
        check(!Config.isWithinDailyWindow(LocalTime.NOON, LocalTime.NOON, LocalTime.NOON), "equal endpoints are never an active window");
        System.out.println("BandwidthScheduleRegression: PASS");
    }
    private static void check(boolean value, String label) { if (!value) throw new AssertionError(label); }
}
