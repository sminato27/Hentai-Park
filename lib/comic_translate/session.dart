import 'dart:async';
import 'dart:io';

import 'package:dio/dio.dart' show CancelToken;
import 'package:flutter/foundation.dart';

import '../core/app_log.dart';
import '../core/models.dart';
import '../core/platform_capabilities.dart';
import '../core/settings.dart';
import 'engines/page_translator.dart';
import 'models.dart';
import 'translate_cache.dart';
import 'translate_queue.dart';
import 'translate_service.dart';

/// Loads the original page bytes (after unscrambling, before cropping), e.g.
/// `ParkImage.pristineBytes`.
typedef ComicPageBytes = Future<Uint8List> Function(
  int index,
  CancelToken token,
);

/// Translation state of one reader. Create it lazily (first use of the translate
/// sheet, or on open only when [autoStartAllowed]); a reader without a session pays
/// nothing.
class ComicTranslateSession extends ChangeNotifier {
  ComicTranslateSession({
    required this._pageBytes,
    ComicTranslateService? service,
    bool? incognito,
    String? target,
    bool? autoTranslate,
    ComicSourceMode? source,
    this._engine,
  }) : _service = service ?? ComicTranslateService.instance,
       _source =
           source ??
           ComicSourceMode.fromCode(AppSettings.instance.comicTranslateSource),
       _incognito = incognito ?? AppSettings.instance.incognito,
       _target =
           target ??
           ComicTranslateService.resolveTarget(
             AppSettings.instance.comicTranslateTarget,
           ),
       _auto = autoTranslate ?? AppSettings.instance.comicTranslateAuto {
    _queue = ComicTranslateQueue(run: _run, onDropped: _dropped);
    _live++;
  }

  /// Times a page is re-queued after the native side cancelled it on its own
  /// (memory trim, app in background) before it fails.
  static const maxNativeRetries = 2;

  /// Sessions not yet disposed. Native sessions are released only when the last one
  /// goes, so closing a reader never cancels the job of a reader opened after it.
  static int _live = 0;
  static bool _nativeUsed = false;

  @visibleForTesting
  static int get liveSessions => _live;

  /// True when the reader may create a session on open: the setting is on, the
  /// platform supports it and the models are ready. Touches the channel only when
  /// the setting is on.
  static Future<bool> autoStartAllowed({ComicTranslateService? service}) async {
    if (!AppSettings.instance.comicTranslateAuto ||
        !PlatformCapabilities.comicTranslation) {
      return false;
    }
    try {
      return (await (service ?? ComicTranslateService.instance).readiness())
          .ready;
    } catch (_) {
      return false;
    }
  }

  final ComicPageBytes _pageBytes;
  final ComicTranslateService _service;
  final bool _incognito;
  final PageTranslator? _engine;
  late final ComicTranslateQueue _queue;
  static int _sessions = 0;
  final String _id = '${DateTime.now().microsecondsSinceEpoch}-${++_sessions}';

  ComicTranslateCache? _cache;
  String _target;
  ComicSourceMode _source;

  /// Language an `auto` analysis decided on (`ocrDecided`); sent as `langHint` for
  /// the following pages so short webtoon slices keep the same OCR. Not part of
  /// any cache key.
  ComicLang? _langHint;
  bool _auto;
  bool _autoChecked = false;
  bool _autoReady = false;
  bool _showTranslated = true;
  bool _disposed = false;
  String? _chapterKey;
  int _pageCount = 0;
  int _generation = 0;
  final _states = <int, ComicPageState>{};
  final _pins = <int, File>{};
  final _force = <int>{};
  final _original = <int>{};
  final _retries = <int, int>{};
  final _running = <Future<void>>{};

  String? get chapterKey => _chapterKey;
  int get pageCount => _pageCount;
  String get target => _target;
  bool get incognito => _incognito;

  /// Google code of the translation target. Changing it drops finished pages
  /// (they were rendered for the old language) and re-queues automatic ones.
  set target(String value) {
    if (value == _target) return;
    _target = value;
    _resetPages();
    _queueWindow();
    notifyListeners();
  }

  /// Requested OCR. Changing it drops finished pages (their analysis and render
  /// belong to the old mode), forgets the `auto` hint and re-queues automatic pages.
  ComicSourceMode get source => _source;
  set source(ComicSourceMode value) {
    if (value == _source) return;
    _source = value;
    _langHint = null;
    _resetPages();
    _queueWindow();
    notifyListeners();
  }

  /// The `auto` hint currently sent with each analysis, or null.
  ComicLang? get langHint => _langHint;

  bool get autoTranslate => _auto;
  set autoTranslate(bool value) {
    if (value == _auto) return;
    _auto = value;
    if (value) _queueWindow();
    notifyListeners();
  }

