import 'dart:convert';
import 'dart:io';

import 'package:crypto/crypto.dart';
import 'package:path/path.dart' as p;

import '../core/async_tasks.dart';
import '../core/storage.dart';
import 'models.dart';

/// Disk cache of analyses (`analysis/<ab>/<key>.json`) and rendered pages
/// (`render/<ab>/<key>.jpg` + `.json` translations) under [root]. LRU by access time
/// (touching the modification time), with files of the active session pinned.
/// Nothing is listed or trimmed until the feature is used.
class ComicTranslateCache {
  ComicTranslateCache(this.root, {this.budgetBytes = defaultBudget});

  static const defaultBudget = 400 * 1024 * 1024;
  static const keyVersion = 1;

  final Directory root;
  final int budgetBytes;

  final _disk = SerialExecutor();
  final _pins = <String, int>{};
  final _index = <String, ({int size, DateTime used})>{};
  bool _indexed = false;
  int _bytes = 0;

  static String contentHash(List<int> bytes) =>
      sha256.convert(bytes).toString();

  static String _hash(List<Object?> parts) =>
      sha256.convert(utf8.encode(jsonEncode(parts))).toString();

  /// Analysis depends only on the image, the REQUESTED OCR mode (`auto`, `ja`,
  /// `zh`) and the native pipeline. The session's `langHint` is not part of it.
  /// In `auto`, [zhPack] (the Chinese pack is installed and ready) changes the
  /// key: without the pack a short Chinese page falls back to the Japanese OCR,
  /// and that result must not be reused once the pack exists. `ja`, `zh` and
  /// `auto` without the pack keep their original keys.
  static String analysisKey({
    required String contentSha,
    required ComicSourceMode mode,
    required int pipelineVersion,
    bool zhPack = false,
  }) => _hash([
    'a$keyVersion',
    contentSha,
    _modeMarker(mode, zhPack),
    pipelineVersion,
  ]);

  static String _modeMarker(ComicSourceMode mode, bool zhPack) =>
      mode == ComicSourceMode.auto && zhPack ? 'auto+zh' : mode.code;

  static String renderKey({
    required String contentSha,
    required ComicSourceMode mode,
    required String target,
    required String engineFingerprint,
    required int pipelineVersion,
    required int styleVersion,
    bool zhPack = false,
  }) => _hash([
    'r$keyVersion',
    contentSha,
    _modeMarker(mode, zhPack),
    target,
    engineFingerprint,
    pipelineVersion,
    styleVersion,
  ]);

  File _file(String kind, String key, String extension) {
    if (!RegExp(r'^[0-9a-f]{64}$').hasMatch(key)) {
      throw ArgumentError.value(key, 'key');
    }
    return File(p.join(root.path, kind, key.substring(0, 2), '$key$extension'));
  }

  File analysisFile(String key) => _file('analysis', key, '.json');
  File renderFile(String key) => _file('render', key, '.jpg');
  File renderMetaFile(String key) => _file('render', key, '.json');

  String _path(File file) => p.normalize(p.absolute(file.path));

  // ── Pins ──

  void retain(File file) {
    final path = _path(file);
    _pins[path] = (_pins[path] ?? 0) + 1;
  }

  void release(File file) {
    final path = _path(file);
    final count = _pins[path] ?? 0;
    if (count <= 1) {
      _pins.remove(path);
    } else {
      _pins[path] = count - 1;
    }
  }

  bool _pinned(String path) =>
      _pins.containsKey(path) ||
      (path.endsWith('.json') &&
          _pins.containsKey('${path.substring(0, path.length - 5)}.jpg'));

  // ── Reads and writes ──

  /// The cached analysis, or null. Entries are untrusted input: invalid ones are
  /// deleted.
  Future<PageAnalysis?> readAnalysis(String key) async {
    final file = analysisFile(key);
    try {
      if (!await file.exists()) return null;
      final analysis = PageAnalysis.fromMap(
        jsonDecode(await file.readAsString()),
      );
      await _touch(file);
      return analysis;
    } on FormatException {
      await _delete(file);
      return null;
    } on FileSystemException {
      return null;
    }
  }

  Future<void> writeAnalysis(String key, PageAnalysis analysis) async {
    final file = analysisFile(key);
    await file.parent.create(recursive: true);
    await writeFileAtomic(file, utf8.encode(jsonEncode(analysis.toJson())));
    await _record(file);
  }

  /// The cached rendered page, or null.
  Future<File?> readRender(String key) async {
    final file = renderFile(key);
    try {
      if (!await file.exists() || await file.length() == 0) return null;
      await _touch(file);
      return file;
    } on FileSystemException {
      return null;
    }
  }

