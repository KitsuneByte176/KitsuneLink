package lt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Adds or removes the per-user "Send with KitsuneLink" entry in the file manager's right-click menu.
 *
 * Windows: registry keys under HKCU (no administrator rights). Windows 11 shows them under "Show more options".
 * Linux: an "Open With" entry plus scripts/service menus for the file managers found in the user's profile
 * (Nautilus/GNOME Files, Nemo, Caja, Dolphin). Everything lives in the user's own profile, nothing system-wide.
 * The launcher is run as {@code launcher --send <paths...>}.
 */
public final class ContextMenu {
    static final String LABEL = "Send with KitsuneLink";
    private final Path userHome;
    private final boolean windows;
    private final boolean explicitPlatform;

    public ContextMenu() { this(Paths.get(System.getProperty("user.home")), isWindows(), false); }

    /** For tests: choose the profile directory and the platform. */
    public ContextMenu(Path userHome, boolean windows) { this(userHome, windows, true); }

    private ContextMenu(Path userHome, boolean windows, boolean explicitPlatform) {
        this.userHome = userHome;
        this.windows = windows;
        this.explicitPlatform = explicitPlatform;
    }

    public static boolean isWindows() { return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"); }

    public boolean supported() {
        if (explicitPlatform) return true;
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return windows || os.contains("linux") || os.contains("nix") || os.contains("nux");
    }

    // ---------------------------------------------------------------- Windows

    private static final String[] WIN_KEYS = {
            "HKCU\\Software\\Classes\\*\\shell\\KitsuneLinkSend",
            "HKCU\\Software\\Classes\\Directory\\shell\\KitsuneLinkSend"};

    /** The reg.exe command lines used to install (for tests and logging). */
    List<List<String>> windowsInstallCommands(Path launcher) {
        List<List<String>> out = new ArrayList<>();
        String exe = launcher.toAbsolutePath().toString();
        for (String key : WIN_KEYS) {
            out.add(List.of("reg", "add", key, "/ve", "/d", LABEL, "/f"));
            out.add(List.of("reg", "add", key, "/v", "Icon", "/d", exe, "/f"));
            out.add(List.of("reg", "add", key + "\\command", "/ve", "/d", "\"" + exe + "\" --send \"%1\"", "/f"));
        }
        return out;
    }

    private boolean run(List<String> command) {
        try {
            Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(15, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- Linux

    private Path applicationsFile() { return userHome.resolve(".local/share/applications/kitsunelink-send.desktop"); }
    private Path nautilusScript() { return userHome.resolve(".local/share/nautilus/scripts/" + LABEL); }
    private Path nemoScript() { return userHome.resolve(".local/share/nemo/scripts/" + LABEL); }
    private Path cajaScript() { return userHome.resolve(".config/caja/scripts/" + LABEL); }
    private Path dolphinMenu() { return userHome.resolve(".local/share/kio/servicemenus/kitsunelink-send.desktop"); }

    private static String quoteExec(Path launcher) {
        // Desktop Entry Exec quoting: wrap in double quotes, escape \ " ` $
        String s = launcher.toAbsolutePath().toString().replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("`", "\\`").replace("$", "\\$");
        return "\"" + s + "\"";
    }

    String openWithEntry(Path launcher) {
        return "[Desktop Entry]\n"
                + "Type=Application\n"
                + "Name=" + LABEL + "\n"
                + "Comment=Send the selected files or folders to another device on your network\n"
                + "Exec=" + quoteExec(launcher) + " --send %F\n"
                + "Terminal=false\n"
                + "Categories=Network;Utility;\n"
                + "MimeType=inode/directory;application/octet-stream;text/plain;application/pdf;application/zip;"
                + "image/png;image/jpeg;image/gif;video/mp4;video/x-matroska;audio/mpeg;audio/x-wav;\n";
    }

    String fileManagerScript(Path launcher) {
        String q = "'" + launcher.toAbsolutePath().toString().replace("'", "'\\''") + "'";
        return "#!/bin/sh\n# Added by KitsuneLink. Remove from KitsuneLink > Settings.\nexec " + q + " --send \"$@\"\n";
    }

    String dolphinEntry(Path launcher) {
        return "[Desktop Entry]\n"
                + "Type=Service\n"
                + "MimeType=all/allfiles;inode/directory;\n"
                + "Actions=kitsunelinkSend\n"
                + "X-KDE-Priority=TopLevel\n\n"
                + "[Desktop Action kitsunelinkSend]\n"
                + "Name=" + LABEL + "\n"
                + "Exec=" + quoteExec(launcher) + " --send %F\n";
    }

    private void write(Path file, String content, boolean executable) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
        if (executable) {
            try { Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x")); }
            catch (Exception ignored) { }
        }
    }

    // ---------------------------------------------------------------- public API

    /** Install the entries for this launcher. Returns a short description of what was added. */
    public String install(Path launcher) throws IOException {
        if (!supported()) throw new IOException("Right-click Send is not available on this system");
        if (!Files.isRegularFile(launcher)) throw new IOException("The KitsuneLink launcher was not found: " + launcher);
        if (windows) {
            for (List<String> c : windowsInstallCommands(launcher))
                if (!run(c)) throw new IOException("Windows refused to add the right-click menu entry");
            return "Added to the Windows right-click menu (under \"Show more options\" on Windows 11)";
        }
        List<String> added = new ArrayList<>();
        write(applicationsFile(), openWithEntry(launcher), false);
        added.add("Open With");
        run(List.of("update-desktop-database", userHome.resolve(".local/share/applications").toString()));
        if (Files.isDirectory(userHome.resolve(".local/share/nautilus")) || Files.isDirectory(userHome.resolve(".config/nautilus"))) {
            write(nautilusScript(), fileManagerScript(launcher), true); added.add("Files (Nautilus) Scripts");
        }
        if (Files.isDirectory(userHome.resolve(".local/share/nemo")) || Files.isDirectory(userHome.resolve(".config/nemo"))) {
            write(nemoScript(), fileManagerScript(launcher), true); added.add("Nemo Scripts");
        }
        if (Files.isDirectory(userHome.resolve(".config/caja"))) {
            write(cajaScript(), fileManagerScript(launcher), true); added.add("Caja Scripts");
        }
        if (Files.isDirectory(userHome.resolve(".local/share/kio")) || Files.exists(userHome.resolve(".config/dolphinrc"))) {
            write(dolphinMenu(), dolphinEntry(launcher), false); added.add("Dolphin menu");
        }
        return "Added: " + String.join(", ", added);
    }

    public void remove() throws IOException {
        if (windows) {
            for (String key : WIN_KEYS) run(List.of("reg", "delete", key, "/f"));
            return;
        }
        for (Path p : List.of(applicationsFile(), nautilusScript(), nemoScript(), cajaScript(), dolphinMenu()))
            Files.deleteIfExists(p);
        run(List.of("update-desktop-database", userHome.resolve(".local/share/applications").toString()));
    }

    public boolean isInstalled() {
        if (windows) return run(List.of("reg", "query", WIN_KEYS[0]));
        return Files.isRegularFile(applicationsFile());
    }
}
