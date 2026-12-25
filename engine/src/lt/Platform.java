package lt;

import java.awt.Desktop;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/** Small OS helpers: open a folder, show a notification when there is no tray, format sizes. */
public final class Platform {
    private Platform() { }

    public static final String OS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    public static boolean windows() { return OS.contains("win"); }
    public static boolean mac() { return OS.contains("mac"); }
    public static String label() { return windows() ? "Windows" : mac() ? "macOS" : OS.contains("linux") ? "Linux" : "Other"; }

    /** Open a folder (or file) in the system file manager. Never throws. */
    public static boolean open(Path p) {
        try {
            if (p == null || !Files.exists(p)) return false;
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
                Desktop.getDesktop().open(p.toFile());
                return true;
            }
            String cmd = windows() ? "explorer" : mac() ? "open" : "xdg-open";
            new ProcessBuilder(cmd, p.toString()).redirectErrorStream(true).start();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Notification without a tray icon (Linux notify-send, macOS osascript). Silent if nothing is available. */
    public static void notifyFallback(String title, String text) {
        try {
            if (mac()) {
                String script = "display notification " + q(text) + " with title " + q(title);
                new ProcessBuilder("osascript", "-e", script).redirectErrorStream(true).start();
            } else if (!windows()) {
                new ProcessBuilder("notify-send", "-a", "KitsuneLink", title, text).redirectErrorStream(true).start();
            }
        } catch (IOException ignored) { /* no notify-send installed: nothing to do */ }
    }

    private static String q(String s) { return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""; }

    public static String fmtBytes(long b) {
        if (b < 1024) return b + " B";
        double v = b;
        String[] u = {"KB", "MB", "GB", "TB"};
        int i = -1;
        while (v >= 1024 && i < u.length - 1) { v /= 1024; i++; }
        return String.format(Locale.ROOT, v >= 100 ? "%.0f %s" : "%.1f %s", v, u[i]);
    }
}
