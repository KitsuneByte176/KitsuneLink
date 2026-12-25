package lt.features;

import lt.Config;
import lt.Engine;
import lt.Json;
import lt.net.Server;

import java.lang.reflect.Field;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;

/** Interrupts a real folder-pull download and verifies reconnect plus partial-file resume. */
public final class FolderPullInterruptedResumeRegression {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("kitsunelink-folder-pull-interrupt");
        Path share = root.resolve("share"), downloads = root.resolve("downloads");
        Files.createDirectories(share); Files.createDirectories(downloads);
        byte[] payload = new byte[5 * 1024 * 1024 + 29];
        new java.util.Random(62026).nextBytes(payload);
        Path source = share.resolve("large.bin"); Files.write(source, payload);

        Config senderConfig = new Config(root.resolve("sender"));
        Config receiverConfig = new Config(root.resolve("receiver"));
        senderConfig.addShare("Test Share", share);
        receiverConfig.setDownloadDir(downloads);
        receiverConfig.setSpeedLimitKB(512);
        int senderPort = freePort(), receiverPort = freePort();
        receiverConfig.rememberPeer(senderConfig.deviceId(), senderConfig.deviceName(), "127.0.0.1", senderPort, false);
        receiverConfig.setPeerCode(senderConfig.deviceId(), senderConfig.code());
        senderConfig.rememberPeer(receiverConfig.deviceId(), receiverConfig.deviceName(), "127.0.0.1", receiverPort, false);
        senderConfig.setPeerCode(receiverConfig.deviceId(), receiverConfig.code());

        Engine sender = new Engine(senderConfig, senderPort, 0, 0, Map.of());
        Engine receiver = new Engine(receiverConfig, receiverPort, 0, 0, Map.of());
        try {
            sender.start(List.of(new SharingFeature()));
            receiver.start(List.of(new FolderPullFeature()));
            Engine.Req request = new Engine.Req(); request.method = "POST"; request.path = "/api/remote/pull";
            request.body = Json.map("peerId", senderConfig.deviceId(), "share", "Test Share", "path", "", "dest", downloads.toString());
            @SuppressWarnings("unchecked") Map<String, Object> accepted = (Map<String, Object>) receiver.routes.get("POST /api/remote/pull").handle(request);
            String pullId = Json.str(accepted, "id", "");

            Path part = null;
            long deadline = System.currentTimeMillis() + 20_000;
            while (System.currentTimeMillis() < deadline) {
                try (var walk = Files.walk(downloads)) {
                    part = walk.filter(p -> p.getFileName().toString().equals("large.bin.part") && Files.isRegularFile(p))
                            .findFirst().orElse(null);
                }
                if (part != null && Files.size(part) >= 256 * 1024) break;
                Thread.sleep(40);
            }
            if (part == null || Files.size(part) < 256 * 1024)
                throw new AssertionError("folder pull never created a meaningful partial file");
            long offset = Files.size(part);

            Field serverField = Engine.class.getDeclaredField("server"); serverField.setAccessible(true);
            Server oldServer = (Server) serverField.get(sender); oldServer.stop();
            Thread.sleep(250);
            Server restarted = new Server(sender); restarted.start(senderPort); serverField.set(sender, restarted);

            Map<String, Object> pull = null;
            long finishDeadline = System.currentTimeMillis() + 50_000;
            while (System.currentTimeMillis() < finishDeadline) {
                @SuppressWarnings("unchecked") List<Map<String, Object>> items = (List<Map<String, Object>>) receiver.state().get("pulls");
                for (Map<String, Object> item : items) if (pullId.equals(item.get("id"))) pull = item;
                if (pull != null && Boolean.TRUE.equals(pull.get("finished"))) break;
                Thread.sleep(75);
            }
            if (pull == null || !"Done".equals(pull.get("status")))
                throw new AssertionError("folder pull did not recover after reconnect: " + pull);
            Path received = Path.of(String.valueOf(pull.get("dest"))).resolve("large.bin");
            if (!Files.isRegularFile(received)) throw new AssertionError("folder-pull destination missing");
            if (!MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(payload),
                    MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(received))))
                throw new AssertionError("resumed folder-pull checksum differs from source");
            if (Files.exists(part)) throw new AssertionError("folder-pull partial file was not committed");

            // The peer remains paired but may no longer browse this device's shares.
            senderConfig.updatePeerPermissions(receiverConfig.deviceId(), true, false, true);
            @SuppressWarnings("unchecked") Map<String, Object> deniedAccepted = (Map<String, Object>) receiver.routes.get("POST /api/remote/pull").handle(request);
            String deniedId = Json.str(deniedAccepted, "id", "");
            Map<String, Object> denied = null;
            long deniedDeadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deniedDeadline) {
                @SuppressWarnings("unchecked") List<Map<String, Object>> items = (List<Map<String, Object>>) receiver.state().get("pulls");
                for (Map<String, Object> item : items) if (deniedId.equals(item.get("id"))) denied = item;
                if (denied != null && Boolean.TRUE.equals(denied.get("finished"))) break;
                Thread.sleep(50);
            }
            if (denied == null || !"Failed".equals(denied.get("status")))
                throw new AssertionError("per-device share-browsing permission was not enforced: " + denied);
            System.out.println("Interrupted folder pull resumed from byte offset " + offset + ", passed SHA-256, and respected browse revocation");
        } finally {
            receiver.stop(); sender.stop();
        }
    }

    private static int freePort() throws Exception { try (ServerSocket s = new ServerSocket(0)) { return s.getLocalPort(); } }
}
