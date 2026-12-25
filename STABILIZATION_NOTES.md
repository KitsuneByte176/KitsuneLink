# KitsuneLink 0.5.0 — Stabilisation update

This update strengthens the existing v0.5.0 engine while retaining its framed secure-channel protocol. The file metadata now carries an optional SHA-256 source identity.

## Included

1. **Bounded inbound sessions** — the TCP server now runs a fixed-size session pool (8 core / 16 maximum workers, queue capacity 32). Excess connections are closed. The server shuts down this pool when stopped.
2. **Folder-pull integrity** — the sharing peer includes a SHA-256 digest in the `read` response; the downloader verifies the complete received file before moving it into place. The digest covers the complete file, including when a ranged read is requested, so it also detects a file changing during a pull.
3. **Nested filename collision mapping** — each raw relative-path prefix is mapped consistently, and sanitised names that collide are assigned a distinct available name at each directory level.
4. **Folder-pull overwrite protection** — a pre-existing destination or `.part` file causes a safe failure instead of replacement.
5. **Content-aware transfer resume** — senders attach the source SHA-256 to each file-start message. Receivers only skip completed files when the remembered identity, size, and actual destination hash all match. Partial files resume only when the prior attempt recorded the same source identity. Files from older peers without this metadata are restarted from byte zero rather than reused without verification. The sender also checks that the file did not change between the initial hash and the actual send.
6. **Regression checks** — `engine/test/PathSafeRegression.java` checks nested sanitisation collisions; `engine/test/TransferResumeRegression.java` checks same-size content changes, matching partial resume, changed-source restart, and safe legacy fallback.

## Verification performed

- Engine compiled with `javac --release 17` on OpenJDK 21.
- PathSafe regression check passed.
- Transfer-resume identity regression check passed.
- Engine JAR rebuilt from the updated source.
- Full JavaFX/Maven build and real two-device tests were not run; Maven is not installed in the build environment.

## M1 completion gate

The original in-memory-only recovery gap has since been addressed by the persistent recovery checkpoint below. M1 is **not yet declared complete**. Remaining acceptance checks are:

- Add socket-level automated tests for actual interrupted send recovery and mixed-version protocol compatibility. Folder-pull interruption/reconnect recovery is now covered by an end-to-end loopback test.
- Verify inbound session shutdown and overload behaviour under real network load.
- Run the full Maven desktop build and Windows/Linux multi-device tests.

Per-device trust and per-device automatic-accept rules are M2 security/device-management work, not M1 blockers. Do not treat this update as a final 1.0 release or a security certification.

## M1 persistent recovery checkpoint

- Receiver recovery metadata is now stored separately in `transfer-resumes.json` under the engine home directory.
- The manifest records the receiving root, path mapping, completed-file sizes and SHA-256 identities, partial-file identities, and expiry.
- On startup, records are restored only when their destination is a direct child of the configured download directory, their expiry is valid, and partial paths pass the existing path-safety checks.
- Saved absolute partial-file paths are never trusted; `.part` paths are reconstructed from validated relative paths and the saved path mapping.
- Manifest updates use a temporary file and atomic replacement where supported. Recovery state is refreshed before receiving file bytes, after each completed file, on failure, on cleanup, and during shutdown.
- Recovery records expire after the existing one-hour resume window. The manifest is metadata only; the received files remain in the configured download directory.
- Added `TransferResumePersistenceRegression`, which writes a recovery manifest, starts a fresh feature instance, and verifies that completed-file identity and partial-file identity are restored.
- Added `FolderPullInterruptedResumeRegression`, which drops and restarts the remote TCP server mid-download, then verifies resumed bytes and the final SHA-256. It also verifies that share-browsing permission revocation is enforced.

Verification: the full regression runner includes the real encrypted file/folder transfer, interrupted folder-pull recovery, per-device transfer-denial, revoked-device rejection, and the other regression programs. A separate manual run of `TransferInterruptedResumeRegression` has also passed once, but it is not in the default suite because it proved flaky when run after other network stress tests. Full JavaFX/Maven packaging and physical two-device testing remain outstanding.

## Additional M1 security hardening

- Incoming destination resolution now rejects symbolic links in the download root and every existing path component, preventing a symlink inside the download tree from redirecting writes outside it.
- Added `PathSafeSymlinkRegression` to verify that a crafted path through a symlink is rejected and no outside file is created.
- Verified engine compilation with `javac --release 17` and ran the path-safety, symlink, resume-identity, and persistent-recovery regression tests. Live multi-device testing and the JavaFX Maven build remain outstanding.

## M1 reliability continuation — large folders and path consistency

