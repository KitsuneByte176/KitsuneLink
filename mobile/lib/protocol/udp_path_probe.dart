import 'dart:async';
import 'dart:io';
import 'dart:math';
import 'dart:typed_data';

/// Simultaneous UDP path check. Both peers must probe at the same time using
/// sockets already bound to their advertised endpoints. This is not a data
/// transport and must never be used for LTF2 frames or file payloads.
abstract final class UdpPathProbe {
  static const List<int> _magic = [0x4b, 0x4c, 0x50, 0x31]; // KLP1
  static const int _request = 1;
  static const int _response = 2;
  static const int _packetSize = 21;

  static Future<bool> probe({
    required RawDatagramSocket socket,
    required InternetAddress remoteAddress,
    required int remotePort,
    Duration timeout = const Duration(seconds: 5),
  }) async {
    if (socket.port < 1 || remotePort < 1 || remotePort > 65535 ||
        timeout < const Duration(milliseconds: 250) ||
        timeout > const Duration(seconds: 15)) {
      throw ArgumentError('A bound UDP socket, valid remote port and 250ms..15s timeout are required');
    }
    final token = List<int>.generate(16, (_) => Random.secure().nextInt(256));
    final request = _packet(_request, token);
    final completer = Completer<bool>();
    late final StreamSubscription<RawSocketEvent> subscription;
    subscription = socket.listen((event) {
      if (event != RawSocketEvent.read || completer.isCompleted) return;
      Datagram? datagram;
      while ((datagram = socket.receive()) != null) {
        final packet = datagram!;
        if (packet.address != remoteAddress || packet.port != remotePort ||
            packet.data.length != _packetSize || !_hasMagic(packet.data)) {
          continue;
        }
        final type = packet.data[4];
        final receivedToken = packet.data.sublist(5);
        if (type == _response && _constantTimeEquals(token, receivedToken)) {
          completer.complete(true);
          break;
        }
        if (type == _request) {
          socket.send(_packet(_response, receivedToken), packet.address, packet.port);
        }
      }
    });
    final deadline = DateTime.now().add(timeout);
    try {
      while (!completer.isCompleted && DateTime.now().isBefore(deadline)) {
        socket.send(request, remoteAddress, remotePort);
        await Future<void>.delayed(const Duration(milliseconds: 150));
      }
      if (completer.isCompleted) return await completer.future;
      return false;
    } finally {
      await subscription.cancel();
    }
  }

  static Uint8List _packet(int type, List<int> token) {
    if (token.length != 16) throw ArgumentError('Probe token must be 16 bytes');
    final result = Uint8List(_packetSize);
    result.setRange(0, 4, _magic);
    result[4] = type;
    result.setRange(5, _packetSize, token);
    return result;
  }

  static bool _hasMagic(List<int> packet) {
    for (var i = 0; i < _magic.length; i++) {
      if (packet[i] != _magic[i]) return false;
    }
    return true;
  }

  static bool _constantTimeEquals(List<int> a, List<int> b) {
    if (a.length != b.length) return false;
    var difference = 0;
    for (var i = 0; i < a.length; i++) {
      difference |= a[i] ^ b[i];
    }
    return difference == 0;
  }
}
