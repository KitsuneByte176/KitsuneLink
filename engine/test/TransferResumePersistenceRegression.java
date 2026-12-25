package lt.features;

import lt.Config;
import lt.Engine;
import lt.Json;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Restart-level regression for the receiver recovery manifest. */
public final class TransferResumePersistenceRegression {
    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        Path home = Files.createTempDirectory("lt-resume-home");
        Path downloads = home.resolve("downloads");
        Files.createDirectories(downloads);
        Config cfg = new Config(home);
        cfg.setDownloadDir(downloads);
        Path base = downloads.resolve("Peer");
        Files.createDirectories(base);
        Path partial = base.resolve("folder").resolve("sample.bin.part");
        Files.createDirectories(partial.getParent());
        Files.write(partial, new byte[]{1, 2, 3, 4});
        String hash = "a".repeat(64);

        Engine firstEngine = new Engine(cfg, 45455, 0, 45454, Map.of());
        TransferFeature first = new TransferFeature();
        first.start(firstEngine);
        Field resumesField = TransferFeature.class.getDeclaredField("resumes");
        resumesField.setAccessible(true);
        Map<String, TransferFeature.Resume> firstResumes = (Map<String, TransferFeature.Resume>) resumesField.get(first);
        TransferFeature.Resume record = new TransferFeature.Resume(base);
        record.expires = System.currentTimeMillis() + 60_000;
        record.topMap.put("folder", "folder");
        record.topMap.put("folder/sample.bin", "sample.bin");
        record.partialHashes.put("folder/sample.bin", hash);
        record.parts.add(partial);
        record.done.put("previous.txt", 12L);
        record.doneHashes.put("previous.txt", "b".repeat(64));
        firstResumes.put("peer|bundle|2|16", record);
        Method persist = TransferFeature.class.getDeclaredMethod("persistResumes");
        persist.setAccessible(true);
        persist.invoke(first);
        firstEngine.scheduler.shutdownNow();

        Engine secondEngine = new Engine(cfg, 45455, 0, 45454, Map.of());
        TransferFeature second = new TransferFeature();
        second.start(secondEngine);
        Map<String, TransferFeature.Resume> restored = (Map<String, TransferFeature.Resume>) resumesField.get(second);
        TransferFeature.Resume loaded = restored.get("peer|bundle|2|16");
        if (loaded == null) throw new AssertionError("resume record was not restored");
        if (!hash.equals(loaded.partialHashes.get("folder/sample.bin"))) throw new AssertionError("partial identity was not restored");
        if (!loaded.parts.contains(partial)) throw new AssertionError("partial file was not re-associated");
        if (!Long.valueOf(12L).equals(loaded.done.get("previous.txt"))) throw new AssertionError("completed-file state was not restored");
        if (!"b".repeat(64).equals(loaded.doneHashes.get("previous.txt"))) throw new AssertionError("completed-file hash was not restored");
        secondEngine.scheduler.shutdownNow();
        System.out.println("Transfer resume persistence regression checks passed");
    }
}
