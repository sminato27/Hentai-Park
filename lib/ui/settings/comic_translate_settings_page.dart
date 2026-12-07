import 'dart:async';

import 'package:flutter/material.dart';

import '../../comic_translate/model_store.dart';
import '../../comic_translate/models.dart';
import '../../comic_translate/session.dart';
import '../../comic_translate/translate_service.dart';
import '../../core/localization.dart';
import '../../core/settings.dart';
import '../../core/translation_options.dart';
import '../kit/kit.dart';
import '../theme.dart';
import 'settings_rows.dart';

/// Settings → Reading → Comic translation: source and target language, translate on open,
/// models (Japanese and optional Chinese pack) and cache. Only reachable when `PlatformCapabilities.comicTranslation` is true.
class ComicTranslateSettingsPage extends StatefulWidget {
  const ComicTranslateSettingsPage({super.key});

  @override
  State<ComicTranslateSettingsPage> createState() =>
      _ComicTranslateSettingsPageState();
}

class _ComicTranslateSettingsPageState
    extends State<ComicTranslateSettingsPage> {
  int? _cacheSize;
  bool _clearing = false;

  @override
  void initState() {
    super.initState();
    unawaited(_measure());
  }

  Future<void> _measure() async {
    int size;
    try {
      size = await ComicTranslateService.instance.cacheSize();
    } catch (_) {
      size = 0;
    }
    if (mounted) setState(() => _cacheSize = size);
  }

  Future<void> _clear() async {
    if (_clearing) return;
    setState(() => _clearing = true);
    try {
      await ComicTranslateService.instance.clearCache();
      if (mounted) context.toast(tr('缓存已清除'));
    } catch (_) {
      if (mounted) context.toast(tr('操作失败，请重试'));
    } finally {
      await _measure();
      if (mounted) setState(() => _clearing = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final size = _cacheSize;
    return Scaffold(
      appBar: AppBar(title: Text(tr('漫画翻译'))),
      body: SettingsBody(
        child: ListView(
          padding: const EdgeInsets.only(bottom: Gap.xxl),
          children: [
            const Padding(
              padding: EdgeInsets.fromLTRB(Gap.page, Gap.s, Gap.page, 0),
              child: ComicTranslateLowRamNote(),
            ),
            const RowGroup(
              children: [
                ComicTranslateSourceChoice(),
                ComicTranslateTargetChoice(),
                ComicTranslateAutoSwitch(),
              ],
            ),
            RowGroup(title: tr('翻译模型'), children: const [ComicModelSection()]),
            RowGroup(
              title: tr('中文识别模型'),
              children: const [ComicModelSection(pack: ComicModelPack.chinese)],
            ),
            RowGroup(
              children: [
                ListRow(
                  leading: const Icon(Icons.cached_rounded),
                  title: tr('漫画翻译缓存'),
                  titleMaxLines: null,
                  subtitle: size == null ? tr('计算中…') : formatBytes(size),
                  trailing: SelectionContainer.disabled(
                    child: OutlinedButton(
                      onPressed: _clearing || size == null ? null : _clear,
                      child: Text(tr('清除'), overflow: TextOverflow.ellipsis),
                    ),
                  ),
                ),
              ],
            ),
            const Padding(
              padding: EdgeInsets.fromLTRB(Gap.page, Gap.m, Gap.page, 0),
              child: ComicTranslatePrivacyNote(),
            ),
          ],
        ),
      ),
    );
  }
}

/// What leaves the device: only the recognised text, sent to Google Translate.
class ComicTranslatePrivacyNote extends StatelessWidget {
  const ComicTranslatePrivacyNote({super.key});

  @override
  Widget build(BuildContext context) => ComicTranslateNote(
    icon: Icons.privacy_tip_outlined,
    text: tr('识别出的页面文字会发送到谷歌翻译；页面图片不会上传，文字识别和绘制都在本机完成。目前支持日文和中文原文。'),
  );
}

/// Shown when the device reports little memory.
class ComicTranslateLowRamNote extends StatefulWidget {
  const ComicTranslateLowRamNote({super.key});

  @override
  State<ComicTranslateLowRamNote> createState() =>
      _ComicTranslateLowRamNoteState();
}

class _ComicTranslateLowRamNoteState extends State<ComicTranslateLowRamNote> {
  bool _lowRam = false;

  @override
  void initState() {
    super.initState();
    ComicTranslateService.instance
        .readiness()
        .then((r) {
          if (mounted && r.lowRam) setState(() => _lowRam = true);
        })
        .catchError((Object _) {});
  }

  @override
  Widget build(BuildContext context) => !_lowRam
      ? const SizedBox.shrink()
      : ComicTranslateNote(
          icon: Icons.memory_rounded,
          text: tr('此设备内存较少，翻译可能很慢或失败'),
          color: context.colors.error,
        );
}

/// An icon and a short explanation, wrapping freely at any font size.
class ComicTranslateNote extends StatelessWidget {
  const ComicTranslateNote({
    super.key,
    required this.icon,
    required this.text,
    this.color,
  });
  final IconData icon;
  final String text;
  final Color? color;

  @override
  Widget build(BuildContext context) {
    final fg = color ?? context.colors.onSurfaceVariant;
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: Gap.xs),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          ExcludeSemantics(child: Icon(icon, size: 18, color: fg)),
          const SizedBox(width: Gap.s),
          Expanded(
            child: Text(
              text,
              style: context.text.bodySmall?.copyWith(color: fg),
            ),
          ),
        ],
      ),
    );
  }
}

