import 'dart:convert';

/// Parsed KLI1 invitation. It contains routing metadata and a public signing
/// key only; pairing credentials are deliberately entered separately.
class NetworkInvitation {
  const NetworkInvitation({
    required this.peerId,
    required this.signingPublicKey,
    required this.rendezvousHost,
    required this.rendezvousPort,
    required this.relayHost,
    required this.relayPort,
    required this.token,
    required this.expiresAtEpochMillis,
  });

  final String peerId;
  final List<int> signingPublicKey;
  final String rendezvousHost;
  final int rendezvousPort;
  final String relayHost;
  final int relayPort;
  final List<int> token;
  final int expiresAtEpochMillis;

  static NetworkInvitation parse(String text, {int? nowEpochMillis}) {
    final value = text.trim();
    if (!value.startsWith('KLI1.') || value.length > 4096) {
      throw const FormatException('This is not a valid KitsuneLink KLI1 invitation.');
    }
    try {
      final encoded = base64Url.normalize(value.substring(5));
      final decoded = jsonDecode(utf8.decode(base64Url.decode(encoded)));
      if (decoded is! Map<String, dynamic> || decoded['version'] != 1) {
        throw const FormatException('Unsupported invitation format.');
      }
      final peerId = decoded['peerId'];
      final signingKeyText = decoded['signingPublicKey'];
      final rendezvousHost = decoded['rendezvousHost'];
      final rendezvousPort = decoded['rendezvousPort'];
      final relayHost = decoded['relayHost'];
      final relayPort = decoded['relayPort'];
      final tokenText = decoded['token'];
      final expiry = decoded['expiresAt'];
      if (peerId is! String || peerId.isEmpty || peerId.length > 100 ||
          signingKeyText is! String || rendezvousHost is! String ||
          relayHost is! String || rendezvousPort is! int || relayPort is! int ||
          tokenText is! String || expiry is! int) {
        throw const FormatException('Invitation fields are missing or invalid.');
      }
      if (!_validHost(rendezvousHost) || !_validHost(relayHost) ||
          rendezvousPort < 1 || rendezvousPort > 65535 ||
          relayPort < 1 || relayPort > 65535) {
        throw const FormatException('Invitation server address is invalid.');
      }
      final signingKey = base64.decode(signingKeyText);
      final token = base64Url.decode(base64Url.normalize(tokenText));
      final now = nowEpochMillis ?? DateTime.now().millisecondsSinceEpoch;
      if (signingKey.length != 44 || token.length != 32 ||
          expiry <= now || expiry - now > 5 * 60 * 1000) {
        throw const FormatException('Invitation is expired or contains invalid key material.');
      }
      return NetworkInvitation(
        peerId: peerId,
        signingPublicKey: List.unmodifiable(signingKey),
        rendezvousHost: rendezvousHost,
        rendezvousPort: rendezvousPort,
        relayHost: relayHost,
        relayPort: relayPort,
        token: List.unmodifiable(token),
        expiresAtEpochMillis: expiry,
      );
    } on FormatException {
      rethrow;
    } catch (_) {
      throw const FormatException('Could not decode the KitsuneLink invitation.');
    }
  }

  static bool _validHost(String host) =>
      host.isNotEmpty && host.length <= 253 &&
      RegExp(r'^[A-Za-z0-9.:-]+$').hasMatch(host);
}
