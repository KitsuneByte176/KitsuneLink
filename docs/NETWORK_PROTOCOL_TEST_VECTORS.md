# Cross-language network protocol test vectors

These fixtures are deterministic interoperability tests, not production credentials.

## Signed peer announcement v1

- Device ID: `kitsune-vector-device`
- Issued at: `1800000000000` ms
- Expires at: `1800000300000` ms
- Nonce: `000102030405060708090a0b0c0d0e0f`
- Candidate: HOST, `203.0.113.7:45455`, expiry `1800000060000` ms
- Ed25519 public key (X.509 SPKI, base64): `MCowBQYDK2VwAyEAebVWLo/mVPlAeLES6KmLp5AfhTrmlb7X4OORC60ElmQ=`
- Complete encoded envelope (base64):

```
AAAAmktMQTEBABVraXRzdW5lLXZlY3Rvci1kZXZpY2UAAAGjGFxQAAAAAaMYYOPgAAECAwQFBgcICQoLDA0ODwEAFWtpdHN1bmUtdmVjdG9yLWRldmljZQAACzIwMy4wLjExMy43sY8AAAGjGF06YAAsMCowBQYDK2VwAyEAebVWLo/mVPlAeLES6KmLp5AfhTrmlb7X4OORC60ElmQAQNyq7fwXjSyPplelzQzuc1kM3myjO1dtj0nOjTwJVaazCYP7xplrQboGLT6PTEOQPDsW+6kVKgdscwc/7zjA1gw=
```

The same envelope is verified by:
- `engine/test/lt/net/SignedPeerAnnouncementRegression.java`
- `mobile/test/signed_peer_announcement_test.dart`

The signing seed used to create this fixture is intentionally not included. Never use the fixture key or candidate as a real device identity.
