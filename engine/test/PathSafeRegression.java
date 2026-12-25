import lt.features.PathSafe;
import java.nio.file.*;
import java.util.*;

public final class PathSafeRegression {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("lt-pathsafe-");
        try {
            Map<String,String> map = new HashMap<>();
            Path first = PathSafe.target(root, map, "folder/a:b.txt");
            Files.createDirectories(first.getParent());
            Files.writeString(first, "first");
            Path second = PathSafe.target(root, map, "folder/a_b.txt");
            if (first.equals(second)) throw new AssertionError("sanitised nested names collided");
            Path repeat = PathSafe.target(root, map, "folder/a:b.txt");
            if (!first.equals(repeat)) throw new AssertionError("same source path did not map consistently");
            if (!Files.readString(first).equals("first")) throw new AssertionError("existing data changed");

            // Names that are illegal or reserved on Windows must be mapped safely
            // on every platform, not only when the test happens to run on Windows.
            for (String reserved : List.of("CON", "con.txt", "NUL", "COM1.log", "LPT9", "AUX", "CONIN$", "name.", "name ")) {
                String safe = PathSafe.sanitize(reserved);
                if (safe.equals(reserved) || safe.isBlank() || safe.endsWith(".") || safe.endsWith(" "))
                    throw new AssertionError("not portable: " + reserved + " -> " + safe);
            }
            if (!PathSafe.sanitize("café").equals(PathSafe.sanitize("cafe\u0301")))
                throw new AssertionError("canonically equivalent Unicode names differ");

            // Simulate a case-insensitive filesystem on Linux: collision checks
            // must still avoid overwriting Foo when the incoming name is foo.
            Path portable = root.resolve("portable");
            Files.createDirectories(portable);
            Files.writeString(portable.resolve("Foo.txt"), "keep");
            String collision = PathSafe.unique(portable, "foo.txt");
            if (collision.equals("foo.txt") || !collision.startsWith("foo ("))
                throw new AssertionError("case-insensitive collision was not avoided: " + collision);
            Files.writeString(portable.resolve("report.txt.part"), "partial");
            String partialCollision = PathSafe.unique(portable, "REPORT.txt");
            if (partialCollision.equals("REPORT.txt"))
                throw new AssertionError("case-insensitive partial-file collision was not avoided");

            System.out.println("PathSafe portable-name and collision checks passed");
        } finally {
            try (var walk = Files.walk(root)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} });
            }
        }
    }
}
