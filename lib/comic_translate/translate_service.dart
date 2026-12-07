import 'dart:async';
import 'dart:io';
import 'dart:isolate';

import 'package:dio/dio.dart' show CancelToken;
import 'package:flutter/foundation.dart';
import 'package:path/path.dart' as p;

import '../core/localization.dart';
import '../core/platform_capabilities.dart';
import '../core/public_contract.dart';
import '../core/storage.dart';
import '../core/translator.dart';
import 'comic_translate_bridge.dart';
import 'engines/google_page_translator.dart';
import 'engines/page_translator.dart';
import 'model_catalog.dart';
import 'model_downloader.dart';
import 'model_store.dart';
import 'models.dart';
import 'translate_cache.dart';

typedef ComicProgressCallback = void Function(
  ComicStage stage,
  int done,
  int total,
);

/// Process-wide entry point of comic translation. Constructing it does no I/O and
/// touches no channel; everything starts on the first real use.
class ComicTranslateService {
  ComicTranslateService({
    this._bridge,
    this._cacheBase,
    this._downloader,
    this._engine,
    this._supported,
    List<ComicModelFile>? modelFiles,
    List<ComicModelFile>? zhModelFiles,
  }) : _modelFiles = modelFiles ?? ComicModelCatalog.files,
       _zhModelFiles = zhModelFiles ?? ComicModelCatalog.zhFiles;

  static ComicTranslateService? _instance;
  static ComicTranslateService get instance =>
      _instance ??= ComicTranslateService();

  ComicTranslateBridge? _bridge;
  final Directory? _cacheBase;
  final ComicModelDownloader? _downloader;
  final PageTranslator Function()? _engine;
  final bool? _supported;
  final List<ComicModelFile> _modelFiles;
  final List<ComicModelFile> _zhModelFiles;

  Future<ComicNativeInfo?>? _init;
  ComicNativeInfo? _info;
  ComicModelStore? _models;
  ComicModelStore? _zhModels;
  ComicTranslateCache? _cache;
  PageTranslator? _defaultEngine;
  Future<void>? _purge;
  bool _unavailable = false;
  final _activeTemporary = <String>{};
  final _gate = _NativeGate();
  int _jobs = 0;

  ComicTranslateBridge get bridge => _bridge ??= MethodChannelComicBridge();

  bool get _platformSupported =>
      _supported ?? PlatformCapabilities.comicTranslation;

  /// Base directory: `AppPaths.cache/comic_translate`.
  Directory get cacheBase =>
      _cacheBase ?? Directory(p.join(AppPaths.cache.path, 'comic_translate'));

  /// Persistent cache (normal mode).
  ComicTranslateCache get cache => _cache ??= ComicTranslateCache(cacheBase);

  PageTranslator get engine =>
      _defaultEngine ??= (_engine?.call() ?? GooglePageTranslator());

  /// Native info after `init`, or null before it or when unavailable.
  ComicNativeInfo? get info => _info;

  /// Calls native `init` once. Null when the platform or engine lacks the channel.
  Future<ComicNativeInfo?> init() {
    if (_unavailable || !_platformSupported) return Future.value();
    return _init ??= _doInit();
  }

  Future<ComicNativeInfo?> _doInit() async {
    try {
      final info = _info = await bridge.init();
      return info;
    } on ComicTranslateError catch (error) {
      if (error.kind == ComicErrorKind.unavailable) {
        _unavailable = true;
        PlatformCapabilities.markComicTranslationUnavailable();
        return null;
      }
      _init = null; // transient failure: retry on next use
      rethrow;
    }
  }

  /// Model store for the directory reported by native `init`.
  Future<ComicModelStore?> models() async {
    final info = await init();
    if (info == null) return null;
    final store = _models ??= ComicModelStore(
      directory: Directory(info.modelsDir),
      downloader: _downloader,
      files: _modelFiles,
    );
    if (!store.checked) await store.refresh();
    return store;
  }

