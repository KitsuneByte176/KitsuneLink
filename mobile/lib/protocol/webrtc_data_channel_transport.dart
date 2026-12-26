import 'dart:async';
import 'dart:collection';
import 'dart:typed_data';

import 'package:flutter_webrtc/flutter_webrtc.dart';

import 'ltf2_client.dart';

/// Adapts an already-open, ordered and reliable WebRTC data channel to the
/// LTF2 byte-stream contract. Messages are split into bounded chunks; LTF2
/// retains its existing encryption, authentication, framing and file checks.
///
/// SDP/ICE negotiation is deliberately owned by the caller. Construct this
/// only for the authenticated "kitsunelink-ltf2" data channel.
class WebRtcDataChannelLtf2Transport implements Ltf2ByteTransport {
  WebRtcDataChannelLtf2Transport(this.channel, {this.onClose}) {
    if (channel.label != 'kitsunelink-ltf2') {
      throw ArgumentError('Unexpected WebRTC data channel label');
    }
    channel.onMessage = (RTCDataChannelMessage message) {
      if (_closed) return;
      if (!message.isBinary) {
        _input.addError(const FormatException('Text received on binary LTF2 data channel'));
        abort();
        return;
      }
      final bytes = Uint8List.fromList(message.binary);
      if (bytes.isEmpty || bytes.length > _messageBytes) {
        _input.addError(const FormatException('Invalid WebRTC message size'));
        abort();
        return;
      }
      if (_queuedMessages >= _maxQueuedMessages) {
        _input.addError(const StateError('WebRTC receive queue exceeded its 4 MiB bound'));
        abort();
        return;
      }
      _queuedMessages++;
      _pending.add(bytes);
      _drainInput();
    };
    channel.onDataChannelState = (RTCDataChannelState state) {
      final name = state.toString().toLowerCase();
      if (name.contains('closed')) _finishInput();
    };
  }

  static const int _messageBytes = 16 * 1024;
  static const int _maxQueuedMessages = 256;
  static const int _highWaterBytes = 1024 * 1024;

  final RTCDataChannel channel;
  final Future<void> Function()? onClose;
  final Queue<Uint8List> _pending = Queue<Uint8List>();
  late final StreamController<List<int>> _input = StreamController<List<int>>(
    onListen: _drainInput,
    onResume: _drainInput,
  );
  Future<void> _sendTail = Future<void>.value();
  bool _closed = false;
  bool _inputClosed = false;
  int _queuedMessages = 0;

  @override
  Stream<List<int>> get input => _input.stream.map((chunk) {
    _queuedMessages--;
    return chunk;
  });

  @override
  void add(List<int> bytes) {
    if (_closed) throw StateError('WebRTC data channel is closed');
    var offset = 0;
    while (offset < bytes.length) {
      final end = (offset + _messageBytes < bytes.length)
          ? offset + _messageBytes
          : bytes.length;
      final chunk = Uint8List.fromList(bytes.sublist(offset, end));
      _sendTail = _sendTail.then((_) => _sendChunk(chunk));
      offset = end;
    }
  }

  Future<void> _sendChunk(Uint8List chunk) async {
    if (_closed) throw StateError('WebRTC data channel is closed');
    while (await channel.getBufferedAmount() > _highWaterBytes) {
      await Future<void>.delayed(const Duration(milliseconds: 10));
      if (_closed) throw StateError('WebRTC data channel is closed');
    }
    await channel.send(RTCDataChannelMessage.fromBinary(chunk));
  }

  @override
  Future<void> flush() => _sendTail;

  @override
  Future<void> close() async {
    if (_closed) return;
    await flush();
    _closed = true;
    _finishInput();
    await channel.close();
    await onClose?.call();
  }

  @override
  void abort() {
    if (_closed) return;
    _closed = true;
    _pending.clear();
    _inputEnding = true;
    if (!_inputClosed) {
      _inputClosed = true;
      unawaited(_input.close());
    }
    unawaited(channel.close().then((_) => onClose?.call()));
  }

  void _drainInput() {
    if (_inputClosed || !_input.hasListener || _input.isPaused) return;
    while (_pending.isNotEmpty && !_input.isPaused) {
      _input.add(_pending.removeFirst());
    }
    if (_inputEnding && _pending.isEmpty) {
      _inputClosed = true;
      unawaited(_input.close());
    }
  }

  bool _inputEnding = false;

  void _finishInput() {
    if (_inputClosed || _inputEnding) return;
    _inputEnding = true;
    _drainInput();
  }
}