  /// Global "show translation" switch.
  bool get showTranslated => _showTranslated;
  set showTranslated(bool value) {
    if (value == _showTranslated) return;
    _showTranslated = value;
    notifyListeners();
  }

  /// Pauses starting new jobs (app lock, reader input unavailable).
  bool get paused => _queue.paused;
  set paused(bool value) => _queue.paused = value;

  /// Whether any page of this chapter has a finished translation.
  bool get hasTranslations =>
      _states.values.any((s) => s.status == ComicPageStatus.done);

  /// Starts a chapter. Same key and count keep the state; a new chapter cancels
  /// pending work and unpins previous pages.
  void attach({required String chapterKey, required int pageCount}) {
    if (_disposed) return;
    if (chapterKey == _chapterKey && pageCount == _pageCount) return;
    final sameChapter = chapterKey == _chapterKey;
    _chapterKey = chapterKey;
    _pageCount = pageCount;
    if (!sameChapter) {
      _resetPages();
      _original.clear();
    } else {
      _states.removeWhere((i, _) => i >= pageCount);
      _retries.removeWhere((i, _) => i >= pageCount);
      _force.removeWhere((i) => i >= pageCount);
      for (final i in _pins.keys.where((i) => i >= pageCount).toList()) {
        _cache?.release(_pins.remove(i)!);
      }
    }
    _queueWindow();
    notifyListeners();
  }

  ComicPageState stateOf(int index) => _states[index] ?? ComicPageState.idle;

  /// The translated JPEG to display, or null for the original image.
  String? translatedPathOf(int index) {
    if (!_showTranslated || _original.contains(index)) return null;
    final state = _states[index];
    return state?.status == ComicPageStatus.done ? state!.path : null;
  }

  /// Version of [translatedPathOf] (changes when a redo rewrites the same file).
  int translatedStampOf(int index) =>
      translatedPathOf(index) == null ? 0 : _states[index]!.stamp;

  /// Page menu "show original": toggles one page between original and translation.
  bool showsOriginal(int index) => _original.contains(index);
  void setShowOriginal(int index, bool original) {
    final changed = original ? _original.add(index) : _original.remove(index);
    if (changed) notifyListeners();
  }

  void setVisiblePage(int index) {
    if (_disposed) return;
    _queue.setVisible(index);
    _queueWindow();
  }

  /// Explicit request (sheet or page menu). [force] redoes analysis and rendering.
  void translatePage(int index, {bool force = false}) {
    if (_disposed || index < 0 || (_pageCount > 0 && index >= _pageCount)) {
      return;
    }
    final state = stateOf(index);
    if (!force &&
        (state.status == ComicPageStatus.done ||
            _queue.isActive(index) ||
            _queue.isWaiting(index))) {
      return;
    }
    if (force) {
      if (_queue.isActive(index)) _queue.cancel(index);
      _force.add(index);
    }
    _original.remove(index);
    _retries.remove(index);
    _states[index] = const ComicPageState(status: ComicPageStatus.queued);
    _queue.enqueue(index, explicit: true);
    notifyListeners();
  }

  void retry(int index) => translatePage(index);

  /// Cancels queued and running pages; finished pages stay.
  void cancelAll() {
    _queue.cancelAll();
    _retries.clear();
    _states.removeWhere(
      (_, s) =>
          s.status == ComicPageStatus.working ||
          s.status == ComicPageStatus.queued,
    );
    notifyListeners();
  }

  Future<ComicReadiness> readiness() => _service.readiness();

  ComicTranslateCache get _sessionCache =>
      _cache ??= _incognito ? _service.temporaryCache(_id) : _service.cache;

  void _resetPages() {
    _generation++;
    _queue.cancelAll();
    _force.clear();
    _retries.clear();
    _states.clear();
    for (final file in _pins.values) {
      _cache?.release(file);
    }
    _pins.clear();
  }

  void _dropped(int index) {
    if (_states[index]?.status == ComicPageStatus.queued) {
      _states.remove(index);
      if (!_disposed) notifyListeners();
    }
  }

  void _queueWindow() {
    if (_disposed || !_auto || _pageCount == 0) return;
    if (!_autoChecked) {
      _autoChecked = true;
      unawaited(
        _service
            .readiness()
            .then((r) {
              _autoReady = r.ready;
              if (_autoReady) _queueWindow();
            })
            .catchError((Object _) {
              _autoChecked = false;
            }),
      );
      return;
    }
    if (!_autoReady) return;
    final start = _queue.visible;
    var queued = false;
    for (var i = start; i <= start + _queue.window && i < _pageCount; i++) {
      final status = stateOf(i).status;
      if (status != ComicPageStatus.idle) continue;
      _states[i] = const ComicPageState(status: ComicPageStatus.queued);
      _queue.enqueue(i);
      queued = true;
    }
    if (queued) notifyListeners();
  }