- Remote share listings now support offset/limit pagination (up to 5,000 entries per page); existing clients that omit pagination parameters continue to receive the first page with the existing `truncated` indicator.
- Folder downloads now page through large directory listings instead of failing at the first 5,000 entries. The client explicitly reports when a remote peer is too old to paginate a truncated listing.
- Folder downloads now use the same `PathSafe` per-segment mapping and symlink checks as ordinary incoming transfers, preventing sanitised-name collisions and unsafe destination traversal.
- Folder download finalisation no longer replaces a destination that appears during the transfer.
- Sender directory scanning now fails visibly on unreadable entries instead of silently omitting them and reporting an incomplete transfer as successful.
- Added `SharingPaginationRegression`, which creates 5,017 entries and verifies paginated listing returns every entry exactly once.
- Verification: Java 17 engine compilation, engine JAR build, and all five regression programs pass. Full JavaFX/Maven build and live multi-device tests are still pending.

## M1 folder-pull reconnect and partial-file resume

- Folder pulls now retry transient socket failures with bounded backoff (2, 5, and 10 seconds) while retaining the destination root for the active pull.
- Each remote file is checked using its full-file SHA-256 metadata before reuse. Existing completed files are skipped only when size and hash match; conflicting destination content is preserved.
- A `.part` file is resumed from its current length only when its recorded SHA-256 identity matches the remote file. Interrupted network reads preserve the partial file; malformed data or checksum mismatches discard it.
- Progress is recalculated on each reconnect to avoid double-counting completed files.
- Limitation: folder-pull partial identity is currently held for the lifetime of the running application. Unlike the primary transfer feature, folder-pull recovery is not yet persisted across an application restart.
- Verification: engine compilation and all five current regression programs pass. This change still requires live two-device interruption testing.

## M1 send-queue regression coverage

- Added `SendQueueRegression` to verify that the configured concurrency limit is enforced, a queued transfer is admitted when a slot is released, and a cancelled waiter exits without consuming a slot.
- This is a deterministic queue-level test; it does not replace socket-level transfer integration tests or multi-device testing.

## M1 folder-pull persistent recovery update

- Added `folder-pull-resumes.json` persistence for interrupted folder downloads.
- Recovery records bind the remote peer/share/path and destination parent to a SHA-256 identity key.
- The receiver restores the original destination root, per-path collision mapping, and expected hashes for partial files.
- Partial files are reused only when the saved expected SHA-256 matches the current remote file metadata; otherwise they are discarded and restarted.
- Recovery metadata is atomically replaced where supported, with a normal replacement fallback.
- Successful or explicitly cancelled folder downloads clear their recovery record; failed/interrupted downloads retain it for a later retry.
- Recovery records expire after seven days and are capped at 100 records.
- Added `FolderPullPersistenceRegression`, which simulates a feature restart and verifies destination, path mapping, and partial identity restoration.

### Verification for this checkpoint

- Java engine compiled with `javac --release 17`.
- All seven engine regression programs passed: path mapping, sharing pagination (5,017 entries), resume identity, transfer-resume persistence, symlink protection, send queue, and folder-pull persistence.
- Full JavaFX/Maven build and live multi-device network testing remain outstanding.

## M1 TCP integration and lifecycle hardening

- Added a real loopback TCP integration regression using the production `Server` and `SecureChannel` implementations.
- Verified encrypted authenticated request/response framing, device-probe disconnect handling, rejection of an incorrect pairing code, bounded accepted-session capacity under a burst of 55 local clients, and prompt closure of an idle authenticated session during server shutdown.
- The TCP server now tracks accepted sockets from accept through handshake/session and closes them during shutdown. This prevents blocked handshakes and idle sessions from lingering until their read timeout.
- `Engine.stop()` now stops the API server and shuts down the scheduler and shared worker pool after feature/network shutdown. Previously these shared executors were not explicitly stopped by the engine lifecycle method.
- Added `EngineShutdownRegression` and `engine/test/run-regressions.sh` to compile and run the complete engine regression suite.
- Verification: Java 17-compatible engine compile; all nine regression programs pass; engine JAR rebuilt.
- Still outstanding: Maven/JavaFX desktop build (Maven is not installed in this environment), and real Windows/Linux multi-device testing. Loopback TCP tests exercise the production protocol but do not substitute for physical multi-device validation.


## M1 build automation and verification handoff

