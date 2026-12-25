import 'dart:convert';
import 'dart:typed_data';

import 'package:cryptography/cryptography.dart';

import 'ltf2.dart';

/// Cryptographic building blocks copied from SecureChannel.java.
///
/// These primitives deliberately expose the exact desktop key and transcript
/// formats. The mobile UI must remain gated until the socket handshake and
/// real desktop/mobile interoperability tests are complete.
abstract final class Ltf2Crypto {
  static const _ed25519SpkiPrefix = <int>[
    0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
  ];
  static const _x25519SpkiPrefix = <int>[
    0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x6e, 0x03, 0x21, 0x00,
  ];

  static final _ed25519 = Ed25519();
  static final _x25519 = X25519();
  static final _aesGcm = AesGcm.with256bits();
  static final _hmac = Hmac.sha256();

  /// Mirrors Config.normalizeCode for the ASCII pairing alphabet.
  static String normalizePairingCode(String code) {
    final normalized = StringBuffer();
    for (final unit in code.codeUnits) {
      final char = String.fromCharCode(unit);
      if (RegExp(r'[A-Za-z0-9]').hasMatch(char)) {
        normalized.write(char.toUpperCase());
      }
    }
    return normalized.toString();
  }

  /// Java PBKDF2WithHmacSHA256(code, UTF-8 salt, 120000, 256).
  static Future<Uint8List> deriveCodeKey(String code) async {
    final normalized = normalizePairingCode(code);
    if (normalized.isEmpty || normalized.length > 128) {
      throw ArgumentError.value(code, 'code', 'Invalid pairing code');
    }
    final algorithm = Pbkdf2(
      macAlgorithm: Hmac.sha256(),
      iterations: Ltf2.pbkdf2Iterations,
      bits: 256,
    );
    final key = await algorithm.deriveKey(
      secretKey: SecretKey(utf8.encode(normalized)),
      nonce: utf8.encode(Ltf2.pairingSaltUtf8),
    );
    return Uint8List.fromList(await key.extractBytes());
  }

  static Future<SimpleKeyPair> createEphemeralX25519() => _x25519.newKeyPair();

  static Future<Uint8List> x25519PublicKey(SimpleKeyPair pair) async {
    final public = await pair.extractPublicKey();
    return Uint8List.fromList(public.bytes);
  }

  static Future<Uint8List> x25519SharedSecret({
    required SimpleKeyPair localKeyPair,
    required List<int> remoteRawPublicKey,
  }) async {
    if (remoteRawPublicKey.length != 32) {
      throw ArgumentError.value(remoteRawPublicKey.length, 'remoteRawPublicKey');
    }
    final shared = await _x25519.sharedSecretKey(
      keyPair: localKeyPair,
      remotePublicKey: SimplePublicKey(
        remoteRawPublicKey,
        type: KeyPairType.x25519,
      ),
    );
    return Uint8List.fromList(await shared.extractBytes());
  }

  static Future<SimpleKeyPair> signingKeyPairFromSeed(List<int> seed) {
    if (seed.length != 32) throw ArgumentError.value(seed.length, 'seed');
    return _ed25519.newKeyPairFromSeed(seed);
  }

  static Future<Uint8List> ed25519PublicKey(SimpleKeyPair pair) async {
    final public = await pair.extractPublicKey();
    return Uint8List.fromList([..._ed25519SpkiPrefix, ...public.bytes]);
  }

  static Future<Uint8List> signTranscript({
    required List<int> seed,
    required List<int> transcript,
  }) async {
    final pair = await signingKeyPairFromSeed(seed);
    final signature = await _ed25519.sign(transcript, keyPair: pair);
    return Uint8List.fromList(signature.bytes);
  }

  static Future<bool> verifyTranscript({
    required List<int> encodedPublicKey,
    required List<int> transcript,
    required List<int> signature,
  }) async {
    if (!_hasPrefix(encodedPublicKey, _ed25519SpkiPrefix) ||
        encodedPublicKey.length != 44 || signature.length != 64) {
      return false;
    }
    final public = SimplePublicKey(
      encodedPublicKey.sublist(_ed25519SpkiPrefix.length),
      type: KeyPairType.ed25519,
    );
    return _ed25519.verify(
      transcript,
      signature: Signature(signature, publicKey: public),
      publicKey: public,
    );
  }

