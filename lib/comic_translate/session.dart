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
    this._engine,
  }) : _service = service ?? ComicTranslateService.instance,
       _incognito = incognito ?? AppSettings.instance.incognito,
       _target =
           target ??
           ComicTranslateService.resolveTarget(
             AppSettings.instance.comicTranslateTarget,
           ),
       _auto = autoTranslate ?? AppSettings.instance.comicTranslateAuto {
    _queue = ComicTranslateQueue(run: _run, onDropped: _dropped);
  }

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
    _states[index] = const ComicPageState(status: ComicPageStatus.queued);
    _queue.enqueue(index, explicit: true);
    notifyListeners();
  }

  void retry(int index) => translatePage(index);

  /// Cancels queued and running pages; finished pages stay.
  void cancelAll() {
    _queue.cancelAll();
    for (final e in _states.entries.toList()) {
      if (e.value.status == ComicPageStatus.working) {
        _states[e.key] = ComicPageState.idle;
      }
    }
    notifyListeners();
  }

  Future<ComicReadiness> readiness() => _service.readiness();

  ComicTranslateCache get _sessionCache =>
      _cache ??= _incognito ? _service.temporaryCache(_id) : _service.cache;

  void _resetPages() {
    _generation++;
    _queue.cancelAll();
    _force.clear();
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
    final force = _force.remove(index);
    try {
      final bytes = await _pageBytes(index, token);
      if (token.isCancelled) {
        throw ComicTranslateError.of(ComicErrorKind.cancelled);
      }
      final cache = _sessionCache;
      final file = await _service.translatePage(
        bytes: bytes,
        target: target,
        cache: cache,
        cancelToken: token,
        priority: priority,
        engine: _engine,
        force: force,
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
      update(ComicPageState(status: ComicPageStatus.done, path: file.path));
    } catch (error, stack) {
      if (!current()) return;
      final cancelled =
          token.isCancelled ||
          (error is SourceError && error.code == 'CANCELLED');
      if (cancelled) {
        if (_states[index]?.status == ComicPageStatus.working) {
          _states.remove(index);
          notifyListeners();
        }
        return;
      }
      final failure = error is SourceError
          ? error
          : ComicTranslateError.of(ComicErrorKind.internal);
      AppLog.error(failure, event: 'comic_translate', stack: stack);
      update(ComicPageState(status: ComicPageStatus.failed, error: failure));
    }
  }

  @override
  void dispose() {
    if (_disposed) return;
    _disposed = true;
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
        if (_cache != null) await _service.releaseNative();
      }().catchError((Object _) {}),
    );
    super.dispose();
  }
}
