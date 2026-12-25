# M6 — Analytics and diagnostics checkpoint (0.7.0)

## Implemented in the desktop client

- Added a dedicated Analytics & Diagnostics workspace.
- Added an explicit, persistent opt-in for local diagnostic collection; it defaults to off.
- Added transfer history counts and success-rate summaries, current aggregate throughput, sync-job file/byte/conflict/failure summaries, and aggregate device activity.
- Added loopback engine API round-trip measurement and desktop JVM memory, processor, OS, Java, and uptime information.
- Added user-initiated diagnostic report export. The report intentionally excludes device names and IDs, IP addresses, file paths, transfer labels, authentication tokens, and raw error messages.
- No diagnostic data is uploaded or transmitted by this feature.

## Measurement limitations

- Transfer totals use the history records currently returned by the engine; the sync figures describe the latest run counters exposed by each job, not lifetime totals.
- The network measurement is the local desktop-to-engine loopback API round trip, not a peer-to-peer WAN/LAN latency test.
- Performance measurements cover the desktop JVM only. Per-process CPU, engine-process memory, disk throughput, and OS-level network throughput are not yet implemented.
- Connection quality is represented by current peer reachability; active packet-loss/jitter probing is not implemented.

## Verification status

- Engine build and regression suite are run for this checkpoint.
- JavaFX compilation and interactive export testing require JavaFX/Maven dependencies and a graphical desktop environment; they are not claimed as passed in this environment.

## Additional local measurements

The view also displays desktop-JVM process CPU load when the runtime exposes it, plus usable disk space at the configured download location. Both values are best-effort and display as unavailable when the operating system does not expose them. The report export contains aggregate transfer bytes and sync counters, not per-device or per-file records.


## 0.7.1 export hardening

- Aligned exported transfer-byte aggregation with the UI (`bytes`, falling back to `total`).
- Added success rate, aggregate live throughput, desktop JVM CPU/memory/uptime, and best-effort usable space at the configured download location to the report.
- Export now writes to a temporary file and atomically replaces the chosen destination when supported, with a safe non-atomic fallback.
- Export remains a manual action. No raw transfer history, device identifiers/names, network addresses, paths, tokens, or raw error messages are serialized.

## 0.7.1 verification

Engine regression checks are rerun for this checkpoint. The JavaFX desktop build and interactive report-export test remain pending until Maven, JavaFX dependencies, and a graphical desktop are available.

## 0.7.2 engine runtime counters

- Added `runtimeDiagnostics` to the authenticated local `/api/state` response.
- Counters include engine uptime, aggregate known/online peer counts, feature/route/operation counts, worker-pool activity/size/queue depth, and sample time.
- The payload deliberately excludes peer names, IDs, IP addresses, transfer names, paths, and credentials.
- The endpoint remains protected by the existing loopback binding, Host validation, and API token checks. Metrics are local and are not uploaded.
- Engine version now reports 0.7.2; desktop Maven project version is 0.7.2.

## 0.7.2 verification

- Engine build completed successfully.
- `engine/test/run-regressions.sh` passed, including encrypted file/folder transfer, identity and permission regressions, engine shutdown, and two-engine sync/restart persistence.
- Full JavaFX compilation and interactive UI validation remain unverified because JavaFX/Maven dependencies and a graphical desktop are unavailable in this environment.


## 0.7.3 desktop runtime integration

- Added a dedicated Engine runtime section to the Diagnostics workspace.
- Displays the aggregate runtime counters returned by `runtimeDiagnostics`: engine uptime, known/online peer counts, feature/route/operation counts, worker activity/size/queue depth, and scheduler pool size.
- Diagnostic report export now includes those same aggregate engine counters, or explicitly records them as unavailable when connected to an older engine.
- The diagnostics opt-in remains off by default; display and export remain local and user initiated.
- Updated engine and desktop project versions to 0.7.3.

## 0.7.3 verification

- Engine build completed successfully.
- Full `engine/test/run-regressions.sh` passed, including encrypted transfer, device identity/permissions, engine shutdown, and encrypted two-engine sync with restart persistence.
- Desktop source was updated but full JavaFX compilation and interactive export validation remain unverified because JavaFX/Maven dependencies and a graphical desktop are unavailable.

## 0.7.4 opt-in persistent runtime history

- Added local runtime diagnostics history with an explicit engine-side opt-in. Collection defaults off; when enabled, the engine records one aggregate sample every five minutes and one immediate sample on opt-in.
- Retention is bounded to the latest 1,440 samples (up to five days at the normal sampling interval). The file contains only numeric aggregate counters and timestamps; peer names/IDs/addresses, file paths, transfer labels, tokens, and error text are not stored.
- The diagnostics checkbox now synchronizes the opt-in with the engine. Turning collection off clears the retained runtime diagnostics file and consent marker.
- Persistence uses a temporary file and atomic replacement where supported. Diagnostics write failures do not interrupt normal engine operation.

## 0.7.4 verification

- Engine build passed.
- Full engine regression suite passed, including new `RuntimeDiagnosticsHistoryRegression` coverage for default-off behavior, opt-in sampling, sensitive-field exclusion, restart persistence, and opt-out deletion.
- JavaFX compilation and interactive desktop verification remain pending because JavaFX/Maven dependencies and a graphical desktop are unavailable in this environment.

### 0.7.5 — authenticated peer connection-quality probe

- Added an explicit diagnostics endpoint for 1–10 bounded samples against a paired, non-blocked peer.
- Each sample opens a normal authenticated secure channel and performs a nonce-bound request/response; the peer operation is registered in the core protocol.
- Reports connection/handshake duration separately from authenticated request/response round-trip duration, with min/median/max and success/failure counts.
- Does not persist peer identifiers, addresses, or per-peer measurements in aggregate runtime history. The response is generated on demand and identifies that RTT includes remote processing time; it is not a pure network transit measurement.
- Two-engine encrypted regression now verifies successful probes and rejects out-of-range sample counts.
- JavaFX desktop presentation and manual UI validation remain pending; this checkpoint exposes the engine API only.


## 0.7.6 desktop compilation fix

The diagnostic export implementation referenced `StandardCopyOption` and `AtomicMoveNotSupportedException` without importing them. Added both explicit `java.nio.file` imports. This fixes the reported Maven compiler symbol-resolution errors without changing the atomic-move/fallback behavior. Full Maven compilation is still subject to the availability of JavaFX dependencies in the build environment.


## 0.7.7 — desktop peer-quality controls

The Diagnostics screen now lists only online, paired, non-blocked peers for an on-demand quality check. Users can select 3, 5, or 10 samples and see handshake and authenticated encrypted request/response min/median/max values. Results are shown in the current UI session only; they are not persisted or exported, avoiding retention of peer-specific measurements. The UI labels round-trip timing accurately as including network and remote processing time.

Verification: engine build and regression suite are run for this checkpoint. JavaFX compilation requires Maven/JavaFX dependencies and must be confirmed on a supported desktop build environment.
