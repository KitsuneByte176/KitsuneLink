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

The existing Socket overloads remain available. Java `Server.handleTransport` now routes accepted reliable streams through the same authenticated session dispatcher. Flutter has the matching `Ltf2ByteTransport` boundary, a TCP adapter, and `Ltf2Client.connectOverTransport`; no LTF2 message, cryptographic handshake, frame format, API or persisted settings are changed.

## Discovery and signalling (NET-2)

LAN UDP broadcast remains independent and continues to work without internet access. Internet discovery will exchange only short-lived device rendezvous metadata and connection candidates. Device IDs and advertised endpoints are not authentication. Before a connection is trusted, the existing LTF2 pairing proof, persistent device signing key and peer-key pinning must succeed.

An optional self-hostable TLS rendezvous service is now implemented. A random 256-bit invitation token scopes a room; the service stores at most two signed announcement envelopes in memory for five minutes (10,000-room cap) and returns them to either peer. It does not store files or private keys. Java and Flutter clients can publish/fetch envelopes; Java regression coverage checks two-peer exchange, room isolation, signature verification and room capacity. This is a replaceable optional service, not a mandatory paid KitsuneLink dependency. It is not yet wired into the device list or automatic candidate selection.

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

A self-hostable TLS relay now exists. `RelayServer` pairs two clients using a random 256-bit room capability and distinct roles, then forwards opaque bytes without parsing LTF2 or persisting payloads. It caps rooms at 128, bytes per room at 20 GiB, room age at two hours, pairing wait at 30 seconds and idle time at 120 seconds. `RelayPeerTransport` implements Java `PeerTransport`; `Server.handleRelayRoom` provides the desktop receiving-side entry point. Flutter has `Ltf2ByteTransport` and `Ltf2Client.connectRelay` for the initiating side. Regressions exercise bidirectional forwarding and an encrypted Java `SecureChannel` handshake over the relay.

NET-5 is still not release-complete: no app UI or invitation flow provisions the token, no automatic direct-first/relay-fallback orchestration is connected to the device list, and Java↔Flutter file transfer over the relay has not been proven. A public-certificate TLS deployment is also still required. The relay is an optional self-hosted process, not a mandatory paid KitsuneLink dependency. Do not claim cross-network transfer is ready until the actual desktop and mobile apps complete a file transfer through it.

## NET-6 security implementation

Java and Flutter now have matching signed-announcement formats. The signed canonical payload binds the device ID, validity window, 128-bit nonce, candidate list and Ed25519 public key. Verification requires the expected device ID and the previously pinned public key. Both clients include bounded in-memory replay guards. Java and Flutter have rendezvous clients; Flutter's `fetchVerified` accepts only the expected peer ID and previously pinned Ed25519 key before exposing candidates. Java regression coverage publishes and retrieves two announcements, verifies signatures, rejects a third room member and checks invitation-token isolation. The announcement is only a signed rendezvous hint: it does not itself authorize a transfer; the normal encrypted LTF2 pairing handshake remains mandatory. Remaining work is wiring verified candidates into the connection state machine, handling first-contact invitation trust, refreshing announcements after network changes, and cross-language integration testing.

## Release gates

- Existing LAN regressions pass unchanged.
- Java and Dart LTF2 interoperability is tested over the new reliable transport.
- NAT/firewall matrix is documented; CGNAT and UDP-blocked cases are not falsely advertised as direct-connect capable.
- Network changes reconnect and resume only from receiver-confirmed offsets.
- Windows, macOS, Linux, Android and iOS are tested on physical networks.
