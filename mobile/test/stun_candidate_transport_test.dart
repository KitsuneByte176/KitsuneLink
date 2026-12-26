import 'package:flutter_test/flutter_test.dart';
import 'package:kitsunelink_mobile/protocol/ltf2_client.dart';
import 'package:kitsunelink_mobile/protocol/signed_peer_announcement.dart';
import 'package:kitsunelink_mobile/security/secure_identity_store.dart';

void main() {
  test('direct TCP selection excludes STUN server-reflexive UDP candidates', () async {
    const now = 1800000000000;
    final identity = MobileIdentity(
      deviceId: 'desktop-candidate-test',
      signingSeed: List<int>.generate(32, (i) => i + 3),
    );
    final announcement = await SignedPeerAnnouncement.create(
      identity: identity,
      nowEpochMillis: now,
      candidates: [
        PeerCandidate(
          deviceId: identity.deviceId,
          kind: PeerCandidateKind.serverReflexive,
          address: '8.8.8.8',
          port: 54321,
          expiresAtEpochMillis: now + 60000,
        ),
        PeerCandidate(
          deviceId: identity.deviceId,
          kind: PeerCandidateKind.host,
          address: '192.168.1.20',
          port: 45455,
          expiresAtEpochMillis: now + 60000,
        ),
      ],
    );
    final selected = Ltf2Client.selectDirectTcpCandidates(
      announcement: announcement,
      expectedPeerId: identity.deviceId,
      nowEpochMillis: now + 1,
    );
    expect(selected, hasLength(1));
    expect(selected.single.kind, PeerCandidateKind.host);
    expect(selected.single.address, '192.168.1.20');
  });

  test('an announcement containing only STUN UDP candidates has no TCP candidates', () async {
    const now = 1800000000000;
    final identity = MobileIdentity(
      deviceId: 'desktop-udp-only',
      signingSeed: List<int>.generate(32, (i) => i + 5),
    );
    final announcement = await SignedPeerAnnouncement.create(
      identity: identity,
      nowEpochMillis: now,
      candidates: [
        PeerCandidate(
          deviceId: identity.deviceId,
          kind: PeerCandidateKind.serverReflexive,
          address: '1.1.1.1',
          port: 40000,
          expiresAtEpochMillis: now + 60000,
        ),
      ],
    );
    expect(
      Ltf2Client.selectDirectTcpCandidates(
        announcement: announcement,
        expectedPeerId: identity.deviceId,
        nowEpochMillis: now + 1,
      ),
      isEmpty,
    );
  });
}
