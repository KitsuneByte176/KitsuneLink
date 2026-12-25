package lt.features;

import lt.Config;
import lt.Engine;
import lt.Json;

import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;

/** Exercises the actual offer/accept/data/checksum/commit path between two engines. */
public final class TransferEndToEndRegression {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("kitsunelink-e2e");
        Path senderHome = root.resolve("sender");
        Path receiverHome = root.resolve("receiver");
        Path downloads = root.resolve("downloads");
        Path sourceDir = root.resolve("source");
        Files.createDirectories(sourceDir.resolve("nested"));
        Files.createDirectories(downloads);
        byte[] payload = new byte[3 * 1024 * 1024 + 137];
        new java.util.Random(4217).nextBytes(payload);
        Path source = sourceDir.resolve("payload.bin");
        Files.write(source, payload);
        Path nested = sourceDir.resolve("nested").resolve("notes.txt");
        Files.writeString(nested, "KitsuneLink end-to-end transfer verification\n");

        Config senderConfig = new Config(senderHome);
        Config receiverConfig = new Config(receiverHome);
        receiverConfig.setDownloadDir(downloads);

        int receiverPort = freePort();
        int senderPort = freePort();
        senderConfig.setPeerCode(receiverConfig.deviceId(), receiverConfig.code());
        senderConfig.rememberPeer(receiverConfig.deviceId(), receiverConfig.deviceName(), "127.0.0.1", receiverPort, false);
        receiverConfig.rememberPeer(senderConfig.deviceId(), senderConfig.deviceName(), "127.0.0.1", senderPort, false);
        receiverConfig.setPeerCode(senderConfig.deviceId(), senderConfig.code());
        receiverConfig.updatePeerProfile(senderConfig.deviceId(), "", "", false, true);

        Engine receiver = new Engine(receiverConfig, receiverPort, freePort(), freePort(), Map.of());
        Engine sender = new Engine(senderConfig, senderPort, freePort(), freePort(), Map.of());
        try {
            receiver.start(List.of(new TransferFeature()));
            sender.start(List.of(new TransferFeature()));

            Engine.Req request = new Engine.Req();
            request.method = "POST";
            request.path = "/api/send";
            request.body = Json.map("peerId", receiverConfig.deviceId(), "paths", List.of(sourceDir.toString()));
            @SuppressWarnings("unchecked")
            Map<String, Object> accepted = (Map<String, Object>) sender.routes.get("POST /api/send").handle(request);
            String transferId = Json.str(accepted, "id", "");
            if (transferId.isBlank()) throw new AssertionError("send API did not return a transfer ID");

            Map<String, Object> transfer = null;
            long deadline = System.currentTimeMillis() + 30_000;
            while (System.currentTimeMillis() < deadline) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> items = (List<Map<String, Object>>) sender.state().get("transfers");
                for (Map<String, Object> item : items)
                    if (transferId.equals(item.get("id"))) transfer = item;
                if (transfer != null && ("done".equals(transfer.get("status")) || "failed".equals(transfer.get("status"))
                        || "declined".equals(transfer.get("status")))) break;
                Thread.sleep(50);
            }
            if (transfer == null || !"done".equals(transfer.get("status")))
                throw new AssertionError("transfer did not complete successfully: " + transfer);

            Path received = downloads.resolve("My PC").resolve(sourceDir.getFileName()).resolve("payload.bin");
            // Device names are generated from the host, so resolve the actual single peer directory.
            try (var children = Files.list(downloads)) {
                Path peerDir = children.filter(Files::isDirectory).findFirst()
                        .orElseThrow(() -> new AssertionError("receiver did not create a peer download directory"));
                received = peerDir.resolve(sourceDir.getFileName()).resolve("payload.bin");
                Path receivedNested = peerDir.resolve(sourceDir.getFileName()).resolve("nested").resolve("notes.txt");
                if (!Files.isRegularFile(receivedNested)
                        || !Files.readString(receivedNested).equals(Files.readString(nested)))
                    throw new AssertionError("nested folder content was not received intact");
            }
            if (!Files.isRegularFile(received)) throw new AssertionError("received file is missing: " + received);
            if (!MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(payload),
                    MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(received))))
                throw new AssertionError("received file checksum differs from source");

            // Revoke only the incoming-file permission; the same authenticated peer must now be declined.
            receiverConfig.updatePeerPermissions(senderConfig.deviceId(), false, true, true);
            @SuppressWarnings("unchecked") Map<String, Object> secondAccepted = (Map<String, Object>) sender.routes.get("POST /api/send").handle(request);
            String deniedId = Json.str(secondAccepted, "id", "");
            Map<String, Object> denied = null;
            long deniedDeadline = System.currentTimeMillis() + 15_000;
            while (System.currentTimeMillis() < deniedDeadline) {
                @SuppressWarnings("unchecked") List<Map<String, Object>> items = (List<Map<String, Object>>) sender.state().get("transfers");
                for (Map<String, Object> item : items) if (deniedId.equals(item.get("id"))) denied = item;
                if (denied != null && ("declined".equals(denied.get("status")) || "failed".equals(denied.get("status")))) break;
                Thread.sleep(50);
            }
            if (denied == null || !"declined".equals(denied.get("status")))
                throw new AssertionError("per-device incoming-file permission was not enforced: " + denied);
            System.out.println("End-to-end encrypted file + folder transfer and per-device receive denial passed (" + payload.length + " bytes)");
        } finally {
            sender.stop();
            receiver.stop();
        }
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) { return socket.getLocalPort(); }
    }
}
