package lt.features;

/** Regression checks for the opt-in incoming-file type folder mapping. */
public final class ReceiveOrganizationRegression {
    public static void main(String[] args) {
        check("photo.JPG", "Images");
        check("nested/video.mp4", "Videos");
        check("voice-note.m4a", "Audio");
        check("report.pdf", "Documents");
        check("backup.tar.gz", "Archives");
        check("README", "Other");
        check("archive.unknown", "Other");
        check("../outside.png", "Images");
        System.out.println("ReceiveOrganizationRegression: OK");
    }

    private static void check(String path, String expected) {
        String actual = TransferFeature.categoryForFileName(path);
        if (!expected.equals(actual))
            throw new AssertionError(path + " expected " + expected + " but got " + actual);
    }
}
