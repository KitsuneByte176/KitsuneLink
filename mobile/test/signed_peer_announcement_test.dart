import 'dart:convert';
import 'package:flutter_test/flutter_test.dart';
import 'package:kitsunelink_mobile/protocol/signed_peer_announcement.dart';
import 'package:kitsunelink_mobile/protocol/ltf2_crypto.dart';
import 'package:kitsunelink_mobile/security/secure_identity_store.dart';

void main() {
  test('signed announcement round-trips and verifies against pinned key', () async {
    final identity = MobileIdentity(
      deviceId: '0123456789abcdef0123456789abcdef',
      signingSeed: List<int>.generate(32, (i) => i + 1),
    );
    final now = 1800000000000;
    final candidate = PeerCandidate(
      deviceId: identity.deviceId,
      kind: PeerCandidateKind.serverReflexive,
      address: '203.0.113.8',
      port: 45000,
      expiresAtEpochMillis: now + 60000,
    );
    final announcement = await SignedPeerAnnouncement.create(
      identity: identity,
      candidates: [candidate],
      nowEpochMillis: now,
    );
    final decoded = await SignedPeerAnnouncement.decodeAndVerify(
      encoded: announcement.encode(),
      expectedDeviceId: identity.deviceId,
      pinnedSigningPublicKey: announcement.signingPublicKey,
      nowEpochMillis: now + 1,
    );
    expect(decoded.deviceId, identity.deviceId);
    expect(decoded.candidates.single.address, candidate.address);
    final replay = AnnouncementReplayGuard();
    expect(replay.accept(decoded, now + 1), isTrue);
    expect(replay.accept(decoded, now + 2), isFalse);
  });

  test('rejects tampered announcements, wrong pins and expired metadata', () async {
    final identity = MobileIdentity(
      deviceId: '0123456789abcdef0123456789abcdef',
      signingSeed: List<int>.generate(32, (i) => 100 + i),
    );
    final now = 1800000000000;
    final announcement = await SignedPeerAnnouncement.create(
      identity: identity,
      candidates: [PeerCandidate(
        deviceId: identity.deviceId,
        kind: PeerCandidateKind.host,
        address: '192.0.2.10',
        port: 12345,
        expiresAtEpochMillis: now + 60000,
      )],
      nowEpochMillis: now,
    );
    final bytes = announcement.encode();
    bytes[bytes.length - 1] ^= 1;
    await expectLater(
      SignedPeerAnnouncement.decodeAndVerify(
        encoded: bytes,
        expectedDeviceId: identity.deviceId,
        pinnedSigningPublicKey: announcement.signingPublicKey,
        nowEpochMillis: now + 1,
      ),
      throwsFormatException,
    );
    final other = await Ltf2Crypto.signingKeyPairFromSeed(List<int>.filled(32, 7));
    final otherKey = await Ltf2Crypto.ed25519PublicKey(other);
    await expectLater(
      SignedPeerAnnouncement.decodeAndVerify(
        encoded: announcement.encode(),
        expectedDeviceId: identity.deviceId,
        pinnedSigningPublicKey: otherKey,
        nowEpochMillis: now + 1,
      ),
      throwsFormatException,
    );
    await expectLater(
      SignedPeerAnnouncement.decodeAndVerify(
        encoded: announcement.encode(),
        expectedDeviceId: identity.deviceId,
        pinnedSigningPublicKey: announcement.signingPublicKey,
        nowEpochMillis: now + 6 * 60 * 1000,
      ),
      throwsFormatException,
    );
  });

  test('verifies the shared Java and Flutter signed-announcement vector', () async {
    const encoded = 'AAAAmktMQTEBABVraXRzdW5lLXZlY3Rvci1kZXZpY2UAAAGjGFxQAAAAAaMYYOPgAAECAwQFBgcICQoLDA0ODwEAFWtpdHN1bmUtdmVjdG9yLWRldmljZQAACzIwMy4wLjExMy43sY8AAAGjGF06YAAsMCowBQYDK2VwAyEAebVWLo/mVPlAeLES6KmLp5AfhTrmlb7X4OORC60ElmQAQNyq7fwXjSyPplelzQzuc1kM3myjO1dtj0nOjTwJVaazCYP7xplrQboGLT6PTEOQPDsW+6kVKgdscwc/7zjA1gw=';
    final bytes = base64.decode(encoded);
    final key = base64.decode('MCowBQYDK2VwAyEAebVWLo/mVPlAeLES6KmLp5AfhTrmlb7X4OORC60ElmQ=');
    final decoded = await SignedPeerAnnouncement.decodeAndVerify(
      encoded: bytes,
      expectedDeviceId: 'kitsune-vector-device',
      pinnedSigningPublicKey: key,
      nowEpochMillis: 1800000000001,
    );
    expect(decoded.candidates.single.address, '203.0.113.7');
    expect(decoded.candidates.single.port, 45455);
    expect(decoded.nonce, List<int>.generate(16, (i) => i));
  });

  test('candidate rejects hostnames and excessive expiry', () {
    final now = 1800000000000;
    expect(() => PeerCandidate(
      deviceId: 'device',
      kind: PeerCandidateKind.host,
      address: 'example.com',
      port: 1234,
      expiresAtEpochMillis: now + 1000,
    ).validate(now), throwsFormatException);
    expect(() => PeerCandidate(
      deviceId: 'device',
      kind: PeerCandidateKind.host,
      address: '192.0.2.1',
      port: 1234,
      expiresAtEpochMillis: now + 6 * 60 * 1000,
    ).validate(now), throwsFormatException);
    expect(() => PeerCandidate(
      deviceId: 'device',
      kind: PeerCandidateKind.host,
      address: 'fe80::1%eth0',
      port: 1234,
      expiresAtEpochMillis: now + 1000,
    ).validate(now), throwsFormatException);
  });
}
