import 'dart:typed_data';

import 'ltf2.dart';

class Ltf2Hello {
  const Ltf2Hello({
    required this.id,
    required this.name,
    required this.nonce,
    required this.ephemeralPublicKey,
    required this.encryption,
    required this.signingPublicKey,
  });

  final String id;
  final String name;
  final List<int> nonce;
  final List<int> ephemeralPublicKey;
  final bool encryption;
  final List<int> signingPublicKey;
}

/// Byte-level helpers matching java.io.DataInputStream/DataOutputStream.
abstract final class Ltf2Wire {
  static Uint8List encodeRawMessage(List<int> payload) {
    if (payload.length > 4096) {
      throw ArgumentError.value(payload.length, 'payload', 'Handshake message too large');
    }
    final out = Uint8List(4 + payload.length);
    ByteData.sublistView(out).setUint32(0, payload.length, Endian.big);
    out.setRange(4, out.length, payload);
    return out;
  }

  static Uint8List encodeHello(Ltf2Hello hello) {
    if (hello.id.isEmpty || hello.id.length > 100 || hello.name.length > 200 ||
        hello.nonce.length != 16 ||
        hello.ephemeralPublicKey.length < 16 || hello.ephemeralPublicKey.length > 256 ||
        hello.signingPublicKey.length < 32 || hello.signingPublicKey.length > 256) {
      throw ArgumentError('Invalid LTF2 hello fields');
    }
    final out = BytesBuilder(copy: false)
      ..add(Ltf2.magic)
      ..add(_writeJavaUtf(hello.id))
      ..add(_writeJavaUtf(hello.name))
      ..add(hello.nonce)
      ..add(_u16(hello.ephemeralPublicKey.length))
      ..add(hello.ephemeralPublicKey)
      ..add([hello.encryption ? 1 : 0])
      ..add(_u16(hello.signingPublicKey.length))
      ..add(hello.signingPublicKey);
    final bytes = out.takeBytes();
    if (bytes.length > 4096) throw ArgumentError('LTF2 hello too large');
    return bytes;
  }

  static Ltf2Hello parseHello(List<int> bytes) {
    final reader = _Reader(bytes);
    if (!_equal(reader.read(4), Ltf2.magic)) {
      throw const FormatException('Not an LTF2 peer');
    }
    final id = reader.readJavaUtf();
    final name = reader.readJavaUtf();
    if (id.isEmpty || id.length > 100 || name.length > 200) {
      throw const FormatException('Invalid LTF2 identity metadata');
    }
    final nonce = reader.read(16);
    final ephemeralLength = reader.readU16();
    if (ephemeralLength < 16 || ephemeralLength > 256) {
      throw const FormatException('Invalid X25519 public key length');
    }
    final ephemeral = reader.read(ephemeralLength);
    final encryptionFlag = reader.read(1).single;
    if (encryptionFlag != 0 && encryptionFlag != 1) {
      throw const FormatException('Invalid encryption flag');
    }
    final signingLength = reader.readU16();
    if (signingLength < 32 || signingLength > 256) {
      throw const FormatException('Invalid Ed25519 public key length');
    }
    final signing = reader.read(signingLength);
    if (!reader.isDone) throw const FormatException('Trailing LTF2 hello data');
    return Ltf2Hello(
      id: id,
      name: name,
      nonce: nonce,
      ephemeralPublicKey: ephemeral,
      encryption: encryptionFlag == 1,
      signingPublicKey: signing,
    );
  }

  static List<int> _writeJavaUtf(String value) {
    final encoded = <int>[];
    for (final unit in value.codeUnits) {
      if (unit >= 0x0001 && unit <= 0x007f) {
        encoded.add(unit);
      } else if (unit <= 0x07ff) {
        encoded
          ..add(0xc0 | ((unit >> 6) & 0x1f))
          ..add(0x80 | (unit & 0x3f));
      } else {
        encoded
          ..add(0xe0 | ((unit >> 12) & 0x0f))
          ..add(0x80 | ((unit >> 6) & 0x3f))
          ..add(0x80 | (unit & 0x3f));
      }
    }
    if (encoded.length > 65535) throw ArgumentError('Modified UTF-8 value too long');
    return [..._u16(encoded.length), ...encoded];
  }

  static List<int> _u16(int value) => [(value >> 8) & 0xff, value & 0xff];

  static bool _equal(List<int> a, List<int> b) {
    if (a.length != b.length) return false;
    for (var i = 0; i < a.length; i++) {
      if (a[i] != b[i]) return false;
    }
    return true;
  }
}

class _Reader {
  _Reader(this.bytes);
  final List<int> bytes;
  int offset = 0;
  bool get isDone => offset == bytes.length;

  List<int> read(int count) {
    if (count < 0 || count > bytes.length - offset) {
      throw const FormatException('Truncated LTF2 message');
    }
    final result = bytes.sublist(offset, offset + count);
    offset += count;
    return result;
  }

  int readU16() {
    final value = read(2);
    return (value[0] << 8) | value[1];
  }

  String readJavaUtf() {
    final length = readU16();
    final encoded = read(length);
    final units = <int>[];
    for (var i = 0; i < encoded.length;) {
      final first = encoded[i++];
      if ((first & 0x80) == 0) {
        units.add(first);
      } else if ((first & 0xe0) == 0xc0) {
        if (i >= encoded.length) throw const FormatException('Invalid modified UTF-8');
        final second = encoded[i++];
        if ((second & 0xc0) != 0x80) throw const FormatException('Invalid modified UTF-8');
        units.add(((first & 0x1f) << 6) | (second & 0x3f));
      } else if ((first & 0xf0) == 0xe0) {
        if (i + 1 >= encoded.length) throw const FormatException('Invalid modified UTF-8');
        final second = encoded[i++], third = encoded[i++];
        if ((second & 0xc0) != 0x80 || (third & 0xc0) != 0x80) {
          throw const FormatException('Invalid modified UTF-8');
        }
        units.add(((first & 0x0f) << 12) | ((second & 0x3f) << 6) | (third & 0x3f));
      } else {
        throw const FormatException('Invalid modified UTF-8');
      }
    }
    return String.fromCharCodes(units);
  }
}