  /// Store of the optional Chinese OCR pack ([ComicModelCatalog.zhFiles]), in the
  /// same directory as [models] but with its own status, progress, download and
  /// removal. The Japanese pipeline never depends on it.
  Future<ComicModelStore?> zhModels() async {
    final info = await init();
    if (info == null) return null;
    final store = _zhModels ??= ComicModelStore(
      directory: Directory(info.modelsDir),
      downloader: _downloader,
      files: _zhModelFiles,
    );
    if (!store.checked) await store.refresh();
    return store;
  }

  Future<ComicReadiness> readiness() async {
    final ComicNativeInfo? info;
    try {
      info = await init();
    } on ComicTranslateError {
      return ComicReadiness.unavailable;
    }
    if (info == null) return ComicReadiness.unavailable;
    final store = await models();
    final status = await store!.refresh();
    return ComicReadiness(
      available: true,
      modelsReady: status == ComicModelStatus.ready,
      modelsInvalid: status == ComicModelStatus.invalid,
      lowRam: info.lowRam,
      memoryClassMb: info.memoryClassMb,
    );
  }

  /// Google code for the translation target: [setting] when valid, otherwise the
  /// interface language.
  static String resolveTarget(String setting) {
    if (PublicContract.translationLanguages.contains(setting)) return setting;
    final ui = normalizeSearchLanguage(
      AppLocalizations.localeKey(AppLocalizations.instance.locale),
    );
    return ui != null && PublicContract.translationLanguages.contains(ui)
        ? ui
        : 'en';
  }

  /// Incognito sessions keep everything in `tmp-<session>`, deleted at the end.
  ComicTranslateCache temporaryCache(String sessionId) {
    _activeTemporary.add('tmp-$sessionId');
    return ComicTranslateCache(
      Directory(p.join(cacheBase.path, 'tmp-$sessionId')),
    );
  }

  Future<void> disposeTemporary(String sessionId, ComicTranslateCache cache) {
    _activeTemporary.remove('tmp-$sessionId');
    return cache.deleteAll();
  }

  /// First use in this process: removes incognito leftovers and stale work files.
  Future<void> _firstUse() => _purge ??= _purgeLeftovers();

  Future<void> _purgeLeftovers() async {
    try {
      await ComicTranslateCache.purgeTemporary(
        cacheBase,
        keep: _activeTemporary,
      );
    } on FileSystemException {
      // Retried on the next process.
    }
  }

