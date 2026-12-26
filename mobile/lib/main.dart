import 'dart:async';
import 'dart:io';

import 'package:file_picker/file_picker.dart';
import 'package:flutter/material.dart';
import 'package:kitsunelink_mobile/discovery/lan_discovery.dart';
import 'package:kitsunelink_mobile/protocol/ltf2_client.dart';
import 'package:kitsunelink_mobile/protocol/ltf2_transfer_sender.dart';
import 'package:kitsunelink_mobile/protocol/network_invitation.dart';
import 'package:kitsunelink_mobile/protocol/rendezvous_client.dart';
import 'package:kitsunelink_mobile/protocol/signed_peer_announcement.dart';
import 'package:kitsunelink_mobile/protocol/webrtc_direct_connector.dart';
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
  final SecureIdentityStore _identityStore =
      SecureIdentityStore(PlatformSecretStore());
  StreamSubscription<List<DiscoveredDevice>>? _subscription;
  List<DiscoveredDevice> _devices = const [];
  MobileIdentity? _identity;
  String? _error;
  String? _busyDeviceId;
  String _transferStatus = '';
  double? _progress;
  bool _scanning = false;
  final AnnouncementReplayGuard _announcementReplayGuard = AnnouncementReplayGuard();

  @override
  void initState() {
    super.initState();
    unawaited(_loadIdentity());
    unawaited(_startDiscovery());
  }

  Future<void> _loadIdentity() async {
    try {
      final identity = await _identityStore.loadOrCreate();
      if (mounted) setState(() => _identity = identity);
    } catch (error) {
      if (mounted) setState(() => _error = 'Secure identity storage unavailable: $error');
    }
  }

  Future<void> _startDiscovery() async {
    if (mounted) setState(() { _scanning = true; _error = null; });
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

  Future<void> _connectAndSend(DiscoveredDevice device, {Future<Ltf2Session> Function(String, FirstContactApproval)? remoteConnector}) async {
    if (_identity == null || _busyDeviceId != null) return;
    final codeController = TextEditingController();
    String? code;
    try {
      final saved = await _identityStore.readPeerCode(device.id);
      if (saved != null) codeController.text = saved;
    } catch (error) {
      _showMessage('Saved pairing credential error: $error');
      codeController.dispose();
      return;
    }

    final entered = await showDialog<bool>(
      context: context,
      builder: (dialogContext) => AlertDialog(
        title: Text('Connect to ${device.name}'),
        content: TextField(
          controller: codeController,
          autofocus: true,
          autocorrect: false,
          enableSuggestions: false,
          textCapitalization: TextCapitalization.characters,
          decoration: const InputDecoration(
            labelText: 'Pairing code',
            hintText: 'ABCDE-FGHIJ',
            helperText: 'Leave the saved code unchanged, or enter a new code.',
          ),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(dialogContext, false),
            child: const Text('Cancel'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(dialogContext, true),
            child: const Text('Continue'),
          ),
        ],
      ),
    );
    if (entered != true || !mounted) {
      codeController.dispose();
      return;
    }
    code = codeController.text.trim();
    codeController.dispose();
    if (code.isEmpty) {
      _showMessage('Enter the pairing code shown by the desktop.');
      return;
    }

    setState(() {
      _busyDeviceId = device.id;
      _error = null;
      _transferStatus = 'Connecting securely to ${device.name}…';
      _progress = null;
    });

    Ltf2Session? session;
    try {
      FirstContactApproval approveFirstContact = ({
        required String peerId,
        required String peerName,
        required String fingerprint,
      }) async {
        if (!mounted) return false;
        return await showDialog<bool>(
              context: context,
              barrierDismissible: false,
              builder: (dialogContext) => AlertDialog(
                title: const Text('Verify this desktop'),
                content: Text(
                  'You are pairing with $peerName. Compare this fingerprint '
                  'with the desktop if it displays one:\n\n$fingerprint\n\n'
                  'Only approve if this is the computer you intended to connect to.',
                ),
                actions: [
                  TextButton(
                    onPressed: () => Navigator.pop(dialogContext, false),
                    child: const Text('Reject'),
                  ),
                  FilledButton(
                    onPressed: () => Navigator.pop(dialogContext, true),
                    child: const Text('Approve identity'),
                  ),
                ],
              ),
            ) ??
            false;
      };
      if (remoteConnector != null) {
        session = await remoteConnector(code, approveFirstContact);
      } else {
        session = await Ltf2Client.connect(
          host: device.host,
          port: device.port,
          pairingCode: code,
          identity: _identity!,
          identityStore: _identityStore,
          expectedPeerId: device.id,
          approveFirstContact: approveFirstContact,
        );
      }

      if (!mounted) return;
      setState(() => _transferStatus = 'Choose files to send to ${device.name}.');
      final selection = await FilePicker.platform.pickFiles(
        allowMultiple: true,
        type: FileType.any,
        withData: false,
      );
      if (selection == null || selection.files.isEmpty) {
        _showMessage('Connected securely. No files were selected.');
        return;
      }

      setState(() {
        _transferStatus = 'Sending files to ${device.name}…';
        _progress = 0;
      });
      await Ltf2TransferSender.sendFiles(
        session: session,
        selected: selection.files,
        onProgress: (sent, total) {
          if (!mounted) return;
          setState(() {
            _progress = total == 0 ? 1 : sent / total;
            _transferStatus = 'Sending ${_formatBytes(sent)} of ${_formatBytes(total)}';
          });
        },
      );
      if (mounted) {
        setState(() {
          _progress = 1;
          _transferStatus = 'Transfer completed to ${device.name}.';
        });
        _showMessage('Files sent successfully.');
      }
    } catch (error) {
      if (mounted) {
        setState(() {
          _error = error.toString();
          _transferStatus = 'Transfer did not complete.';
        });
      }
    } finally {
      await session?.close();
      if (mounted) setState(() => _busyDeviceId = null);
    }
  }

  Future<void> _connectRemoteInvite() async {
    if (_identity == null || _busyDeviceId != null) return;
    final controller = TextEditingController();
    final pasted = await showDialog<String>(
      context: context,
      builder: (dialogContext) => AlertDialog(
        title: const Text('Connect across networks'),
        content: SizedBox(
          width: 520,
          child: TextField(
            controller: controller,
            autofocus: true,
            minLines: 3,
            maxLines: 5,
            autocorrect: false,
            decoration: const InputDecoration(
              labelText: 'Paste KitsuneLink invitation',
              hintText: 'KLI1.…',
              helperText: 'The invitation expires after five minutes. Your pairing code is entered separately.',
              border: OutlineInputBorder(),
            ),
          ),
        ),
        actions: [
          TextButton(onPressed: () => Navigator.pop(dialogContext), child: const Text('Cancel')),
          FilledButton(onPressed: () => Navigator.pop(dialogContext, controller.text), child: const Text('Continue')),
        ],
      ),
    );
    controller.dispose();
    if (pasted == null || pasted.trim().isEmpty || !mounted) return;

    try {
      final invitation = NetworkInvitation.parse(pasted);
      final now = DateTime.now().millisecondsSinceEpoch;
      final announcements = await RendezvousClient.fetchVerified(
        host: invitation.rendezvousHost,
        port: invitation.rendezvousPort,
        invitationToken: invitation.token,
        expectedPeerId: invitation.peerId,
        pinnedSigningPublicKey: invitation.signingPublicKey,
        nowEpochMillis: now,
        replayGuard: _announcementReplayGuard,
      );
      if (announcements.isEmpty) {
        throw const SocketException('No valid signed desktop announcement was found. Ask the desktop to create a fresh invitation.');
      }
      if (announcements.length != 1) {
        throw const FormatException('The invitation returned an unexpected number of desktop announcements.');
      }
      final remoteDevice = DiscoveredDevice(
        id: invitation.peerId,
        name: 'Remote KitsuneLink desktop',
        host: invitation.relayHost,
        port: invitation.relayPort,
        platform: 'Remote',
        lastSeen: DateTime.now(),
      );
      await _connectAndSend(
        remoteDevice,
        remoteConnector: (pairingCode, approve) async {
          final session = await Ltf2Client.connectDirectFirst(
            announcement: announcements.single,
            expectedPeerId: invitation.peerId,
            pairingCode: pairingCode,
            identity: _identity!,
            identityStore: _identityStore,
            approveFirstContact: approve,
            relayHost: invitation.relayHost,
            relayPort: invitation.relayPort,
            relayRoomToken: invitation.token,
            onStatus: (message) {
              if (mounted) setState(() => _transferStatus = message);
            },
          );
          // The original authenticated LTF2 connection is the private
          // signaling channel. A direct ICE/SCTP data channel gets its own
          // fresh LTF2 handshake; on ICE failure keep the working TCP/relay.
          final directSession = await WebRtcDirectConnector.tryConnect(
            signalingSession: session,
            pairingCode: pairingCode,
            identity: _identity!,
            identityStore: _identityStore,
            approveFirstContact: approve,
            expectedPeerSigningKey: announcements.single.signingPublicKey,
            expectedPeerId: invitation.peerId,
            onStatus: (message) {
              if (mounted) setState(() => _transferStatus = message);
            },
          );
          return directSession ?? session;
        },
      );
    } catch (error) {
      if (mounted) {
        setState(() {
          _error = error.toString();
          _transferStatus = 'Remote connection did not start.';
        });
      }
    }
  }

  void _showMessage(String message) {
    if (!mounted) return;
    ScaffoldMessenger.of(context)
      ..hideCurrentSnackBar()
      ..showSnackBar(SnackBar(content: Text(message)));
  }

  String _formatBytes(int bytes) {
    if (bytes < 1024) return '$bytes B';
    if (bytes < 1024 * 1024) return '${(bytes / 1024).toStringAsFixed(1)} KB';
    if (bytes < 1024 * 1024 * 1024) {
      return '${(bytes / (1024 * 1024)).toStringAsFixed(1)} MB';
    }
    return '${(bytes / (1024 * 1024 * 1024)).toStringAsFixed(2)} GB';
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
      actions: [
        IconButton(
          tooltip: 'Scan again',
          onPressed: _scanning || _busyDeviceId != null ? null : _startDiscovery,
          icon: const Icon(Icons.refresh),
        ),
      ],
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
                'Choose a KitsuneLink desktop on the same local network, verify its identity, '
                'and send files over an encrypted connection.',
              ),
              const SizedBox(height: 12),
              if (_identity != null)
                Text(
                  'This phone identity: ${_identity!.deviceId.substring(0, 8)}',
                  style: Theme.of(context).textTheme.labelSmall,
                ),
              FilledButton.tonalIcon(
                onPressed: _identity == null || _busyDeviceId != null ? null : _connectRemoteInvite,
                icon: const Icon(Icons.public),
                label: const Text('Connect using internet invitation'),
              ),
              if (_identity == null && _error == null)
                const LinearProgressIndicator(),
              if (_error != null)
                Card(
                  child: Padding(
                    padding: const EdgeInsets.all(12),
                    child: Text(_error!),
                  ),
                ),
              if (_transferStatus.isNotEmpty) ...[
                const SizedBox(height: 8),
                Text(_transferStatus),
                if (_progress != null) ...[
                  const SizedBox(height: 8),
                  LinearProgressIndicator(value: _progress),
                ],
              ],
              const SizedBox(height: 12),
              if (_scanning && _devices.isEmpty)
                const Center(child: CircularProgressIndicator()),
              if (!_scanning && _devices.isEmpty && _error == null)
                const Card(
                  child: Padding(
                    padding: EdgeInsets.all(16),
                    child: Text(
                      'No KitsuneLink desktops found on this Wi-Fi. To connect from another network, '
                      'use the internet invitation button above.',
                    ),
                  ),
                ),
              Expanded(
                child: ListView.separated(
                  itemCount: _devices.length,
                  separatorBuilder: (_, __) => const SizedBox(height: 8),
                  itemBuilder: (context, index) {
                    final device = _devices[index];
                    final busy = _busyDeviceId == device.id;
                    return Card(
                      child: ListTile(
                        leading: const CircleAvatar(
                          child: Icon(Icons.desktop_windows),
                        ),
                        title: Text(device.name),
                        subtitle: Text('${device.platform} • ${device.address}'),
                        trailing: busy
                            ? const SizedBox(
                                width: 22,
                                height: 22,
                                child: CircularProgressIndicator(strokeWidth: 2),
                              )
                            : const Icon(Icons.send),
                        enabled: _identity != null && _busyDeviceId == null,
                        onTap: () => _connectAndSend(device),
                      ),
                    );
                  },
                ),
              ),
              const Padding(
                padding: EdgeInsets.only(top: 8),
                child: Text(
                  'Mobile test build: phone-to-desktop file sending is enabled. '
                  'Phone-side receiving, folder selection and background transfers are not included yet.',
                  style: TextStyle(fontSize: 12),
                ),
              ),
            ],
          ),
        ),
      ),
    ),
  );
}
