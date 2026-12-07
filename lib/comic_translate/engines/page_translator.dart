import 'package:dio/dio.dart' show CancelToken;

import '../models.dart';

/// One region of a page, in reading order.
class PageTextItem {
  const PageTextItem({
    required this.id,
    required this.text,
    this.kind = 'bubble',
    this.vertical = false,
  });

  final int id;
  final String text;
  final String kind;
  final bool vertical;
}

class PageRequest {
  const PageRequest({
    required this.source,
    required this.target,
    required this.items,
  });

  /// Language the page was read in (`PageAnalysis.ocrLang`).
  final ComicLang source;

  /// Google language code from `PublicContract.translationLanguages`.
  final String target;
  final List<PageTextItem> items;
}

/// A translation engine for whole pages. Only the recognized text is sent; never
/// the image.
abstract interface class PageTranslator {
  /// Engine id (`google`).
  String get id;

  /// Part of the render cache key; must change when output can change. Never
  /// contains URLs or credentials.
  String get fingerprint;

  bool get online;

  /// Returns region id to translated text. Missing ids are rendered untouched.
  Future<Map<int, String>> translatePage(
    PageRequest request, {
    CancelToken? cancelToken,
  });
}
