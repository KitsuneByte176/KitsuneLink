package lt.features;

import java.io.IOException;

/** Verifies hostile or inconsistent transfer metadata is rejected before destination writes. */
public final class TransferProtocolLimitsRegression {
    private static void rejects(Checked action, String message) throws Exception {
        try { action.run(); throw new AssertionError("Accepted invalid metadata: " + message); }
        catch (IOException expected) { /* expected */ }
    }
    @FunctionalInterface private interface Checked { void run() throws Exception; }

    public static void main(String[] args) throws Exception {
        TransferFeature.validateOffer(0, 0);
        TransferFeature.validateOffer(1, 1024);
        TransferFeature.validateOffer(TransferFeature.MAX_OFFER_FILES, TransferFeature.MAX_OFFER_BYTES);
        rejects(() -> TransferFeature.validateOffer(-1, 0), "negative count");
        rejects(() -> TransferFeature.validateOffer(TransferFeature.MAX_OFFER_FILES + 1L, 0), "excessive count");
        rejects(() -> TransferFeature.validateOffer(0, -1), "negative total");
        rejects(() -> TransferFeature.validateOffer(0, TransferFeature.MAX_OFFER_BYTES + 1), "excessive total");

        String hash = "a".repeat(64);
        TransferFeature.validateIncomingPath("folder/empty");
        TransferFeature.validateIncomingFileMetadata("folder/file.bin", 10, 10, hash);
        rejects(() -> TransferFeature.validateIncomingPath("x".repeat(TransferFeature.MAX_RELATIVE_PATH_BYTES + 1)), "oversized directory path");
        rejects(() -> TransferFeature.validateIncomingFileMetadata("x", -1, 10, hash), "negative file size");
        rejects(() -> TransferFeature.validateIncomingFileMetadata("x", 11, 10, hash), "file larger than offer");
        rejects(() -> TransferFeature.validateIncomingFileMetadata("x".repeat(TransferFeature.MAX_RELATIVE_PATH_BYTES + 1), 1, 1, hash), "oversized path");
        rejects(() -> TransferFeature.validateIncomingFileMetadata("x", 1, 1, "not-a-hash"), "invalid SHA-256");
        rejects(() -> TransferFeature.validateReceivedTotals(0, 10, 1, 10), "missing file");
        rejects(() -> TransferFeature.validateReceivedTotals(1, 9, 1, 10), "short byte total");
        rejects(() -> TransferFeature.validateReceivedTotals(2, 10, 1, 10), "extra file");
        System.out.println("Transfer protocol bounds and declared-total integrity checks passed");
    }
}
