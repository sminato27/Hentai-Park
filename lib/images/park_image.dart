import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:isolate';
import 'dart:ui' as ui;

import 'package:dio/dio.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter/painting.dart';

import '../core/models.dart';
import '../engine/cancellation.dart';
import '../engine/source_manager.dart';
import 'crop_borders.dart';
import 'image_decryption.dart';
import 'image_network.dart';
import 'image_store.dart';
import 'image_tasks.dart';

/// Loads an image for a source: direct URL, or a page resolved lazily through the source
/// (`resolveImage`), with the source's default headers and an optional pixel transform.
@immutable
class ParkImage extends ImageProvider<ParkImage> {
  const ParkImage({
    required this.source,
    this.url = '',
    this.headers = const {},
    this.cacheKey,
    this.fallbacks = const [],
    this.transform,
    this.decryption,
    this.lazy,
    this.highPriority = false,
    this.localPath,
    this.crop = false,
    this.translatedPath,
    this.translatedStamp = 0,
  });

  /// A direct image (cover, thumbnail or page with a known URL).
  factory ParkImage.url(
    String source,
    String url, {
    Map<String, String>? headers,
  }) {
    if (url.startsWith('file://')) {
      return ParkImage(source: source, localPath: Uri.parse(url).toFilePath());
    }
    final m = SourceManager.instance.manifest(source);
    return ParkImage(
      source: source,
      url: url,
      headers: {...?m?.imageHeaders, ...?headers},
      decryption: ImageDecryption.fromJson(m?.json['imageDecrypt']),
    );
  }

  /// A reader page. Pages without a URL are resolved through the source on first load.
  factory ParkImage.page(
    String source,
    String workId,
    String? chapterId,
    int index,
    PageImage page, {
    bool crop = false,
    String? translatedPath,
    int translatedStamp = 0,
  }) {
    final m = SourceManager.instance.manifest(source);
    if (page.url.startsWith('file://')) {
      return ParkImage(
        source: source,
        localPath: Uri.parse(page.url).toFilePath(),
        transform: page.transform,
        crop: crop,
        translatedPath: translatedPath,
        translatedStamp: translatedStamp,
      );
    }
    return ParkImage(
      source: source,
      url: page.url,
      headers: {...?m?.imageHeaders, ...page.headers},
      decryption: ImageDecryption.fromJson(m?.json['imageDecrypt']),
      cacheKey:
          page.cacheKey ??
          (page.needsResolve
              ? '$source:$workId:${chapterId ?? ''}:$index'
              : null),
      fallbacks: page.fallbacks,
      transform: page.transform,
      lazy: page.needsResolve
          ? LazyPage(workId, chapterId, index, page.token)
          : null,
      highPriority: true,
      crop: crop,
      translatedPath: translatedPath,
      translatedStamp: translatedStamp,
    );
  }

  final String source;
  final String url;
  final Map<String, String> headers;
  final String? cacheKey;
  final List<String> fallbacks;
  final Map<String, dynamic>? transform;
  final ImageDecryption? decryption;
  final LazyPage? lazy;
  final bool highPriority;
  final String? localPath;

  /// Trim uniform page margins after decoding (reader "crop borders").
  final bool crop;

  /// Translated rendition of this page (comic translation cache). Already unscrambled;
  /// [crop] still applies. When it cannot be read, it is deleted and the original is
  /// shown. Does not change [identity].
  final String? translatedPath;

  /// Version of the file at [translatedPath] (size and modification time). A redo that
  /// renames a new file over the same path changes it, so the image cache decodes the
  /// new file. Ignored when [translatedPath] is null.
  final int translatedStamp;

  String get identity =>
      localPath ?? decryption?.cacheKey(cacheKey ?? url) ?? cacheKey ?? url;

  @override
  Future<ParkImage> obtainKey(ImageConfiguration configuration) =>
      SynchronousFuture(this);

