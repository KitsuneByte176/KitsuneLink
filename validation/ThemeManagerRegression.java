package lt.fx;
import java.nio.file.Files;
import java.nio.file.Path;
public final class ThemeManagerRegression {
    public static void main(String[] args) throws Exception {
        if (!"light".equals(ThemeManager.resolve("light"))) throw new AssertionError("explicit light theme ignored");
        if (!"dark".equals(ThemeManager.resolve("dark"))) throw new AssertionError("explicit dark theme ignored");
        if (!"black".equals(ThemeManager.resolve("black"))) throw new AssertionError("explicit black theme ignored");
        System.setProperty("kitsunelink.theme", "light");
        if (!"light".equals(ThemeManager.resolve("system"))) throw new AssertionError("system override ignored");
        System.setProperty("kitsunelink.theme", "black");
        if (!"black".equals(ThemeManager.resolve("system"))) throw new AssertionError("black system override ignored");
        System.clearProperty("kitsunelink.theme");
        String detected = ThemeManager.resolve("system");
        if (!"light".equals(detected) && !"dark".equals(detected)) throw new AssertionError("invalid system theme");
        String sheet = ThemeManager.accentStylesheet("#A12BC3");
        if (sheet == null || !Files.exists(Path.of(java.net.URI.create(sheet)))) throw new AssertionError("custom accent stylesheet not written");
        String css = Files.readString(Path.of(java.net.URI.create(sheet)));
        if (!css.contains("#A12BC3") || !css.contains(".primary-action")) throw new AssertionError("custom accent CSS missing expected selectors");
        String fallbackSheet = ThemeManager.accentStylesheet("not-a-colour");
        String fallbackCss = Files.readString(Path.of(java.net.URI.create(fallbackSheet)));
        if (!fallbackCss.contains("#168F83")) throw new AssertionError("invalid accent was not safely reset");
        Path blackCss = Path.of("desktop/src/main/resources/lt/fx/black.css");
        if (!Files.exists(blackCss)) throw new AssertionError("true black stylesheet missing");
        String black = Files.readString(blackCss);
        if (!black.contains(".app-header, .sidebar, .status-bar") || !black.contains(".dashboard-hero, .surface-card, .metric-card, .identity-card")
                || !black.contains(".page-scroll > .viewport") || !black.contains("-fx-background-color: #000000"))
            throw new AssertionError("true black overrides missing for workspace surfaces");
        int finalOverrides = black.lastIndexOf("Final true-black surface overrides");
        if (finalOverrides < 0 || black.indexOf(".app-root { -fx-background-color: #0b111b; }") > finalOverrides)
            throw new AssertionError("true black overrides must follow shared workspace rules");
        System.out.println("Theme regressions passed: light, dark, black, system override, platform fallback, and custom accent stylesheet");
    }
}
