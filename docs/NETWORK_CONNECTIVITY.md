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

Direct connectivity requires candidate exchange plus connectivity checks (ICE-style). The implementation must account for host, server-reflexive and IPv6 candidates, simultaneous checks, consent/keepalive, path failure and network changes. Do not implement raw UDP as if it were a reliable LTF2 stream. A reliable ordered data channel is required.

NET-4 now exchanges short-lived UDP candidates in both directions for the phone-initiated invitation flow. The desktop publishes its signed server-reflexive candidate and retains the exact STUN-bound socket. After the desktop's announcement has been verified against the invitation key and the LTF2 session has authenticated the phone (including first-contact fingerprint approval), the phone gathers a server-reflexive candidate on its own bound UDP socket and sends that candidate through the encrypted, authenticated LTF2 session. The desktop verifies that the candidate device ID matches the authenticated LTF2 peer, accepts only a live server-reflexive candidate with a public IP address, and starts its check from the retained STUN socket. The candidate is therefore not accepted from unauthenticated rendezvous room contents.

Both endpoints run the random-token KLP1 check concurrently on their already-bound sockets. Each sends requests and answers valid requests from the expected endpoint; each validates the response source and token. The check is bounded and is only a connectivity diagnostic. STUN failure, unavailable UDP, invalid candidates or timeout do not interrupt direct TCP attempts or the TLS relay fallback. Private, loopback, link-local, multicast and common CGNAT/reserved IPv4 mappings are not advertised as internet candidates.

This is now a **two-sided simultaneous UDP reachability check**, but it is still not a complete ICE agent or a file-data transport. It does not yet implement nominated candidate-pair selection across multiple interfaces, ongoing consent/keepalive, STUN mapping refresh, automatic re-gathering after network changes, or a reliable ordered WebRTC/QUIC data channel. The app still transfers over authenticated TCP or the encrypted relay; the UDP check does not carry LTF2 frames or file bytes. Symmetric NAT, carrier-grade NAT, UDP blocking and restrictive firewalls can still prevent a direct path. NET-5 relay fallback remains necessary for dependable coverage across those networks.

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

Java and Flutter now have matching signed-announcement formats and a shared deterministic Ed25519 test vector. The signed canonical payload binds the device ID, validity window, 128-bit nonce, candidate list and Ed25519 public key. Existing peers are verified against their pinned key; for first contact, the key is carried in the short-lived invitation, but the normal LTF2 signed handshake and explicit fingerprint approval remain the trust decision before the phone pins it. Both clients include bounded in-memory replay guards. Java and Flutter rendezvous clients retrieve and verify the expected peer before exposing candidates. The KLI1 invitation format also has a shared Java/Flutter parser/encoder regression vector. The announcement is only a signed rendezvous hint: it does not authorize a transfer; the normal encrypted LTF2 pairing handshake remains mandatory. Remaining work includes true simultaneous ICE-style checks with both peers publishing UDP candidates, consent/keepalive and mapping refresh after network changes, a production-grade reliable ordered direct data channel (for example an interoperable WebRTC DataChannel/QUIC implementation), and physical cross-network validation. Java↔Flutter relay file-transfer interoperability is covered by CI; it still needs physical-device validation.

## Release gates

- Existing LAN regressions pass unchanged.
- Java and Dart LTF2 interoperability is tested over the new reliable transport.
- NAT/firewall matrix is documented; CGNAT and UDP-blocked cases are not falsely advertised as direct-connect capable.
- Network changes reconnect and resume only from receiver-confirmed offsets.
- Windows, macOS, Linux, Android and iOS are tested on physical networks.