  /// Translates one page and returns the rendered JPEG. [bytes] are the original
  /// image bytes after unscrambling and before cropping. [mode] is the requested
  /// OCR (cache keys use it); [langHint] is only sent with [ComicSourceMode.auto]
  /// and never enters a cache key. [onAnalysis] receives the page analysis (fresh
  /// or cached) before translation.
  Future<File> translatePage({
    required Uint8List bytes,
    required String target,
    required ComicTranslateCache cache,
    required CancelToken cancelToken,
    double Function()? priority,
    PageTranslator? engine,
    ComicSourceMode mode = ComicSourceMode.ja,
    ComicLang? langHint,
    bool force = false,
    ComicProgressCallback? onProgress,
    void Function(PageAnalysis analysis)? onAnalysis,
  }) async {
    void check() {
      if (cancelToken.isCancelled) {
        throw ComicTranslateError.of(ComicErrorKind.cancelled);
      }
    }

    final info = await init();
    if (info == null) throw ComicTranslateError.of(ComicErrorKind.unavailable);
    await _firstUse();
    final store = (await models())!;
    if (await store.refresh() != ComicModelStatus.ready) {
      throw ComicTranslateError.of(
        store.status == ComicModelStatus.invalid
            ? ComicErrorKind.modelInvalid
            : ComicErrorKind.notReady,
      );
    }
    if (mode == ComicSourceMode.zh) {
      final zh = (await zhModels())!;
      if (await zh.refresh() == ComicModelStatus.absent) {
        throw ComicTranslateError.of(
          ComicErrorKind.zhPackMissing,
          missing: [
            for (final f in zh.files)
              if (!await zh.fileOf(f).exists()) f.id,
          ],
        );
      }
    }
    check();
    // In auto, pages analysed without the Chinese pack (Japanese fallback) must
    // not be reused after it is installed, so the pack state enters the keys.
    // `refresh` only stats the files (no hashing). Any failure counts as no pack.
    var zhPack = false;
    if (mode == ComicSourceMode.auto) {
      try {
        final zh = await zhModels();
        zhPack = zh != null && await zh.refresh() == ComicModelStatus.ready;
      } on Object {
        zhPack = false;
      }
    }
    final translator = engine ?? this.engine;
    final contentSha = bytes.length > 256 * 1024
        ? await _hashInIsolate(bytes)
        : ComicTranslateCache.contentHash(bytes);
    final renderKey = ComicTranslateCache.renderKey(
      contentSha: contentSha,
      mode: mode,
      target: target,
      engineFingerprint: translator.fingerprint,
      pipelineVersion: info.pipelineVersion,
      styleVersion: ComicRenderStyle.version,
      zhPack: zhPack,
    );
    if (!force) {
      final hit = await cache.readRender(renderKey);
      if (hit != null) return hit;
    }
    final analysisKey = ComicTranslateCache.analysisKey(
      contentSha: contentSha,
      mode: mode,
      pipelineVersion: info.pipelineVersion,
      zhPack: zhPack,
    );
    final jobId = 'c${DateTime.now().microsecondsSinceEpoch}-${++_jobs}';
    final work = Directory(p.join(cache.root.path, 'work'));
    final input = File(p.join(work.path, '$jobId.in'));
    File? output;
    final progress = bridge.progress
        .where((e) => e.jobId == jobId)
        .listen((e) => onProgress?.call(e.stage, e.done, e.total));
    final cancelNative = cancelToken.whenCancel.asStream().listen(
      (_) => unawaited(bridge.cancel(jobId)),
    );
    try {
      await work.create(recursive: true);
      await input.writeAsBytes(bytes, flush: true);
      check();
      var analysis = force ? null : await cache.readAnalysis(analysisKey);
      if (analysis == null) {
        analysis = await _native<PageAnalysis>(
          priority,
          cancelToken,
          store,
          () => bridge.analyze(
            jobId: jobId,
            inputPath: input.path,
            mode: mode,
            langHint: mode == ComicSourceMode.auto ? langHint : null,
          ),
        );
        // An analysis cut short by the OCR time budget would freeze missing
        // balloons in the cache; only complete analyses are kept.
        if (!analysis.ocrBudgetExceeded) {
          await cache.writeAnalysis(analysisKey, analysis);
        }
      }
      check();
      onAnalysis?.call(analysis);
      final regions = [
        for (final r in analysis.regions)
          if (r.translatable) r,
      ];
      onProgress?.call(ComicStage.translate, 0, regions.length);
      final translations = regions.isEmpty
          ? const <int, String>{}
          : await translator.translatePage(
              PageRequest(
                source: analysis.ocrLang,
                target: target,
                items: [
                  for (final r in regions)
                    PageTextItem(
                      id: r.id,
                      text: r.text,
                      kind: r.kind,
                      vertical: r.raw['vertical'] == true,
                    ),
                ],
              ),
              cancelToken: cancelToken,
            );
      onProgress?.call(ComicStage.translate, regions.length, regions.length);
      check();
      // A page whose OCR was cut short by the time budget is shown but never
      // cached, so the next open (or a redo) analyses it again.
      final partial = analysis.ocrBudgetExceeded;
      final out = output = partial
          ? File(p.join(work.path, '$jobId.out.jpg'))
          : await cache.renderOutput(renderKey, jobId);
      await _native(
        priority,
        cancelToken,
        store,
        () => bridge.render(
          jobId: jobId,
          inputPath: input.path,
          outputPath: out.path,
          targetLang: target,
          rtl: target == 'ar',
          regions: [
            for (final r in regions)
              if (translations[r.id] case final text?) r.toRenderMap(text),
          ],
        ),
      );
      check();
      if (partial) {
        output = null; // kept under work/, purged on the next first use
        return out;
      }
      final file = await cache.commitRender(renderKey, out, translations);
      output = null;
      unawaited(cache.trim().catchError((Object _) {}));
      return file;
    } finally {
      await progress.cancel();
      await cancelNative.cancel();
      for (final f in [input, ?output]) {
        try {
          if (await f.exists()) await f.delete();
        } on FileSystemException {
          // Purged on the next first use.
        }
      }
    }
  }

