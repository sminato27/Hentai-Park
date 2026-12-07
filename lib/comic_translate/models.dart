import '../core/models.dart';

/// Languages the on-device OCR can read: Japanese (manga-ocr) and Chinese
/// (PP-OCRv5, optional pack).
enum ComicLang {
  ja('ja', 'ja'),

  /// `zh-CN` translates both Traditional and Simplified; Google's `auto` misdetects
  /// Traditional Chinese, so it is never used.
  zh('zh', 'zh-CN');

  const ComicLang(this.code, this.googleSource);

  /// Channel code (`ocrLang`, `langHint`).
  final String code;

  /// Source language sent to Google.
  final String googleSource;

  /// Null for anything but `ja` / `zh`.
  static ComicLang? fromCode(Object? code) =>
      values.where((l) => l.code == code).firstOrNull;
}

/// OCR the user asked for (`AppSettings.comicTranslateSource`): `auto` lets the
/// native side pick per page.
enum ComicSourceMode {
  auto('auto'),
  ja('ja'),
  zh('zh');

  const ComicSourceMode(this.code);

  /// Channel `sourceLang` and cache-key code.
  final String code;

  /// Unknown or empty codes fall back to [auto].
  static ComicSourceMode fromCode(String? code) =>
      values.where((m) => m.code == code).firstOrNull ?? auto;
}

/// Native pipeline stages reported by `progress`, plus the Dart-side network step.
enum ComicStage { decode, detect, ocr, translate, render }

/// Per-page state shown by the reader badge.
enum ComicPageStatus { idle, queued, working, done, failed }

/// What kind of failure a page hit, so the UI can offer the right action.
enum ComicErrorKind {
  /// Device or engine (headless, non-Android) has no comic channel.
  unavailable,

  /// Models missing; the UI offers the download.
  notReady,

  /// The page is Chinese (mode `zh` or detected by `auto`) and the optional Chinese
  /// OCR pack is not downloaded; the UI offers its download.
  zhPackMissing,

  /// A model file failed size/SHA validation; the UI offers re-download.
  modelInvalid,
  tooLarge,
  unsupported,
  decodeFailed,
  outOfMemory,
  ocrFailed,
  cancelled,

  /// The native side stopped the job on its own (memory trim, app in background)
  /// more times than a page is retried.
  interrupted,
  network,

  /// The model download hit a full disk.
  diskFull,

  /// "Download on Wi-Fi only" is on and the device is on mobile data.
  waitingWifi,

  /// A model download redirect left the Hugging Face allowlist.
  untrustedUrl,
  badArgument,
  internal,
}

/// Errors of the comic translation feature. [rawMessage] is always a fixed Chinese
/// localization key (no OCR text, path or URL), so it is safe for diagnostics.
class ComicTranslateError extends SourceError {
  ComicTranslateError(
    this.kind,
    String code,
    String message, {
    this.missing = const [],
    this.model,
    super.status,
    super.params,
    super.diagnostics,
  }) : super(code, message);

