# KitsuneLink M3 — folder synchronisation

## What is implemented

M3 adds an encrypted paired-device folder synchronisation feature to the engine and a Sync workspace in the JavaFX desktop client.

- One-way `pull` (remote root to local folder), one-way `push` (local folder to remote root), and `two-way` jobs.
- Explicit sync-root registration on the device that owns the destination. A peer cannot choose an arbitrary path on the other device.
- Recursive manifests with 1,000-entry pages and a short-lived per-scan cache.
- SHA-256 content identity; size and modification time are informational, not the deciding identity.
- Incremental comparisons against a persisted last-successful baseline.
- Same-directory staging files, SHA-256 verification, and atomic replacement where the filesystem supports it.
- Interrupted upload/download staging can be resumed from its saved byte count.
- Conflict copies when two-way sync sees two different versions changed from the previous baseline. The feature does not silently discard either version.
- Empty directory creation, exclusion patterns, local filesystem watching, and periodic full reconciliation for remote-side changes and watcher recovery.
- Optional deletion propagation. It is off by default and remote deletions require the receiving device's separate **Allow this device to delete files through folder sync** permission.
- Persistent roots, jobs, and successful content baselines; scheduled jobs are restored after engine restart.
- Pause, resume, run-now, update, and remove job APIs.

## Setup

1. Pair both devices in **Devices**.
2. On the device that will expose the remote folder, open **Sync** and choose **Register folder…**. This explicitly authorises that directory as a sync root.
3. On the device that will own the sync job, open **Sync** and choose **Create sync job…**.
4. Select the paired device, its registered remote root, a local folder, and `pull`, `push`, or `two-way` mode.
5. Leave deletion propagation off unless you intentionally want deletions to flow. If the job needs to delete files on the remote device, that device's owner must enable the corresponding permission in **Devices → Device profile…** for this paired device.

A two-way job is configured from one side. It reads and writes within the selected local folder and the explicitly registered remote root. To reverse which machine owns the job, create another job on the other machine with the roots reversed; avoid running two overlapping jobs for the same pair of folders.

## Behaviour and safety

- File contents are compared by SHA-256. Timestamp-only changes do not trigger a transfer.
- A first two-way sync preserves different pre-existing files as conflict copies rather than guessing which one is authoritative.
- Later simultaneous edits create a local copy labelled `conflict-remote` and a remote copy labelled `conflict-local`; the original contents are preserved on both sides.
- Exclusions are glob patterns. The default exclusions are `*.tmp`, `*.part`, `.DS_Store`, and `Thumbs.db`.
- Symbolic links are not traversed or synchronised. Relative paths are validated, and writes are constrained to the registered root.
- Remote file writes require that the remote owner allows incoming files. Remote deletion additionally requires the dedicated sync-deletion permission.
- A local filesystem watcher schedules prompt sync runs after local changes. Periodic scans remain enabled to detect changes on the remote device and recover from missed watcher events.
- Jobs default to a five-minute reconciliation interval; the engine API accepts 30 to 86,400 seconds.

## Current M3 limits

- The engine enforces a 50,000-entry limit per root and a depth limit of 64. The current file-size ceiling is 1 TiB; practical limits depend on disk space and network reliability.
- Empty directories are represented in manifests and created on the other side. Empty-directory removal is propagated when deletion propagation is enabled; a non-empty directory is never removed.
- Conflict copies are retained; there is no automatic conflict-resolution editor or retention/cleanup policy yet.
- Hashing reads every regular file during a manifest scan. This is correct but can be disk-intensive for very large trees; a metadata/hash cache is a future optimisation.
- Filesystem watchers are platform-dependent. Periodic reconciliation is the fallback, not a guarantee of instant remote-change notification.
- Physical Windows/Linux/macOS multi-device validation and the JavaFX Maven build still need to be completed in an environment with Maven and those operating systems.

## Engine API

Local loopback API (requires the engine's per-run token):

- `POST /api/sync/roots/add` — `{path, name?}`
- `POST /api/sync/roots/remove` — `{id}`
- `POST /api/sync/remote-roots` — `{peerId}`
- `POST /api/sync/jobs/create` — `{peerId, remoteRootId, remoteRootName?, localRoot, mode, intervalSeconds?, propagateDeletes?, exclusions?}`
- `POST /api/sync/jobs/run` — `{id}`
- `POST /api/sync/jobs/pause` / `POST /api/sync/jobs/resume` / `POST /api/sync/jobs/remove` — `{id}`
- `POST /api/sync/jobs/update` — `{id, intervalSeconds?, propagateDeletes?, exclusions?, enabled?}`
- `GET /api/state` includes `syncRoots` and `syncJobs`.

Peer protocol operations are sent only over the existing authenticated `SecureChannel`: `sync.roots`, `sync.manifest`, `sync.read`, `sync.write`, `sync.mkdir`, and `sync.delete`.

## Verification

Run `./engine/test/run-regressions.sh`. `SyncEndToEndRegression` uses two real engine instances on loopback TCP and checks root discovery, paginated manifests, interrupted upload recovery, pull, push, watcher-triggered updates, empty-directory creation, conflict copies, deletion permission enforcement, pause/resume, SHA-256 equality, and persistence across engine restarts.
