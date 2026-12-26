import 'package:flutter_test/flutter_test.dart';
import 'package:kitsunelink_mobile/protocol/network_invitation.dart';

void main() {
  test('parses the shared Java KLI1 invitation vector', () {
    const invite = 'KLI1.eyJ2ZXJzaW9uIjoxLCJwZWVySWQiOiJraXRzdW5lLXZlY3Rvci1kZXZpY2UiLCJzaWduaW5nUHVibGljS2V5IjoiTUNvd0JRWURLMlZ3QXlFQWViVldMby9tVlBsQWVMRVM2S21McDVBZmhUcm1sYjdYNE9PUkM2MEVsbVE9IiwicmVuZGV6dm91c0hvc3QiOiJyZW5kZXp2b3VzLmV4YW1wbGUiLCJyZW5kZXp2b3VzUG9ydCI6NDU0NTgsInJlbGF5SG9zdCI6InJlbGF5LmV4YW1wbGUiLCJyZWxheVBvcnQiOjQ1NDU3LCJ0b2tlbiI6IkFBRUNBd1FGQmdjSUNRb0xEQTBPRHhBUkVoTVVGUllYR0JrYUd4d2RIaDgiLCJleHBpcmVzQXQiOjE4MDAwMDAzMDAwMDB9';
    final invitation = NetworkInvitation.parse(invite, nowEpochMillis: 1800000000001);
    expect(invitation.peerId, 'kitsune-vector-device');
    expect(invitation.rendezvousHost, 'rendezvous.example');
    expect(invitation.rendezvousPort, 45458);
    expect(invitation.relayHost, 'relay.example');
    expect(invitation.relayPort, 45457);
    expect(invitation.token, List<int>.generate(32, (i) => i));
    expect(invitation.signingPublicKey.length, 44);
  });

  test('rejects expired, malformed and oversized invitations', () {
    const invite = 'KLI1.eyJ2ZXJzaW9uIjoxLCJwZWVySWQiOiJraXRzdW5lLXZlY3Rvci1kZXZpY2UiLCJzaWduaW5nUHVibGljS2V5IjoiTUNvd0JRWURLMlZ3QXlFQWViVldMby9tVlBsQWVMRVM2S21McDVBZmhUcm1sYjdYNE9PUkM2MEVsbVE9IiwicmVuZGV6dm91c0hvc3QiOiJyZW5kZXp2b3VzLmV4YW1wbGUiLCJyZW5kZXp2b3VzUG9ydCI6NDU0NTgsInJlbGF5SG9zdCI6InJlbGF5LmV4YW1wbGUiLCJyZWxheVBvcnQiOjQ1NDU3LCJ0b2tlbiI6IkFBRUNBd1FGQmdjSUNRb0xEQTBPRHhBUkVoTVVGUllYR0JrYUd4d2RIaDgiLCJleHBpcmVzQXQiOjE4MDAwMDAzMDAwMDB9';
    expect(() => NetworkInvitation.parse(invite, nowEpochMillis: 1800000300000), throwsFormatException);
    expect(() => NetworkInvitation.parse('not-an-invite'), throwsFormatException);
    expect(() => NetworkInvitation.parse('KLI1.${List<String>.filled(5000, 'A').join()}'), throwsFormatException);
  });
}