  factory ComicTranslateError.of(
    ComicErrorKind kind, {
    List<String> missing = const [],
    String? model,
  }) {
    final (code, message, reason) = switch (kind) {
      ComicErrorKind.unavailable => ('UNSUPPORTED', '此设备不支持漫画翻译', null),
      ComicErrorKind.notReady => ('CONFIG', '漫画翻译模型未下载', null),
      ComicErrorKind.zhPackMissing => ('CONFIG', '这一页是中文，请先下载中文识别模型', null),
      ComicErrorKind.modelInvalid => ('CONFIG', '漫画翻译模型已损坏，请重新下载', null),
      ComicErrorKind.tooLarge => ('UNSUPPORTED', '图片过大，无法翻译', null),
      ComicErrorKind.unsupported => (
        'UNSUPPORTED',
        '不支持翻译此图片（动图、旋转图片或条漫长图）',
        null,
      ),
      ComicErrorKind.decodeFailed => ('PARSE', '图片解码失败，无法翻译', null),
      ComicErrorKind.outOfMemory => (
        'UNSUPPORTED',
        '内存不足，无法翻译此页',
        'LOW_MEMORY',
      ),
      ComicErrorKind.ocrFailed => ('UNKNOWN', '文字识别失败', null),
      ComicErrorKind.cancelled => ('CANCELLED', '已取消', null),
      ComicErrorKind.interrupted => ('UNKNOWN', '翻译被系统中断，请稍后重试', 'LOW_MEMORY'),
      ComicErrorKind.network => ('NETWORK', '翻译请求失败，请检查网络后重试', null),
      ComicErrorKind.diskFull => ('CONFIG', '存储空间不足，无法下载模型', null),
      ComicErrorKind.waitingWifi => ('NETWORK', '等待 Wi-Fi', null),
      ComicErrorKind.untrustedUrl => ('CONFIG', '模型下载地址不受信任', null),
      ComicErrorKind.badArgument => ('CONFIG', '漫画翻译参数无效', null),
      ComicErrorKind.internal => ('UNKNOWN', '漫画翻译失败', null),
    };
    return ComicTranslateError(
      kind,
      code,
      message,
      missing: missing,
      model: model,
      diagnostics: {'reason': ?reason},
    );
  }

  final ComicErrorKind kind;

  /// For [ComicErrorKind.notReady] / [ComicErrorKind.zhPackMissing]: model ids the
  /// native side reported missing.
  final List<String> missing;

  /// For [ComicErrorKind.modelInvalid]: the catalogue id of the bad file, when the
  /// native side reported it (`details.model`). Not logged.
  final String? model;

  /// True when the invalid file belongs to the Chinese pack (`ocr_zh_*`).
  bool get zhModel => model != null && model!.startsWith('ocr_zh_');
}

/// Result of the native `init` call.
class ComicNativeInfo {
  const ComicNativeInfo({
    required this.pipelineVersion,
    required this.modelsDir,
    this.abi = '',
    this.sdk = 0,
    this.memoryClassMb = 0,
    this.lowRam = false,
    this.detectorReady = false,
    this.jaOcrReady = false,
    this.zhOcrReady = false,
  });

  factory ComicNativeInfo.fromMap(Object? raw) {
    if (raw is! Map) throw ComicTranslateError.of(ComicErrorKind.internal);
    final version = raw['pipelineVersion'];
    final dir = raw['modelsDir'];
    if (version is! int || dir is! String || dir.isEmpty) {
      throw ComicTranslateError.of(ComicErrorKind.internal);
    }
    final ocr = raw['ocr'];
    final ja = ocr is Map ? ocr['ja'] : null;
    final zh = ocr is Map ? ocr['zh'] : null;
    return ComicNativeInfo(
      pipelineVersion: version,
      modelsDir: dir,
      abi: raw['abi'] is String ? raw['abi'] as String : '',
      sdk: raw['sdk'] is int ? raw['sdk'] as int : 0,
      memoryClassMb: raw['memoryClassMb'] is int
          ? raw['memoryClassMb'] as int
          : 0,
      lowRam: raw['lowRam'] == true,
      detectorReady: raw['detectorReady'] == true,
      jaOcrReady: ja is Map && ja['ready'] == true,
      zhOcrReady: zh is Map && zh['ready'] == true,
    );
  }

  final int pipelineVersion;
  final String modelsDir;
  final String abi;
  final int sdk;
  final int memoryClassMb;
  final bool lowRam;
  final bool detectorReady;
  final bool jaOcrReady;

  /// ocr.zh.ready: the optional Chinese pack is on disk (size check only).
  final bool zhOcrReady;
}

/// One detected text region. The map is opaque: Dart reads only [id], [kind], [text]
/// and [read], and sends the whole map back to `render`.
class ComicRegion {
  ComicRegion._(this.raw, this.id, this.kind, this.text, this.read);

  static const kinds = {'bubble', 'caption', 'free', 'sfx'};
  static const reads = {'ok', 'unreadable', 'low_conf'};
  static const maxText = 2000;

