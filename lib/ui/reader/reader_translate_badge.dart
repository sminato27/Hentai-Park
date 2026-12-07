import 'package:flutter/material.dart';

import '../../comic_translate/models.dart';
import '../../core/localization.dart';
import '../../core/models.dart';
import '../kit/kit.dart';
import '../theme.dart';

/// Name of a translation stage shown while a page is being translated.
String comicStageLabel(ComicStage? stage) => switch (stage) {
  ComicStage.decode || null => tr('读取图片'),
  ComicStage.detect => tr('检测文字'),
  ComicStage.ocr => tr('识别文字'),
  ComicStage.translate => tr('翻译文字'),
  ComicStage.render => tr('绘制译文'),
};

/// Whether a failed page needs the models (download or re-download, including the
/// Chinese pack) instead of a retry.
bool comicNeedsModels(SourceError? error) =>
    error is ComicTranslateError &&
    (error.kind == ComicErrorKind.notReady ||
        error.kind == ComicErrorKind.modelInvalid ||
        error.kind == ComicErrorKind.zhPackMissing);

/// Translation state of one page, drawn in its top corner. Only built when the reader has a
/// translation session; an idle page shows nothing.
class PageTranslateBadge extends StatelessWidget {
  const PageTranslateBadge({
    super.key,
    required this.state,
    required this.showsOriginal,
    required this.onRetry,
    required this.onToggleOriginal,
    required this.onOpenSettings,
  });

  final ComicPageState state;

  /// The page has a translation but the original is displayed.
  final bool showsOriginal;
  final VoidCallback onRetry;
  final VoidCallback onToggleOriginal;

  /// Opens the translation sheet (missing or damaged models).
  final VoidCallback onOpenSettings;

  @override
  Widget build(BuildContext context) {
    switch (state.status) {
      case ComicPageStatus.idle:
        return const SizedBox.shrink();
      case ComicPageStatus.queued:
        return _Pill(
          icon: const Icon(Icons.schedule_rounded),
          label: tr('排队中'),
        );
      case ComicPageStatus.working:
        final stage = comicStageLabel(state.stage);
        final count = state.total > 1 && state.stage != ComicStage.decode
            ? ' ${state.done}/${state.total}'
            : '';
        return _Pill(
          icon: const SizedBox.square(
            dimension: 14,
            child: CircularProgressIndicator(
              strokeWidth: 2,
              color: Scrims.onScrim,
            ),
          ),
          label: '$stage$count',
        );
      case ComicPageStatus.failed:
        final needsModels = comicNeedsModels(state.error);
        return _Tappable(
          tooltip: needsModels ? tr('下载模型') : tr('点按重试'),
          onTap: needsModels ? onOpenSettings : onRetry,
          child: _Pill(
            icon: const Icon(Icons.error_outline_rounded),
            label: tr('翻译失败'),
          ),
        );
      case ComicPageStatus.done:
        return _Tappable(
          tooltip: showsOriginal ? tr('显示译图') : tr('显示原图'),
          onTap: onToggleOriginal,
          child: _Pill(
            icon: Icon(
              showsOriginal ? Icons.image_outlined : Icons.translate_rounded,
            ),
          ),
        );
    }
  }
}

/// At least 48 dp of touch target around the visual pill.
class _Tappable extends StatelessWidget {
  const _Tappable({
    required this.tooltip,
    required this.onTap,
    required this.child,
  });
  final String tooltip;
  final VoidCallback onTap;
  final Widget child;

  @override
  Widget build(BuildContext context) => Tooltip(
    message: tooltip,
    child: Semantics(
      button: true,
      label: tooltip,
      excludeSemantics: true,
      child: GestureDetector(
        behavior: HitTestBehavior.opaque,
        onTap: onTap,
        child: ConstrainedBox(
          constraints: const BoxConstraints(minWidth: 48, minHeight: 48),
          child: Align(widthFactor: 1, heightFactor: 1, child: child),
        ),
      ),
    ),
  );
}

class _Pill extends StatelessWidget {
  const _Pill({required this.icon, this.label});
  final Widget icon;
  final String? label;

  @override
  Widget build(BuildContext context) => DecoratedBox(
    decoration: const ShapeDecoration(color: Scrims.strong, shape: Radii.pill),
    child: Padding(
      padding: const EdgeInsets.symmetric(horizontal: Gap.s, vertical: Gap.xs),
      child: IconTheme.merge(
        data: const IconThemeData(color: Scrims.onScrim, size: 16),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            icon,
            if (label != null) ...[
              const SizedBox(width: Gap.xs),
              Flexible(
                child: Text(
                  label!,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: context.text.labelSmall?.copyWith(
                    color: Scrims.onScrim,
                    fontFeatures: const [FontFeature.tabularFigures()],
                  ),
                ),
              ),
            ],
          ],
        ),
      ),
    ),
  );
}
