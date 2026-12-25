package lt.fx;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Resolves the persisted appearance preference without changing application data. */
final class ThemeManager {
    private ThemeManager() {}

    static String resolve(String requested) {
        String choice = requested == null ? "system" : requested.toLowerCase(Locale.ROOT);
        if ("light".equals(choice) || "dark".equals(choice) || "black".equals(choice) || "fox".equals(choice)) return choice;
        String override = System.getProperty("kitsunelink.theme", "").trim().toLowerCase(Locale.ROOT);
        if ("light".equals(override) || "dark".equals(override) || "black".equals(override) || "fox".equals(override)) return override;

        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        try {
            if (os.contains("win")) return windowsPrefersLight() ? "light" : "dark";
            if (os.contains("mac")) return macPrefersLight() ? "light" : "dark";
            return linuxPrefersLight() ? "light" : "dark";
        } catch (Exception ignored) {
            // A deterministic, high-contrast fallback when the desktop preference is unavailable.
            return "dark";
        }
    }

    /** Writes a tiny user-specific accent override stylesheet. */
    static String accentStylesheet(String requested) {
        String accent = requested == null ? "#168F83" : requested.trim();
        if (!accent.matches("#[0-9a-fA-F]{6}")) accent = "#168F83";
        String css = ".root { -fx-accent: " + accent + "; -fx-focus-color: " + accent + "; -fx-faint-focus-color: derive(" + accent + ", 82%); }\n"
                + ".button:default, .button.primary-action, .primary-action { -fx-background-color: " + accent + "; -fx-border-color: " + accent + "; }\n"
                + ".button:default:hover, .button.primary-action:hover, .primary-action:hover { -fx-background-color: derive(" + accent + ", 12%); }\n"
                + ".nav-button-selected, .table-row-cell:selected { -fx-background-color: derive(" + accent + ", 82%); -fx-border-color: derive(" + accent + ", 58%); }\n"
                + ".nav-button-selected { -fx-text-fill: derive(" + accent + ", -35%); }\n"
                + ".brand-mark { -fx-background-color: linear-gradient(to bottom right, derive(" + accent + ", 22%), " + accent + "); }\n"
                + ".pairing-code, .metric-value, .hyperlink { -fx-text-fill: " + accent + "; }\n"
                + ".progress-bar .bar, .check-box:selected .box { -fx-background-color: " + accent + "; -fx-border-color: " + accent + "; }\n"
                + ".text-field:focused, .text-area:focused, .combo-box:focused, .button:focused { -fx-border-color: " + accent + "; }\n";
        try {
            Path dir = Path.of(System.getProperty("user.home", "."), ".kitsunelink");
            Files.createDirectories(dir);
            Path file = dir.resolve("custom-accent.css");
            Files.writeString(file, css, StandardCharsets.UTF_8);
            return file.toUri().toString();
        } catch (Exception ignored) { return null; }
    }

    private static boolean windowsPrefersLight() throws Exception {
        Process p = new ProcessBuilder("reg", "query",
                "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
                "/v", "AppsUseLightTheme").redirectErrorStream(true).start();
        String output = readWithTimeout(p, 700);
        return output.matches("(?is).*AppsUseLightTheme\\s+REG_DWORD\\s+0x1\\b.*");
    }

    private static boolean macPrefersLight() throws Exception {
        Process p = new ProcessBuilder("defaults", "read", "-g", "AppleInterfaceStyle")
                .redirectErrorStream(true).start();
        String output = readWithTimeout(p, 700).trim();
        return !"dark".equalsIgnoreCase(output);
    }

    private static boolean linuxPrefersLight() {
        Map<String, String> env = System.getenv();
        String gtk = env.getOrDefault("GTK_THEME", "").toLowerCase(Locale.ROOT);
        if (gtk.contains("dark")) return false;
        if (!gtk.isBlank()) return true;
        String color = env.getOrDefault("COLORFGBG", "");
        if (!color.isBlank()) {
            String[] parts = color.split(";");
            try { return Integer.parseInt(parts[parts.length - 1]) >= 7; }
            catch (NumberFormatException ignored) { /* use fallback */ }
        }
        return false;
    }

    private static String readWithTimeout(Process process, long timeoutMs) throws Exception {
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("Timed out reading system appearance");
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                process.getInputStream(), StandardCharsets.UTF_8))) {
            StringBuilder out = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) out.append(line).append('\n');
            return out.toString();
        }
    }
}