  /// Validates the fields Dart relies on; everything else is validated by the native
  /// `RegionCodec.fromMap`. Throws [FormatException] on hostile or broken input.
  factory ComicRegion.fromMap(Object? value) {
    if (value is! Map) throw const FormatException('region');
    final id = value['id'], kind = value['kind'];
    final text = value['text'], read = value['read'];
    if (id is! int ||
        id < 0 ||
        kind is! String ||
        !kinds.contains(kind) ||
        text is! String ||
        text.length > maxText ||
        read is! String ||
        !reads.contains(read)) {
      throw const FormatException('region');
    }
    return ComicRegion._(
      Map<String, Object?>.unmodifiable({
        for (final e in value.entries)
          if (e.key is String && e.key != 'translation')
            e.key as String: e.value,
      }),
      id,
      kind,
      text,
      read,
    );
  }

  final Map<String, Object?> raw;
  final int id;
  final String kind;
  final String text;
  final String read;

  /// Regions whose text goes to the translator: readable, non-empty and not SFX.
  bool get translatable => read == 'ok' && kind != 'sfx' && text.trim() != '';

  Map<String, Object?> toRenderMap(String translation) => {
    ...raw,
    'translation': translation.length > maxText
        ? translation.substring(0, maxText)
        : translation,
  };
}

/// Result of `analyze`, also stored as `analysis/*.json`.
class PageAnalysis {
  const PageAnalysis({
    required this.width,
    required this.height,
    required this.pipelineVersion,
    required this.regions,
    this.stats = const {},
    this.ocrLang = ComicLang.ja,
    this.ocrDecided = false,
  });

  static const maxRegions = 200;

  /// Accepts both the channel map and the decoded JSON cache (untrusted).
  /// `ocrLang` and `ocrDecided` are top-level fields (never in `stats`, which keeps
  /// numbers and booleans only); an absent `ocrLang` (pipeline 1 cache) means `ja`.
  factory PageAnalysis.fromMap(Object? raw) {
    if (raw is! Map) throw const FormatException('analysis');
    final width = raw['width'], height = raw['height'];
    final version = raw['pipelineVersion'];
    final regions = raw['regions'];
    final lang = raw['ocrLang'] == null
        ? ComicLang.ja
        : ComicLang.fromCode(raw['ocrLang']);
    final decided = raw['ocrDecided'];
    if (width is! int ||
        height is! int ||
        width <= 0 ||
        height <= 0 ||
        version is! int ||
        regions is! List ||
        regions.length > maxRegions ||
        lang == null ||
        (decided != null && decided is! bool)) {
      throw const FormatException('analysis');
    }
    final parsed = regions.map(ComicRegion.fromMap).toList(growable: false);
    if (parsed.map((r) => r.id).toSet().length != parsed.length) {
      throw const FormatException('analysis');
    }
    final stats = raw['stats'];
    return PageAnalysis(
      width: width,
      height: height,
      pipelineVersion: version,
      regions: parsed,
      ocrLang: lang,
      ocrDecided: decided == true,
      stats: {
        if (stats is Map)
          for (final e in stats.entries)
            if (e.key is String && (e.value is num || e.value is bool))
              e.key as String: e.value,
      },
    );
  }

  final int width;
  final int height;
  final int pipelineVersion;
  final List<ComicRegion> regions;
  final Map<String, Object?> stats;

  /// OCR that read the page; also the translation source language.
  final ComicLang ocrLang;

  /// True when mode `auto` decided [ocrLang] from the page itself (probe); the
  /// session then sends it as `langHint` for the following pages.
  final bool ocrDecided;

  /// True when native stopped OCR early because the time budget ran out.
  bool get ocrBudgetExceeded => stats['ocrBudgetExceeded'] == true;

  Map<String, Object?> toJson() => {
    'width': width,
    'height': height,
    'pipelineVersion': pipelineVersion,
    'ocrLang': ocrLang.code,
    'ocrDecided': ocrDecided,
    'regions': [for (final r in regions) r.raw],
    'stats': stats,
  };
}

