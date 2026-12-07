import 'dart:async';

import 'package:flutter/services.dart';

import 'model_catalog.dart';
import 'models.dart';

/// Dart side of the `hentai_park/comic` channel (Android main engine only).
///
/// Contract (see WP-C report): `init`, `analyze`, `render`, `cancel`, `release`
/// from Dart; `progress` from Kotlin. Native errors arrive as
/// [PlatformException.code] and are mapped by [comicErrorFrom].
abstract class ComicTranslateBridge {
  Future<ComicNativeInfo> init();

  /// [mode] goes out as `sourceLang` (`auto`, `ja`, `zh`); [langHint] only with
  /// [ComicSourceMode.auto] (the language a previous page was decided as).
  Future<PageAnalysis> analyze({
    required String jobId,
    required String inputPath,
    ComicSourceMode mode = ComicSourceMode.ja,
    ComicLang? langHint,
  });

  Future<RenderOutcome> render({
    required String jobId,
    required String inputPath,
    required String outputPath,
    required String targetLang,
    required List<Map<String, Object?>> regions,
    bool rtl = false,
    int quality = 92,
    ComicRenderStyle style = const ComicRenderStyle(),
  });

  Future<void> cancel(String jobId);

  /// Closes native sessions after the current job (queued on `park-comic`).
  Future<void> release();

  /// Native progress events for every job.
  Stream<ComicProgress> get progress;
}

/// Maps channel failures to [ComicTranslateError]; [MissingPluginException] means the
/// engine (e.g. the headless subscription engine) has no comic channel.
ComicTranslateError comicErrorFrom(Object error) {
  if (error is ComicTranslateError) return error;
  if (error is MissingPluginException) {
    return ComicTranslateError.of(ComicErrorKind.unavailable);
  }
  if (error is PlatformException) {
    final details = error.details;
    final missing = details is Map && details['missing'] is List
        ? (details['missing'] as List).whereType<String>().toList()
        : const <String>[];
    final model = details is Map && details['model'] is String
        ? details['model'] as String
        : null;
    final kind = switch (error.code) {
      'BAD_ARGUMENT' => ComicErrorKind.badArgument,
      // Only the optional Chinese pack is missing: the page is Chinese.
      'NOT_READY'
          when missing.isNotEmpty && missing.every(ComicModelCatalog.isZhId) =>
        ComicErrorKind.zhPackMissing,
      'NOT_READY' => ComicErrorKind.notReady,
      'TOO_LARGE' => ComicErrorKind.tooLarge,
      'DECODE_FAILED' => ComicErrorKind.decodeFailed,
      'UNSUPPORTED' => ComicErrorKind.unsupported,
      'OOM' => ComicErrorKind.outOfMemory,
      'CANCELLED' => ComicErrorKind.cancelled,
      'MODEL_INVALID' => ComicErrorKind.modelInvalid,
      'OCR_FAILED' => ComicErrorKind.ocrFailed,
      _ => ComicErrorKind.internal,
    };
    return ComicTranslateError.of(
      kind,
      missing: missing,
      model: kind == ComicErrorKind.modelInvalid ? model : null,
    );
  }
  return ComicTranslateError.of(ComicErrorKind.internal);
}

/// MethodChannel implementation. Creating it does nothing; the channel handler is
/// installed on the first call.
class MethodChannelComicBridge implements ComicTranslateBridge {
  MethodChannelComicBridge({MethodChannel? channel})
    : _channel = channel ?? const MethodChannel('hentai_park/comic');

  final MethodChannel _channel;
  final _progress = StreamController<ComicProgress>.broadcast();
  bool _listening = false;

  void _listen() {
    if (_listening) return;
    _listening = true;
    _channel.setMethodCallHandler((call) async {
      if (call.method != 'progress') return null;
      final event = ComicProgress.fromMap(call.arguments);
      if (event != null) _progress.add(event);
      return null;
    });
  }

  Future<T?> _invoke<T>(String method, [Object? arguments]) async {
    _listen();
    try {
      return await _channel.invokeMethod<T>(method, arguments);
    } catch (error) {
      throw comicErrorFrom(error);
    }
  }

  @override
  Stream<ComicProgress> get progress => _progress.stream;

  @override
  Future<ComicNativeInfo> init() async =>
      ComicNativeInfo.fromMap(await _invoke<Object?>('init', const {}));

  @override
  Future<PageAnalysis> analyze({
    required String jobId,
    required String inputPath,
    ComicSourceMode mode = ComicSourceMode.ja,
    ComicLang? langHint,
  }) async {
    final raw = await _invoke<Object?>('analyze', {
      'jobId': jobId,
      'inputPath': inputPath,
      'sourceLang': mode.code,
      if (mode == ComicSourceMode.auto && langHint != null)
        'langHint': langHint.code,
    });
    try {
      return PageAnalysis.fromMap(raw);
    } on FormatException {
      throw ComicTranslateError.of(ComicErrorKind.internal);
    }
  }

  @override
  Future<RenderOutcome> render({
    required String jobId,
    required String inputPath,
    required String outputPath,
    required String targetLang,
    required List<Map<String, Object?>> regions,
    bool rtl = false,
    int quality = 92,
    ComicRenderStyle style = const ComicRenderStyle(),
  }) async => RenderOutcome.fromMap(
    await _invoke<Object?>('render', {
      'jobId': jobId,
      'inputPath': inputPath,
      'outputPath': outputPath,
      'quality': quality,
      'targetLang': targetLang,
      'rtl': rtl,
      'style': style.toMap(),
      'regions': regions,
    }),
  );

  @override
  Future<void> cancel(String jobId) async {
    try {
      await _invoke<void>('cancel', {'jobId': jobId});
    } on ComicTranslateError {
      // Cancelling a finished or unknown job is not an error.
    }
  }

  @override
  Future<void> release() async {
    try {
      await _invoke<void>('release', const {});
    } on ComicTranslateError {
      // Nothing to release when the channel is absent.
    }
  }
}
