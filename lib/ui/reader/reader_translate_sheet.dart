import 'package:flutter/material.dart';

import '../../comic_translate/model_store.dart';
import '../../comic_translate/models.dart';
import '../../comic_translate/session.dart';
import '../../comic_translate/translate_service.dart';
import '../../core/localization.dart';
import '../kit/adaptive_sheet.dart';
import '../kit/kit.dart';
import '../settings/comic_translate_settings_page.dart';
import '../theme.dart';
import 'reader_translate_badge.dart';

/// The reader's comic translation sheet for [page] (0-based).
Future<void> showReaderTranslateSheet(
  BuildContext context, {
  required ComicTranslateSession session,
  required int page,
}) => showAdaptiveSheet<void>(
  context: context,
  isScrollControlled: true,
  showDragHandle: true,
  builder: (ctx) => ReaderTranslatePanel(
    session: session,
    page: page,
    onTranslated: () => Navigator.maybePop(ctx),
  ),
);

/// Show translation, translate or cancel, source and target language, translate on open,
/// the models (Japanese and Chinese pack) and the privacy notice.
class ReaderTranslatePanel extends StatefulWidget {
  const ReaderTranslatePanel({
    super.key,
    required this.session,
    required this.page,
    this.onTranslated,
  });
  final ComicTranslateSession session;
  final int page;

  /// Called after a translation was requested (the sheet closes so the page shows).
  final VoidCallback? onTranslated;

  @override
  State<ReaderTranslatePanel> createState() => _ReaderTranslatePanelState();
}

class _ReaderTranslatePanelState extends State<ReaderTranslatePanel> {
  ComicModelStore? _store;

  ComicTranslateSession get session => widget.session;
  int get page => widget.page;

  @override
  void initState() {
    super.initState();
    ComicTranslateService.instance
        .models()
        .then((store) {
          if (!mounted || store == null) return;
          store.addListener(_changed);
          setState(() => _store = store);
        })
        .catchError((Object _) {});
  }

  void _changed() {
    if (mounted) setState(() {});
  }

  @override
  void dispose() {
    _store?.removeListener(_changed);
    super.dispose();
  }

  bool get _busy {
    for (var i = 0; i < session.pageCount; i++) {
      final status = session.stateOf(i).status;
      if (status == ComicPageStatus.queued ||
          status == ComicPageStatus.working) {
        return true;
      }
    }
    return false;
  }

  @override
  Widget build(BuildContext context) {
    return ConstrainedBox(
      constraints: BoxConstraints(
        maxHeight: MediaQuery.sizeOf(context).height * .85,
      ),
      child: SafeArea(
        child: SingleChildScrollView(
          padding: const EdgeInsets.only(bottom: Gap.l),
          child: ListenableBuilder(
            listenable: session,
            builder: (context, _) => _content(context),
          ),
        ),
      ),
    );
  }

  Widget _content(BuildContext context) {
    final state = session.stateOf(page);
    final done = state.status == ComicPageStatus.done;
    final working =
        state.status == ComicPageStatus.queued ||
        state.status == ComicPageStatus.working;
    final busy = _busy;
    final c = context.colors;
    return Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: Gap.page),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Text(tr('漫画翻译'), style: context.text.titleLarge),
              const SizedBox(height: Gap.xs),
              Text(
                tr('第 {value0} 页', {'value0': page + 1}),
                style: context.text.bodyMedium?.copyWith(
                  color: c.onSurfaceVariant,
                ),
              ),
              const SizedBox(height: Gap.s),
              const ComicTranslatePrivacyNote(),
              const ComicTranslateLowRamNote(),
              if (working) ...[
                const SizedBox(height: Gap.s),
                Text(
                  state.status == ComicPageStatus.queued
                      ? tr('排队中')
                      : comicStageLabel(state.stage),
                  style: context.text.bodyMedium,
                ),
              ],
              if (state.status == ComicPageStatus.failed &&
                  state.error != null) ...[
                const SizedBox(height: Gap.s),
                Text(
                  state.error!.message,
                  style: context.text.bodyMedium?.copyWith(color: c.error),
                ),
              ],
              const SizedBox(height: Gap.m),
              SelectionContainer.disabled(
                child: Wrap(
                  spacing: Gap.s,
                  runSpacing: Gap.s,
                  children: [
                    FilledButton.icon(
                      onPressed: working || !(_store?.ready ?? false)
                          ? null
                          : () {
                              session.translatePage(page, force: done);
                              widget.onTranslated?.call();
                            },
                      icon: const Icon(Icons.translate_rounded),
                      label: Text(done ? tr('重新翻译此页') : tr('翻译此页')),
                    ),
                    if (busy)
                      OutlinedButton.icon(
                        onPressed: session.cancelAll,
                        icon: const Icon(Icons.close_rounded),
                        label: Text(tr('取消翻译')),
                      ),
                  ],
                ),
              ),
            ],
          ),
        ),
        const SizedBox(height: Gap.s),
        SwitchListTile.adaptive(
          title: SelectionContainer.disabled(child: Text(tr('显示翻译后的页面'))),
          value: session.showTranslated,
          onChanged: (v) => session.showTranslated = v,
        ),
        ComicTranslateSourceChoice(session: session),
        ComicTranslateTargetChoice(session: session),
        ComicTranslateAutoSwitch(session: session),
        const Divider(indent: Gap.page, endIndent: Gap.page),
        Padding(
          padding: const EdgeInsets.fromLTRB(Gap.page, Gap.m, Gap.page, 0),
          child: Text(
            tr('翻译模型'),
            style: context.text.labelLarge?.copyWith(
              color: c.onSurfaceVariant,
              fontWeight: FontWeight.w600,
            ),
          ),
        ),
        const ComicModelSection(),
        Padding(
          padding: const EdgeInsets.fromLTRB(Gap.page, Gap.m, Gap.page, 0),
          child: Text(
            tr('中文识别模型'),
            style: context.text.labelLarge?.copyWith(
              color: c.onSurfaceVariant,
              fontWeight: FontWeight.w600,
            ),
          ),
        ),
        const ComicModelSection(pack: ComicModelPack.chinese),
      ],
    );
  }
}
