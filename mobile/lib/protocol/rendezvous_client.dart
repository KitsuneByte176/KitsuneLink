import 'dart:async';
import 'dart:io';
import 'dart:typed_data';

import 'signed_peer_announcement.dart';

/// TLS client for the optional short-lived rendezvous service. Returned
/// announcements are untrusted until verified against an already-pinned key.
abstract final class RendezvousClient {
  static const int _maxAnnouncementBytes = 8192;
  static const List<int> _magic = [0x4b, 0x4c, 0x52, 0x56]; // KLRV

  static Future<void> publish({
    required String host,
    required int port,
    required List<int> invitationToken,
    required List<int> signedAnnouncement,
    SecurityContext? securityContext,
  }) async {
    _validateToken(invitationToken);
    if (signedAnnouncement.length < 64 ||
        signedAnnouncement.length > _maxAnnouncementBytes) {
      throw ArgumentError('Invalid signed announcement size');
    }
    final socket = await SecureSocket.connect(
      host,
      port,
      context: securityContext,
      timeout: const Duration(seconds: 10),
    );
    try {
      final packet = BytesBuilder(copy: false)
        ..add(_header(1, invitationToken))
        ..add(_u32(signedAnnouncement.length))
        ..add(signedAnnouncement);
      socket.add(packet.takeBytes());
      await socket.flush();
      final reader = _RendezvousReader(socket);
      final status = (await reader.readExact(1)).single;
      if (status != 0) {
        throw const SocketException('Rendezvous room is full or unavailable');
      }
    } finally {
      await socket.close();
    }
  }

  static Future<List<Uint8List>> fetch({
    required String host,
    required int port,
    required List<int> invitationToken,
    SecurityContext? securityContext,
  }) async {
    _validateToken(invitationToken);
    final socket = await SecureSocket.connect(
      host,
      port,
      context: securityContext,
      timeout: const Duration(seconds: 10),
    );
    try {
      socket.add(_header(2, invitationToken));
      await socket.flush();
      final reader = _RendezvousReader(socket);
      final status = (await reader.readExact(1)).single;
      if (status != 0) throw const SocketException('Rendezvous lookup failed');
      final count = (await reader.readExact(1)).single;
      if (count > 2) throw const FormatException('Rendezvous returned too many announcements');
      final result = <Uint8List>[];
      for (var i = 0; i < count; i++) {
        final lengthBytes = await reader.readExact(4);
        final length = ByteData.sublistView(Uint8List.fromList(lengthBytes))
            .getUint32(0, Endian.big);
        if (length < 64 || length > _maxAnnouncementBytes) {
          throw const FormatException('Invalid rendezvous announcement length');
        }
        result.add(Uint8List.fromList(await reader.readExact(length)));
      }
      return List.unmodifiable(result);
    } finally {
      await socket.close();
    }
  }

  /// Fetches and verifies only the expected already-paired peer's announcement.
  /// All other/untrusted envelopes are ignored; replayed valid envelopes fail.
  static Future<List<SignedPeerAnnouncement>> fetchVerified({
    required String host,
    required int port,
    required List<int> invitationToken,
    required String expectedPeerId,
    required List<int> pinnedSigningPublicKey,
    required int nowEpochMillis,
    required AnnouncementReplayGuard replayGuard,
    SecurityContext? securityContext,
  }) async {
    final raw = await fetch(
      host: host,
      port: port,
      invitationToken: invitationToken,
      securityContext: securityContext,
    );
    final verified = <SignedPeerAnnouncement>[];
    for (final bytes in raw) {
      SignedPeerAnnouncement? announcement;
      try {
        announcement = await SignedPeerAnnouncement.decodeAndVerify(
          encoded: bytes,
          expectedDeviceId: expectedPeerId,
          pinnedSigningPublicKey: pinnedSigningPublicKey,
          nowEpochMillis: nowEpochMillis,
        );
      } on FormatException {
        // The room also contains our own announcement and may contain invalid
        // data. Only the expected peer's correctly pinned signature is used.
        continue;
      }
      if (!replayGuard.accept(announcement, nowEpochMillis)) {
        throw const FormatException('Rendezvous announcement replay detected');
      }
      verified.add(announcement);
    }
    return List.unmodifiable(verified);
  }

  static List<int> _header(int operation, List<int> token) =>
      [..._magic, 1, operation, ...token];

  static List<int> _u32(int value) => [
    (value >> 24) & 0xff,
    (value >> 16) & 0xff,
    (value >> 8) & 0xff,
    value & 0xff,
  ];

  static void _validateToken(List<int> token) {
    if (token.length != 32) throw ArgumentError('Invitation token must be 32 bytes');
  }
}

class _RendezvousReader {
  _RendezvousReader(Stream<List<int>> input)
      : _iterator = StreamIterator<List<int>>(input);

  final StreamIterator<List<int>> _iterator;
  final List<int> _buffer = [];
  bool _done = false;

  Future<List<int>> readExact(int count) async {
    if (count < 0 || count > RendezvousClient._maxAnnouncementBytes + 16) {
      throw const FormatException('Invalid rendezvous read length');
    }
    while (_buffer.length < count && !_done) {
      _done = !await _iterator.moveNext().timeout(const Duration(seconds: 10));
      if (!_done) _buffer.addAll(_iterator.current);
    }
    if (_buffer.length < count) throw const SocketException('Unexpected end of rendezvous response');
    final result = _buffer.sublist(0, count);
    _buffer.removeRange(0, count);
    return result;
  }
}