  @override
  ImageStreamCompleter loadImage(ParkImage key, ImageDecoderCallback decode) {
    return MultiFrameImageStreamCompleter(
      codec: _loadCodec(decode),
      scale: 1,
      debugLabel: identity,
    );
  }

  Future<ui.Codec> _loadCodec(ImageDecoderCallback decode) async {
    if (translatedPath case final path?) {
      final translated = await _loadTranslated(path, decode);
      if (translated != null) return _process(translated, 0);
    }
    ui.Codec? codec;
    for (var attempt = 0; attempt < 2; attempt++) {
      final bytes = await loadBytes(priority: ImagePriority.visible);
      try {
        codec = await decode(await ui.ImmutableBuffer.fromUint8List(bytes));
        // Some decoders accept the header and fail only on the first frame.
        codec = _ReadyCodec(codec, await codec.getNextFrame());
        break;
      } catch (_) {
        codec?.dispose();
        codec = null;
        if (localPath != null || attempt > 0) rethrow;
        await ImageStore.instance.invalidate(identity, partition: source);
      }
    }
    return _process(codec!, _segments);
  }

  /// Decodes the translated rendition; on any failure deletes only that file (never
  /// the image cache entry) so the caller falls back to the original.
  Future<ui.Codec?> _loadTranslated(
    String path,
    ImageDecoderCallback decode,
  ) async {
    ui.Codec? codec;
    try {
      final bytes = await File(path).readAsBytes();
      codec = await decode(await ui.ImmutableBuffer.fromUint8List(bytes));
      return _ReadyCodec(codec, await codec.getNextFrame());
    } catch (_) {
      codec?.dispose();
      try {
        await File(path).delete();
      } catch (_) {}
      return null;
    }
  }

  Future<ui.Codec> _process(ui.Codec decoded, int segments) async {
    if (segments <= 1 && !crop) return decoded;
    if (decoded.frameCount > 1) return decoded; // animated: leave untouched
    final frame = await decoded.getNextFrame();
    decoded.dispose();
    var image = frame.image;
    if (segments > 1) image = await unscrambleStrips(image, segments);
    if (crop) image = await cropBorders(image);
    return _SingleFrameCodec(image);
  }

  int get _segments {
    final t = transform;
    if (t == null || t['type'] != 'unscramble-strips') return 0;
    return (t['segments'] as num?)?.toInt() ?? 0;
  }

  /// The bytes of the image as displayed: raw file bytes when no processing applies, otherwise
  /// the restored / cropped image encoded as PNG (used for saving and sharing pages).
  /// With [translatedPath], the translated JPEG (falling back to the original when it
  /// cannot be read).
  Future<Uint8List> displayBytes() async {
    if (translatedPath case final path? when !crop) {
      try {
        return await File(path).readAsBytes();
      } catch (_) {}
    }
    if (translatedPath == null && _segments <= 1 && !crop) return loadBytes();
    final codec = await _loadCodec(
      (buffer, {getTargetSize}) => ui.instantiateImageCodecFromBuffer(buffer),
    );
    final frame = await codec.getNextFrame();
    codec.dispose();
    final data = await frame.image.toByteData(format: ui.ImageByteFormat.png);
    frame.image.dispose();
    return data!.buffer.asUint8List();
  }

  /// Original bytes after unscrambling and before cropping (input of comic
  /// translation). Unscrambled pages are re-encoded as PNG.
  Future<Uint8List> pristineBytes({
    CancelToken? cancelToken,
    ImagePriority? priority,
  }) async {
    final bytes = await loadBytes(cancelToken: cancelToken, priority: priority);
    final segments = _segments;
    if (segments <= 1) return bytes;
    final codec = await ui.instantiateImageCodec(bytes);
    try {
      if (codec.frameCount > 1) return bytes;
      final frame = await codec.getNextFrame();
      final image = await unscrambleStrips(frame.image, segments);
      try {
        final data = await image.toByteData(format: ui.ImageByteFormat.png);
        return data!.buffer.asUint8List();
      } finally {
        image.dispose();
      }
    } finally {
      codec.dispose();
    }
  }

