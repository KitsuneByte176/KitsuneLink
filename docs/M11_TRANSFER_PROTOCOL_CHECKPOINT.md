# M11 — Incoming transfer protocol integrity (0.11.0)

## Scope

M11 hardens the receiver against malformed or internally inconsistent transfer offers before accepting file payloads.

## Changes

- Bound remote offers to 100,000 files and 1 PiB declared payload size.
- Bound UTF-8 relative path metadata to 4,096 bytes and cap file-plus-directory records at 200,000.
- Require every incoming file entry to declare a non-negative size no larger than the offer total and a 64-character SHA-256 digest.
- Reject additional files or bytes beyond the declared offer and require the final received file count and byte total to match exactly.
- Keep content verification and resumable partial-file behavior in place; the new checks complement, rather than replace, end-to-end SHA-256 verification.
- Corrected the sync regression helper so an expected `Failed` state is treated as an expected result. Previously the helper threw before it could accept that state, making the deletion-permission test timing-sensitive and falsely failing.

## Validation

Run `bash engine/build.sh` and `bash engine/test/run-regressions.sh` from the repository root. The protocol-limits regression covers boundary values, invalid sizes, oversized paths, malformed hashes, missing/extra files, and mismatched byte totals. The existing encrypted file/folder transfer and two-engine sync tests cover valid traffic, resume, integrity, and permission enforcement.

## Platform validation note

The engine is compiled with Java 17. This checkpoint does not claim native Windows/macOS execution or JavaFX packaging validation; those remain CI/platform smoke-test responsibilities.
