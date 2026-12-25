package lt;

import java.nio.file.*;
import java.util.List;

/** The Linux right-click entries are written into (and removed from) the user's profile only. */
public final class ContextMenuRegression {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("kitsunelink-ctx-");
        try {
            Path profile = Files.createDirectories(root.resolve("home"));
            Files.createDirectories(profile.resolve(".local/share/nautilus"));
            Files.createDirectories(profile.resolve(".config/caja"));
            Path launcher = root.resolve("my app/KitsuneLink");
            Files.createDirectories(launcher.getParent());
            Files.writeString(launcher, "#!/bin/sh\n");

            ContextMenu menu = new ContextMenu(profile, false);
            check(!menu.isInstalled(), "not installed at first");
            String what = menu.install(launcher);
            check(menu.isInstalled(), "installed after install()");
            check(what.contains("Open With") && what.contains("Nautilus") && what.contains("Caja"), "reports what was added: " + what);
            Path desktop = profile.resolve(".local/share/applications/kitsunelink-send.desktop");
            String entry = Files.readString(desktop);
            String escaped = launcher.toAbsolutePath().toString().replace("\\", "\\\\");
            check(entry.contains("Exec=\"" + escaped + "\" --send %F"), "Exec line quotes the launcher path");
            Path script = profile.resolve(".local/share/nautilus/scripts/Send with KitsuneLink");
            check(Files.readString(script).contains("--send \"$@\"") && (ContextMenu.isWindows() || Files.isExecutable(script)), "Nautilus script forwards the selection and is executable");
            check(!Files.exists(profile.resolve(".local/share/nemo")), "file managers that are not present get nothing");
            check(!Files.exists(profile.resolve(".local/share/kio")), "Dolphin menu is not created when KDE is absent");

            menu.remove();
            check(!menu.isInstalled() && !Files.exists(script), "remove() deletes every entry");

            // Windows command lines (executed with reg.exe on Windows only).
            ContextMenu win = new ContextMenu(profile, true);
            List<List<String>> cmds = win.windowsInstallCommands(Paths.get("C:\\Program Files\\KitsuneLink\\KitsuneLink.exe"));
            check(cmds.size() == 6, "three reg commands for files and for folders");
            check(cmds.stream().anyMatch(c -> c.contains("HKCU\\Software\\Classes\\*\\shell\\KitsuneLinkSend\\command")
                    && c.stream().anyMatch(a -> a.endsWith("--send \"%1\"") && a.startsWith("\""))), "command value quotes the exe and %1");
            check(cmds.stream().allMatch(c -> c.get(2).startsWith("HKCU\\")), "only the current user's registry hive is touched");
            System.out.println("ContextMenuRegression: PASS");
        } finally {
            try (var walk = Files.walk(root)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } });
            }
        }
    }
    private static void check(boolean ok, String label) { if (!ok) throw new AssertionError(label); }
}