  Future<void> _run(int index, CancelToken token, double Function() priority) {
    final future = _translate(index, token, priority);
    _running.add(future);
    return future.whenComplete(() => _running.remove(future));
  }

  Future<void> _translate(
    int index,
    CancelToken token,
    double Function() priority,
  ) async {
    final generation = _generation;
    final target = _target;
    final source = _source;
    // A forced redo must not carry the hint, so a wrong one can be corrected.
    final force = _force.remove(index);
    final hint = source == ComicSourceMode.auto && !force ? _langHint : null;
    bool current() => !_disposed && generation == _generation;
    void update(ComicPageState state) {
      if (!current()) return;
      _states[index] = state;
      notifyListeners();
    }

    update(
      const ComicPageState(
        status: ComicPageStatus.working,
        stage: ComicStage.decode,
      ),
    );
    try {
      final bytes = await _pageBytes(index, token);
      if (token.isCancelled) {
        throw ComicTranslateError.of(ComicErrorKind.cancelled);
      }
      final cache = _sessionCache;
      _nativeUsed = true;
      final file = await _service.translatePage(
        bytes: bytes,
        target: target,
        cache: cache,
        cancelToken: token,
        priority: priority,
        engine: _engine,
        mode: source,
        langHint: hint,
        force: force,
        onAnalysis: (analysis) {
          // Only a decided `auto` result locks the language; undecided ones (no
          // readable text, SFX only) never set or clear it.
          if (current() &&
              source == ComicSourceMode.auto &&
              analysis.ocrDecided) {
            _langHint = analysis.ocrLang;
          }
        },
        onProgress: (stage, done, total) => update(
          ComicPageState(
            status: ComicPageStatus.working,
            stage: stage,
            done: done,
            total: total,
          ),
        ),
      );
      if (!current()) return;
      final previous = _pins[index];
      cache.retain(file);
      _pins[index] = file;
      if (previous != null) cache.release(previous);
      _retries.remove(index);
      update(
        ComicPageState(
          status: ComicPageStatus.done,
          path: file.path,
          stamp: await _stampOf(file),
        ),
      );
    } catch (error, stack) {
      if (!current()) return;
      if (token.isCancelled) {
        // Cancelled from Dart (user, page change, forced redo): nothing to retry.
        if (_states[index]?.status == ComicPageStatus.working) {
          _states.remove(index);
          notifyListeners();
        }
        return;
      }
      var failure = error is SourceError
          ? error
          : ComicTranslateError.of(ComicErrorKind.internal);
      if (failure.code == 'CANCELLED') {
        // Cancelled by the native side (memory trim, app in background): queue the
        // page again; the queue is paused in the background and resumes on return.
        final attempts = (_retries[index] ?? 0) + 1;
        if (attempts <= maxNativeRetries) {
          _retries[index] = attempts;
          if (force) _force.add(index);
          _states[index] = const ComicPageState(status: ComicPageStatus.queued);
          _queue.enqueue(index, explicit: true);
          notifyListeners();
          return;
        }
        _retries.remove(index);
        failure = ComicTranslateError.of(ComicErrorKind.interrupted);
      }
      // A vanished or invalid Chinese pack must not leave the hint on zh, or every
      // following page would fail the same way.
      if (failure is ComicTranslateError &&
          (failure.kind == ComicErrorKind.zhPackMissing ||
              (failure.kind == ComicErrorKind.modelInvalid &&
                  failure.zhModel))) {
        _langHint = null;
      }
      AppLog.error(failure, event: 'comic_translate', stack: stack);
      update(ComicPageState(status: ComicPageStatus.failed, error: failure));
    }
  }

  static Future<int> _stampOf(File file) async {
    try {
      final stat = await file.stat();
      return Object.hash(stat.size, stat.modified.microsecondsSinceEpoch);
    } on FileSystemException {
      return 0;
    }
  }

  @override
  void dispose() {
    if (_disposed) return;
    _disposed = true;
    _live--;
    _langHint = null;
    _queue.dispose();
    for (final file in _pins.values) {
      _cache?.release(file);
    }
    _pins.clear();
    final cache = _cache;
    final running = _running.toList();
    unawaited(
      () async {
        await Future.wait(running.map((f) => f.catchError((Object _) {})));
        if (cache != null && _incognito) {
          await _service.disposeTemporary(_id, cache);
        }
        if (_live == 0 && _nativeUsed) {
          _nativeUsed = false;
          await _service.releaseNative();
        }
      }().catchError((Object _) {}),
    );
    super.dispose();
  }
}
