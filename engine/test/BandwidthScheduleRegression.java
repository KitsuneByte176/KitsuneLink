package lt;

import java.time.LocalTime;
import java.nio.file.Files;
import java.nio.file.Path;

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
        Path home = null;
        try {
            home = Files.createTempDirectory("kitsunelink-bandwidth-");
            Config cfg = new Config(home);
            cfg.setBandwidthSchedule(true, "22:00", "07:00", 2048);
            Config restarted = new Config(home);
            check(restarted.bandwidthScheduleEnabled(), "schedule enabled setting persists");
            check(restarted.bandwidthScheduleStart().equals("22:00"), "schedule start persists");
            check(restarted.bandwidthScheduleEnd().equals("07:00"), "schedule end persists");
            check(restarted.bandwidthScheduleLimitKB() == 2048, "schedule speed persists");
            try { restarted.setBandwidthSchedule(true, "09:00", "09:00", 512); throw new AssertionError("empty window accepted"); }
            catch (IllegalArgumentException expected) { }
        } catch (Exception ex) { throw new AssertionError(ex); }
        finally {
            if (home != null) try (var walk = Files.walk(home)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} });
            } catch (Exception ignored) { }
        }
        System.out.println("BandwidthScheduleRegression: PASS");
    }
    private static void check(boolean value, String label) { if (!value) throw new AssertionError(label); }
}
