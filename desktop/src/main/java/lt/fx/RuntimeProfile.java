package lt.fx;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;

/** Conservative adaptive settings for older PCs; never changes transfer/security semantics. */
final class RuntimeProfile {
    private RuntimeProfile() {}

    static boolean lowResource() {
        if ("1".equals(System.getenv("KITSUNELINK_LOW_RESOURCE"))
                || Boolean.getBoolean("kitsunelink.lowResource")) return true;
        try {
            Object bean = ManagementFactory.getOperatingSystemMXBean();
            Class<?> extended = Class.forName("com.sun.management.OperatingSystemMXBean");
            if (extended.isInstance(bean)) {
                Method method = extended.getMethod("getTotalMemorySize");
                Object value = method.invoke(bean);
                if (value instanceof Number n && n.longValue() > 0
                        && n.longValue() <= 2L * 1024 * 1024 * 1024) return true;
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // Older JVMs may not expose the physical-memory extension.
        }
        return Runtime.getRuntime().availableProcessors() <= 2;
    }

    static int uiWorkerCount() { return lowResource() ? 2 : 4; }
    static long pollIntervalMillis() { return lowResource() ? 2200 : 1200; }
    static int engineHeapMb() { return lowResource() ? 192 : 384; }
}