- Added `.github/workflows/build.yml` with an engine regression job and JavaFX Maven compile/package jobs on Ubuntu and Windows. This makes desktop compilation reproducible in a hosted CI environment where Maven and dependency downloads are available.
- Updated the README known-limits section to reflect paginated folder listings and persistent folder-pull recovery, replacing obsolete statements that claimed those capabilities were absent.
- Local verification in this environment: `bash engine/test/run-regressions.sh` completed all nine regression programs successfully on OpenJDK 21 with Java 17 source compatibility.
- The hosted GitHub Actions jobs have not yet run from this local ZIP; their results must be checked after the project is pushed. Physical Windows/Linux device-to-device tests also remain external acceptance checks.


## M1 incoming destination-conflict protection

- Ordinary incoming file finalisation now commits a verified `.part` file without `REPLACE_EXISTING`.
- If a destination file appears after path allocation (for example, created by the user while the transfer is running), the incoming transfer fails safely instead of overwriting that file.
- The existing destination is preserved and the verified `.part` file remains available for diagnosis/retry.
- Added `IncomingConflictRegression` to reproduce the race condition and assert that existing content is unchanged.
- Verification: all ten engine regression programs pass using Java 17 source compatibility on OpenJDK 21; engine JAR rebuilt.
- Still outstanding: hosted CI execution, full Maven/JavaFX build, and physical Windows/Linux device-to-device transfer testing.

## KitsuneLink product rename (M1 checkpoint)

- Rebranded user-facing desktop titles, notifications, tray menu labels, help/error text, documentation, Maven display name, and launcher name to **KitsuneLink**.
- Kept Java package/class names, engine JAR filename, TCP/UDP ports, protocol magic, and the existing `~/.lantransfer` data directory unchanged to avoid breaking existing installations and paired-device compatibility during the rename.
- Added `KITSUNELINK_HOME` as the preferred data-directory override while retaining `LANTRANSFER_HOME` as a supported legacy alias.
- No automatic migration or deletion of existing user data is performed. A future dedicated migration can be added after the upgrade path is tested.
- Re-ran all ten engine regression programs successfully and rebuilt the engine JAR. JavaFX/Maven and physical two-device testing remain outstanding.

## M1 end-to-end transfer verification

Added `lt.features.TransferEndToEndRegression` to the regression suite. It starts two independent engine instances on loopback TCP, pairs the sender with the receiver's current pairing code, enables receiver auto-accept for the isolated test, and sends a directory containing a multi-megabyte binary file plus a nested text file. The test waits for the sender's terminal state, verifies the nested file contents, and verifies the binary payload by SHA-256. This exercises the real encrypted offer/accept/data/end/checksum/commit flow rather than only testing the secure TCP session.

The full engine regression suite now contains 11 programs and passes in the current Java 21 environment. This is automated loopback integration evidence; it does not claim validation across physical devices, operating systems, Wi-Fi conditions, or mixed application versions.


## M2 device ecosystem foundation

Implemented in this continuation:

- Device profiles persist aliases, groups, favourites, per-device incoming-transfer permission, share-browsing permission, clipboard-text permission, and automatic-accept preference. Existing paired devices retain prior permissions by default for compatibility.
- The Devices tab exposes profile editing, group/favourite labels, and access revocation. Automatic acceptance is configured per paired device and is off by default.
- Incoming file offers, share enumeration/list/stat/read, and inbound clipboard text are checked against the authenticated peer's permissions. Disabling incoming file permission also disables that peer's automatic acceptance.
- Revocation clears the locally stored pairing credential, disables auto-accept, and persists a blocked-device ID. The TCP server rejects authenticated sessions from blocked IDs before dispatching feature operations. Re-pairing clears the block. Forgetting a device also adds its ID to the block list.
- Device-profile regression covers persistence, permission changes, auto-accept revocation, and block persistence/re-pair behaviour.

Verification: all 11 regression programs pass after these changes, including encrypted file/folder end-to-end transfer. Full JavaFX compilation and real two-device revocation/permission testing remain outstanding because Maven and a second physical device are unavailable in this environment. M2 is in progress, not complete.


## M2 device ecosystem — foundation checkpoint

- Persistent device profiles now include alias, group, favourite, last-seen time, discovered platform label, and per-device permissions. Discovery continues to use the legacy `LANTransfer` beacon identifier for peer compatibility while adding a `KitsuneLink` product marker and platform metadata.
- The Devices tab supports profile editing, activity summaries, platform labels, favourites, groups, permission controls, access revocation, and forgetting devices.
- Per-device policy controls incoming file offers, share browsing/reading, clipboard text, and automatic acceptance. Automatic acceptance is opt-in per paired device only; unknown devices are not auto-accepted.
- Revocation clears the locally stored pairing credential, disables automatic acceptance, and adds the device ID to a persistent block list. The TCP server rejects authenticated sessions from blocked IDs before feature dispatch. Re-pairing removes the block.
- `DeviceProfileRegression`, `ServerTcpIntegrationRegression`, `TransferEndToEndRegression`, and `FolderPullInterruptedResumeRegression` cover persistence, session rejection, receive denial, browse denial, and interrupted download recovery.

