package lt.features;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.text.Normalizer;

/** Path checks for names that arrive from the network. Never trust them. */
public final class PathSafe {
    private PathSafe() {}

    private static final boolean WINDOWS = java.io.File.separatorChar == '\\';

    /** Make one file/folder name safe to create on any OS. */
    public static String sanitize(String seg) {
        StringBuilder sb = new StringBuilder();
        for (char c : seg.toCharArray()) {
            if (c < 0x20 || "<>:\"|?*\\/".indexOf(c) >= 0) sb.append('_');
            else sb.append(c);
        }
        // Canonicalize equivalent Unicode spellings so peers on different filesystems
        // do not create visually identical names with different byte sequences.
        String s = Normalizer.normalize(sb.toString(), Normalizer.Form.NFC);
        // Windows does not allow trailing dots or spaces
        int end = s.length();
        while (end > 0 && (s.charAt(end - 1) == '.' || s.charAt(end - 1) == ' ')) end--;
        s = s.substring(0, end);
        if (s.isEmpty()) s = "_";
        if (s.length() > 200) s = s.substring(0, 200);
        if (s.matches("(?i)^(con|prn|aux|nul|conin\\$|conout\\$|com[1-9¹²³]|lpt[1-9¹²³])(\\..*)?$")) s = "_" + s;
        return s;
    }

    /** Split a '/'-separated relative path from the network; reject anything that could escape. */
    public static List<String> segments(String rel) throws IOException {
        if (rel == null || rel.isEmpty() || rel.startsWith("/") || rel.endsWith("/")) throw new IOException("Unsafe path");
        List<String> out = new ArrayList<>();
        for (String s : rel.split("/", -1)) {
            if (s.isEmpty() || s.equals(".") || s.equals("..") || s.indexOf('\0') >= 0 || s.indexOf('\\') >= 0)
                throw new IOException("Unsafe path: " + rel);
            out.add(s);
        }
        return out;
    }

    /** Same checks for a path inside a share (may be empty = the share itself). */
    public static List<String> shareSegments(String rel) throws IOException {
        if (rel == null || rel.isEmpty()) return List.of();
        List<String> out = new ArrayList<>();
        for (String s : rel.split("/", -1)) {
            if (s.isEmpty() || s.equals(".") || s.equals("..") || s.indexOf('\0') >= 0 || s.indexOf('\\') >= 0
                    || (WINDOWS && s.indexOf(':') >= 0))
                throw new IOException("Bad path");
            out.add(s);
        }
        return out;
    }

    /** Pick a name in `dir` that isn't taken, adding " (2)", " (3)"... */
    public static String unique(Path dir, String name) {
        if (!taken(dir, name)) return name;
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 2; ; i++) {
            String n = stem + " (" + i + ")" + ext;
            if (!taken(dir, n)) return n;
        }
    }

    private static boolean taken(Path dir, String name) {
        // Enforce Windows/macOS-style case and compatibility-insensitive collision
        // handling even when tests or transfers run on a case-sensitive filesystem.
        String wanted = portableKey(name);
        String wantedPart = portableKey(name + ".part");
        if (Files.exists(dir.resolve(name)) || Files.exists(dir.resolve(name + ".part"))) return true;
        if (!Files.isDirectory(dir)) return false;
        try (var entries = Files.list(dir)) {
            return entries.anyMatch(path -> {
                String existing = path.getFileName().toString();
                String key = portableKey(existing);
                return key.equals(wanted) || key.equals(wantedPart);
            });
        } catch (IOException ignored) {
            // Fail conservatively: inability to inspect a destination must not
            // cause a potentially destructive name reuse.
            return true;
        }
    }

    private static String portableKey(String name) {
        return Normalizer.normalize(name, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    /**
     * Where to write an incoming file. The first path segment (top-level file or folder name) is made
     * unique once per transfer so nothing existing is overwritten.
     */
    public static Path target(Path base, Map<String, String> topMap, String rel) throws IOException {
        List<String> raw = segments(rel);
        Path root = base.toAbsolutePath().normalize();
        Files.createDirectories(root);
        if (Files.isSymbolicLink(root)) throw new IOException("Unsafe download directory: symbolic link");
        Path parent = root;
        StringBuilder rawPrefix = new StringBuilder();
        for (int i = 0; i < raw.size(); i++) {
            String original = raw.get(i);
            if (rawPrefix.length() > 0) rawPrefix.append('/');
            rawPrefix.append(original);
            String key = rawPrefix.toString();
            String mapped = topMap.get(key);
            if (mapped == null) {
                String clean = sanitize(original);
                mapped = unique(parent, clean);
                topMap.put(key, mapped);
            }
            parent = parent.resolve(mapped).normalize();
            if (!parent.startsWith(root)) throw new IOException("Unsafe path: " + rel);
            // Lexical containment is not enough: an existing symlink inside the download tree
            // could redirect a write outside it. Reject symlinks at every path component.
            if (Files.isSymbolicLink(parent)) throw new IOException("Unsafe path: symbolic link in destination: " + rel);
            if (i < raw.size() - 1 && Files.exists(parent, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    && !Files.isDirectory(parent, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Unsafe path: parent is not a directory: " + rel);
        }
        return parent;
    }
}