  static Future<Uint8List> hmacSha256({
    required List<int> key,
    required List<int> data,
  }) async {
    final mac = await _hmac.calculateMac(data, secretKey: SecretKey(key));
    return Uint8List.fromList(mac.bytes);
  }

  static Future<Uint8List> pairingProof({
    required List<int> codeKey,
    required String role,
    required List<int> transcriptHash,
  }) async {
    if (role != 'C' && role != 'S') {
      throw ArgumentError.value(role, 'role');
    }
    return hmacSha256(
      key: codeKey,
      data: [...ascii.encode(role), ...transcriptHash],
    );
  }

  static Future<Uint8List> deriveDirectionKey({
    required List<int> codeKey,
    required List<int> sharedSecret,
    required List<int> transcriptHash,
    required String direction,
  }) async {
    if (direction != 'c2s' && direction != 's2c') {
      throw ArgumentError.value(direction, 'direction');
    }
    return hmacSha256(
      key: codeKey,
      data: [...sharedSecret, ...transcriptHash, ...ascii.encode(direction)],
    );
  }

  /// Java X509EncodedKeySpec form for X25519 public keys.
  static Uint8List x25519X509(List<int> rawPublicKey) {
    if (rawPublicKey.length != 32) {
      throw ArgumentError.value(rawPublicKey.length, 'rawPublicKey');
    }
    return Uint8List.fromList([..._x25519SpkiPrefix, ...rawPublicKey]);
  }

  static Uint8List x25519RawFromX509(List<int> encoded) {
    if (encoded.length != 44 || !_hasPrefix(encoded, _x25519SpkiPrefix)) {
      throw const FormatException('Invalid X25519 X.509 public key');
    }
    return Uint8List.fromList(encoded.sublist(_x25519SpkiPrefix.length));
  }

  /// Java AES/GCM/NoPadding: 12-byte counter nonce, 128-bit tag, no AAD.
  static Future<Uint8List> encryptFrame({
    required List<int> key,
    required int counter,
    required List<int> plaintext,
  }) async {
    if (key.length != 32) throw ArgumentError.value(key.length, 'key');
    final box = await _aesGcm.encrypt(
      plaintext,
      secretKey: SecretKey(key),
      nonce: _counterNonce(counter),
    );
    return Uint8List.fromList([...box.cipherText, ...box.mac.bytes]);
  }

  static Future<Uint8List> decryptFrame({
    required List<int> key,
    required int counter,
    required List<int> ciphertextAndTag,
  }) async {
    if (key.length != 32 || ciphertextAndTag.length < 16) {
      throw const FormatException('Invalid encrypted LTF2 frame');
    }
    final bodyEnd = ciphertextAndTag.length - 16;
    final box = SecretBox(
      ciphertextAndTag.sublist(0, bodyEnd),
      nonce: _counterNonce(counter),
      mac: Mac(ciphertextAndTag.sublist(bodyEnd)),
    );
    try {
      return Uint8List.fromList(await _aesGcm.decrypt(
        box,
        secretKey: SecretKey(key),
      ));
    } on SecretBoxAuthenticationError {
      throw const FormatException('LTF2 frame authentication failed');
    }
  }

  static Uint8List _counterNonce(int counter) {
    if (counter < 0 || counter > 0x7fffffffffffffff) {
      throw RangeError.range(counter, 0, 0x7fffffffffffffff, 'counter');
    }
    final nonce = Uint8List(12);
    ByteData.sublistView(nonce).setUint64(4, counter, Endian.big);
    return nonce;
  }

  static bool _hasPrefix(List<int> value, List<int> prefix) {
    if (value.length < prefix.length) return false;
    var diff = 0;
    for (var i = 0; i < prefix.length; i++) {
      diff |= value[i] ^ prefix[i];
    }
    return diff == 0;
  }
}
