package lt.features;

import lt.Json;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Verifies remote share pagination returns every child exactly once. */
public final class SharingPaginationRegression {
    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("lt-list-page-");
        try {
            final int count = 5_017;
            for (int i = 0; i < count; i++) Files.createFile(root.resolve(String.format("item-%05d.bin", i)));
            Set<String> names = new HashSet<>();
            int offset = 0;
            boolean more;
            do {
                Map<String, Object> page = SharingFeature.listPage(root, offset, 5_000);
                List<Object> items = (List<Object>) page.get("items");
                for (Object item : items) {
                    String name = Json.str((Map<String, Object>) item, "name", "");
                    if (!names.add(name)) throw new AssertionError("duplicate item across pages: " + name);
                }
                more = Json.bool(page, "hasMore", false);
                if (items.isEmpty() && more) throw new AssertionError("empty page claimed more results");
                offset += items.size();
            } while (more);
            if (names.size() != count) throw new AssertionError("expected " + count + " entries, got " + names.size());
            System.out.println("Sharing pagination regression checks passed (" + names.size() + " entries)");
        } finally {
            try (var walk = Files.walk(root)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} });
            }
        }
    }
}