  /// Raw (still scrambled) bytes; also used by the downloader.
  Future<Uint8List> loadBytes({
    CancelToken? cancelToken,
    ImagePriority? priority,
  }) async {
    final requestedPriority =
        priority ??
        (highPriority ? ImagePriority.visible : ImagePriority.background);
    if (cancelToken?.cancelError case final error?) throw error;
    if (localPath != null) {
      final bytes = await File(localPath!).readAsBytes();
      if (cancelToken?.cancelError case final error?) throw error;
      return bytes;
    }
    final lazyPage = lazy;
    if (lazyPage == null) {
      return ImageStore.instance.load(
        manifest: SourceManager.instance.manifest(source),
        url: url,
        headers: headers,
        cacheKey: cacheKey,
        fallbacks: fallbacks,
        decryption: decryption,
        priority: requestedPriority,
        partition: source,
        cancelToken: cancelToken,
      );
    }
    return _lazyTasks.run(
      jsonEncode([
        source,
        identity,
        lazyPage.token,
        imageTransportGeneration(source),
      ]),
      (token, priority) => _loadLazy(lazyPage, token, priority),
      priority: requestedPriority,
      cancelToken: cancelToken,
      onPromoted: () {
        _resolving.refresh();
        ImageStore.instance.refreshPriorities();
      },
    );
  }

  static final _lazyTasks = ImageTasks<Uint8List>();
  static final _resolving = ImageScheduler(hostLimit: () => 2, maximum: 4);

  Future<Uint8List> _loadLazy(
    LazyPage lazyPage,
    CancelToken cancelToken,
    ImagePriority Function() priority,
  ) async {
    final generation = imageTransportGeneration(source);
    final hit = await ImageStore.instance.cached(identity, partition: source);
    if (cancelToken.cancelError case final error?) throw error;
    if (hit != null) return hit;
    Object? lastError;
    for (var retry = 0; retry < 3; retry++) {
      if (cancelToken.cancelError case final error?) throw error;
      try {
        final release = await _resolving.acquire(
          source,
          priority: priority,
          token: cancelToken,
        );
        late PageImage page;
        try {
          page = await awaitCancelled(
            SourceManager.instance.resolveImage(
              source,
              id: lazyPage.workId,
              chapterId: lazyPage.chapterId,
              index: lazyPage.index,
              token: lazyPage.token,
              retry: retry,
              cancelToken: cancelToken,
            ),
            cancelToken,
          );
        } finally {
          release();
        }
        if (generation != imageTransportGeneration(source)) {
          throw SourceError('CANCELLED', '媒体会话已关闭');
        }
        return await ImageStore.instance.load(
          manifest: SourceManager.instance.manifest(source),
          url: page.url,
          headers: {...headers, ...page.headers},
          cacheKey: cacheKey,
          fallbacks: page.fallbacks,
          decryption: decryption,
          priority: priority(),
          priorityOf: priority,
          partition: source,
          cancelToken: cancelToken,
        );
      } on SourceError catch (e) {
        lastError = e;
        if (e.code == 'BLOCKED' ||
            e.code == 'LOGIN_REQUIRED' ||
            e.code == 'NOT_FOUND' ||
            e.code == 'CANCELLED' ||
            e.code == 'CONFIG') {
          rethrow;
        }
      }
    }
    throw lastError ?? SourceError('NETWORK', '图片加载失败');
  }

  @override
  bool operator ==(Object other) =>
      other is ParkImage &&
      other.source == source &&
      other.identity == identity &&
      other.crop == crop &&
      other.translatedPath == translatedPath &&
      (translatedPath == null || other.translatedStamp == translatedStamp) &&
      mapEquals(other.transform, transform);

