package lt.fx;

import javafx.scene.control.*;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.stage.DirectoryChooser;
import javafx.stage.FileChooser;
import javafx.stage.Window;

import java.io.File;
import java.nio.file.Path;
import java.text.DecimalFormat;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

final class UiSupport {
    private UiSupport() {}

    @SuppressWarnings("unchecked") static List<Map<String, Object>> maps(Object value) {
        if (!(value instanceof List<?> list)) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : list) if (item instanceof Map<?, ?>) out.add((Map<String, Object>) item);
        return out;
    }
    @SuppressWarnings("unchecked") static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> ? (Map<String, Object>) value : Map.of();
    }
    static String str(Map<String, Object> map, String key) { return str(map, key, ""); }
    static String str(Map<String, Object> map, String key, String fallback) {
        Object v = map == null ? null : map.get(key);
        return v == null ? fallback : String.valueOf(v);
    }
    static long num(Map<String, Object> map, String key) {
        Object v = map == null ? null : map.get(key);
        return v instanceof Number n ? n.longValue() : 0;
    }
    static double decimal(Map<String, Object> map, String key) {
        Object v = map == null ? null : map.get(key);
        return v instanceof Number n ? n.doubleValue() : 0;
    }
    static boolean bool(Map<String, Object> map, String key) {
        return bool(map, key, false);
    }
    static boolean bool(Map<String, Object> map, String key, boolean fallback) {
        Object v = map == null ? null : map.get(key);
        return v instanceof Boolean b ? b : fallback;
    }

    static String size(long bytes) {
        if (bytes < 1000) return bytes + " B";
        double n = bytes;
        String[] units = {"KB", "MB", "GB", "TB"};
        int i = -1;
        while (n >= 1000 && i < units.length - 1) { n /= 1000; i++; }
        return new DecimalFormat(n >= 100 ? "0" : "0.0").format(n) + " " + units[i];
    }
    static String speed(double value) { return value > 0 ? size((long) value) + "/s" : ""; }
    static String eta(double seconds) {
        long s = Math.max(0, (long) seconds);
        if (s < 60) return s + "s";
        if (s < 3600) return (s / 60) + "m " + String.format(Locale.ROOT, "%02d", s % 60) + "s";
        return (s / 3600) + "h " + String.format(Locale.ROOT, "%02d", (s % 3600) / 60) + "m";
    }

    static void info(Window owner, String title, String message) {
        Alert a = new Alert(Alert.AlertType.INFORMATION);
        a.initOwner(owner); a.setTitle(title); a.setHeaderText(null); a.setContentText(message); a.showAndWait();
    }
    static void warn(Window owner, String title, String message) {
        Alert a = new Alert(Alert.AlertType.WARNING);
        a.initOwner(owner); a.setTitle(title); a.setHeaderText(null); a.setContentText(message); a.showAndWait();
    }
    static boolean confirm(Window owner, String title, String message) {
        Alert a = new Alert(Alert.AlertType.CONFIRMATION);
        a.initOwner(owner); a.setTitle(title); a.setHeaderText(null); a.setContentText(message);
        return a.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK;
    }
    static String input(Window owner, String title, String prompt, String initial) {
        TextInputDialog d = new TextInputDialog(initial == null ? "" : initial);
        d.initOwner(owner); d.setTitle(title); d.setHeaderText(null); d.setContentText(prompt);
        return d.showAndWait().orElse(null);
    }
    static void copy(String value) {
        ClipboardContent content = new ClipboardContent(); content.putString(value == null ? "" : value);
        Clipboard.getSystemClipboard().setContent(content);
    }
    static Path chooseFolder(Window owner, String title, String initial) {
        DirectoryChooser chooser = new DirectoryChooser(); chooser.setTitle(title);
        if (initial != null && !initial.isBlank()) {
            File f = new File(initial);
            if (f.isDirectory()) chooser.setInitialDirectory(f);
        }
        File result = chooser.showDialog(owner);
        return result == null ? null : result.toPath();
    }
    static List<Path> chooseFiles(Window owner, String title) {
        FileChooser chooser = new FileChooser(); chooser.setTitle(title);
        List<File> files = chooser.showOpenMultipleDialog(owner);
        return files == null ? List.of() : files.stream().map(File::toPath).toList();
    }
    static Path chooseSave(Window owner, String title, String initialName) {
        FileChooser chooser = new FileChooser(); chooser.setTitle(title);
        if (initialName != null && !initialName.isBlank()) chooser.setInitialFileName(initialName);
        File result = chooser.showSaveDialog(owner);
        return result == null ? null : result.toPath();
    }
    static String when(long epochMillis) {
        if (epochMillis <= 0) return "";
        return DateTimeFormatter.ofPattern("d MMM yyyy  HH:mm").withZone(ZoneId.systemDefault())
                .format(Instant.ofEpochMilli(epochMillis));
    }
}
