import 'dart:async';
import 'dart:io';

import 'package:crypto/crypto.dart';
import 'package:dio/dio.dart' show CancelToken;
import 'package:path/path.dart' as p;

import '../core/settings.dart';
import '../engine/background_downloads.dart';
import '../engine/network_client.dart';
import '../library/downloads.dart' show DownloadManager;
import 'model_catalog.dart';
import 'models.dart';

/// Model hosts: `huggingface.co`, `*.huggingface.co` and the `*.hf.co` CDN; https on
/// port 443, without credentials.
bool comicModelUriAllowed(Uri uri) {
  if (uri.scheme != 'https' || uri.userInfo.isNotEmpty || uri.port != 443) {
    return false;
  }
  final host = uri.host.toLowerCase();
  return host == 'huggingface.co' ||
      host.endsWith('.huggingface.co') ||
      host.endsWith('.hf.co');
}

/// Streams pinned model files into `<dir>/<fileName>`: `.part` file, `Range` resume,
/// streaming SHA-256 and an atomic rename. Redirects are followed manually (at most
/// [maxRedirects]) and each hop must pass [allow].
class ComicModelDownloader {
  ComicModelDownloader({
    HttpClient Function()? client,
    bool Function(Uri uri)? allow,
    bool Function()? networkAllowed,
    this._background,
    Uri Function(ComicModelFile file)? urlOf,
    this.maxRedirects = 5,
    this.timeout = const Duration(seconds: 45),
  }) : _client = client ?? _defaultClient,
       _allow = allow ?? comicModelUriAllowed,
       _networkAllowed = networkAllowed ?? _defaultNetworkAllowed,
       _urlOf = urlOf ?? ((file) => file.url);

  final HttpClient Function() _client;
  final bool Function(Uri uri) _allow;
  final bool Function() _networkAllowed;
  final BackgroundDownloads? _background;
  final Uri Function(ComicModelFile file) _urlOf;
  final int maxRedirects;
  final Duration timeout;

  static HttpClient _defaultClient() =>
      createHttpClient(proxy: AppSettings.instance.proxy)
        ..autoUncompress = false;
  static bool _defaultNetworkAllowed() =>
      DownloadManager.instance.networkAllowed;

  /// Downloads every missing file of [files] under one background lease.
  /// [onProgress] receives bytes on disk across all files and their total size.
  Future<void> downloadAll(
    List<ComicModelFile> files,
    Directory dir, {
    required CancelToken cancelToken,
    void Function(int received, int total)? onProgress,
  }) async {
    final total = files.fold(0, (sum, f) => sum + f.size);
    final lease = await (_background ?? BackgroundDownloads.instance).acquire(
      cancelToken: cancelToken,
    );
    try {
      lease.check();
      var finished = 0;
      for (final file in files) {
        await download(
          file,
          dir,
          cancelToken: cancelToken,
          onProgress: (received, _) {
            lease.reportProgress(finished + received, total);
            onProgress?.call(finished + received, total);
          },
        );
        finished += file.size;
        lease.reportProgress(finished, total);
        onProgress?.call(finished, total);
      }
    } finally {
      await lease.release();
    }
  }

  /// Downloads one file. A valid existing file is kept; an interrupted `.part` is
  /// resumed. Cancellation and network errors keep the `.part` for a later resume;
  /// a full disk fails with [ComicErrorKind.diskFull].
  Future<void> download(
    ComicModelFile model,
    Directory dir, {
    required CancelToken cancelToken,
    void Function(int received, int total)? onProgress,
  }) async {
    try {
      await _download(model, dir, cancelToken, onProgress);
    } on FileSystemException catch (error) {
      if (isDiskFull(error)) {
        throw ComicTranslateError.of(ComicErrorKind.diskFull);
      }
      rethrow;
    }
  }

  /// ENOSPC (28) on Android/Linux/macOS; ERROR_HANDLE_DISK_FULL (39) and
  /// ERROR_DISK_FULL (112) on Windows.
  static bool isDiskFull(Object error) {
    if (error is! FileSystemException) return false;
    final code = error.osError?.errorCode;
    return Platform.isWindows ? code == 39 || code == 112 : code == 28;
  }

  Future<void> _download(
    ComicModelFile model,
    Directory dir,
    CancelToken cancelToken,
    void Function(int received, int total)? onProgress,
  ) async {
    await dir.create(recursive: true);
    final target = File(p.join(dir.path, model.fileName));
    if (await target.exists()) {
      if (await target.length() == model.size &&
          await _hash(target) == model.sha256) {
        onProgress?.call(model.size, model.size);
        return;
      }
      await target.delete();
    }
    final part = File('${target.path}.part');
    var resumed = false;
    for (var attempt = 0; attempt < 2; attempt++) {
      var offset = await part.exists() ? await part.length() : 0;
      if (offset > model.size) {
        await part.delete();
        offset = 0;
      }
      if (offset > 0) resumed = true;
      if (offset < model.size) {
        await _fetch(model, part, offset, cancelToken, onProgress);
      }
      _checkCancelled(cancelToken);
      if (await _hash(part) == model.sha256) {
        _checkCancelled(cancelToken);
        if (await target.exists()) await target.delete();
        await part.rename(target.path);
        return;
      }
      await part.delete();
      // A corrupt resumed part gets one fresh download; a fresh one fails at once.
      if (!resumed) break;
      resumed = false;
    }
    throw ComicTranslateError(
      ComicErrorKind.modelInvalid,
      'CONFIG',
      '模型文件校验失败，请重新下载',
    );
  }