  /// Runs one native call at a time, the closest page first.
  Future<T> _native<T>(
    double Function()? priority,
    CancelToken token,
    ComicModelStore store,
    Future<T> Function() call,
  ) async {
    final release = await _gate.acquire(priority ?? () => 0, token);
    try {
      if (token.isCancelled) {
        throw ComicTranslateError.of(ComicErrorKind.cancelled);
      }
      return await call();
    } on ComicTranslateError catch (error) {
      if (token.isCancelled) {
        throw ComicTranslateError.of(ComicErrorKind.cancelled);
      }
      if (error.kind == ComicErrorKind.modelInvalid) {
        (error.zhModel ? _zhModels : store)?.markInvalid();
      }
      if (error.kind == ComicErrorKind.notReady) unawaited(store.refresh());
      if (error.kind == ComicErrorKind.zhPackMissing) {
        unawaited(_zhModels?.refresh());
      }
      rethrow;
    } finally {
      release();
    }
  }

  /// Closes native sessions after the current job (no-op before `init`).
  Future<void> releaseNative() async {
    if (_info == null) return;
    await bridge.release();
  }

  /// Size of the persistent cache (for the storage page).
  Future<int> cacheSize() async {
    final base = cacheBase;
    if (!await base.exists()) return 0;
    return cache.size();
  }

  /// Clears unpinned cache entries (for the storage page).
  Future<void> clearCache() async {
    if (!await cacheBase.exists()) return;
    await cache.clear();
  }

  @visibleForTesting
  static set instanceForTesting(ComicTranslateService? service) =>
      _instance = service;
}

/// Top level on purpose: a closure created inside [ComicTranslateService.translatePage]
/// shares its context with the other closures of that method, which capture `this`
/// (futures, streams), and `Isolate.run` fails with "object is unsendable" when
/// the captured context holds them. Only [bytes] is captured here.
Future<String> _hashInIsolate(Uint8List bytes) =>
    Isolate.run(() => ComicTranslateCache.contentHash(bytes));

/// A single-slot gate whose waiters are served by lowest priority value.
class _NativeGate {
  bool _busy = false;
  final _waiting = <_GateWaiter>[];

  Future<void Function()> acquire(
    double Function() priority,
    CancelToken token,
  ) async {
    if (token.isCancelled) {
      throw ComicTranslateError.of(ComicErrorKind.cancelled);
    }
    if (!_busy) {
      _busy = true;
      return _releaser();
    }
    final waiter = _GateWaiter(priority);
    _waiting.add(waiter);
    final cancel = token.whenCancel.asStream().listen((_) {
      if (_waiting.remove(waiter) && !waiter.ready.isCompleted) {
        waiter.ready.completeError(
          ComicTranslateError.of(ComicErrorKind.cancelled),
        );
      }
    });
    try {
      await waiter.ready.future;
    } finally {
      await cancel.cancel();
    }
    return _releaser();
  }

  void Function() _releaser() {
    var done = false;
    return () {
      if (done) return;
      done = true;
      if (_waiting.isEmpty) {
        _busy = false;
        return;
      }
      var next = _waiting.first;
      for (final w in _waiting) {
        if (w.priority() < next.priority()) next = w;
      }
      _waiting.remove(next);
      next.ready.complete();
    };
  }
}

class _GateWaiter {
  _GateWaiter(this.priority);
  final double Function() priority;
  final ready = Completer<void>();
}