M2 is **in progress**, not complete. QR pairing, richer platform/device metadata and icons, improved group filtering, and physical cross-device validation remain outstanding. No security certification is implied.

## Device management and regression harness update

- The desktop Devices tab now supports text search and filters for online, offline, favourites, paired, needs-pairing, and revoked devices. It also displays last-seen timestamps.
- The engine now exposes the persistent revoked/blocked state in each peer record, allowing the UI to distinguish a revoked device from a normal offline device.
- Regression scripts now allocate isolated temporary class directories, preventing concurrent test runs from overwriting one another's compiled classes.
- The slower real-network folder interruption/reconnect scenario has its own `engine/test/run-recovery-regressions.sh` runner. It is separate from the fast default suite so a slow network test does not hold up every local regression run.

## M2 incremental update — device groups

Added a group-summary API (`GET /api/peers/groups`) reporting device, online, and favourite counts for each configured group. The JavaFX Devices filter now includes dynamically discovered group choices, and its refresh signature tracks last-seen updates. The device-profile regression now checks group-summary counts. This is a development checkpoint; M2 remains open pending QR pairing, persistent cryptographic device identity, and physical multi-device validation.

## M3 folder synchronisation implementation

Added the built-in `SyncFeature` and the JavaFX Sync workspace. Sync roots are explicitly registered by the device owner; jobs support pull, push, and two-way modes. The engine exchanges paginated SHA-256 manifests over the authenticated encrypted channel, stages and verifies file data before commit, resumes interrupted partial uploads/downloads, preserves simultaneous edits as conflict copies, supports exclusions and empty directories, and uses local filesystem watching plus scheduled reconciliation. File and directory deletion propagation is opt-in and gated by a separate per-device `allowSyncDelete` permission on the receiving device. Sync roots, jobs, and last-successful content baselines persist across restarts.

Verification added in `SyncEndToEndRegression`: two real loopback engine instances cover paginated manifests, interrupted upload recovery, pull/push/two-way behavior, watcher-triggered delta updates, empty directory creation/removal, conflict copies, exclusion patterns, symlink and traversal protection, deletion permission rejection, pause/resume, SHA-256 equality, and persistence after restart. The complete 12-program core suite passes. Separate folder-recovery and TCP network suites also pass. The JavaFX Maven build and physical multi-OS device testing remain environment-dependent and are not claimed as verified here.


## M12 production readiness foundation (0.12.0)

- Synchronized engine and desktop project versions.
- Expanded engine regression and JavaFX compile CI matrices to Ubuntu, Windows, and macOS.
- Added a source release-preflight script and a dedicated CI job.
- Local preflight, engine build, and complete engine regression suite passed. Hosted CI jobs remain to be observed.

## M13 native app-image packaging (0.13.0)

- Added Maven runtime dependency staging and a manifest classpath for the desktop application JAR.
- Added shell and Windows batch packaging entry points using the JDK `jpackage` tool.
- Added a native app-image CI job for Ubuntu, Windows, and macOS. Local packaging was not run because Maven is unavailable in this environment.

## M14 upgrade safety and release handoff (0.14.0)

- Aligned CLI data-directory resolution with the desktop launcher and preserved explicit `--home`, preferred `KITSUNELINK_HOME`, legacy `LANTRANSFER_HOME`, and default `.lantransfer` behavior.
- Added `MainHomeRegression` to the full suite.
- Added release metadata and SHA-256 generation for native app-images, plus backup/rollback guidance.
- Local source preflight, engine build, all engine regressions, manifest generation, and checksum verification passed. Native app-image creation remains pending on Maven-equipped target-OS runners.

## M15 security, performance and validation (0.15.0)

- Updated engine and desktop versions and CI artifact naming to 0.15.0.
- Re-ran the complete engine regression suite, TCP integration regression, and native credential-store helper/fallback regressions on Linux/OpenJDK 21.
- Built the Java 17-targeted engine JAR and ran release preflight.
- Real Windows/macOS credential-store behavior, native app-image execution, physical-device LAN soak tests, and sustained throughput benchmarks remain unverified.


## M16 final release candidate (1.0.0)

- Synchronized engine, desktop and CI artifact versions at 1.0.0.
- Added final release checklist and explicit platform-validation boundaries.
- Re-ran source preflight, Java 17 engine build and the full engine regression runner.
- Native installers, code signing, hosted CI results and physical multi-device certification remain external release gates.
