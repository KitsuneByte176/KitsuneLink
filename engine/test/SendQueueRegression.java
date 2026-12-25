package lt.features;

import lt.Config;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Verifies queue capacity, FIFO admission, and cancellation while waiting. */
public final class SendQueueRegression {
    public static void main(String[] args) throws Exception {
        Path home = Files.createTempDirectory("lt-send-queue-");
        try {
            Config cfg = new Config(home);
            cfg.setMaxConcurrent(1);
            SendQueue queue = new SendQueue(cfg);
            if (!queue.acquire("first", () -> false, p -> {})) throw new AssertionError("first slot not granted");

            CountDownLatch secondQueued = new CountDownLatch(1);
            CountDownLatch secondAcquired = new CountDownLatch(1);
            AtomicInteger secondPosition = new AtomicInteger(-1);
            Thread second = new Thread(() -> {
                try {
                    boolean ok = queue.acquire("second", () -> false, p -> {
                        secondPosition.set(p);
                        secondQueued.countDown();
                    });
                    if (ok) {
                        secondAcquired.countDown();
                        queue.release();
                    }
                } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            });
            second.start();
            if (!secondQueued.await(2, TimeUnit.SECONDS)) throw new AssertionError("second transfer never entered queue");
            if (secondAcquired.await(150, TimeUnit.MILLISECONDS)) throw new AssertionError("queue exceeded configured concurrency");
            if (secondPosition.get() != 1) throw new AssertionError("unexpected queue position: " + secondPosition.get());
            queue.release();
            if (!secondAcquired.await(2, TimeUnit.SECONDS)) throw new AssertionError("queued transfer did not acquire released slot");
            second.join(2_000);

            queue.acquire("holder", () -> false, p -> {});
            AtomicBoolean cancelledAcquired = new AtomicBoolean(true);
            CountDownLatch cancelQueued = new CountDownLatch(1);
            Thread cancelled = new Thread(() -> {
                try {
                    cancelledAcquired.set(queue.acquire("cancelled", () -> true, p -> cancelQueued.countDown()));
                } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            });
            cancelled.start();
            cancelled.join(2_000);
            if (cancelled.isAlive()) throw new AssertionError("cancelled waiter did not leave queue");
            if (cancelledAcquired.get()) throw new AssertionError("cancelled waiter acquired a slot");
            queue.release();
            System.out.println("Send queue regression checks passed");
        } finally {
            try (var walk = Files.walk(home)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} });
            }
        }
    }
}
