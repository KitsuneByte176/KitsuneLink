import 'dart:async';
import 'dart:io';
import 'dart:math';
import 'dart:typed_data';

class StunEndpoint {
  const StunEndpoint(this.address, this.port);
  final InternetAddress address;
  final int port;
  @override
  String toString() => '${address.address}:$port';
}

/// RFC 5389 Binding discovery. Use the same bound RawDatagramSocket later
/// for peer probing so the NAT mapping and advertised port stay consistent.
abstract final class StunClient {
  static const int _magicCookie = 0x2112a442;
  static const int _bindingSuccess = 0x0101;
  static const int _xorMappedAddress = 0x0020;

  static Future<StunEndpoint> discoverAny({
    required RawDatagramSocket socket,
    required List<InternetAddress> servers,
    int port = 3478,
    Duration timeoutPerServer = const Duration(seconds: 3),
  }) async {
    if (socket.port < 1 || servers.isEmpty || servers.length > 8 ||
        port < 1 || port > 65535 ||
        timeoutPerServer < const Duration(milliseconds: 100) ||
        timeoutPerServer > const Duration(seconds: 30)) {
      throw ArgumentError('Invalid bound socket, STUN server list or timeout');
    }
    Object? lastFailure;
    for (final server in servers) {
      try {
        return await _discover(socket, InternetAddress(server.address,
            type: server.type), port, timeoutPerServer);
      } catch (error) {
        lastFailure = error;
      }
    }
    throw SocketException('All configured STUN servers failed: $lastFailure');
  }

  /// Rejects private, loopback, link-local, multicast and CGNAT mappings.
  static bool isPublicEndpoint(InternetAddress address) {
    if (address.address == '0.0.0.0' || address.address == '::' ||
        address.isLoopback || address.isLinkLocal || address.isMulticast) return false;
    final bytes = address.rawAddress;
    if (bytes.length == 4) {
      final a = bytes[0], b = bytes[1], c = bytes[2];
      if (a == 0 || a == 10 || a == 127 || a >= 224 ||
          (a == 100 && b >= 64 && b <= 127) ||
          (a == 169 && b == 254) ||
          (a == 172 && b >= 16 && b <= 31) ||
          (a == 192 && (b == 0 || b == 168)) ||
          (a == 198 && (b == 18 || b == 19 || b == 51)) ||
          (a == 203 && b == 0 && c == 113)) return false;
    } else if (bytes.length == 16) {
      if ((bytes[0] & 0xfe) == 0xfc) return false;
    }
    return true;
  }

  static Future<StunEndpoint> _discover(
    RawDatagramSocket socket,
    InternetAddress server,
    int port,
    Duration timeout,
  ) async {
    final transaction = List<int>.generate(12, (_) => Random.secure().nextInt(256));
    final request = Uint8List(20)
      ..[0] = 0
      ..[1] = 1
      ..[2] = 0
      ..[3] = 0;
    ByteData.sublistView(request).setUint32(4, _magicCookie, Endian.big);
    request.setRange(8, 20, transaction);
    final completer = Completer<Datagram>();
    late final StreamSubscription<RawSocketEvent> subscription;
    subscription = socket.listen((event) {
      if (event != RawSocketEvent.read || completer.isCompleted) return;
      Datagram? datagram;
      while ((datagram = socket.receive()) != null) {
        final packet = datagram!;
        if (packet.address != server || packet.port != port) continue;
        completer.complete(packet);
        break;
      }
    });
    try {
      socket.send(request, server, port);
      final datagram = await completer.future.timeout(timeout);
      return parseResponse(datagram.data, transaction);
    } finally {
      await subscription.cancel();
    }
  }

  static StunEndpoint parseResponse(List<int> packet, List<int> transaction) {
    if (packet.length < 20 || transaction.length != 12) {
      throw const FormatException('Truncated STUN response');
    }
    final data = ByteData.sublistView(Uint8List.fromList(packet));
    if (data.getUint16(0, Endian.big) != _bindingSuccess ||
        data.getUint32(4, Endian.big) != _magicCookie ||
        data.getUint16(2, Endian.big) != packet.length - 20 ||
        data.getUint16(2, Endian.big) % 4 != 0) {
      throw const FormatException('Invalid STUN Binding Success response');
    }
    for (var i = 0; i < 12; i++) {
      if (packet[8 + i] != transaction[i]) {
        throw const FormatException('STUN transaction ID mismatch');
      }
    }
    var offset = 20;
    while (offset < packet.length) {
      if (offset + 4 > packet.length) throw const FormatException('Truncated STUN attribute');
      final type = data.getUint16(offset, Endian.big);
      final length = data.getUint16(offset + 2, Endian.big);
      final value = offset + 4;
      final padded = (length + 3) & ~3;
      if (value + padded > packet.length) throw const FormatException('STUN attribute exceeds message');
      if (type == _xorMappedAddress) {
        if (length < 8) throw const FormatException('Invalid XOR-MAPPED-ADDRESS');
        final family = packet[value + 1];
        final mappedPort = data.getUint16(value + 2, Endian.big) ^ 0x2112;
        if (mappedPort < 1 || mappedPort > 65535) {
          throw const FormatException('Invalid mapped port');
        }
        if (family == 1 && length == 8) {
          final bytes = List<int>.generate(4, (i) =>
              packet[value + 4 + i] ^ ((_magicCookie >> (24 - 8 * i)) & 255));
          return StunEndpoint(InternetAddress.fromRawAddress(Uint8List.fromList(bytes)), mappedPort);
        }
        if (family == 2 && length == 20) {
          final mask = <int>[
            0x21, 0x12, 0xa4, 0x42,
            ...transaction,
          ];
          final bytes = List<int>.generate(16, (i) => packet[value + 4 + i] ^ mask[i]);
          return StunEndpoint(InternetAddress.fromRawAddress(Uint8List.fromList(bytes)), mappedPort);
        }
        throw const FormatException('Unsupported XOR-MAPPED-ADDRESS family');
      }
      offset = value + padded;
    }
    throw const FormatException('STUN response has no XOR-MAPPED-ADDRESS');
  }
}
