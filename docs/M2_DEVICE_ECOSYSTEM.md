# KitsuneLink M2 — Device ecosystem status

## Implemented foundation

- Persistent device aliases, groups, favourites, platform labels and last-seen timestamps.
- Device activity summaries from the existing persistent transfer history.
- Desktop device search and filters for online/offline, favourites, paired/unpaired and revoked devices.
- Last-seen timestamps exposed in the device table for faster device triage.
- Revoked status explicitly exposed by the engine API so the desktop can distinguish a blocked peer from an ordinary offline device.
- Per-device policy controls for incoming files, browsing/read access to local shares, and incoming clipboard text.
- Per-device automatic acceptance, off by default and gated on pairing plus incoming-file permission.
- Device access revocation: clear the saved pairing credential, disable automatic acceptance, persist a blocked device ID, and reject authenticated sessions from that ID before feature dispatch.
- Re-pairing clears the block; forgetting a device removes its profile but retains the block.
- Discovery retains the old LAN Transfer beacon identifier for compatibility and adds KitsuneLink product/platform metadata.

## Remaining M2 work

- QR-based pairing and a well-defined, versioned pairing payload.
- Cryptographic device identity: persistent signing keys, identity-key pinning, safe key rotation and migration. Current pairing authenticates knowledge of a shared device code; it does not cryptographically bind the asserted device ID to a long-term key.
- Richer platform/device metadata and avatar support.
- Device-group filtering and management refinements.
- More complete activity analytics and permission audit history.
- Physical Windows/Linux multi-device validation and later Android client validation.

## Current verification

The core regression runner covers the device profile, access revocation, receive-permission enforcement, encrypted file/folder transfer, and transfer/persistence checks. Separate recovery and network runners cover interrupted folder-pull recovery, browse-permission enforcement, loopback TCP session rejection, and bounded-session/shutdown checks. JavaFX compilation remains unverified because Maven is not installed in the current build environment.

M2 is in progress. This document does not represent a security certification or a completed M2 release.

## M2 progress update — group discovery and filtering

- Added `GET /api/peers/groups`, which returns a sorted summary for each non-empty group, including device count, online count, and favourite count.
- The desktop Devices filter now derives group filters from the current device list, so users can quickly narrow the device table to a named group without maintaining a separate stale group registry.
- Device-table refresh signatures now include `lastSeen`, so the displayed last-seen value refreshes as discovery updates it.
- `DeviceProfileRegression` now verifies group summary counts as well as profile persistence and revocation behaviour.

This is an incremental M2 feature, not completion of M2. QR pairing, persistent cryptographic identity, and physical multi-device validation remain outstanding.
