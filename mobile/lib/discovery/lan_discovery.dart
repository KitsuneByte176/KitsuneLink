import 'dart:async';
import 'dart:convert';
import 'dart:io';

/// Passive listener for desktop KitsuneLink LAN announcements.
/// UDP discovery is untrusted metadata, never proof of device identity.
class DiscoveredDevice {
  const DiscoveredDevice({
    required this.id, required this.name, required this.host,
    required this.port, required this.platform, required this.lastSeen,
  });
  final String id, name, host, platform;
  final int port;
  final DateTime lastSeen;
  String get address => host + ':' + port.toString();

  static DiscoveredDevice? parse(String text, InternetAddress source, DateTime now) {
    try {
      final value = jsonDecode(text);
      if (value is! Map<String, dynamic> ||
          value['app'] != 'LANTransfer' || value['product'] != 'KitsuneLink') return null;
      final id = value['id'], name = value['name'], port = value['port'];
      final platform = value['platform'];
      if (id is! String || id.isEmpty || id.length > 100 ||
          name is! String || name.trim().isEmpty || name.length > 200 ||
          port is! int || port < 1 || port > 65535) return null;
      return DiscoveredDevice(
        id: id,
        name: name.replaceAll(RegExp(r'[\x00-\x1f\x7f]'), '').trim(),
        host: source.address,
        port: port,
        platform: platform is String ? platform : 'Unknown',
        lastSeen: now,
      );
    } on FormatException {
      return null;
    }
  }
}

/// Receives the desktop engine's UDP 45454 announcements every two seconds.
class LanDiscovery {
  LanDiscovery({this.discoveryPort = 45454, this.expiry = const Duration(seconds: 8)});
  final int discoveryPort;
  final Duration expiry;
  final Map<String, DiscoveredDevice> _devices = {};
  final _updates = StreamController<List<DiscoveredDevice>>.broadcast();
  RawDatagramSocket? _socket;
  StreamSubscription<RawSocketEvent>? _subscription;
  Timer? _pruner;
  Stream<List<DiscoveredDevice>> get devices => _updates.stream;

  Future<void> start() async {
    if (_socket != null) return;
    final socket = await RawDatagramSocket.bind(InternetAddress.anyIPv4, discoveryPort, reuseAddress: true);
    socket.broadcastEnabled = true;
    _socket = socket;
    _subscription = socket.listen((event) {
      if (event != RawSocketEvent.read) return;
      Datagram? packet;
      while ((packet = socket.receive()) != null) {
        final datagram = packet!;
        final parsed = DiscoveredDevice.parse(
          utf8.decode(datagram.data, allowMalformed: true),
          datagram.address,
          DateTime.now(),
        );
        if (parsed == null) continue;
        _devices[parsed.id] = parsed;
        _publish();
      }
    });
    _pruner = Timer.periodic(const Duration(seconds: 2), (_) {
      final cutoff = DateTime.now().subtract(expiry);
      _devices.removeWhere((_, device) => device.lastSeen.isBefore(cutoff));
      _publish();
    });
  }

  void _publish() {
    final result = _devices.values.toList()
      ..sort((a, b) => a.name.toLowerCase().compareTo(b.name.toLowerCase()));
    if (!_updates.isClosed) _updates.add(result);
  }

  Future<void> dispose() async {
    _pruner?.cancel();
    await _subscription?.cancel();
    _socket?.close();
    _socket = null;
    await _updates.close();
  }
}
