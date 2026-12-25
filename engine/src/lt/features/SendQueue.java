package lt.features;

import lt.Config;

import java.util.LinkedList;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

/** First-come-first-served gate: at most "maxConcurrent" sends run at once, the rest wait in line. */
final class SendQueue {
    private final Config cfg;
    private final LinkedList<String> waiting = new LinkedList<>();
    private int running;

    SendQueue(Config cfg) { this.cfg = cfg; }

    /** Blocks until it is this transfer's turn. Returns false if it was cancelled while waiting. */
    synchronized boolean acquire(String id, BooleanSupplier cancelled, IntConsumer position) throws InterruptedException {
        waiting.add(id);
        try {
            while (true) {
                if (cancelled.getAsBoolean()) return false;
                int idx = waiting.indexOf(id);
                if (idx == 0 && running < cfg.maxConcurrent()) { running++; return true; }
                position.accept(idx + 1);
                wait(300); // also re-checks if the limit was raised in Settings
            }
        } finally {
            waiting.remove(id);
            notifyAll();
        }
    }

    synchronized void release() { running--; notifyAll(); }

    /** "Send next": move a waiting transfer to the front of the line. */
    synchronized boolean toFront(String id) {
        if (!waiting.remove(id)) return false;
        waiting.addFirst(id);
        notifyAll();
        return true;
    }
}
