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

An optional self-hostable TLS rendezvous service is implemented and wired into the desktop invitation API and mobile invitation flow. A random 256-bit invitation token scopes a room; the service stores at most two signed announcement envelopes in memory for five minutes (10,000-room cap) and returns them to clients. It does not store files or private keys. Java and Flutter clients can publish/fetch envelopes. The desktop can create a five-minute invitation and the phone can paste it, verify the signed announcement, and attempt the advertised candidates. This service is optional; there is no mandatory KitsuneLink subscription or hosted endpoint.

## STUN and NAT discovery (NET-3)

STUN Binding is used only to learn a server-reflexive UDP endpoint. A successful STUN response does not prove that a peer-to-peer path can be established and does not reveal all NAT filtering behavior. Use multiple configured STUN servers, short timeouts and bounded retries. Never treat a STUN endpoint as a device identity.

The Java and Flutter STUN helpers parse RFC 5389 XOR-MAPPED-ADDRESS for IPv4 and IPv6 and validate the transaction ID and response source. Both support bounded multi-server fallback on a caller-owned bound UDP socket. Desktop invitation creation now attempts STUN discovery against a bounded configurable server list (system property `kitsunelink.stun.servers`, defaulting to `stun.l.google.com:19302,stun.cloudflare.com:3478`). A successful public mapping is added to the device-signed announcement as a `SERVER_REFLEXIVE` candidate, and the exact UDP socket is retained until the invitation candidate expires or the engine shuts down. STUN failure is non-fatal: the invitation still publishes host candidates and the relay remains available.

A server-reflexive candidate is explicitly a **UDP endpoint**. The mobile direct-first LTF2 path now filters these candidates out of TCP `Socket.connect` attempts; it only tries `HOST` candidates as TCP endpoints and otherwise proceeds to relay fallback. Private, loopback, link-local, multicast and common non-routable/CGNAT IPv4 mappings are not advertised as internet candidates. A local fake-STUN regression verifies candidate creation and retention of the same bound socket; Flutter tests verify that UDP candidates are never treated as TCP.

This completes STUN gathering and signed candidate publication for the desktop invitation path, not end-to-end NAT traversal. The mapped socket is not yet used for simultaneous UDP connectivity checks, keepalive/consent, mapping refresh, or a reliable ordered data channel. Network changes can invalidate a published mapping. Broader RFC 8489 attributes, alternate-server behavior and live-provider interoperability still require testing.

## Direct connectivity (NET-4)

Direct transfers use an interoperable WebRTC DataChannel, not raw UDP. The desktop uses the Apache-2.0 `webrtc-java` 1.0.2 runtime (Windows, macOS and Linux native classifiers); Flutter uses `flutter_webrtc` 1.8.0 (Android, iOS and desktop plugin targets). The dependency is isolated from the dependency-free engine source through `DirectTransportProvider` and Java `ServiceLoader`, so the standalone engine regression scripts do not need native WebRTC libraries.

The phone first establishes the ordinary authenticated, encrypted LTF2 connection (direct TCP or TLS relay). It creates an ordered, fully reliable SCTP DataChannel named `kitsunelink-ltf2`, gathers ICE candidates, and sends its SDP offer only inside that authenticated LTF2 session. The desktop answers using the same encrypted signaling channel and returns its gathered candidates. WebRTC performs ICE connectivity checks and candidate-pair selection, then establishes DTLS-SRTP/SCTP. No file content is sent to the rendezvous or signaling service.

Once the DataChannel opens, both endpoints create a **new LTF2 session over that channel** and repeat the normal device identity, pairing-code, transcript-signature and AES-GCM handshake. This preserves the existing LTF2 file-transfer protocol, receiver policy, integrity checks and resume semantics. The channel is ordered and reliable; adapters split the LTF2 byte stream into 16 KiB messages, apply send back-pressure, and cap receive buffering at 4 MiB. A failed ICE negotiation before the channel opens leaves the already authenticated TCP/TLS-relay session available as fallback. A failed direct LTF2 authentication is surfaced and is never silently downgraded. If the direct channel fails during a file transfer, the mobile sender classifies the failure as a transport interruption, takes the still-authenticated control/relay session, and retries the same files. The desktop's existing partial-transfer state supplies receiver-confirmed offsets, so only missing bytes are resent. User rejection, file validation errors and other application-level failures are not retried.

The desktop accepts SDP only on an encrypted LTF2 session, bounds SDP size and negotiation rate, caps active direct peers, and closes the WebRTC runtime when the peer/channel closes or the engine stops. ICE restart offers are also carried only over the authenticated LTF2 signaling session. The phone monitors ICE connection state, initiates a bounded restart after disconnection/failure, and keeps the signaling session alive with a small authenticated keepalive. WebRTC itself supplies ICE consent freshness, connectivity checks and SCTP retransmission.

