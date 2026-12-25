# KitsuneLink

Formerly LAN Transfer. The product has been renamed to **KitsuneLink**; existing device identities, settings, pairing data and transfer history remain in the legacy `~/.lantransfer` data directory for a safe upgrade. `KITSUNELINK_HOME` is the preferred override; the previous `LANTRANSFER_HOME` variable remains supported.

Send files and whole folders between Windows, macOS, and Linux computers on the same Wi-Fi / network (including mixed operating systems),
and share folders, files and videos so the other PC can view or stream them **without copying**.

The desktop interface is built with **JavaFX**. The networking engine remains plain Java and communicates with the
JavaFX client through its token-protected local HTTP API.

```
┌────────────── JavaFX desktop ──────────────────────────────┐
│ Dashboard | Devices | Transfers | Browse | Clipboard       │
│ My shares | Sync | History | Settings                    │
└──────────────────────────┬─────────────────────────────────┘
                           │ local HTTP API (127.0.0.1 + random token)
┌──────────────────────────┴──── Java engine ────────────────┐
│ core: settings, known devices, secure channel, local API    │
│ features: discovery · transfer · sharing · sync · text · history  │
└──────────────────────────┬─────────────────────────────────┘
                           │ TCP 45455 (encrypted) + UDP 45454 (discovery)
                     the other PC's engine
```

## Incoming-file conflict handling

Incoming files are verified before finalisation. If a destination file appears after the receive path has been allocated, KitsuneLink preserves the existing file and reports a conflict rather than replacing it. The partial download is retained for diagnosis or a later retry.

## Requirements

- Windows 10/11 x64, a supported Debian-family Linux x64 desktop, or supported macOS.
- Java 17 or newer when running from source; native installers bundle their runtime.
- A graphical desktop session.
- **Recommended:** 4 GB RAM and a dual-core CPU.
- **Low-resource target:** 2 GB RAM and older dual-core CPUs. The app automatically reduces worker threads, UI polling and decorative animation on detected low-memory / low-core systems. You can force this profile on any PC by setting `KITSUNELINK_LOW_RESOURCE=1` before launching. The packaged desktop JVM is capped at 384 MB; its separate engine process uses a smaller adaptive heap.
- **1 GB RAM:** best-effort target only. The app is tuned to reduce memory use, but the operating system, JavaFX graphics stack and other running programs may leave too little memory. Large transfers and media preview can need more memory. This is not a guaranteed minimum specification.

JavaFX 21 is used so the application remains compatible with Java 17. No Python or PySide6 installation is required.

**Windows 7 is not supported by the current installer.** The current desktop requires Java 17 and JavaFX 21; the existing source also uses Java 17 language/runtime APIs. Windows 7 needs a separate legacy port and dedicated runtime/JavaFX build, plus security and interoperability testing. Do not try to install the standard Windows EXE on Windows 7 or assume compatibility.

## Download and install