/// Original language of the page: automatic (per page), Japanese or Chinese. The row for
/// auto explains how the choice is made.
class ComicTranslateSourceChoice extends StatelessWidget {
  const ComicTranslateSourceChoice({super.key, this.session});
  final ComicTranslateSession? session;

  @override
  Widget build(BuildContext context) {
    final s = AppSettings.instance;
    return ListenableBuilder(
      listenable: s.domain(SettingsDomain.reader),
      builder: (context, _) {
        final mode = ComicSourceMode.fromCode(s.comicTranslateSource);
        return Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            SettingsChoice<String>(
              leading: const Icon(Icons.language_rounded),
              title: tr('原文语言'),
              value: mode.code,
              options: {
                ComicSourceMode.auto.code: tr('自动'),
                ComicSourceMode.ja.code: tr('日文'),
                ComicSourceMode.zh.code: tr('中文'),
              },
              onChanged: (v) {
                s.comicTranslateSource = v;
                session?.source = ComicSourceMode.fromCode(v);
              },
            ),
            if (mode == ComicSourceMode.auto)
              Padding(
                padding: const EdgeInsets.fromLTRB(
                  Gap.page,
                  0,
                  Gap.page,
                  Gap.m,
                ),
                child: Text(
                  tr('自动：按页面文字判断。以假名为主用日文；几乎没有假名、只有横排汉字时用中文（中文需要先下载中文识别模型）'),
                  style: context.text.bodySmall?.copyWith(
                    color: context.colors.onSurfaceVariant,
                  ),
                ),
              ),
          ],
        );
      },
    );
  }
}

/// Target language: the interface language or one of the translation languages.
class ComicTranslateTargetChoice extends StatelessWidget {
  const ComicTranslateTargetChoice({super.key, this.session});
  final ComicTranslateSession? session;

  @override
  Widget build(BuildContext context) {
    final s = AppSettings.instance;
    return ListenableBuilder(
      listenable: s.domain(SettingsDomain.reader),
      builder: (context, _) => SettingsChoice<String>(
        leading: const Icon(Icons.translate_rounded),
        title: tr('翻译目标语言'),
        value: translateLanguages.containsKey(s.comicTranslateTarget)
            ? s.comicTranslateTarget
            : '',
        options: {
          '': tr('跟随界面语言'),
          for (final e in translateLanguages.entries) e.key: tr(e.value),
        },
        onChanged: (v) {
          s.comicTranslateTarget = v;
          session?.target = ComicTranslateService.resolveTarget(v);
        },
      ),
    );
  }
}

/// Translate the visible page and the next two when the reader opens.
class ComicTranslateAutoSwitch extends StatelessWidget {
  const ComicTranslateAutoSwitch({super.key, this.session});
  final ComicTranslateSession? session;

  @override
  Widget build(BuildContext context) {
    final s = AppSettings.instance;
    return ListenableBuilder(
      listenable: s.domain(SettingsDomain.reader),
      builder: (context, _) => SwitchListTile.adaptive(
        title: SelectionContainer.disabled(child: Text(tr('打开时自动翻译'))),
        subtitle: SelectionContainer.disabled(
          child: Text(tr('打开阅读器时自动翻译当前页和后面两页（需要先下载模型）')),
        ),
        value: s.comicTranslateAuto,
        onChanged: (v) {
          s.comicTranslateAuto = v;
          session?.autoTranslate = v;
        },
      ),
    );
  }
}

/// Which downloadable model pack a [ComicModelSection] manages.
enum ComicModelPack {
  /// Detector, manga-ocr (Japanese) and the shared pipeline files.
  japanese,

