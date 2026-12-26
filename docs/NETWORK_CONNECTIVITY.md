# KitsuneLink cross-network connectivity (NET)

## Goals

- Keep existing LAN discovery and TCP/LTF2 behavior working unchanged.
- Reuse the authenticated LTF2 session over reliable, ordered byte-stream transports.
- Prefer direct peer-to-peer connectivity; never upload files to a discovery service.
- Treat discovery/signalling data as untrusted hints. LTF2 identity verification remains authoritative.
- Make relay use optional and visible to users.

## Transport architecture (NET-1)

`PeerTransport` is the byte-stream boundary consumed by LTF2. `SocketPeerTransport` wraps the current TCP socket and is the compatibility/default LAN transport. New transports must preserve ordered, reliable byte delivery, bounded buffering, close semantics and read timeouts.

Raw UDP is **not** a `PeerTransport`: UDP datagrams can be lost, duplicated and reordered. A future direct transport must use a reliable stream technology (for example an ICE-negotiated WebRTC DataChannel configured for ordered reliable delivery, or another reviewed equivalent) before LTF2 frames can run over it.

The existing Socket overloads remain available. The transport overloads are additive; no LTF2 message, cryptographic handshake, frame format, API or persisted settings are changed.

## Discovery and signalling (NET-2)

LAN UDP broadcast remains independent and continues to work without internet access. Internet discovery will exchange only short-lived device rendezvous metadata and connection candidates. Device IDs and advertised endpoints are not authentication. Before a connection is trusted, the existing LTF2 pairing proof, persistent device signing key and peer-key pinning must succeed.

The initial design must support manual invitation exchange so a central directory is not mandatory. Any optional signalling service must be replaceable and must not receive file payloads or private keys.

## STUN and NAT discovery (NET-3)

STUN Binding is used only to learn a server-reflexive UDP endpoint. A successful STUN response does not prove that a peer-to-peer path can be established and does not reveal all NAT filtering behavior. Use multiple configured STUN servers, short timeouts and bounded retries. Never treat a STUN endpoint as a device identity.

The Java STUN helper parses RFC 5389 XOR-MAPPED-ADDRESS for IPv4 and IPv6 and validates the transaction ID and response source. Broader RFC 8489 attributes, alternate-server behavior and live-provider interoperability still require testing before claiming complete STUN coverage.

## Direct connectivity (NET-4)

Direct connectivity requires candidate exchange plus connectivity checks (ICE-style). The implementation must account for host, server-reflexive and IPv6 candidates, simultaneous checks, consent/keepalive, path failure and network changes. Do not implement raw UDP as if it were a reliable LTF2 stream. A reliable ordered data channel is required.

The current NET-4 code provides a bounded simultaneous UDP path probe for exchanged candidates. It confirms reachability only; it does **not** carry file data and is not an LTF2 transport. The next implementation step is an ICE-negotiated reliable ordered data channel (for example WebRTC DataChannel) and Java/Dart interoperability. A direct path is best-effort: symmetric NAT, carrier-grade NAT, UDP blocking and restrictive firewalls can prevent it. NET-5 relay fallback is required for dependable coverage across those networks.

## Security requirements

- Signalling and STUN are untrusted.
- No unauthenticated endpoint may trigger a file transfer.
- Never disable host firewalls or silently open router ports.
- Preserve LTF2 transcript signatures, pairing authentication, peer-key pinning and encrypted frames.
- Sign rendezvous announcements with the same persistent Ed25519 device identity used by LTF2; verify against the already pinned public key before using any candidate.
- Enforce short announcement lifetimes, bounded candidate counts, numeric IP-only endpoints, nonce-based replay rejection and bounded memory.
- Signalling metadata is not a pairing credential and must never replace the authenticated LTF2 handshake.
- Bound connection attempts, packet sizes, candidate counts, retries and memory.
- Avoid logging pairing codes, private keys, file contents or full invitation secrets.

## NET-5 relay fallback status

A first self-hostable relay foundation now exists: `RelayServer` accepts TLS connections, pairs two clients using a random 256-bit room capability and distinct roles, then forwards opaque bytes without parsing LTF2 or persisting payloads. The room table is capped at 128 rooms; each room is capped at 20 GiB and two hours, pairing waits at most 30 seconds, and idle sockets time out. `RelayPeerTransport` implements the Java `PeerTransport` boundary and preserves buffered bytes after the relay handshake. A loopback regression exercises bidirectional byte forwarding.

This is not yet a complete user-facing fallback: the desktop accept/session flow and Flutter `Ltf2Session` do not yet create/join relay rooms, invitations do not yet provision relay capabilities, and a public-certificate TLS deployment plus Java↔Flutter relay interoperability test are still required. The relay server is an optional process, not a mandatory paid KitsuneLink dependency. Direct connectivity remains the preferred path. Do not describe NET-5 as complete until both desktop and mobile clients can establish a room and complete an authenticated LTF2 file transfer through it.

## NET-6 security implementation

Java and Flutter now have matching signed-announcement formats. The signed canonical payload binds the device ID, validity window, 128-bit nonce, candidate list and Ed25519 public key. Verification requires the expected device ID and the previously pinned public key. Both clients include bounded in-memory replay guards. The Java and Flutter regression suites cover signature tampering, identity/key substitution, expiry and replay. The announcement is only a signed rendezvous hint: it does not itself authorize a transfer; the normal encrypted LTF2 pairing handshake remains mandatory.

## Release gates

- Existing LAN regressions pass unchanged.
- Java and Dart LTF2 interoperability is tested over the new reliable transport.
- NAT/firewall matrix is documented; CGNAT and UDP-blocked cases are not falsely advertised as direct-connect capable.
- Network changes reconnect and resume only from receiver-confirmed offsets.
- Windows, macOS, Linux, Android and iOS are tested on physical networks.
