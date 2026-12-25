package lt;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** One-time codes expire, are consumed once, and exchange into the unchanged persistent credential. */
public final class OneTimePairingCodeRegression {
    public static void main(String[] args) throws Exception {
        Path home = Files.createTempDirectory("kitsunelink-one-time-code-");
        try {
            Config cfg = new Config(home);
            String persistent = cfg.code();
            String temporary = cfg.generateOneTimeCode();
            check(temporary.length() == Config.CODE_LENGTH, "temporary code has normal code length");
            check(!temporary.equals(persistent), "temporary code differs from persistent code");
            check(cfg.oneTimeCode().equals(temporary), "temporary code is available");
            check(cfg.oneTimeCodeExpiresAt() > System.currentTimeMillis(), "temporary code has future expiry");

            Config restarted = new Config(home);
            check(restarted.oneTimeCode().equals(temporary), "temporary code survives engine restart until expiry");
            check(restarted.code().equals(persistent), "generating temporary code does not rotate persistent code");
            check(restarted.reserveOneTimeCode(temporary, "peer-a"), "first authenticated peer reserves code");
            check("peer-a".equals(restarted.oneTimeCodeReservedBy()), "reservation survives restart");
            check(!restarted.reserveOneTimeCode(temporary, "peer-b"), "another peer cannot claim reserved code");
            check(!restarted.consumeOneTimeCode(temporary, "peer-b"), "another peer cannot consume reserved code");
            check(restarted.consumeOneTimeCode(temporary, "peer-a"), "reserved peer consumes code on confirmation");
            check(!restarted.consumeOneTimeCode(temporary, "peer-a"), "second use is rejected");
            check(restarted.oneTimeCode() == null, "consumed code is no longer available");
            check(restarted.code().equals(persistent), "persistent device code remains unchanged");

            restarted.setPeerCode("peer-a", temporary);
            check(restarted.peerPairingConfirmationPending("peer-a"), "new peer credential requires confirmation");
            restarted.completePeerPairing("peer-a", persistent);
            check(!restarted.peerPairingConfirmationPending("peer-a"), "pairing confirmation flag is cleared");
            check(restarted.peerCode("peer-a").equals(persistent), "temporary credential is replaced with persistent session credential");

            String expiring = restarted.generateOneTimeCode();
            Map<String, Object> persisted = Json.parseObject(Files.readString(home.resolve("config.json")));
            persisted.put("oneTimeCodeExpiresAt", System.currentTimeMillis() - 1);
            Files.writeString(home.resolve("config.json"), Json.write(persisted));
            Config expired = new Config(home);
            check(expired.oneTimeCode() == null, "expired code is rejected after restart");
            check(!expired.consumeOneTimeCode(expiring, null), "expired code cannot be consumed");
            System.out.println("OneTimePairingCodeRegression: PASS");
        } finally {
            try (var walk = Files.walk(home)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} });
            }
        }
    }
    private static void check(boolean value, String label) { if (!value) throw new AssertionError(label); }
}
