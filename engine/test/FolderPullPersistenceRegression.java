package lt.features;

import lt.Config;
import lt.Engine;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Verifies that folder-pull destination mappings and partial-file identity survive feature restart. */
public final class FolderPullPersistenceRegression {
    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        Path home = Files.createTempDirectory("lt-folder-pull-home");
        Path parent = Files.createDirectories(home.resolve("downloads"));
        Path root = Files.createDirectories(parent.resolve("Example"));
        Path part = root.resolve("docs/report.pdf.part");
        Files.createDirectories(part.getParent());
        Files.write(part, new byte[]{1, 2, 3});

        Config cfg = new Config(home);
        Engine e1 = new Engine(cfg, 0, 0, 0, Map.of());
        FolderPullFeature f1 = new FolderPullFeature();
        f1.start(e1);
        Class<?> pullClass = Class.forName("lt.features.FolderPullFeature$Pull");
        Constructor<?> ctor = pullClass.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        String identity = "a".repeat(64);
        Object p1 = ctor.newInstance("pull1", "peer", "Peer", "share", "folder", "Example", identity);
        set(p1, "parent", parent);
        set(p1, "root", root);
        set(p1, "dest", root.toString());
        Map<String,String> paths = (Map<String,String>) get(p1, "pathMap");
        paths.put("docs", "docs");
        paths.put("docs/report.pdf", "report.pdf");
        Map<String,String> hashes = (Map<String,String>) get(p1, "partialHashes");
        hashes.put("docs/report.pdf", "b".repeat(64));
        Method persist = FolderPullFeature.class.getDeclaredMethod("persist", pullClass);
        persist.setAccessible(true);
        persist.invoke(f1, p1);
        e1.scheduler.shutdownNow();

        Engine e2 = new Engine(cfg, 0, 0, 0, Map.of());
        FolderPullFeature f2 = new FolderPullFeature();
        f2.start(e2);
        Object p2 = ctor.newInstance("pull2", "peer", "Peer", "share", "folder", "Example", identity);
        set(p2, "parent", parent);
        Method restore = FolderPullFeature.class.getDeclaredMethod("restore", pullClass);
        restore.setAccessible(true);
        restore.invoke(f2, p2);
        if (!root.equals(get(p2, "root"))) throw new AssertionError("destination root was not restored");
        if (!"report.pdf".equals(((Map<String,String>) get(p2, "pathMap")).get("docs/report.pdf")))
            throw new AssertionError("path mapping was not restored");
        if (!"b".repeat(64).equals(((Map<String,String>) get(p2, "partialHashes")).get("docs/report.pdf")))
            throw new AssertionError("partial content identity was not restored");
        e2.scheduler.shutdownNow();
        System.out.println("Folder pull persistence regression checks passed");
    }

    private static Object get(Object o, String field) throws Exception {
        Field f = o.getClass().getDeclaredField(field); f.setAccessible(true); return f.get(o);
    }
    private static void set(Object o, String field, Object value) throws Exception {
        Field f = o.getClass().getDeclaredField(field); f.setAccessible(true); f.set(o, value);
    }
}
