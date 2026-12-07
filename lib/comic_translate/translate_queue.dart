import 'dart:async';

import 'package:dio/dio.dart' show CancelToken;

typedef ComicQueueJob = Future<void> Function(
  int index,
  CancelToken token,
  double Function() priority,
);

/// Page jobs of one reader session. Up to [maxActive] jobs run at once so the next
/// page can use the native stage while another waits on the network (the native
/// stage itself is serialized by the service). The next job is always the one
/// closest to the visible page, pages ahead first.
class ComicTranslateQueue {
  ComicTranslateQueue({
    required this.run,
    this.maxActive = 2,
    this.window = 2,
    this.onDropped,
  });

  final ComicQueueJob run;
  final int maxActive;

  /// Automatic translation covers the visible page and at most [window] ahead.
  final int window;

  /// Called for waiting pages removed by [setVisible] or [cancelAll].
  final void Function(int index)? onDropped;

  final _waiting = <int, bool>{}; // index -> explicit
  final _active = <int, CancelToken>{};
  final _again = <int, bool>{};
  int _visible = 0;
  bool _paused = false;
  bool _disposed = false;

  int get visible => _visible;
  bool get paused => _paused;
  set paused(bool value) {
    if (_paused == value) return;
    _paused = value;
    _pump();
  }

  bool isWaiting(int index) => _waiting.containsKey(index);
  bool isActive(int index) => _active.containsKey(index);
  Iterable<int> get waiting => _waiting.keys;
  Iterable<int> get active => _active.keys;

  /// Lower is sooner. Pages ahead of the visible one win ties over pages behind.
  double priorityOf(int index) {
    final d = index - _visible;
    return d >= 0 ? d.toDouble() : -d + 0.5;
  }

  bool inWindow(int index) => index >= _visible && index <= _visible + window;

  /// Queues [index]. Explicit requests (user taps) survive page changes; automatic
  /// ones are dropped once they leave the window.
  void enqueue(int index, {bool explicit = false}) {
    if (_disposed) return;
    if (_active.containsKey(index)) {
      // Running (e.g. being cancelled for a forced redo): queue again afterwards.
      _again[index] = explicit || (_again[index] ?? false);
      return;
    }
    _waiting[index] = explicit || (_waiting[index] ?? false);
    _pump();
  }

  void setVisible(int index) {
    _visible = index;
    final dropped = [
      for (final e in _waiting.entries)
        if (!e.value && !inWindow(e.key)) e.key,
    ];
    for (final i in dropped) {
      _waiting.remove(i);
      onDropped?.call(i);
    }
    _pump();
  }

  void cancel(int index) {
    if (_waiting.remove(index) != null) onDropped?.call(index);
    _active[index]?.cancel('page cancelled');
  }

  void cancelAll() {
    final waiting = _waiting.keys.toList();
    _waiting.clear();
    _again.clear();
    waiting.forEach(onDropped ?? (_) {});
    for (final token in _active.values) {
      token.cancel('session cancelled');
    }
  }

  void dispose() {
    _disposed = true;
    cancelAll();
  }

  void _pump() {
    while (!_disposed &&
        !_paused &&
        _active.length < maxActive &&
        _waiting.isNotEmpty) {
      var next = _waiting.keys.first;
      for (final i in _waiting.keys) {
        if (priorityOf(i) < priorityOf(next)) next = i;
      }
      _waiting.remove(next);
      final token = CancelToken();
      _active[next] = token;
      final index = next;
      unawaited(
        Future.sync(() => run(index, token, () => priorityOf(index)))
            .catchError((Object _) {})
            .whenComplete(() {
              if (identical(_active[index], token)) _active.remove(index);
              if (_again.remove(index) case final explicit? when !_disposed) {
                _waiting[index] = explicit || (_waiting[index] ?? false);
              }
              _pump();
            }),
      );
    }
  }
}