**Remaining limitations and validation:** no TURN server is bundled or automatically hosted. Symmetric NAT, carrier-grade NAT, UDP-blocking firewalls and restrictive enterprise networks may still require the existing self-hosted TLS relay. The app-level ICE restart is initiated by the phone after it detects a path failure; desktop-initiated restart is not yet implemented. A direct path that fails during a transfer falls back automatically to the still-authenticated control/relay session and resumes from receiver-confirmed offsets. The Java WebRTC stream adapter has a desktop loopback LTF2 regression test, and CI now runs a real Flutter Linux↔Java desktop WebRTC DataChannel transfer with the full authenticated LTF2 handshake and a 700 KB file. Physical tests across independent networks (including Airtel Wi-Fi/mobile) remain release gates.

## Security requirements

- Signalling and STUN are untrusted.
- No unauthenticated endpoint may trigger a file transfer.
- Never disable host firewalls or silently open router ports.
- Preserve LTF2 transcript signatures, pairing authentication, peer-key pinning and encrypted frames.
- Sign rendezvous announcements with the same persistent Ed25519 device identity used by LTF2. Require a pinned-key match before using candidates for a connection; exchange post-pairing candidate updates only inside the authenticated encrypted LTF2 session.
- Enforce short announcement lifetimes, bounded candidate counts, numeric IP-only endpoints, nonce-based replay rejection and bounded memory.
- Signalling metadata is not a pairing credential and must never replace the authenticated LTF2 handshake.
- Bound connection attempts, packet sizes, candidate counts, retries and memory.
- Avoid logging pairing codes, private keys, file contents or full invitation secrets.

## NET-5 relay fallback status

A self-hostable TLS relay now exists. `RelayServer` pairs two clients using a random 256-bit room capability and distinct roles, then forwards opaque bytes without parsing LTF2 or persisting payloads. It caps rooms at 128, bytes per room at 20 GiB, room age at two hours, pairing wait at five minutes and idle time at 120 seconds. `RelayPeerTransport` implements Java `PeerTransport`; `Server.handleRelayRoom` provides the desktop receiving-side entry point. Flutter has `Ltf2ByteTransport` and `Ltf2Client.connectRelay` for the initiating side. The Java↔Flutter CI interoperability workflow exercises a real encrypted LTF2 file transfer over the TLS relay: Java starts the rendezvous and relay servers plus the desktop secure-channel receiver; Flutter verifies the signed invitation, falls back after an intentionally unreachable direct candidate, completes LTF2 authentication, sends a 700 KB file, and Java verifies the received SHA-256. This validates the relay path in CI, not on independent physical networks.

The desktop Phone page now creates a short-lived KLI1 invitation through the authenticated local API, checks relay TLS reachability, starts the desktop as relay receiver, and publishes a signed candidate announcement. It also displays the desktop's SHA-256 signing-key fingerprint. The mobile app can paste the invitation, fetch and verify the expected desktop announcement, attempt up to four direct TCP candidates first, and automatically fall back to the relay when all direct TCP socket connections fail. The LTF2 handshake key must match the invitation's signed-announcement key. The invitation does not contain the pairing code; the user enters it separately and compares the phone fingerprint with the desktop before approving first contact. NET-5's Java↔Flutter relay transfer path is covered by CI, but physical device testing across independent networks remains outstanding. No public hosted relay/rendezvous service is provided. Users must self-host both services on publicly reachable infrastructure; hosting may have a cost even though KitsuneLink itself requires no subscription.

## NET-6 security implementation

Java and Flutter now have matching signed-announcement formats and a shared deterministic Ed25519 test vector. The signed canonical payload binds the device ID, validity window, 128-bit nonce, candidate list and Ed25519 public key. Existing peers are verified against their pinned key; for first contact, the key is carried in the short-lived invitation, but the normal LTF2 signed handshake and explicit fingerprint approval remain the trust decision before the phone pins it. Both clients include bounded in-memory replay guards. Java and Flutter rendezvous clients retrieve and verify the expected peer before exposing candidates. The KLI1 invitation format also has a shared Java/Flutter parser/encoder regression vector. The announcement is only a signed rendezvous hint: it does not authorize a transfer; the normal encrypted LTF2 pairing handshake remains mandatory. The direct path now uses WebRTC ICE negotiation and an ordered/reliable DataChannel carrying a second authenticated LTF2 session. The desktop and mobile exchange SDP over the encrypted LTF2 control session, and the phone can request a bounded ICE restart after a network interruption. Remaining validation includes Java↔Flutter native WebRTC interoperability, desktop-initiated ICE restart, automatic relay switch after a later direct-path failure, and physical cross-network testing. Java↔Flutter relay file-transfer interoperability is covered by CI; it still needs physical-device validation.

## Release gates

- Existing LAN regressions pass unchanged.
- Java and Dart LTF2 interoperability is tested over both the TLS relay and the new reliable WebRTC DataChannel.
- NAT/firewall matrix is documented; CGNAT and UDP-blocked cases are not falsely advertised as direct-connect capable.
- Network changes trigger an authenticated ICE restart; if the direct data channel still fails, the sender automatically retries over the authenticated relay path from receiver-confirmed offsets.
- Windows, macOS, Linux, Android and iOS are tested on physical networks.
