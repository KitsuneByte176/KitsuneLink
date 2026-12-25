package lt;

import java.io.*;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.List;
import java.util.concurrent.*;

/** Single-instance guard and the local window control channel. */
public final class UiLinkRegression {
    public static void main(String[] args) throws Exception {
        Path home = Files.createTempDirectory("kitsunelink-uilink-");
        try {
            BlockingQueue<String> got = new LinkedBlockingQueue<>();
            UiLink first = UiLink.acquire(home, got::add);
            check(first != null, "first window acquires the guard");
            check(UiLink.acquire(home, c -> { }) == null, "second window is refused while the first is alive");
            check(UiLink.send(home, "PING"), "PING is answered");
            check(got.isEmpty(), "PING is not forwarded to the handler");
            check(UiLink.send(home, "SHOW"), "SHOW is accepted");
            check("SHOW".equals(got.poll(3, TimeUnit.SECONDS)), "SHOW reaches the handler");

            List<Path> sent = List.of(Paths.get("/tmp/a b.txt"), Paths.get("/tmp/we ird,na;me&x.bin"));
            check(UiLink.send(home, UiLink.encodeSend(sent)), "SEND is accepted");
            String cmd = got.poll(3, TimeUnit.SECONDS);
            check(cmd != null && UiLink.decodeSend(cmd).equals(sent.stream().map(Path::toAbsolutePath).toList()), "SEND round-trips awkward paths");

            // A wrong token must be rejected and never reach the handler.
            String info = Files.readString(home.resolve("ui.lock"));
            int port = ((Number) Json.parseObject(info).get("port")).intValue();
            try (Socket s = new Socket(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), port)) {
                s.getOutputStream().write("KL1 deadbeef QUIT\n".getBytes(StandardCharsets.UTF_8));
                s.getOutputStream().flush();
                String reply = new BufferedReader(new InputStreamReader(s.getInputStream())).readLine();
                check("NO".equals(reply), "wrong token is refused");
            }
            try (Socket s = new Socket(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), port)) {
                s.getOutputStream().write("POST / HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                s.getOutputStream().flush();
                String reply = new BufferedReader(new InputStreamReader(s.getInputStream())).readLine();
                check("NO".equals(reply), "an HTTP request from a web page is refused");
            }
            check(got.poll(300, TimeUnit.MILLISECONDS) == null, "rejected commands never reach the handler");

            first.close();
            check(!UiLink.send(home, "PING"), "no answer after the window closed");
            UiLink again = UiLink.acquire(home, got::add);
            check(again != null, "a new window can start after the old one closed");
            again.close();

            // A stale ui.lock left behind by a crash must not block a new window.
            Files.writeString(home.resolve("ui.lock"), "{\"port\":1,\"token\":\"x\",\"pid\":1}");
            UiLink recovered = UiLink.acquire(home, got::add);
            check(recovered != null, "stale lock file is replaced");
            check(UiLink.send(home, "PING"), "recovered window answers");
            recovered.close();
            System.out.println("UiLinkRegression: PASS");
        } finally {
            try (var walk = Files.walk(home)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } });
            }
        }
    }
    private static void check(boolean ok, String label) { if (!ok) throw new AssertionError(label); }
}
