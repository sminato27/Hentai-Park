import 'dart:async';

import 'package:dio/dio.dart' show CancelToken;

import '../../core/models.dart';
import '../../core/translator.dart';
import '../../engine/cancellation.dart';
import '../models.dart';
import 'page_translator.dart';

typedef GoogleTextTranslate = Future<String> Function(
  String text,
  String target,
  String source,
);

/// Google web translation (the endpoint the app already uses). One request per page:
/// items are sent as numbered lines (`[1] …`) and the reply is split on the same
/// markers. When the split does not match or the batch is rejected (HTTP 400/414),
/// each item is sent alone (one at a time).
class GooglePageTranslator implements PageTranslator {
  GooglePageTranslator({
    GoogleTextTranslate? translate,
    this.rateLimitWait = const Duration(seconds: 30),
    this.maxBatchChars = 500,
  }) : _translate = translate ?? _defaultTranslate;

  final GoogleTextTranslate _translate;
  final Duration rateLimitWait;

  /// Keeps the GET query within URL limits (CJK text is percent-encoded to about nine
  /// bytes per character, so 500 characters stay near 5 KB); larger pages use several
  /// batches.
  final int maxBatchChars;

  static DateTime? _rateLimitedUntil;

  static Future<String> _defaultTranslate(
    String text,
    String target,
    String source,
  ) => Translator.instance.translateText(text, target, source: source);

  @override
  String get id => 'google';

  @override
  String get fingerprint => 'google:2';

  @override
  bool get online => true;

  static final _marker = RegExp(r'^\s*[\[［【⟦]\s*(\d{1,3})\s*[\]］】⟧]\s*(.*)$');

  /// Builds the request text for [texts]: one `[n] text` line per item.
  static String encodeBatch(List<String> texts) => [
    for (var i = 0; i < texts.length; i++)
      '[${i + 1}] ${texts[i].replaceAll(RegExp(r'\s*\n\s*'), ' ').trim()}',
  ].join('\n');

  /// Splits a translated batch; null unless markers 1..[count] appear once, in order.
  static List<String>? decodeBatch(String reply, int count) {
    final out = <String>[];
    for (final line in reply.split('\n')) {
      final match = _marker.firstMatch(line);
      if (match != null) {
        if (int.parse(match[1]!) != out.length + 1) return null;
        out.add(match[2]!.trim());
      } else if (out.isNotEmpty && line.trim().isNotEmpty) {
        out[out.length - 1] = '${out.last} ${line.trim()}'.trim();
      } else if (line.trim().isNotEmpty) {
        return null;
      }
    }
    return out.length == count ? out : null;
  }

  @override
  Future<Map<int, String>> translatePage(
    PageRequest request, {
    CancelToken? cancelToken,
  }) async {
    final items = request.items.where((i) => i.text.trim().isNotEmpty).toList();
    final out = <int, String>{};
    for (final batch in _batches(items)) {
      final texts = [for (final item in batch) item.text];
      List<String>? parts;
      if (batch.length > 1) {
        try {
          final reply = await _send(
            encodeBatch(texts),
            request.target,
            request.source.googleSource,
            cancelToken,
          );
          parts = decodeBatch(reply, batch.length);
        } on ComicTranslateError catch (error) {
          // URL too long or request refused as a whole: retry item by item.
          if (error.status != 400 && error.status != 414) rethrow;
        }
      }
      if (parts == null) {
        parts = [];
        for (final text in texts) {
          parts.add(
            (await _send(
              text.replaceAll(RegExp(r'\s*\n\s*'), ' ').trim(),
              request.target,
              request.source.googleSource,
              cancelToken,
            )).trim(),
          );
        }
      }
      for (var i = 0; i < batch.length; i++) {
        if (parts[i].isNotEmpty) out[batch[i].id] = parts[i];
      }
    }
    return out;
  }

  Iterable<List<PageTextItem>> _batches(List<PageTextItem> items) sync* {
    var current = <PageTextItem>[];
    var chars = 0;
    for (final item in items) {
      final length = item.text.length + 8;
      if (current.isNotEmpty && chars + length > maxBatchChars) {
        yield current;
        current = [];
        chars = 0;
      }
      current.add(item);
      chars += length;
    }
    if (current.isNotEmpty) yield current;
  }

  Future<String> _send(
    String text,
    String target,
    String source,
    CancelToken? token,
  ) async {
    for (var attempt = 0; ; attempt++) {
      await _waitRateLimit(token);
      if (token?.cancelError != null) {
        throw ComicTranslateError.of(ComicErrorKind.cancelled);
      }
      try {
        return await awaitCancelled(_translate(text, target, source), token);
      } on SourceError catch (error) {
        if (token?.cancelError != null) {
          throw ComicTranslateError.of(ComicErrorKind.cancelled);
        }
        if (error.status != 429 || attempt >= 1) {
          if (error is ComicTranslateError) rethrow;
          throw ComicTranslateError(
            ComicErrorKind.network,
            error.code == 'NETWORK' ? 'NETWORK' : 'UNKNOWN',
            error.rawMessage,
            status: error.status,
            params: error.params,
          );
        }
        _rateLimitedUntil = DateTime.now().add(rateLimitWait);
      } catch (error) {
        if (token?.cancelError != null) {
          throw ComicTranslateError.of(ComicErrorKind.cancelled);
        }
        if (error is ComicTranslateError) rethrow;
        throw ComicTranslateError.of(ComicErrorKind.network);
      }
    }
  }

  static Future<void> _waitRateLimit(CancelToken? token) async {
    final until = _rateLimitedUntil;
    if (until == null) return;
    final wait = until.difference(DateTime.now());
    if (wait <= Duration.zero) {
      _rateLimitedUntil = null;
      return;
    }
    try {
      await awaitCancelled(Future<void>.delayed(wait), token);
    } catch (_) {
      throw ComicTranslateError.of(ComicErrorKind.cancelled);
    }
  }
}
