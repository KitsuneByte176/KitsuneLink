import 'dart:async';
import 'dart:io';
import 'package:flutter/material.dart';
import 'package:kitsunelink_mobile/discovery/lan_discovery.dart';
import 'package:kitsunelink_mobile/security/secure_identity_store.dart';

void main() => runApp(const KitsuneLinkApp());

class KitsuneLinkApp extends StatelessWidget {
  const KitsuneLinkApp({super.key});
  @override
  Widget build(BuildContext context) => MaterialApp(
    title: 'KitsuneLink',
    theme: ThemeData(
      colorScheme: ColorScheme.fromSeed(seedColor: const Color(0xFF356AE6)),
      useMaterial3: true,
    ),
    home: const MobileHomePage(),
  );
}

class MobileHomePage extends StatefulWidget {
  const MobileHomePage({super.key});
  @override
  State<MobileHomePage> createState() => _MobileHomePageState();
}

class _MobileHomePageState extends State<MobileHomePage> {
  final LanDiscovery _discovery = LanDiscovery();
  StreamSubscription<List<DiscoveredDevice>>? _subscription;
  List<DiscoveredDevice> _devices = const [];
  MobileIdentity? _identity;
  String? _error;
  bool _scanning = false;

  @override
  void initState() {
    super.initState();
    unawaited(_loadIdentity());
    unawaited(_startDiscovery());
  }

  Future<void> _loadIdentity() async {
    try {
      final identity = await SecureIdentityStore(PlatformSecretStore()).loadOrCreate();
      if (mounted) setState(() => _identity = identity);
    } catch (error) {
      if (mounted) setState(() => _error = 'Secure identity storage unavailable: $error');
    }
  }

  Future<void> _startDiscovery() async {
    setState(() { _scanning = true; });
    try {
      await _discovery.start();
      await _subscription?.cancel();
      _subscription = _discovery.devices.listen((devices) {
        if (mounted) setState(() => _devices = devices);
      });
    } on SocketException catch (error) {
      if (mounted) setState(() => _error = error.message);
    } catch (error) {
      if (mounted) setState(() => _error = error.toString());
    } finally {
      if (mounted) setState(() => _scanning = false);
    }
  }

  @override
  void dispose() {
    unawaited(_subscription?.cancel());
    unawaited(_discovery.dispose());
    _identity?.signingSeed.fillRange(0, _identity!.signingSeed.length, 0);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: AppBar(
      title: const Text('KitsuneLink'),
      actions: [IconButton(
        tooltip: 'Scan again',
        onPressed: _scanning ? null : _startDiscovery,
        icon: const Icon(Icons.refresh),
      )],
    ),
    body: Center(
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 560),
        child: Padding(
          padding: const EdgeInsets.all(20),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Text('Your devices', style: Theme.of(context).textTheme.headlineMedium),
              const SizedBox(height: 8),
              const Text(
                'Desktop devices on your local network appear here. '
                'Discovery is not authentication; secure pairing is required before transfers.',
              ),
              const SizedBox(height: 12),
              if (_identity != null)
                Text('This phone identity: ' + _identity!.deviceId.substring(0, 8),
                  style: Theme.of(context).textTheme.labelSmall),
              if (_identity == null && _error == null)
                const LinearProgressIndicator(),
              if (_error != null) Card(child: Padding(
                padding: const EdgeInsets.all(12),
                child: Text(_error!),
              )),
              const SizedBox(height: 12),
              if (_scanning && _devices.isEmpty)
                const Center(child: CircularProgressIndicator()),
              if (!_scanning && _devices.isEmpty && _error == null)
                const Card(child: Padding(
                  padding: EdgeInsets.all(16),
                  child: Text(
                    'No KitsuneLink desktops found yet. Make sure your phone and '
                    'computer are on the same Wi-Fi network and UDP port 45454 is allowed.',
                  ),
                )),
              Expanded(child: ListView.separated(
                itemCount: _devices.length,
                separatorBuilder: (_, __) => const SizedBox(height: 8),
                itemBuilder: (context, index) {
                  final device = _devices[index];
                  return ListTile(
                    leading: const CircleAvatar(child: Icon(Icons.desktop_windows)),
                    title: Text(device.name),
                    subtitle: Text(device.platform + ' • ' + device.address),
                    trailing: const Icon(Icons.lock_outline),
                    onTap: () => showDialog<void>(
                      context: context,
                      builder: (context) => AlertDialog(
                        title: Text(device.name),
                        content: const Text(
                          'This desktop has been discovered, but secure LTF2 pairing '
                          'is not yet enabled. No connection or transfer has started.',
                        ),
                        actions: [TextButton(
                          onPressed: () => Navigator.pop(context),
                          child: const Text('Close'),
                        )],
                      ),
                    ),
                  );
                },
              )),
            ],
          ),
        ),
      ),
    ),
  );
}
