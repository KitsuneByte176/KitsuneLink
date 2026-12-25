# KitsuneLink v0.5.0 — Initial Technical Audit

**Audit date:** 24 December 2026  
**Reviewed baseline:** `lan-transfer-0_5_0.zip`  
**Scope:** Java engine, JavaFX desktop source, build configuration, README, transfer/resume logic, sharing/path handling, and security-related code.

## Executive summary

The project has a useful modular starting point: the JavaFX desktop communicates with a plain-Java engine through a loopback-only HTTP API; LAN device communication uses a dedicated framed protocol; file transfers use SHA-256; and the sharing layer attempts to keep remote paths inside configured shares.

The engine source compiles successfully with Java 17. A full desktop/Maven build and live multi-device tests were not run during this audit because Maven is not installed in the audit environment. This is a source review, not a penetration test or a security certification.

**Recommendation:** keep the existing architecture for now. Address the data-integrity and resource-control findings below before starting synchronization work. Do not perform a broad rewrite yet.

## Verified build and project findings

| Area | Result | Notes |
|---|---|---|
| Java engine compilation | Pass | `javac --release 17` completed successfully. |
| Compiler warnings | 5 | Mostly missing `serialVersionUID` declarations and one unused try-with-resources variable. |
| Desktop Maven build | Not verified | Maven is unavailable in the audit environment. |
| Project version metadata | Mismatch found | `Engine.VERSION` is `0.5.0`, while `desktop/pom.xml` declares `0.4.0`. The desktop artifact metadata should match the release baseline. |
| Automated tests | Not found | No test source tree or automated test suite was present in the ZIP. |

## Findings — prioritised

### P1 — Fix before expanding the product

#### 1. Incoming network work uses an unbounded cached thread pool

**Evidence:** `Engine` creates its shared executor with `Executors.newCachedThreadPool`. `Server.acceptLoop` submits each accepted TCP socket to that pool. Each unauthenticated connection can remain in the handshake path for up to 15 seconds; authenticated sessions can remain idle until the 60-second socket timeout.

**Impact:** a device on the local network could open many connections and cause the engine to create a large number of worker threads. This can exhaust memory or scheduler capacity and make legitimate transfers unavailable. The per-IP authentication-failure counter does not provide a hard global connection limit, and malformed handshakes are not all counted as authentication failures.

**Recommended change:** use bounded execution capacity for network sessions, add a maximum concurrent unauthenticated-handshake count, apply connection/read timeouts consistently, and reject excess connections cleanly. Keep UI/API work and long-running file transfers from starving one another by using appropriately sized executors.

#### 2. Resume can incorrectly skip a changed file with the same path and size

**Evidence:** `TransferFeature` identifies a resumable transfer using peer ID, transfer label, file count, and total byte count. Completed files are recorded as `relative path -> size`. On retry, a file is skipped when its relative path and size match the recorded values. The skip decision does not compare a content hash or a stable transfer-manifest identity.

**Impact:** if a sender changes a file during an interrupted transfer but the new file has the same size and path, the receiver may skip it and keep the old contents. This violates the expected meaning of resume and can silently leave stale data.

**Recommended change:** introduce a transfer/session identifier and a manifest containing per-file identity. Before a completed file is skipped, verify that its content hash matches the sender's current file. Keep partial-file resume, but bind it to the same manifest identity. Add regression tests for same-size content changes.

#### 3. Sanitised filenames can collide and overwrite each other

**Evidence:** `PathSafe.target` sanitises every path segment, but only allocates a unique name for the top-level segment. Nested names that become identical after sanitisation are not disambiguated. For example, a sender on a filesystem that permits `a:b.txt` and `a_b.txt` can send both to a Windows receiver; both names sanitise to `a_b.txt`. The receive path later moves the `.part` file with `REPLACE_EXISTING`.

**Impact:** two distinct source files can map to one destination path. One file may overwrite the other without a clear warning. Similar collisions can occur for trailing dots/spaces and other platform-specific filename rules.

**Recommended change:** build a deterministic collision-safe mapping for every directory level, not just the transfer's top-level names. Preserve the mapping for the lifetime of a transfer and report any rename to the user. Add cross-platform tests using names that collide after sanitisation.

#### 4. Folder downloads do not verify content with SHA-256

**Evidence:** normal incoming transfers calculate and compare SHA-256. `FolderPullFeature.fetch` instead checks that the number of bytes received equals the remote length. The folder-pull path does not compare a content digest.

**Impact:** a folder download has weaker integrity verification than an ordinary file transfer. When transport encryption is disabled, a same-length corruption may not be detected by this code path.

**Recommended change:** extend the remote read protocol to provide a trustworthy content digest, or add an integrity-verification step for folder pulls. Keep the verification consistent across normal sends, folder pulls, and future sync operations.

### P2 — Address during stabilisation

#### 5. Corrupt configuration can be overwritten without preserving a backup

**Evidence:** `Config.load` catches parsing errors, starts with a new empty configuration, and saves defaults when fields are missing. Unlike `History.load`, it does not first preserve the unreadable `config.json` as a `.bad` file.