  static Future<String> _hash(File file) async =>
      (await sha256.bind(file.openRead()).first).toString();

  void _checkCancelled(CancelToken token) {
    if (!token.isCancelled) return;
    final stopped = BackgroundDownloads.interruption(
      token.cancelError ?? Object(),
    );
    throw stopped ?? ComicTranslateError.of(ComicErrorKind.cancelled);
  }

  void _checkNetwork() {
    if (!_networkAllowed()) {
      throw ComicTranslateError.of(ComicErrorKind.waitingWifi);
    }
  }

  static ComicTranslateError _failed({int? status}) => status == null
      ? ComicTranslateError(
          ComicErrorKind.network,
          'NETWORK',
          '模型下载失败，请检查网络后重试',
        )
      : ComicTranslateError(
          ComicErrorKind.network,
          'NETWORK',
          '下载失败：HTTP {status}',
          status: status,
          params: {'status': status},
        );

  Future<void> _fetch(
    ComicModelFile model,
    File part,
    int offset,
    CancelToken token,
    void Function(int received, int total)? onProgress,
  ) async {
    var uri = _urlOf(model);
    for (var hop = 0; hop <= maxRedirects; hop++) {
      if (!_allow(uri)) {
        throw ComicTranslateError.of(ComicErrorKind.untrustedUrl);
      }
      _checkCancelled(token);
      _checkNetwork();
      final client = _client();
      final cancellation = token.whenCancel.asStream().listen(
        (_) => client.close(force: true),
      );
      try {
        final request = await client.getUrl(uri).timeout(timeout);
        request.followRedirects = false;
        request.headers.set(HttpHeaders.acceptEncodingHeader, 'identity');
        if (offset > 0) {
          request.headers.set(HttpHeaders.rangeHeader, 'bytes=$offset-');
        }
        final response = await request.close().timeout(timeout);
        final status = response.statusCode;
        if (const {301, 302, 303, 307, 308}.contains(status)) {
          await response.drain<void>().catchError((Object _) {});
          final location = response.headers.value(HttpHeaders.locationHeader);
          if (location == null || location.isEmpty) throw _failed();
          uri = uri.resolve(location);
          continue;
        }
        if (status == 416) {
          // The stored part no longer matches the server file: start over.
          await response.drain<void>().catchError((Object _) {});
          if (await part.exists()) await part.delete();
          offset = 0;
          continue;
        }
        var append = false;
        if (status == 206 && offset > 0) {
          final range = RegExp(
            r'^bytes (\d+)-(\d+)/(\d+)$',
          ).firstMatch(response.headers.value('content-range')?.trim() ?? '');
          if (range == null ||
              int.parse(range[1]!) != offset ||
              int.parse(range[3]!) != model.size) {
            await response.drain<void>().catchError((Object _) {});
            if (await part.exists()) await part.delete();
            offset = 0;
            continue;
          }
          append = true;
        } else if (status == 200) {
          offset = 0;
        } else {
          await response.drain<void>().catchError((Object _) {});
          throw _failed(status: status);
        }
        final encoding = response.headers.value(
          HttpHeaders.contentEncodingHeader,
        );
        if (encoding != null && encoding != 'identity') {
          await response.drain<void>().catchError((Object _) {});
          throw _failed();
        }
        final expected = model.size - offset;
        if (response.contentLength >= 0 && response.contentLength != expected) {
          await response.drain<void>().catchError((Object _) {});
          throw _failed();
        }
        await part.parent.create(recursive: true);
        final sink = await part.open(
          mode: append ? FileMode.append : FileMode.write,
        );
        var received = offset;
        try {
          await for (final chunk in response.timeout(timeout)) {
            _checkCancelled(token);
            _checkNetwork();
            received += chunk.length;
            if (received > model.size) throw _failed();
            await sink.writeFrom(chunk);
            onProgress?.call(received, model.size);
          }
          await sink.flush();
        } finally {
          await sink.close();
        }
        if (received != model.size) throw _failed();
        return;
      } on ComicTranslateError {
        _checkCancelled(token);
        rethrow;
      } catch (error) {
        _checkCancelled(token);
        if (isDiskFull(error)) {
          throw ComicTranslateError.of(ComicErrorKind.diskFull);
        }
        throw _failed();
      } finally {
        await cancellation.cancel();
        client.close(force: true);
      }
    }
    throw _failed();
  }
}
