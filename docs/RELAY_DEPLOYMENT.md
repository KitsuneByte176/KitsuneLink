# Optional KitsuneLink relay (NET-5 foundation)

The relay is an optional self-hosted TLS service. It is not a file-storage service: it pairs two clients holding the same random 32-byte room token and forwards their byte streams without interpreting LTF2 frames. The LTF2 pairing handshake and encryption remain end-to-end between the devices.

## Build

From the repository root with Java 17 or newer:

```bash
mkdir -p build/relay
javac --release 17 -d build/relay $(find engine/src -name '*.java')
```

## Create a TLS certificate

For a public deployment, use a certificate issued by a trusted CA for the relay DNS name. A self-signed certificate is suitable only for local testing, and every client must explicitly trust that certificate.

Example test keystore:

```bash
keytool -genkeypair -alias kitsunelink-relay -keyalg RSA -keysize 3072 \
  -validity 365 -storetype PKCS12 -keystore relay.p12 \
  -dname "CN=relay.example.test" -ext "SAN=dns:relay.example.test"
```

## Run

```bash
KITSUNELINK_RELAY_KEYSTORE_PASSWORD='CHANGE-THIS-KEYSTORE-PASSWORD' \
java -cp build/relay lt.net.RelayServer relay.p12 45457
```

Expose only the configured TLS port through the host firewall. Do not expose the keystore or its password. Use a process supervisor and keep the JRE patched. The server currently has in-memory rooms only; restart drops all active rooms.

## Optional rendezvous service

The same PKCS12 keystore can be used by the metadata-only rendezvous service. Run it as a separate process:

```bash
KITSUNELINK_RELAY_KEYSTORE_PASSWORD='CHANGE-THIS-KEYSTORE-PASSWORD' \
java -cp build/relay lt.net.RendezvousServer relay.p12 45458
```

The rendezvous service stores at most two signed announcement envelopes per random 32-byte invitation token, for five minutes, with a 10,000-room cap. It stores the envelopes in memory only. It does not validate device trust on behalf of clients: each client must verify the returned announcement against the expected device ID and already-pinned Ed25519 key before using its candidates.

## Current limits

- TLS 1.2/1.3 listener; clients must validate the relay certificate.
- 128 simultaneous rooms maximum.
- Two peers per room, with distinct roles.
- five-minute pairing wait, 120-second idle timeout.
- 20 GiB maximum forwarded bytes per room and two-hour maximum room age.
- No file persistence and no payload inspection.
- No public hosted relay or rendezvous endpoint is provided by this repository.
- The desktop Phone page can create a five-minute KLI1 invitation, start its receiving-side relay session, and publish a signed candidate announcement. The Flutter app can paste the invitation, verify the announcement, attempt direct TCP candidates, and fall back to the relay. A real Java desktop ↔ Flutter phone encrypted file transfer still needs an end-to-end integration test on physical devices/networks.

## Important integration status

The Java relay server, Java `PeerTransport` client adapter, and loopback forwarding regression are the first NET-5 implementation slice. The desktop session acceptor, mobile `Ltf2Session`, invitation/room-token UI, automatic direct-first selection and a real Java↔Flutter TLS relay transfer are not yet integrated. Therefore this document is a deployment guide for the relay foundation, not a claim that cross-network transfers are already available in the app.
