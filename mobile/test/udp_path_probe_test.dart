import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:kitsunelink_mobile/protocol/udp_path_probe.dart';
import 'package:kitsunelink_mobile/protocol/ltf2_client.dart';
import 'package:kitsunelink_mobile/protocol/signed_peer_announcement.dart';

void main() {
  test('simultaneous peers confirm a UDP path on their already-bound sockets', () async {
    final a = await RawDatagramSocket.bind(InternetAddress.loopbackIPv4, 0);
    final b = await RawDatagramSocket.bind(InternetAddress.loopbackIPv4, 0);
    try {
      final results = await Future.wait([
        UdpPathProbe.probe(
          socket: a,
          remoteAddress: InternetAddress.loopbackIPv4,
          remotePort: b.port,
          timeout: const Duration(seconds: 2),
        ),
        UdpPathProbe.probe(
          socket: b,
          remoteAddress: InternetAddress.loopbackIPv4,
          remotePort: a.port,
          timeout: const Duration(seconds: 2),
        ),
      ]);
      expect(results, [true, true]);
    } finally {
      a.close();
      b.close();
    }
  });


  test('mobile probes a signed desktop STUN candidate using a fresh UDP socket', () async {
    final desktop = await RawDatagramSocket.bind(InternetAddress.loopbackIPv4, 0);
    final subscription = desktop.listen((event) {
      if (event != RawSocketEvent.read) return;
      Datagram? packet;
      while ((packet = desktop.receive()) != null) {
        final request = packet!;
        if (request.data.length != 21 ||
            request.data[0] != 0x4b ||
            request.data[1] != 0x4c ||
            request.data[2] != 0x50 ||
            request.data[3] != 0x31 ||
            request.data[4] != 1) {
          continue;
        }
        final response = request.data.toList()..[4] = 2;
        desktop.send(response, request.address, request.port);
      }
    });
    try {
      final now = DateTime.now().millisecondsSinceEpoch;
      final candidate = PeerCandidate(
        deviceId: 'desktop-probe-test',
        kind: PeerCandidateKind.serverReflexive,
        address: '127.0.0.1',
        port: desktop.port,
        expiresAtEpochMillis: now + 60000,
      );
      final reachable = await Ltf2Client.probeServerReflexiveCandidate(
        candidate,
        timeout: const Duration(seconds: 1),
      );
      expect(reachable, isTrue);
    } finally {
      await subscription.cancel();
      desktop.close();
    }
  });

  test('a peer that does not answer produces a bounded false result', () async {
    final socket = await RawDatagramSocket.bind(InternetAddress.loopbackIPv4, 0);
    try {
      final result = await UdpPathProbe.probe(
        socket: socket,
        remoteAddress: InternetAddress.loopbackIPv4,
        remotePort: 1,
        timeout: const Duration(milliseconds: 250),
      );
      expect(result, isFalse);
    } finally {
      socket.close();
    }
  });
}
