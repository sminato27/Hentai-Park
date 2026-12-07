part of 'reader_page.dart';

/// Comic page translation. The session is created on first use (the sheet or the page menu)
/// or on open when "translate on open" is on and the models are ready; until then the reader
/// adds no layer, badge, channel call or cache scan.
mixin _ReaderTranslate on _ReaderBase {
  String get _translateChapterKey =>
      '${widget.work.uid}\u0000${_chapterId ?? ''}';

  /// Starts the session on open only when the setting allows it (no channel call otherwise).
  void _startTranslateIfAuto() {
    if (!PlatformCapabilities.comicTranslation ||
        !_settings.comicTranslateAuto) {
      return;
    }
    ComicTranslateSession.autoStartAllowed().then((allowed) {
      if (allowed && mounted) _ensureTranslate();
    });
  }

  ComicTranslateSession _ensureTranslate() {
    final existing = _translate;
    if (existing != null) return existing;
    final session = ComicTranslateSession(
      pageBytes: (index, token) async {
        final pages = _pages;
        if (!mounted || pages == null || index >= pages.length) {
          throw ComicTranslateError.of(ComicErrorKind.cancelled);
        }
        return _provider(
          index,
          original: true,
        ).pristineBytes(cancelToken: token, priority: ImagePriority.background);
      },
    );
    session.addListener(_onTranslateChanged);
    session.paused = !_translateActive;
    setState(() => _translate = session);
    _attachTranslate();
    session.setVisiblePage(_page);
    return session;
  }

  void _onTranslateChanged() {
    if (mounted) setState(() {});
  }

  /// Background and the app lock pause new jobs; the reader's own sheets do not.
  bool get _translateActive {
    final state = WidgetsBinding.instance.lifecycleState;
    return (state == null || state == AppLifecycleState.resumed) &&
        !AppLock.instance.locked;
  }

  void _syncTranslatePause() => _translate?.paused = !_translateActive;

  /// Binds the session to the loaded chapter. Call in the same frame the pages change, so
  /// translations of another chapter are never shown.
  void _attachTranslate() {
    final pages = _pages;
    if (pages == null) return;
    _translate?.attach(
      chapterKey: _translateChapterKey,
      pageCount: pages.length,
    );
  }

  /// A chapter (re)load starts: stop its jobs and hide translations until the pages arrive.
  void _detachTranslate(int startPage) {
    final session = _translate;
    if (session == null) return;
    session
      ..cancelAll()
      ..attach(chapterKey: _translateChapterKey, pageCount: 0)
      ..setVisiblePage(startPage);
  }

  void _disposeTranslate() {
    final session = _translate;
    if (session == null) return;
    _translate = null;
    session.removeListener(_onTranslateChanged);
    session.dispose();
  }

  Future<void> _openTranslateSheet([int? page]) async {
    if (!PlatformCapabilities.comicTranslation) return;
    final session = _ensureTranslate();
    await showReaderTranslateSheet(
      context,
      session: session,
      page: page ?? _page,
    );
  }

  /// Page menu "translate / redo this page": opens the sheet when the models are missing.
  Future<void> _translateFromMenu(int index) async {
    final session = _ensureTranslate();
    final readiness = await session.readiness();
    if (!mounted || _translate != session) return;
    if (!readiness.ready) {
      await _openTranslateSheet(index);
      return;
    }
    session.translatePage(
      index,
      force: session.stateOf(index).status == ComicPageStatus.done,
    );
  }

  /// The page with its translation badge; unchanged when there is no session. With a session
  /// the layer stays in place for every state so the page image is never rebuilt.
  Widget _withTranslateBadge(int index, Widget page) {
    final session = _translate;
    if (session == null) return page;
    var state = session.stateOf(index);
    if (state.status == ComicPageStatus.done && !session.showTranslated) {
      state = ComicPageState.idle;
    }
    return Stack(
      children: [
        page,
        Positioned.fill(
          child: Padding(
            padding: const EdgeInsets.all(Gap.xs),
            child: Align(
              alignment: AlignmentDirectional.topEnd,
              child: PageTranslateBadge(
                state: state,
                showsOriginal: session.showsOriginal(index),
                onRetry: () => session.retry(index),
                onToggleOriginal: () => session.setShowOriginal(
                  index,
                  !session.showsOriginal(index),
                ),
                onOpenSettings: () => _openTranslateSheet(index),
              ),
            ),
          ),
        ),
      ],
    );
  }
}
