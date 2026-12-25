package lt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Finished transfers, kept on disk (history.json in the engine's home folder) so they survive a restart. Thread-safe. */
public final class History {
    public static final int MAX = 500;

    private final Path file;
    private final List<Map<String, Object>> items = new ArrayList<>(); // oldest first

    public History(Path home) {
        this.file = home.resolve("history.json");
        load();
    }

    @SuppressWarnings("unchecked")
    private void load() {
        if (!Files.exists(file)) return;
        try {
            Map<String, Object> d = Json.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            for (Object o : Json.list(d, "items")) if (o instanceof Map) items.add(new LinkedHashMap<>((Map<String, Object>) o));
        } catch (Exception e) {
            Engine.log("history.json unreadable, keeping a copy and starting empty: " + e);
            try { Files.move(file, file.resolveSibling("history.json.bad"), StandardCopyOption.REPLACE_EXISTING); } catch (IOException ignored) { }
            items.clear();
        }
    }

    private void save() {
        try {
            Path tmp = file.resolveSibling("history.json.tmp");
            Files.writeString(tmp, Json.write(Json.map("items", items)), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            Engine.log("Could not save history: " + e);
        }
    }

    public synchronized void add(Map<String, Object> rec) {
        String id = String.valueOf(rec.get("id"));
        items.removeIf(m -> id.equals(String.valueOf(m.get("id"))));
        items.add(new LinkedHashMap<>(rec));
        while (items.size() > MAX) items.remove(0);
        save();
    }

    /** Newest first. */
    public synchronized List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>(items.size());
        for (int i = items.size() - 1; i >= 0; i--) out.add(new LinkedHashMap<>(items.get(i)));
        return out;
    }

    public synchronized Map<String, Object> get(String id) {
        for (Map<String, Object> m : items) if (id.equals(String.valueOf(m.get("id")))) return new LinkedHashMap<>(m);
        return null;
    }

    public synchronized boolean remove(String id) {
        boolean r = items.removeIf(m -> id.equals(String.valueOf(m.get("id"))));
        if (r) save();
        return r;
    }

    public synchronized void clear() {
        items.clear();
        save();
    }
}