  @override
  int get hashCode => translatedPath == null
      ? Object.hash(source, identity, crop)
      : Object.hash(source, identity, crop, translatedPath, translatedStamp);

  @override
  String toString() => 'ParkImage($source, $identity)';
}

@immutable
class LazyPage {
  const LazyPage(this.workId, this.chapterId, this.index, this.token);
  final String workId;
  final String? chapterId;
  final int index;
  final String? token;
}

/// Reassembles an image cut into [segments] horizontal strips stored in reverse order (JMComic).
/// Strip heights are floor(h / n) with the remainder added to the (source) first strip.
Future<ui.Image> unscrambleStrips(ui.Image src, int segments) async {
  final w = src.width.toDouble();
  final h = src.height;
  final base = h ~/ segments;
  final over = h % segments;
  final recorder = ui.PictureRecorder();
  final canvas = ui.Canvas(recorder);
  final paint = ui.Paint()..filterQuality = ui.FilterQuality.none;
  for (var i = 0; i < segments; i++) {
    var move = base;
    final ySrc = h - base * (i + 1) - over;
    var yDst = base * i;
    if (i == 0) {
      move += over;
    } else {
      yDst += over;
    }
    canvas.drawImageRect(
      src,
      ui.Rect.fromLTWH(0, ySrc.toDouble(), w, move.toDouble()),
      ui.Rect.fromLTWH(0, yDst.toDouble(), w, move.toDouble()),
      paint,
    );
  }
  final picture = recorder.endRecording();
  final out = await picture.toImage(src.width, h);
  picture.dispose();
  src.dispose();
  return out;
}

/// Crops uniform margins off [src] (detection runs on a background isolate). Returns [src] unchanged
/// when there is nothing to crop.
Future<ui.Image> cropBorders(ui.Image src) async {
  final data = await src.toByteData();
  if (data == null) return src;
  final w = src.width, h = src.height;
  final rect = await compute(_detect, (
    TransferableTypedData.fromList([data.buffer.asUint8List()]),
    w,
    h,
  ));
  if (rect == null) return src;
  final recorder = ui.PictureRecorder();
  final canvas = ui.Canvas(recorder);
  canvas.drawImageRect(
    src,
    ui.Rect.fromLTRB(
      rect.left.toDouble(),
      rect.top.toDouble(),
      rect.right.toDouble(),
      rect.bottom.toDouble(),
    ),
    ui.Rect.fromLTWH(0, 0, rect.width.toDouble(), rect.height.toDouble()),
    ui.Paint()..filterQuality = ui.FilterQuality.none,
  );
  final picture = recorder.endRecording();
  final out = await picture.toImage(rect.width, rect.height);
  picture.dispose();
  src.dispose();
  return out;
}

CropRect? _detect((TransferableTypedData, int, int) args) =>
    detectContentRect(args.$1.materialize().asUint8List(), args.$2, args.$3);

class _SingleFrameCodec implements ui.Codec {
  _SingleFrameCodec(this._image);
  final ui.Image _image;

  @override
  int get frameCount => 1;
  @override
  int get repetitionCount => 0;
  @override
  Future<ui.FrameInfo> getNextFrame() async => _Frame(_image.clone());
  @override
  void dispose() => _image.dispose();
}

class _ReadyCodec implements ui.Codec {
  _ReadyCodec(this._codec, this._first);
  final ui.Codec _codec;
  ui.FrameInfo? _first;
  @override
  int get frameCount => _codec.frameCount;
  @override
  int get repetitionCount => _codec.repetitionCount;
  @override
  Future<ui.FrameInfo> getNextFrame() async {
    final first = _first;
    _first = null;
    return first ?? await _codec.getNextFrame();
  }

  @override
  void dispose() {
    _first?.image.dispose();
    _first = null;
    _codec.dispose();
  }
}

class _Frame implements ui.FrameInfo {
  _Frame(this.image);
  @override
  final ui.Image image;
  @override
  Duration get duration => Duration.zero;
}
