import lt.Config;
import lt.Engine;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;

/** Verifies that engine shutdown releases network and shared executor resources. */
public final class EngineShutdownRegression {
    public static void main(String[] args) throws Exception {
        Path home = Files.createTempDirectory("lt-engine-shutdown");
        Engine engine = new Engine(new Config(home), 0, 0, 0, Map.of());
        if (!(engine.pool instanceof ThreadPoolExecutor workers))
            throw new AssertionError("engine worker executor is not inspectable/bounded");
        if (!(workers.getQueue() instanceof ArrayBlockingQueue<?>))
            throw new AssertionError("engine worker queue must be bounded");
        if (workers.getMaximumPoolSize() != 32 || workers.getQueue().remainingCapacity() + workers.getQueue().size() != 128)
            throw new AssertionError("unexpected worker executor capacity");
        if (!(workers.getRejectedExecutionHandler() instanceof ThreadPoolExecutor.CallerRunsPolicy))
            throw new AssertionError("worker saturation must apply caller back-pressure");
        engine.start(List.of());
        engine.stop();
        if (!engine.scheduler.isShutdown()) throw new AssertionError("scheduler remained active after stop");
        if (!engine.pool.isShutdown()) throw new AssertionError("worker pool remained active after stop");
        System.out.println("Engine shutdown and bounded-worker regression checks passed");
    }
}