KitsuneLink is distributed as a native installer for each desktop platform. The branded download page is [KitsuneLink Downloads](https://kitsunebyte176.github.io/KitsuneLink/) (published from `docs/` by the GitHub Pages workflow):

- **Windows:** `KitsuneLink-Setup-<version>.exe` — run the installer and follow the prompts.
- **Linux (Debian, Ubuntu, Linux Mint and derivatives):** `KitsuneLink-<version>-amd64.deb` — install with `sudo apt install ./KitsuneLink-1.1.0-amd64.deb` (or open it with your software installer).
- **macOS:** `KitsuneLink-<version>-macOS.dmg` — open the disk image and move KitsuneLink into Applications.

Installers bundle a private Java runtime, so end users do not need to install Java or Maven separately. Linux `.deb` packages are built for the runner architecture (currently x86-64). Windows and macOS installers are built on their respective operating systems; packages are not cross-compiled.

The desktop launchers, Windows installer, Linux package and macOS disk image use a generated KitsuneLink fox icon. Installer filenames are stable and platform-specific. When a version tag such as `v1.1.0` is pushed, GitHub Actions builds all three platform installers and attaches them to that GitHub Release. Before a release is published, successful workflow artifacts can be downloaded from the workflow run's **Artifacts** section. Checksums are included alongside the installer files.

For maintainers, run `scripts\package-native.bat exe` on Windows, `bash scripts/package-native.sh deb` on Debian/Ubuntu, or `bash scripts/package-native.sh dmg` on macOS. Building installers requires JDK 21 with `jpackage`, Maven 3.9+, and the platform packaging prerequisites (WiX on Windows; `dpkg-deb` for Debian packages). See `docs/PACKAGING.md` for details.

## Run

On both PCs:

- Windows: run `run.bat`
- Linux/macOS: run `./run.sh`

The launch script builds the engine JAR if it is missing, then launches the JavaFX desktop using Maven. You can also run
`mvn javafx:run` from the `desktop/` directory. To rebuild only the networking engine, run `engine/build.bat` or
`engine/build.sh`.

1. Both PCs should appear in the **Devices** tab within a few seconds.
2. Select the other PC → **Enter pairing code…** and type the code shown in the top-right of that PC's window. You only do this once per device.
3. **Send files…** / **Send folder…**, or drag files onto the window. The other PC gets a prompt: **Accept** or **Decline**.
4. Received files go to `Downloads/KitsuneLink/<sender name>/` (change it in **Settings**).
5. **My shares** → share a folder or file. On the other PC, **Browse** → pick your PC → double-click to view pictures,
   play supported videos/music, or read text, all streamed live. **Save a copy…** to download a file.

## Desktop features

- **Dashboard** — online and paired device counts, active transfers, sync-job overview, recent transfer activity and quick navigation.
- **Devices** — automatic discovery, add by IP, pairing codes, device profiles, favourites, groups, per-device permissions, activity summaries, access revocation, send files/folders, drag and drop.
- **Transfers** — live progress, speed, ETA, incoming approval prompts, cancel and retry/resume.
- **Browse** — navigate paired devices' read-only shares, preview common image/text formats, play supported audio/video, save files and download complete folders.
- **Clipboard** — send typed text or the system clipboard and manage the in-memory message history.
- **My shares** — add folders/files and stop sharing them.
- **Sync** — register local sync roots, create pull/push/two-way jobs, review status/conflicts, pause/resume, and control deletion propagation.
- **History** — saved transfer history (latest 500), open received folder, remove entries or clear history.
- **Diagnostics** — local engine, network, runtime and device diagnostics.
- **Settings** — device name, download folder, encryption, desktop notifications, System/Light/Dark/Black appearance and a customizable accent colour. Automatic acceptance is managed per paired device in its profile.

Keyboard navigation: `Ctrl+1` Dashboard, `Ctrl+2` Devices, `Ctrl+3` Transfers, `Ctrl+4` Browse, `Ctrl+5` Clipboard, `Ctrl+6` My shares, `Ctrl+7` Sync, `Ctrl+8` History and `Ctrl+9` Settings and `Ctrl+0` Diagnostics.

### New in 0.2

* Clipboard tab — send a piece of text (a link, a note, or whatever you just copied) to a paired device, and keep a short history of what was sent and received. Optional: copy incoming text to your clipboard automatically (off by default). The clipboard history lives in memory only. Text limit: 200,000 characters per item.
* Resume and automatic retry — if the connection drops, the sender retries by itself up to 4 more times and continues each file where it stopped.
* Dark / light theme — Settings → Appearance.

### New in 0.3

* Download a whole folder — Browse tab → open a shared folder (or select one) → Download folder… → pick where to put it.

### New in 0.4

* Transfer history survives a restart — every finished transfer (done, failed, declined, cancelled) is saved in `~/.lantransfer/history.json` (legacy-compatible data directory) (newest 500 kept).
* System tray icon and desktop notifications remain provided by the Java engine. The JavaFX window now includes a History tab as well.

### M7 — Resilience and recovery (0.8.0)

* Corrupt configuration is preserved in a timestamped backup before defaults are regenerated.
* Configuration saves use unique temporary files and atomic replacement with a portable fallback.
* Symbolic-link configuration paths fail closed.
* Added automated recovery, persistence, and symlink regression coverage.

### Stabilisation update (0.5.0)


### M1 folder reliability update

- Large remote folders can now be listed in pages of up to 5,000 entries and downloaded without stopping at the first page.
- Folder downloads share the hardened incoming path mapper, including symlink checks and collision-safe names.
- Folder downloads refuse to overwrite a destination that appears during transfer.
- Sender scanning reports unreadable files instead of silently skipping them.

* Incoming TCP sessions now use a bounded worker pool and excess connections are closed instead of creating unlimited threads.
* Folder downloads now verify the SHA-256 digest supplied by the sharing device before saving a file. This requires the updated engine on the sending/sharing device.
* Incoming transfer paths now maintain a stable per-directory name mapping and disambiguate names that collide after cross-platform sanitisation.
* Folder downloads refuse to overwrite an existing destination file or partial file.
* Transfer resume now uses per-file SHA-256 identity: same-size changed files are not skipped, and partial data is reused only for the same source content. Older peers without this metadata safely restart the file from zero.
* Added engine regression checks for nested filename collisions and content-aware transfer resume.

### New in 0.5

* Transfer queue — only a set number of sends run at once (Settings → *Sends at the same time*, default 2). The rest show **Queued** in the Transfers tab; select one and press **Send next** to move it to the front. Cancel works while queued.
* Speed limit — Settings → *Speed limit (MB/s)* caps what this PC sends and downloads (folder downloads included). 0 = unlimited. Streaming a video from your shares is not limited.

## If a device doesn't show up

* Allow Java through the firewall when Windows asks (private networks). Ports: **TCP 45455**, **UDP 45454**.
* Some guest/public Wi-Fi networks block devices from seeing each other. Use **Add by IP…**: the IP of each PC is shown at the top of its Devices tab (for example `192.168.1.20`).

## Security (what it does and doesn't do)

* Every connection must prove it knows the pairing code of the device it's talking to (checked both ways), so a random device on your Wi-Fi can't browse your shares or send you files. Wrong guesses are slowed down and blocked.
* Transfers are encrypted (X25519 key exchange + AES-256-GCM) when either PC has encryption on. Turn it off on both PCs for a little more speed; then files travel readable on the network, but pairing still applies.
* Incoming transfers need your Accept unless you explicitly enable automatic acceptance for that paired device in Devices → Device profile. Unknown devices are never auto-accepted. Files are checked with SHA-256 when they arrive; file names from the other PC are sanitised so they can't write outside your received folder.
* Device profiles support display aliases, groups, favourites, per-device permissions for incoming files, share browsing, clipboard text, sync deletion, and per-device automatic acceptance. Revoking access blocks that device ID from opening authenticated sessions; pairing it again clears the block.
* Shares are read-only and can't be escaped with `..` or symlinks.
* The desktop talks to the engine only on `127.0.0.1` with a random per-run token.
* Honest limit: the pairing code is 10 characters (~49 bits) and is stretched with PBKDF2, but someone who records your Wi-Fi traffic could try to guess it offline. For sensitive use, press **New code** now and then.

## Where things are

```
engine/src/lt/Engine.java       core + feature registration
engine/src/lt/api/ApiServer.java local HTTP API
engine/src/lt/features/         discovery, transfer, sharing, sync, text, folder pull, history
engine/src/lt/net/SecureChannel.java  authentication, encryption and message framing
desktop/src/main/java/lt/fx/   JavaFX desktop client
desktop/src/main/resources/    light and dark JavaFX styles
```

## Known limits

Folder downloads now support paginated listings and persist validated partial-file recovery metadata across application restarts. Recovery still depends on the remote peer retaining the same shared content and supporting the current folder-listing and digest protocol. One connection per transfer is fast enough for gigabit networks but is not tuned for 10 Gbit. Media preview depends on the codecs available in the JavaFX runtime; unsupported formats can be opened in the operating system's default player.

## JavaFX visual refresh

The desktop client now ships with a refreshed premium visual theme: a midnight dark palette by default, a matching light palette, refined navigation, clearer contrast, rounded controls, improved tables, focus states, and progress indicators. The existing engine API and transfer behavior are unchanged. Use Settings → Appearance to switch between System, Light, Dark, and true Black. The same panel includes a custom accent colour picker and reset option; the selected theme and accent are saved locally for the current user.


### Persistent transfer recovery (M1 checkpoint)

Interrupted incoming transfers now retain validated recovery metadata across application restarts. Recovery records expire after one hour and are stored in `transfer-resumes.json` inside the engine's data directory. The receiver reconstructs partial-file paths from validated relative paths rather than trusting absolute paths from disk. Both completed and partial files retain the SHA-256 identity checks introduced in the preceding M1 checkpoint.

### Folder-pull recovery update

Folder downloads now retry transient connection failures and resume matching `.part` files during the same running session. Completed files are reused only after size and SHA-256 verification. Folder-pull recovery metadata is not yet persisted across an application restart.

### Folder download recovery

Interrupted folder downloads now preserve their destination mapping and partial-file identity in `folder-pull-resumes.json`. Repeating the same folder download to the same destination can reuse verified partial data after an application restart. Recovery records expire after seven days. Existing completed destination files are still checked against the remote SHA-256 digest before being treated as complete.

### Engine regression tests

With a JDK 17 or newer, run the complete engine regression suite from the project root:

```bash
./engine/test/run-regressions.sh
```

The suite covers path safety, symlink protection, content-aware and persistent resume, large-folder pagination, send-queue behaviour, folder-pull recovery, encrypted transfer, paired-device profiles, two-engine folder sync, connection-capacity limits, and engine shutdown. The JavaFX desktop build still requires Maven and the dependencies declared in `desktop/pom.xml`.


## Continuous integration

GitHub Actions runs engine regressions and JavaFX compilation on Ubuntu, Windows, and macOS. It also creates a native `jpackage` app-image on each platform and attaches a release manifest with SHA-256 checksums. These hosted checks complement, but do not replace, manual launch tests and testing between physical devices on a real LAN.

## Device profiles and access controls

Open **Devices → Device profile…** to set a display name, group, favourite status, and per-device permissions. You can separately allow incoming files, browsing your read-only shares, incoming clipboard text, and deletion requests from folder sync. Automatic acceptance is off by default and can only be enabled for a paired device that is allowed to send files. **Revoke access** clears the saved pairing credential, disables automatic acceptance, and blocks the known device ID; pairing it again restores access. The **Activity…** action shows transfer totals and recent history for that device.

Device discovery continues to use the legacy LAN Transfer beacon identifier so older peers can still be discovered. New beacons also advertise KitsuneLink and the desktop platform label.

**Security limitation:** these are device-ID-based controls, not yet a complete cryptographic device-identity system. The current pairing handshake proves knowledge of the device pairing code, but does not yet pin a long-term public key to each device ID. A future security milestone must add authenticated identity-key pinning before these controls can be treated as resistant to a malicious peer impersonating another device after learning the shared pairing code.


## Developer verification

- `./engine/test/run-regressions.sh` compiles the engine and runs the 12 core regression programs.
- `./engine/test/run-recovery-regressions.sh` performs a real interrupted folder-pull/reconnect test and verifies the resumed file with SHA-256.
- `./engine/test/run-network-regressions.sh` runs the separate loopback TCP integration checks, including revoked-device rejection and bounded-session/shutdown checks.
- `engine/build.sh` rebuilds the engine JAR.
- The JavaFX desktop build and native app-image packaging require Maven and a JDK with `jpackage`; local packaging must be run on each target OS.


## M3 folder synchronisation

The Sync workspace supports encrypted one-way and two-way folder jobs between explicitly registered sync roots. It includes incremental SHA-256 manifests, interrupted transfer staging, conflict copies, exclusions, local file watching, scheduled reconciliation, and optional permission-gated deletion propagation. See [docs/FOLDER_SYNC_M3.md](docs/FOLDER_SYNC_M3.md) for setup, API details, safety rules, verification, and current limitations.


### Security checkpoint update (0.5.2)

Per-share access allowlists are now enforced for share discovery, browsing, metadata, and downloads. Configure them through `POST /api/shares/permissions`; an empty `allowedPeers` array restores access for all paired devices. See `docs/M4_SECURITY_CHECKPOINT.md` for the current implementation status and remaining platform-specific work.

### M4 security foundation (0.5.5)

- Persistent Ed25519 device identities, signed `LTF2` handshakes, SHA-256 identity fingerprints, key pinning, and explicit out-of-band fingerprint verification.
- No fallback to the unsigned legacy handshake. Pairing handshakes have a 15-second socket timeout; repeated failed pairing attempts are throttled per source IP, and session concurrency is bounded.
- Per-device receive, browse, download, upload, clipboard and sync-delete permissions, plus per-share device allowlists and independent automatic-accept settings.
- Native credential-store adapters for Windows DPAPI CurrentUser, macOS Keychain and Linux Secret Service. Existing keys migrate without changing the device fingerprint. Where native stores are unavailable, the compatibility fallback remains owner-only on POSIX filesystems; this is not equivalent to native key protection.
- Security audit events cover identity pinning/key changes, fingerprint verification, pairing failures and throttling, credential changes, revocation, device permissions and share access changes.
- Run `bash engine/test/run-native-credential-regressions.sh` to exercise the native helper boundary with a local `secret-tool` test double. This does not replace testing with the real OS credential service.
- Config and audit writes reject symbolic-link redirection. Native helper processes have bounded output and a timeout.

**Platform caveat:** Linux engine tests and helper test doubles pass in this environment. Real DBus Secret Service, Windows DPAPI, macOS Keychain, desktop packaging and physical-device security tests must still be run on their target platforms.

### M5 desktop workspace foundation (0.6.0)

- Added a live dashboard with online/paired device counts, active transfer count and configured sync-job count.
- Added recent completed-transfer activity and shortcuts into device management, browsing, transfers and sync.
- Added `Ctrl+1` through `Ctrl+9` navigation shortcuts for Dashboard, Devices, Transfers, Browse, Clipboard, My shares, Sync, History and Settings.
- Existing M1–M4 workflows and the engine protocol remain intact.

The JavaFX source has not been compiled in this environment because Maven and JavaFX dependencies are unavailable; the M5 desktop checkpoint requires a Maven/JavaFX build and UI smoke test before release.


### M5 dashboard keyboard access (0.6.3)

The Dashboard Live activity and Recent transfers lists now expose accessible descriptions and support Enter/Space activation in addition to double-click navigation. This improves keyboard-only operation without changing engine APIs or transfer behavior.


### M6 analytics and diagnostics (0.7.1)

The Diagnostics workspace provides opt-in local analytics for transfer history, sync-job counters, device reachability, loopback engine response time, desktop JVM memory/CPU, and free space at the configured download location. Collection is disabled by default and no telemetry is transmitted. Users can explicitly export an aggregated text report; device identifiers/names, network addresses, file paths, transfer labels, tokens, and raw error text are excluded. See [docs/M6_ANALYTICS_DIAGNOSTICS_CHECKPOINT.md](docs/M6_ANALYTICS_DIAGNOSTICS_CHECKPOINT.md) for scope and measurement limitations.


### M6 diagnostics export hardening (0.7.1)

The diagnostic report now includes the same byte-count fallback used by the on-screen transfer summary, success rate, current aggregate throughput, and best-effort desktop JVM CPU/memory/uptime and configured-download-volume free-space measurements. Export writes through a temporary file and uses an atomic replacement when supported, reducing the chance of leaving a partially written report. Export remains user-initiated and local; no raw transfer records or device identifiers are added.

### M6 engine runtime diagnostics (0.7.2)

The authenticated local state response now includes privacy-preserving engine runtime counters: uptime, aggregate known/online peer counts, registered feature/route/operation counts, and worker-pool activity and queue depth. The counters exclude peer identities, addresses, names, file paths, transfer labels and credentials. They are served only through the existing loopback API protected by its Host check and API token; no telemetry is uploaded. See the M6 checkpoint document for verification limits.


### M6 desktop compilation fix (0.7.6)

Added the missing `java.nio.file` imports for atomic diagnostic-report replacement (`StandardCopyOption` and `AtomicMoveNotSupportedException`). No runtime behavior or diagnostic data format changed.

### M6 peer-quality diagnostics UI (0.7.7)

The Diagnostics screen can run an on-demand authenticated encrypted-channel probe against an online paired device. It reports handshake and request/response min/median/max across 3, 5, or 10 samples. Peer-specific results are displayed only in the current session and are not persisted or exported. Round-trip values include remote processing time and are not presented as pure network transit latency.


### M7 startup resilience (0.8.1)

Engine startup now distinguishes required built-in features from optional tray/third-party extensions. A required-feature failure aborts startup and rolls back already-started features and engine services; an optional extension failure is logged, cleaned up, and skipped. `StartupFailurePolicyRegression` injects both failure types and verifies rollback/isolation.

### M8 transactional settings persistence (0.8.2)

Settings writes now surface persistence failures instead of silently continuing. If a write or replacement fails, the in-memory settings map is restored to the last successfully persisted snapshot, the previous config file remains untouched, and temporary files are cleaned up. `ConfigRecoveryRegression` uses a deterministic injected writer failure to verify rollback, file preservation, and temporary-file cleanup alongside corrupt-config recovery and symlink rejection.

### M9 resource bounds (0.9.0)

The engine now uses a bounded shared worker pool (maximum 32 workers and 128 queued tasks) with caller-side back-pressure under saturation. TCP sessions retain their independent bounded executor. This prevents slow or excessive concurrent requests from causing unbounded worker-thread growth.

### M10 portable paths and upgrade safety (0.10.0)

- Incoming names are normalized to canonical Unicode and sanitized for Windows reserved device names, control characters, separators, and trailing dots/spaces on every platform.
- Collision allocation uses Unicode compatibility normalization and case folding, including `.part` partial-transfer files, so a transfer tested on a case-sensitive filesystem does not rely on behavior unavailable on common case-insensitive filesystems.
- Added regression coverage for Windows-reserved names, canonically equivalent Unicode, case-insensitive collisions, partial-file collisions, and in-place upgrade of a legacy settings file while preserving device identity, shares, peer profiles, revocations, and unknown extension fields.
- CI continues to compile the JavaFX desktop on Ubuntu and Windows; those hosted platform jobs must pass before claiming a cross-platform release. Local verification here covers the Java 17 engine suite only.

### M11 incoming transfer protocol integrity (0.11.0)

Incoming transfer offers now have explicit file-count, total-size, and relative-path metadata limits. The receiver requires valid SHA-256 metadata and rejects file counts or byte totals that do not exactly match the authenticated offer. Existing encrypted transfer, resume, and content-hash checks remain enabled. See `docs/M11_TRANSFER_PROTOCOL_CHECKPOINT.md`.


### M12 production readiness foundation (0.12.0)

- Engine and desktop versions are synchronized.
- CI definitions cover Linux, Windows, and macOS for engine regressions and JavaFX compilation.
- `scripts/release-preflight.sh` checks source prerequisites and version consistency.

### M13 native desktop app-images (0.13.0)

- Maven stages runtime dependencies and creates a runnable desktop JAR manifest.
- `scripts/package-app-image.sh` (Linux/macOS) and `scripts/package-app-image.bat` (Windows) use `jpackage` to create a platform-native app-image under `desktop/target/dist/`.
- CI publishes per-platform app-image artifacts. App-images are bundles, not signed installers.

### M14 upgrade safety and release handoff (0.14.0)

- Engine CLI profile selection now matches the desktop launcher: `--home`, then `KITSUNELINK_HOME`, then legacy `LANTRANSFER_HOME`, then `~/.lantransfer`.
- `MainHomeRegression` verifies the precedence and legacy data-directory fallback.
- CI app-image artifacts include `release-manifest.json` and per-file `SHA256SUMS.txt`. See `docs/M14_UPGRADE_AND_RELEASE.md` for backup, upgrade, and rollback guidance.

### M15 security, performance and validation (0.15.0)

M15 runs the full engine regression suite plus separate TCP integration and native credential-store helper regressions. Coverage includes encrypted transfers and sync, protocol bounds, symlink safety, identity/revocation, bounded workers, restart recovery, and credential-store fallback behavior. See `docs/M15_SECURITY_PERFORMANCE_VALIDATION.md` for the tested environment and explicit real-device limitations.


### M16 — 1.0.0 release candidate

M16 synchronizes the engine, desktop Maven project and CI artifact names at `1.0.0`, and adds the final release-candidate checklist in `docs/M16_FINAL_RELEASE.md`. This source package is a reproducible release candidate; it is not a claim that platform signing, installer distribution, automatic updates, or physical-device certification are complete.

## Professional desktop UI

The JavaFX client includes coordinated light and dark themes, with a System appearance option. The workspace uses responsive icon navigation, scrollable page layouts, a dashboard overview, a header Send files action, consistent cards and form controls, and keyboard navigation shortcuts. The engine API and transfer protocol are unchanged by the UI redesign. See `docs/UI_COMPLETE_DESIGN.md` for scope and validation boundaries.


### M17 — 1.0.1 background engine and desktop reliability

M17 begins the background-engine lifecycle transition. The desktop launches the engine without stdin-watch shutdown, and closing the window can hide the UI while preserving the engine. Settings includes a default-on background preference and an explicit authenticated quit action. The engine's existing authenticated `/api/shutdown` route is used for complete shutdown. Status recovery now reports retrying and clears on a successful poll.

The Black theme and custom accent colour are documented in Settings; Diagnostics is available with Ctrl+0. See [docs/M17_BACKGROUND_ENGINE.md](docs/M17_BACKGROUND_ENGINE.md) for the implemented scope and outstanding work.

### M18 — 1.1.0 reliability, right-click Send and phone page

- **One window only.** Starting KitsuneLink a second time brings the existing window forward instead of opening another (a file lock plus a token-protected local channel, `lt.UiLink`).
- **Tray menu.** "Open KitsuneLink" brings the window back after it was closed to the background, and Quit now also closes the window. Double-clicking the tray icon opens the window.
- **Incoming-transfer prompts** are shown one at a time, no longer jump to another tab, show a count on the Transfers entry, and close by themselves if the sender gives up.
- **Right-click "Send with KitsuneLink".** The installed app adds it for the current user on first run (Windows: registry entries under HKCU, shown under "Show more options" on Windows 11; Linux: "Open With" plus Nautilus, Nemo, Caja and Dolphin entries when those are present). It can be turned off in Settings. Selecting several files gathers them into one send.
- **Phone page.** The Phone tab shows a QR code that opens a mobile-friendly web interface in the phone's browser (Android or iPhone; no app installation required) to send files, drawings, voice notes and text to this PC, and download files placed in the "to phone" folder. Off until started; one-time 10-minute code, per-phone session cookie, local-network addresses only, stops after 30 idle minutes. Large uploads use server-confirmed 1 MiB chunks and persist resume metadata with the partial file for up to 24 hours, including across a KitsuneLink engine restart; reconnect the phone with a fresh QR code and reselect the same file to continue.
