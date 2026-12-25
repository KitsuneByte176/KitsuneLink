package lt;

import java.util.function.BooleanSupplier;

/** Shared speed limit for everything this PC sends or downloads (0 = unlimited). Thread-safe. */
public final class Throttle {
    private final Config cfg;
    private long next; // nanoTime when the "bytes already paid for" run out

    public Throttle(Config cfg) { this.cfg = cfg; }

    /** Call before moving n bytes; sleeps just long enough to keep the average under the limit. */
    public void acquire(long n, BooleanSupplier cancelled) {
        long kb = cfg.effectiveSpeedLimitKB();
        if (kb <= 0 || n <= 0) return;
        long wait;
        synchronized (this) {
            long now = System.nanoTime();
            if (next < now) next = now;
            wait = next - now;
            next += n * 1_000_000_000L / (kb * 1024);
        }
        try {
            while (wait > 1_000_000L && !cancelled.getAsBoolean()) { // sleep in slices so Cancel stays quick
                long slice = Math.min(wait, 200_000_000L);
                Thread.sleep(slice / 1_000_000L, (int) (slice % 1_000_000L));
                wait -= slice;
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
}
