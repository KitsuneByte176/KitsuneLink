import 'dart:io';

import 'network_invitation.dart';
import 'rendezvous_client.dart';
import 'signed_peer_announcement.dart';
import 'stun_client.dart';
import 'udp_path_probe.dart';
import '../security/secure_identity_store.dart';

/// Publishes a phone-owned, short-lived UDP candidate and runs a simultaneous
/// reachability check against the desktop's signed server-reflexive candidate.
/// This is diagnostic connectivity only; it never carries LTF2 or file data.
abstract final class MobileUdpCandidateExchange {
  static Future<bool> publishAndProbe({
    required NetworkInvitation invitation,
    required SignedPeerAnnouncement desktopAnnouncement,
    required MobileIdentity identity,
    Duration probeTimeout = const Duration(seconds: 4),
  }) async {
    final socket = await RawDatagramSocket.bind(InternetAddress.anyIPv4, 0);
    try {
      final servers = await InternetAddress.lookup('stun.l.google.com')
          .timeout(const Duration(seconds: 3));
      final ipv4Servers = servers
          .where((address) => address.type == InternetAddressType.IPv4)
          .toList(growable: false);
      if (ipv4Servers.isEmpty) return false;

      final mapped = await StunClient.discoverAny(
        socket: socket,
        servers: ipv4Servers,
        port: 19302,
        timeoutPerServer: const Duration(seconds: 2),
      );
      if (!StunClient.isPublicEndpoint(mapped.address)) return false;

      final now = DateTime.now().millisecondsSinceEpoch;
      final expiry = [
        invitation.expiresAtEpochMillis,
        now + const Duration(minutes: 4).inMilliseconds,
      ].reduce((a, b) => a < b ? a : b);
      final candidate = PeerCandidate(
        deviceId: identity.deviceId,
        kind: PeerCandidateKind.serverReflexive,
        address: mapped.address.address,
        port: mapped.port,
        expiresAtEpochMillis: expiry,
      );
      final announcement = await SignedPeerAnnouncement.create(
        identity: identity,
        candidates: [candidate],
        nowEpochMillis: now,
      );
      await RendezvousClient.publish(
        host: invitation.rendezvousHost,
        port: invitation.rendezvousPort,
        invitationToken: invitation.token,
        signedAnnouncement: announcement.encode(),
      );

      // The desktop polls this same invitation room and probes from its
      // retained STUN socket. Both endpoints send and answer KLP1 checks.
      final remoteCandidates = desktopAnnouncement.candidates.where(
        (item) => item.kind == PeerCandidateKind.serverReflexive,
      );
      for (final remote in remoteCandidates) {
        final address = InternetAddress.tryParse(remote.address);
        if (address == null || !StunClient.isPublicEndpoint(address) ||
            remote.expiresAtEpochMillis <= now) continue;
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
      socket.close();
    }
  }
}