  /// Optional PP-OCRv5 pack for Chinese pages.
  chinese,
}

/// Model status with download (progress), cancel and delete.
class ComicModelSection extends StatefulWidget {
  const ComicModelSection({super.key, this.pack = ComicModelPack.japanese});

  /// The pack this section shows and manages.
  final ComicModelPack pack;

  @override
  State<ComicModelSection> createState() => _ComicModelSectionState();
}

class _ComicModelSectionState extends State<ComicModelSection> {
  ComicModelStore? _store;
  bool _loading = true;
  bool _removing = false;

  @override
  void initState() {
    super.initState();
    unawaited(_load());
  }

  Future<void> _load() async {
    ComicModelStore? store;
    try {
      final service = ComicTranslateService.instance;
      store = widget.pack == ComicModelPack.chinese
          ? await service.zhModels()
          : await service.models();
    } catch (_) {
      store = null;
    }
    if (!mounted) return;
    store?.addListener(_changed);
    setState(() {
      _store = store;
      _loading = false;
    });
  }

  void _changed() {
    if (mounted) setState(() {});
  }

  @override
  void dispose() {
    _store?.removeListener(_changed);
    super.dispose();
  }

  Future<void> _remove(ComicModelStore store) async {
    final ok = await confirmAction(
      context,
      title: widget.pack == ComicModelPack.chinese
          ? tr('删除中文识别模型？')
          : tr('删除漫画翻译模型？'),
      message: tr('删除后需要重新下载才能翻译。'),
      confirmLabel: tr('删除'),
      destructive: true,
    );
    if (!ok || !mounted) return;
    setState(() => _removing = true);
    try {
      await store.remove();
    } catch (_) {
      if (mounted) context.toast(tr('删除失败，请重试'));
    } finally {
      if (mounted) setState(() => _removing = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final store = _store;
    final c = context.colors;
    final String status;
    if (_loading) {
      status = tr('计算中…');
    } else if (store == null) {
      status = tr('此设备不支持漫画翻译');
    } else {
      status = switch (store.status) {
        ComicModelStatus.absent => tr('需要下载翻译模型（约 {size}）', {
          'size': formatBytes(store.totalBytes),
        }),
        ComicModelStatus.downloading => tr('正在下载模型：{received} / {total}', {
          'received': formatBytes(store.receivedBytes),
          'total': formatBytes(store.totalBytes),
        }),
        ComicModelStatus.ready => tr('模型已就绪（{size}）', {
          'size': formatBytes(store.totalBytes),
        }),
        ComicModelStatus.invalid => tr('漫画翻译模型已损坏，请重新下载'),
      };
    }
    final error = store?.status == ComicModelStatus.downloading
        ? null
        : store?.lastError;
    final downloading = store?.status == ComicModelStatus.downloading;
    return Padding(
      padding: const EdgeInsets.fromLTRB(Gap.page, Gap.m, Gap.page, Gap.m),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text(status, style: context.text.bodyLarge),
          if (downloading) ...[
            const SizedBox(height: Gap.s),
            LinearProgressIndicator(
              value: store!.progress,
              semanticsLabel: widget.pack == ComicModelPack.chinese
                  ? tr('中文识别模型')
                  : tr('翻译模型'),
            ),
          ],
          if (error != null) ...[
            const SizedBox(height: Gap.s),
            Text(
              error.message,
              style: context.text.bodySmall?.copyWith(color: c.error),
            ),
          ],
          if (store != null) ...[
            const SizedBox(height: Gap.m),
            SelectionContainer.disabled(
              child: Wrap(
                spacing: Gap.s,
                runSpacing: Gap.s,
                children: [
                  if (downloading)
                    OutlinedButton.icon(
                      onPressed: store.cancel,
                      icon: const Icon(Icons.close_rounded),
                      label: Text(tr('取消下载')),
                    )
                  else if (store.status != ComicModelStatus.ready)
                    FilledButton.tonalIcon(
                      onPressed: _removing
                          ? null
                          : () => unawaited(
                              store.download().catchError((Object _) {}),
                            ),
                      icon: const Icon(Icons.download_rounded),
                      label: Text(tr('下载模型')),
                    ),
                  if (!downloading && store.status != ComicModelStatus.absent)
                    OutlinedButton.icon(
                      onPressed: _removing ? null : () => _remove(store),
                      icon: const Icon(Icons.delete_outline_rounded),
                      label: Text(tr('删除模型')),
                    ),
                ],
              ),
            ),
          ],
        ],
      ),
    );
  }
}
