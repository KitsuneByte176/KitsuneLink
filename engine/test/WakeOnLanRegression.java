package lt;

/** Validates Wake-on-LAN magic packet construction and MAC input handling. */
public final class WakeOnLanRegression {
    public static void main(String[] args) {
        byte[] packet = Engine.wakeOnLanPacket("AA:BB:CC:DD:EE:FF");
        check(packet.length == 102, "magic packet length");
        for (int i = 0; i < 6; i++) check((packet[i] & 0xff) == 0xff, "sync stream");
        for (int i = 0; i < 16; i++) {
            for (int j = 0; j < 6; j++)
                check((packet[6 + i * 6 + j] & 0xff) == new int[]{0xaa,0xbb,0xcc,0xdd,0xee,0xff}[j], "repeated MAC");
        }
        check(Engine.wakeOnLanPacket("AABBCCDDEEFF").length == 102, "plain MAC accepted");
        rejects("AA:BB:CC:DD:EE");
        rejects("GG:BB:CC:DD:EE:FF");
        System.out.println("WakeOnLanRegression: PASS");
    }
    private static void rejects(String mac) {
        try { Engine.wakeOnLanPacket(mac); throw new AssertionError("invalid MAC accepted: " + mac); }
        catch (IllegalArgumentException expected) { }
    }
    private static void check(boolean value, String label) { if (!value) throw new AssertionError(label); }
}
