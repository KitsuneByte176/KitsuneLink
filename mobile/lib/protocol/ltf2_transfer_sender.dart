import 'dart:io';

import 'package:crypto/crypto.dart';
import 'package:file_picker/file_picker.dart';

import 'ltf2.dart';
import 'ltf2_client.dart';

typedef TransferProgress = void Function(int sentBytes, int totalBytes);

/// Implements the desktop TransferFeature "offer" wire protocol for phone-to-PC
/// file transfers. Folder upload and phone-side receiving are deliberately not
/// advertised until their platform lifecycle and interoperability tests exist.
abstract final class Ltf2TransferSender {
  static const int _chunkBytes = 256 * 1024;
  static const int _maxFiles = 1000;

  static Future<void> sendFiles({
    required Ltf2Session session,
    required List<PlatformFile> selected,
    required TransferProgress onProgress,
  }) async {
    try {
      await _sendFilesOnce(session: session, selected: selected, onProgress: onProgress);
    } on Ltf2TransportException {
      final fallback = session.takeFallback();
      if (fallback == null) rethrow;
      await session.close();
      try {
        // The desktop's persisted partial-transfer state returns its last
        // receiver-confirmed offset, so retrying does not duplicate accepted bytes.
        await _sendFilesOnce(session: fallback, selected: selected, onProgress: onProgress);
      } finally {
        await fallback.close();
      }
    }
  }

  static Future<void> _sendFilesOnce({
    required Ltf2Session session,
    required List<PlatformFile> selected,
    required TransferProgress onProgress,
  }) async {
    if (selected.isEmpty || selected.length > _maxFiles) {
      throw ArgumentError('Choose between 1 and $_maxFiles files.');
    }

    final files = <_SourceFile>[];
    final usedNames = <String>{};
    var total = 0;
    for (final item in selected) {
      final path = item.path;
      if (path == null || path.isEmpty) {
        throw StateError('Could not access "${item.name}". Please choose a file stored on this device.');
      }
      final file = File(path);
      final size = await file.length();
      if (size < 0) throw StateError('Invalid file size for ${item.name}.');
      final name = _uniqueName(_safeName(item.name), usedNames);
      final hash = await _sha256File(file);
      files.add(_SourceFile(file: file, name: name, size: size, hash: hash));
      total += size;
    }

    final offer = await session.request({
      'op': 'offer',
      'label': files.length == 1 ? files.single.name : '${files.length} phone files',
      'count': files.length,
      'total': total,
      'top': files.take(10).map((f) => f.name).toList(),
    });
    if (offer['ok'] != true) {
      throw StateError(offer['error']?.toString() ?? 'The desktop rejected the offer.');
    }
    if (offer['accept'] != true) {
      throw StateError(offer['reason']?.toString() ?? 'The desktop declined the transfer.');
    }

    final resumed = offer['resume'] == true;
    var sentTotal = 0;
    onProgress(0, total);
    for (final source in files) {
      await session.sendJson({
        't': 'file',
        'path': source.name,
        'size': source.size,
        'sha256': source.hash,
      });

      var offset = 0;
      if (resumed) {
        final decision = await session.receiveJson();
        final kind = decision['t'];
        if (kind == 'skip') {
          sentTotal += source.size;
          onProgress(sentTotal, total);
          continue;
        }
        if (kind != 'start') {
          throw StateError(decision['error']?.toString() ?? 'Unexpected resume response.');
        }
        final rawOffset = decision['offset'];
        if (rawOffset is! int || rawOffset < 0 || rawOffset > source.size) {
          throw StateError('The desktop supplied an invalid resume offset.');
        }
        offset = rawOffset;
        sentTotal += offset;
        onProgress(sentTotal, total);
      }

      var position = offset;
      await for (final incoming in source.file.openRead(offset)) {
        for (var start = 0; start < incoming.length; start += _chunkBytes) {
          final end = (start + _chunkBytes < incoming.length)
              ? start + _chunkBytes
              : incoming.length;
          final chunk = incoming.sublist(start, end);
          await session.sendFrame(Ltf2.dataFrameType, chunk);
          position += chunk.length;
          sentTotal += chunk.length;
          onProgress(sentTotal, total);
        }
      }
      if (position != source.size) {
        throw StateError('"${source.name}" changed while it was being sent.');
      }
      await session.sendJson({'t': 'end', 'sha256': source.hash});
    }

    await session.sendJson({'t': 'done'});
    final result = await session.receiveJson();
    if (result['ok'] != true) {
      throw StateError(result['error']?.toString() ?? 'The desktop could not finish the transfer.');
    }
    onProgress(total, total);
  }

  static Future<String> _sha256File(File file) async {
    final digest = await sha256.bind(file.openRead()).first;
    return digest.toString();
  }

  static String _safeName(String raw) {
    final leaf = raw.replaceAll(String.fromCharCode(92), '/').split('/').last;
    final cleaned = leaf.replaceAll(RegExp(r'[\x00-\x1f\x7f]'), '').trim();
    if (cleaned.isEmpty || cleaned == '.' || cleaned == '..') {
      throw ArgumentError('A selected file has an invalid name.');
    }
    return cleaned;
  }

  static String _uniqueName(String base, Set<String> used) {
    if (used.add(base.toLowerCase())) return base;
    final dot = base.lastIndexOf('.');
    final stem = dot > 0 ? base.substring(0, dot) : base;
    final extension = dot > 0 ? base.substring(dot) : '';
    for (var i = 2; i < 10000; i++) {
      final candidate = '$stem ($i)$extension';
      if (used.add(candidate.toLowerCase())) return candidate;
    }
    throw StateError('Too many files have the same name.');
  }
}

class _SourceFile {
  const _SourceFile({
    required this.file,
    required this.name,
    required this.size,
    required this.hash,
  });
  final File file;
  final String name;
  final int size;
  final String hash;
}
