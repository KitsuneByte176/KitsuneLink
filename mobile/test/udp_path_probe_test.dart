import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:kitsunelink_mobile/protocol/udp_path_probe.dart';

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
