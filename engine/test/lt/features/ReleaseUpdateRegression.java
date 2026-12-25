package lt.features;

/** Release tag comparison checks without performing network requests. */
public final class ReleaseUpdateRegression {
    public static void main(String[] args) {
        check(ReleaseUpdateFeature.compareVersions("v1.2.0", "1.1.9") > 0, "newer patch/minor release");
        check(ReleaseUpdateFeature.compareVersions("1.1.0", "v1.1.0") == 0, "v prefix ignored");
        check(ReleaseUpdateFeature.compareVersions("1.1.0", "1.1.1") < 0, "older version");
        check(ReleaseUpdateFeature.compareVersions("1.10.0", "1.9.9") > 0, "numeric version components");
        check(ReleaseUpdateFeature.compareVersions("1.1.0-rc1", "1.1.0") == 0, "release core parsed consistently");
        System.out.println("ReleaseUpdateRegression: PASS");
    }
    private static void check(boolean value, String label) { if (!value) throw new AssertionError(label); }
}
