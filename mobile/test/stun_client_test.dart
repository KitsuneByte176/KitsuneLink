import 'dart:io';
import 'dart:typed_data';

import 'package:flutter_test/flutter_test.dart';
import 'package:kitsunelink_mobile/protocol/stun_client.dart';

void main() {
  test('only public STUN mappings may be advertised as internet candidates', () {
    expect(StunClient.isPublicEndpoint(InternetAddress('1.1.1.1')), isTrue);
    for (final address in [
      '10.0.0.1', '172.16.0.1', '192.168.1.1', '100.64.0.1',
      '127.0.0.1', '169.254.1.1', '224.0.0.1', '0.0.0.0',
    ]) {
      expect(StunClient.isPublicEndpoint(InternetAddress(address)), isFalse,
          reason: '$address must not be advertised');
    }
  });

  test('decodes RFC 5389 IPv4 XOR-MAPPED-ADDRESS', () {
    final tx = List<int>.generate(12, (i) => i + 1);
    final packet = _response(tx, InternetAddress('203.0.113.7'));
    final endpoint = StunClient.parseResponse(packet, tx);
    expect(endpoint.address.address, '203.0.113.7');
    expect(endpoint.port, 54321);
  });

  test('decodes RFC 5389 IPv6 XOR-MAPPED-ADDRESS', () {
    final tx = List<int>.generate(12, (i) => 20 + i);
    final address = InternetAddress('2001:db8::1234');
    final packet = _response(tx, address);
    final endpoint = StunClient.parseResponse(packet, tx);
    expect(endpoint.address.address, address.address);
    expect(endpoint.port, 54321);
  });

  test('uses the same bound UDP socket for multi-server discovery', () async {
    final server = await RawDatagramSocket.bind(InternetAddress.loopbackIPv4, 0);
    final client = await RawDatagramSocket.bind(InternetAddress.loopbackIPv4, 0);
    final originalPort = client.port;
    final subscription = server.listen((event) {
      if (event != RawSocketEvent.read) return;
      final request = server.receive();
      if (request == null || request.data.length != 20) return;
      final tx = request.data.sublist(8, 20);
      final reply = _response(tx, InternetAddress('198.51.100.9'));
      server.send(reply, request.address, request.port);
    });
    try {
      final mapped = await StunClient.discoverAny(
        socket: client,
        servers: [InternetAddress.loopbackIPv4],
        port: server.port,
        timeoutPerServer: const Duration(seconds: 1),
      );
      expect(mapped.address.address, '198.51.100.9');
      expect(mapped.port, 54321);
      expect(client.port, originalPort);
    } finally {
      await subscription.cancel();
      client.close();
      server.close();
    }
  });

  test('rejects mismatched transaction IDs and truncated attributes', () {
    final tx = List<int>.generate(12, (i) => i + 1);
    final packet = _response(tx, InternetAddress('198.51.100.5'));
    final wrong = [...tx];
    wrong[0] ^= 0xff;
    expect(() => StunClient.parseResponse(packet, wrong), throwsFormatException);
    expect(() => StunClient.parseResponse(packet.sublist(0, packet.length - 1), tx),
        throwsFormatException);
  });
}

Uint8List _response(List<int> tx, InternetAddress address) {
  final isV4 = address.type == InternetAddressType.IPv4;
  final raw = address.rawAddress;
  final length = isV4 ? 8 : 20;
  final packet = Uint8List(20 + 4 + length);
  final data = ByteData.sublistView(packet);
  data.setUint16(0, 0x0101, Endian.big);
  data.setUint16(2, 4 + length, Endian.big);
  data.setUint32(4, 0x2112a442, Endian.big);
  packet.setRange(8, 20, tx);
  data.setUint16(20, 0x0020, Endian.big);
  data.setUint16(22, length, Endian.big);
  packet[24] = 0;
  packet[25] = isV4 ? 1 : 2;
  data.setUint16(26, 54321 ^ 0x2112, Endian.big);
  final mask = [0x21, 0x12, 0xa4, 0x42, ...tx];
  for (var i = 0; i < raw.length; i++) {
    packet[28 + i] = raw[i] ^ mask[i];
  }
  return packet;
}
