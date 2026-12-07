import 'dart:async';
import 'dart:io';

import 'package:dio/dio.dart' show CancelToken;
import 'package:flutter/foundation.dart';
import 'package:path/path.dart' as p;

import '../core/models.dart';
import 'model_catalog.dart';
import 'model_downloader.dart';
import 'models.dart';

enum ComicModelStatus { absent, downloading, ready, invalid }

/// Model files in the directory reported by native `init`
/// (`noBackupFilesDir/comic/models`). Only catalogue files and their `.part`
/// files are ever touched.
class ComicModelStore extends ChangeNotifier {
  ComicModelStore({
    required this.directory,
    this._downloader,
    this.files = ComicModelCatalog.files,
  });

  final Directory directory;
  final List<ComicModelFile> files;
  final ComicModelDownloader? _downloader;

  ComicModelStatus _status = ComicModelStatus.absent;
  bool _checked = false;
  bool _invalid = false;
  int _received = 0;
  SourceError? _error;
  CancelToken? _token;
  Future<void>? _running;

  ComicModelStatus get status => _status;
  bool get ready => _status == ComicModelStatus.ready;
  bool get checked => _checked;

  /// Bytes on disk during a download (including resumed parts).
  int get receivedBytes => _received;
  int get totalBytes => files.fold(0, (sum, f) => sum + f.size);

  /// 0..1 while downloading, null otherwise.
  double? get progress => _status == ComicModelStatus.downloading
      ? (totalBytes == 0 ? null : (_received / totalBytes).clamp(0.0, 1.0))
      : null;

  /// Last download failure (cleared when a new download starts).
  SourceError? get lastError => _error;

  File fileOf(ComicModelFile file) =>
      File(p.join(directory.path, file.fileName));

  /// Cheap check (existence and exact size). SHA-256 is verified by the downloader
  /// and again by the native side when it opens the models.
  Future<ComicModelStatus> refresh() async {
    if (_status == ComicModelStatus.downloading) return _status;
    var next = ComicModelStatus.ready;
    for (final file in files) {
      final f = fileOf(file);
      if (!await f.exists()) {
        if (next == ComicModelStatus.ready) next = ComicModelStatus.absent;
        continue;
      }
      if (await f.length() != file.size) next = ComicModelStatus.invalid;
    }
    if (_invalid && next == ComicModelStatus.ready) {
      next = ComicModelStatus.invalid;
    }
    _checked = true;
    _set(next);
    return next;
  }

  /// Native side reported MODEL_INVALID: the next [download] re-verifies every file.
  void markInvalid() {
    _invalid = true;
    if (_status != ComicModelStatus.downloading) {
      _set(ComicModelStatus.invalid);
    }
  }

  /// Starts (or joins) the download of every missing file.
  Future<void> download() {
    final running = _running;
    if (running != null) return running;
    final token = _token = CancelToken();
    _error = null;
    _received = 0;
    _set(ComicModelStatus.downloading);
    final future = _download(token);
    _running = future;
    return future.whenComplete(() {
      if (identical(_running, future)) {
        _running = null;
        _token = null;
      }
    });
  }

  Future<void> _download(CancelToken token) async {
    var last = DateTime.fromMillisecondsSinceEpoch(0);
    try {
      await (_downloader ?? ComicModelDownloader()).downloadAll(
        files,
        directory,
        cancelToken: token,
        onProgress: (received, _) {
          _received = received;
          final now = DateTime.now();
          if (now.difference(last).inMilliseconds >= 250) {
            last = now;
            notifyListeners();
          }
        },
      );
      _invalid = false;
      _status = ComicModelStatus.absent;
      await refresh();
    } catch (error) {
      _error = error is SourceError
          ? error
          : ComicTranslateError.of(ComicErrorKind.internal);
      _status = ComicModelStatus.absent;
      await refresh();
      rethrow;
    }
  }

  void cancel() => _token?.cancel('user cancelled');

  /// Cancels a running download and deletes the model files and partial files.
  Future<void> remove() async {
    cancel();
    try {
      await _running;
    } catch (_) {}
    for (final file in files) {
      for (final f in [fileOf(file), File('${fileOf(file).path}.part')]) {
        try {
          if (await f.exists()) await f.delete();
        } on FileSystemException {
          // Retried by the next removal.
        }
      }
    }
    _invalid = false;
    await refresh();
  }

  /// Bytes used by model files and partial downloads.
  Future<int> sizeOnDisk() async {
    var total = 0;
    for (final file in files) {
      for (final f in [fileOf(file), File('${fileOf(file).path}.part')]) {
        try {
          if (await f.exists()) total += await f.length();
        } on FileSystemException {
          // Removed concurrently.
        }
      }
    }
    return total;
  }

  void _set(ComicModelStatus status) {
    if (_status == status) return;
    _status = status;
    notifyListeners();
  }
}