  /// A temporary output path next to the final render file (same directory, so the
  /// commit is an atomic rename).
  Future<File> renderOutput(String key, String jobId) async {
    final file = renderFile(key);
    await file.parent.create(recursive: true);
    return File('${file.path}.part-$jobId');
  }

  /// Publishes [produced] as the render for [key] and stores the translations.
  Future<File> commitRender(
    String key,
    File produced,
    Map<int, String> translations,
  ) async {
    final file = renderFile(key);
    await produced.rename(file.path);
    await writeFileAtomic(
      renderMetaFile(key),
      utf8.encode(
        jsonEncode({for (final e in translations.entries) '${e.key}': e.value}),
      ),
    );
    await _record(file);
    await _record(renderMetaFile(key));
    return file;
  }

  Future<void> removeRender(String key) async {
    await _delete(renderFile(key));
    await _delete(renderMetaFile(key));
  }

  Future<void> removeAnalysis(String key) => _delete(analysisFile(key));

  // ── Index and LRU ──

  Future<void> _ensureIndex() async {
    if (_indexed) return;
    _index.clear();
    _bytes = 0;
    for (final kind in const ['analysis', 'render']) {
      final dir = Directory(p.join(root.path, kind));
      if (!await dir.exists()) continue;
      await for (final entity in dir.list(
        recursive: true,
        followLinks: false,
      )) {
        if (entity is! File) continue;
        try {
          final stat = await entity.stat();
          if (stat.type != FileSystemEntityType.file) continue;
          _index[_path(entity)] = (size: stat.size, used: stat.modified);
          _bytes += stat.size;
        } on FileSystemException {
          // Removed concurrently.
        }
      }
    }
    _indexed = true;
  }

  Future<void> _record(File file) => _disk.run(() async {
    await _ensureIndex();
    final path = _path(file);
    _bytes -= _index.remove(path)?.size ?? 0;
    try {
      final stat = await file.stat();
      if (stat.type == FileSystemEntityType.file) {
        _index[path] = (size: stat.size, used: DateTime.now());
        _bytes += stat.size;
      }
    } on FileSystemException {
      // Not indexed.
    }
  });

  Future<void> _touch(File file) async {
    try {
      await file.setLastModified(DateTime.now());
    } on FileSystemException {
      // Read-only timestamps only weaken the LRU order.
    }
    await _record(file);
  }

  Future<void> _delete(File file) => _disk.run(() async {
    try {
      if (await file.exists()) await file.delete();
    } on FileSystemException {
      return;
    }
    if (_indexed) _bytes -= _index.remove(_path(file))?.size ?? 0;
  });

  Future<int> size() => _disk.run(() async {
    await _ensureIndex();
    return _bytes;
  });

  /// Deletes least recently used, unpinned files until the cache fits [budget].
  Future<void> trim([int? budget]) => _disk.run(() async {
    await _ensureIndex();
    final limit = budget ?? budgetBytes;
    if (_bytes <= limit) return;
    final files = _index.entries.toList()
      ..sort((a, b) => a.value.used.compareTo(b.value.used));
    for (final entry in files) {
      if (_bytes <= limit) break;
      if (_pinned(entry.key)) continue;
      try {
        final file = File(entry.key);
        if (await file.exists()) await file.delete();
        _bytes -= _index.remove(entry.key)?.size ?? 0;
      } on FileSystemException {
        // Retried by the next trim.
      }
    }
  });

  /// Removes every unpinned file.
  Future<void> clear() => trim(0);

  /// Deletes the whole cache directory (incognito sessions).
  Future<void> deleteAll() => _disk.run(() async {
    _index.clear();
    _bytes = 0;
    _indexed = false;
    try {
      if (await root.exists()) await root.delete(recursive: true);
    } on FileSystemException {
      // Purged on the next first use.
    }
  });

  /// Deletes leftover incognito directories (`tmp-*`) and work files under [base],
  /// except the directory names in [keep].
  static Future<void> purgeTemporary(
    Directory base, {
    Set<String> keep = const {},
  }) async {
    if (!await base.exists()) return;
    await for (final entity in base.list(followLinks: false)) {
      final name = p.basename(entity.path);
      if (entity is! Directory ||
          !name.startsWith('tmp-') ||
          keep.contains(name)) {
        continue;
      }
      try {
        await entity.delete(recursive: true);
      } on FileSystemException {
        // Next first use retries.
      }
    }
    final work = Directory(p.join(base.path, 'work'));
    try {
      if (await work.exists()) await work.delete(recursive: true);
    } on FileSystemException {
      // Next first use retries.
    }
  }
}
