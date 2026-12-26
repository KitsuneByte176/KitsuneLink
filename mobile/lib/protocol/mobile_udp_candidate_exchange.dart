import 'dart:async';
import 'dart:io';

import '../security/secure_identity_store.dart';
import 'ltf2_client.dart';
import 'signed_peer_announcement.dart';
import 'stun_client.dart';
import 'udp_path_probe.dart';

/// Sends a phone-owned, short-lived UDP candidate over authenticated LTF2 and
/// runs a simultaneous reachability check against the desktop's signed STUN
/// candidate. This check never carries LTF2 frames or file data.
abstract final class MobileUdpCandidateExchange {
  static Future<bool> publishAndProbe({
    required Ltf2Session session,
    required SignedPeerAnnouncement desktopAnnouncement,
    required MobileIdentity identity,
    Duration probeTimeout = const Duration(seconds: 4),
  }) async {
    final usableRemoteCandidates = <PeerCandidate>[];
    for (final remote in desktopAnnouncement.candidates) {
      if (remote.kind != PeerCandidateKind.serverReflexive ||
          remote.expiresAtEpochMillis <= DateTime.now().millisecondsSinceEpoch) continue;
      final address = InternetAddress.tryParse(remote.address);
      if (address != null && StunClient.isPublicEndpoint(address)) {
        usableRemoteCandidates.add(remote);
      }
    }
    if (usableRemoteCandidates.isEmpty) return false;

    RawDatagramSocket? socket;
    try {
      socket = await RawDatagramSocket.bind(InternetAddress.anyIPv4, 0);
      final ipv4Servers = <InternetAddress>[];
      for (final host in [
        'stun.l.google.com',
        'stun1.l.google.com',
        'stun2.l.google.com',
        'stun3.l.google.com',
        'stun4.l.google.com',
      ]) {
        try {
          final resolved = await InternetAddress.lookup(host)
              .timeout(const Duration(seconds: 2));
          ipv4Servers.addAll(resolved.where(
            (address) => address.type == InternetAddressType.IPv4,
          ));
        } on Exception {
          // Try the next independently configured STUN hostname.
        }
        if (ipv4Servers.length >= 8) break;
      }
      final uniqueServers = ipv4Servers.toSet().take(8).toList(growable: false);
      if (uniqueServers.isEmpty) return false;

      final mapped = await StunClient.discoverAny(
        socket: socket,
        servers: uniqueServers,
        port: 19302,
        timeoutPerServer: const Duration(seconds: 2),
      );
      if (!StunClient.isPublicEndpoint(mapped.address)) return false;

      final now = DateTime.now().millisecondsSinceEpoch;
      final expiry = now + const Duration(minutes: 4).inMilliseconds;
      final candidate = PeerCandidate(
        deviceId: identity.deviceId,
        kind: PeerCandidateKind.serverReflexive,
        address: mapped.address.address,
        port: mapped.port,
        expiresAtEpochMillis: expiry,
      );
      // The authenticated LTF2 session already proved this device's identity.
      // Send the candidate over that encrypted session rather than trusting a
      // self-signed rendezvous message to trigger a network probe.
      final response = await session.request({
        'op': 'network.udpCandidate',
        'candidate': {
          'deviceId': candidate.deviceId,
          'kind': 'server_reflexive',
          'address': candidate.address,
          'port': candidate.port,
          'expiresAt': candidate.expiresAtEpochMillis,
        },
      });
      if (response['ok'] != true ||
          response['op'] != 'network.udpCandidate.accepted') return false;

      // The desktop probes from its retained STUN socket. Both endpoints send
      // and answer KLP1 checks concurrently over the authenticated session.
      for (final remote in usableRemoteCandidates) {
        final address = InternetAddress.tryParse(remote.address)!;
        final reachable = await UdpPathProbe.probe(
          socket: socket,
          remoteAddress: address,
          remotePort: remote.port,
          timeout: probeTimeout,
        );
        if (reachable) return true;
      }
      return false;
    } on SocketException {
      return false;
    } on FormatException {
      return false;
    } on TimeoutException {
      return false;
    } on Exception {
      return false;
    } finally {
      socket?.close();
    }
  }
}