**Impact:** a damaged configuration can cause remembered devices, pairing codes, shares, and preferences to be lost when the new defaults are saved.

**Recommended change:** preserve the unreadable file before rebuilding defaults, use a timestamped backup name, and show a clear recovery warning. Add a test using malformed JSON.

#### 6. Configuration save lacks an atomic-move fallback

**Evidence:** `Config.save` writes a temporary file and calls `Files.move(..., ATOMIC_MOVE)`, but does not retry with a normal replace if the filesystem does not support atomic moves. `History.save` already has such a fallback.

**Impact:** settings may fail to persist on filesystems that do not support atomic moves. The failure is logged but not surfaced to the user.

**Recommended change:** use the same `AtomicMoveNotSupportedException` fallback as `History.save`, and add a save/load test.

#### 7. Automatic acceptance is global rather than per trusted device

**Evidence:** `Config` stores one global `autoAccept` boolean, and `TransferFeature.handleOffer` accepts every paired sender automatically when that flag is enabled.

**Impact:** this does not meet the intended product policy of trusted-device-specific automation. A user cannot allow automatic acceptance from one device while requiring approval from another.

**Recommended change:** migrate to per-device trust settings with safe defaults. Pairing, permission to browse shares, permission to send, and permission to auto-accept should be separate decisions. Existing global setting should be migrated conservatively, not silently broadened.

#### 8. Feature startup failures are logged but do not fail engine startup

**Evidence:** `Engine.start` catches an exception from each feature's `start` method, logs it, and continues starting the engine.

**Impact:** the application may start with a missing feature and only partial functionality. A user may not understand why an operation or UI section is unavailable.

**Recommended change:** distinguish optional external features from built-in core features. A failed built-in feature should produce a visible degraded-startup state or stop startup with a clear diagnostic.

#### 9. Desktop build and integration testing remain unverified

**Evidence:** the project has no automated test suite in the supplied ZIP. The engine compiles, but Maven is unavailable in this environment, so JavaFX compilation and packaging were not checked.

**Impact:** changes to the UI, packaging, and engine/desktop integration can regress without an automated signal.

**Recommended change:** add unit tests for path mapping, resume identity, config migration, and protocol framing; add engine integration tests with two local engine instances; then add a Maven build check in CI.

## Existing strengths worth preserving

- JavaFX UI is separated from the plain-Java engine through a loopback HTTP API.
- The API binds to `127.0.0.1`, checks a per-run token, and validates the Host header.
- LAN device sessions use X25519 key agreement and AES-GCM when encryption is negotiated.
- Normal file transfers use SHA-256 verification.
- Share path resolution uses real paths and rejects paths that resolve outside the share root.
- Incoming transfer paths are normalised and sanitised before writing.
- Transfer history is persisted and bounded to the latest 500 records.
- Folder download, sharing, clipboard, queueing, speed limiting, and tray features are already separated into feature classes.

These are useful foundations. The next phase should strengthen them rather than replace them.

## Recommended implementation order

1. Add regression tests for path collisions and resume identity.
2. Fix filename collision handling and resume identity before relying on either feature for important data.
3. Bound network connection/thread usage.
4. Add folder-download integrity verification.
5. Improve configuration recovery and save fallback.
6. Implemented the first per-device permission and auto-accept controls, with access revocation and loopback enforcement tests; long-term identity-key pinning remains outstanding.
7. Add remaining mixed-version/network tests and verify the full Maven desktop build.
8. Only then begin the first synchronization prototype.

## Limitations of this audit

- No full Maven/JavaFX build was run because Maven was not available.
- No Windows, Linux, macOS, or Android runtime testing was performed.
- Loopback end-to-end transfer and interrupted folder-pull recovery tests now exist; no physical two-device, cross-OS, or adversarial network testing was performed.
- No formal cryptographic review or penetration test was performed.
- Findings are based on the supplied v0.5.0 source and build files; they should be rechecked against later commits before applying fixes.

## M7 follow-up status

The M7 resilience work starts with configuration durability and recovery. The current implementation now preserves malformed settings before rebuilding defaults, uses unique temporary files and atomic replacement with a non-atomic fallback, and rejects symbolic-link configuration paths. `ConfigRecoveryRegression` exercises settings round-trip, corrupt-file backup preservation, subsequent restart after recovery, temporary-file cleanup, and symlink rejection. Remaining M7 work includes lifecycle failure policy for built-in versus optional extensions, wider fault-injection coverage, and verified Windows/Linux desktop packaging.


## M7 and M8 resilience follow-up

M7 (0.8.1) resolves the built-in/optional extension startup ambiguity: required core features fail startup and trigger rollback; tray and external extensions are optional and isolated. The startup failure policy is covered by `StartupFailurePolicyRegression`.

M8 (0.8.2) hardens settings persistence. Config writes use a replaceable writer boundary, throw a clear failure instead of swallowing I/O errors, and restore the last persisted in-memory snapshot when persistence fails. The deterministic failure-injection path verifies that the previous on-disk config is unchanged and no temporary file remains. Desktop Maven packaging, cross-platform launch tests, and upgrade testing against real 0.7.x user homes remain release gates.
