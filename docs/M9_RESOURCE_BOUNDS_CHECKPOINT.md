# M9 — Bounded Engine Work Scheduling (0.9.0)

## Delivered

- Replaced the engine's unbounded cached worker pool with a bounded `ThreadPoolExecutor`.
- Worker concurrency is capped at 32 threads, with 8 core workers and a queue capped at 128 tasks.
- `CallerRunsPolicy` provides back-pressure when both workers and the queue are saturated rather than creating unbounded threads or silently discarding work.
- The existing TCP session executor remains separately bounded (16 workers plus a 32-task queue), and the engine shutdown path still stops shared executors.
- Extended `EngineShutdownRegression` to assert worker-pool bounds, bounded queue capacity, saturation policy, and shutdown.

## Verification

- Engine build and regression suite status is recorded in the M9 build and regression logs.
- Maven/JavaFX packaging and cross-platform desktop launch tests remain separate release gates.

## Operational note

The shared worker pool serves API handling, discovery, notifications, and background transfer work. Under saturation, submitters may execute work inline; this is deliberate back-pressure. Capacity values should be revisited with real workload measurements before raising them.