/// Result of `render`.
class RenderOutcome {
  const RenderOutcome({
    required this.outputPath,
    required this.width,
    required this.height,
    required this.bytes,
    this.rendered = const [],
    this.skipped = const [],
  });

  factory RenderOutcome.fromMap(Object? raw) {
    if (raw is! Map) throw ComicTranslateError.of(ComicErrorKind.internal);
    final path = raw['outputPath'];
    final width = raw['width'], height = raw['height'], bytes = raw['bytes'];
    if (path is! String || width is! int || height is! int || bytes is! int) {
      throw ComicTranslateError.of(ComicErrorKind.internal);
    }
    final rendered = raw['rendered'];
    final skipped = raw['skipped'];
    return RenderOutcome(
      outputPath: path,
      width: width,
      height: height,
      bytes: bytes,
      rendered: [if (rendered is List) ...rendered.whereType<int>()],
      skipped: [
        if (skipped is List)
          for (final s in skipped)
            if (s is Map && s['id'] is int)
              (
                id: s['id'] as int,
                reason: s['reason'] is String ? s['reason'] as String : '',
              ),
      ],
    );
  }

  final String outputPath;
  final int width;
  final int height;
  final int bytes;
  final List<int> rendered;
  final List<({int id, String reason})> skipped;
}

/// Native progress event (`progress` from Kotlin).
class ComicProgress {
  const ComicProgress(this.jobId, this.stage, this.done, this.total);
  final String jobId;
  final ComicStage stage;
  final int done;
  final int total;

  static ComicProgress? fromMap(Object? raw) {
    if (raw is! Map) return null;
    final job = raw['jobId'], stage = raw['stage'];
    final done = raw['done'], total = raw['total'];
    final parsed = ComicStage.values
        .where((s) => s.name == stage && s != ComicStage.translate)
        .firstOrNull;
    if (job is! String || parsed == null || done is! int || total is! int) {
      return null;
    }
    return ComicProgress(job, parsed, done, total);
  }
}

/// Render style sent to the native side. Bump [version] whenever drawing changes.
class ComicRenderStyle {
  const ComicRenderStyle({this.fontScale = 1.0, this.bold = true});
  static const version = 1;
  final double fontScale;
  final bool bold;
  Map<String, Object?> toMap() => {'fontScale': fontScale, 'bold': bold};
}

/// Immutable state of one page in a session.
class ComicPageState {
  const ComicPageState({
    this.status = ComicPageStatus.idle,
    this.stage,
    this.done = 0,
    this.total = 0,
    this.error,
    this.path,
    this.stamp = 0,
  });

  static const idle = ComicPageState();

  final ComicPageStatus status;
  final ComicStage? stage;
  final int done;
  final int total;
  final SourceError? error;

  /// Translated JPEG, set when [status] is [ComicPageStatus.done].
  final String? path;

  /// Changes when the file at [path] is rewritten (e.g. a forced redo renames a new
  /// JPEG over the same path), so image caches keyed on it do not reuse the old decode.
  final int stamp;

  ComicPageState copyWith({
    ComicPageStatus? status,
    ComicStage? stage,
    int? done,
    int? total,
  }) => ComicPageState(
    status: status ?? this.status,
    stage: stage ?? this.stage,
    done: done ?? this.done,
    total: total ?? this.total,
    error: error,
    path: path,
    stamp: stamp,
  );
}

/// What is still missing before pages can be translated.
class ComicReadiness {
  const ComicReadiness({
    required this.available,
    required this.modelsReady,
    this.lowRam = false,
    this.memoryClassMb = 0,
    this.modelsInvalid = false,
  });

  static const unavailable = ComicReadiness(
    available: false,
    modelsReady: false,
  );

  /// Android with a responding comic channel. Only the Japanese pipeline counts;
  /// the optional Chinese pack has its own store (`ComicTranslateService.zhModels`).
  final bool available;
  final bool modelsReady;
  final bool modelsInvalid;

  /// The device is low on memory; the UI warns but does not block.
  final bool lowRam;
  final int memoryClassMb;
  bool get ready => available && modelsReady;
}
