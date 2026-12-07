/*
 * Derived from Panelglass (https://github.com/smnexstudio/Panelglass), commit cb915b9eb80dd1fb94a92ca731b3526a30859001:
 * the detection flow of core/ocr/.../ComicTextDetector.kt (recognition targets, 6 % crop padding, unsure free text
 * dropped), core/pipeline/.../DetectionStage.kt (build, classify, order) and the per-region layout of
 * core/render/.../RegionRenderer.kt (balloon target, erase, mask fallback, balloon shape, fitted lettering).
 * Copyright 2026 smnexstudio. Licensed under the Apache License, Version 2.0
 * (http://www.apache.org/licenses/LICENSE-2.0). See the Panelglass NOTICE.
 *
 * Modified by the HentaiPark authors (2026): one synchronous, cancellable pipeline over a block [Raster]; regions
 * serialised for the Flutter channel; the page is erased and lettered in place (erase all, then lay out, then draw)
 * instead of producing patches; no ML Kit, panel cutting, SFX lettering or LaMa. Distributed as part of HentaiPark.
 */
package com.hentaipark.hentai_park.comic.core

import java.util.concurrent.CancellationException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class AnalyzeOptions(
    val maxRegions: Int = ComicPipeline.MAX_REGIONS,
    /** manga-ocr confidence under which a free-text reading is taken for art (Panelglass: real text ≥ 0.87). */
    val freeMinConf: Float = 0.80f,
    /** Balloon/caption readings under this confidence are kept but marked [ReadState.LOW_CONF]. */
    val lowConfMin: Float = 0.50f,
    /**
     * Cost cap: at most this many crops go to the OCR per page (the decoder has no KV cache, so each crop costs up to
     * maxTokens² decoder positions). Targets are ranked text-in-balloon, lone balloon, free text, then by area; the
     * rest become [ReadState.UNREADABLE] regions, counted in stats `ocrSkippedLimit`.
     */
    val maxOcrCrops: Int = ComicPipeline.MAX_OCR_CROPS,
    /**
     * Wall-clock budget of the OCR stage, checked before each crop (a crop in progress is not interrupted; only
     * [Cancel] does that). Once spent, the remaining targets become UNREADABLE, stats `ocrBudgetExceeded` is true and
     * `ocrSkippedBudget` counts them.
     */
    val ocrBudgetMs: Long = ComicPipeline.OCR_BUDGET_MS,
    /**
     * Id of a Chinese pack file the caller found corrupt (SHA-256 or size), or null. The pack is then unusable: a page
     * that needs it throws MODEL_INVALID for this id; Japanese pages are not affected.
     */
    val zhInvalid: String? = null,
)

/**
 * [ocrLang] is the OCR that read the page; [ocrDecided] is true only when an [OcrMode.AUTO] probe chose it on enough
 * evidence (never with a JA hint or an unoverridden ZH hint, never for a Chinese page on 2–3 ideographs only, never when
 * the OCR budget ran out), so the caller may keep it as the hint for the next pages. A ZH hint on a page whose PP-OCR
 * reads hold enough kana ([ComicPipeline.ZH_KANA_SHARE]) returns JA, decided.
 */
data class AnalysisResult(
    val width: Int, val height: Int, val regions: List<Region>, val stats: Map<String, Any>,
    val ocrLang: Lang = Lang.JA, val ocrDecided: Boolean = false,
)

data class RenderStyle(val fontScale: Float = 1f, val bold: Boolean = true, val rtl: Boolean = false)

data class Skip(val id: Int, val reason: String)

/**
 * What the AUTO probe chose: Japanese (decided or not), Chinese for the session ([ZH_DECIDED]) or for this page only
 * ([ZH_PAGE]), or Chinese without the pack ([NEED_PACK]: the page throws the pack's error).
 */
internal enum class AutoPick { JA_DECIDED, JA, ZH_DECIDED, ZH_PAGE, NEED_PACK }

data class RenderResult(val rendered: List<Int>, val skipped: List<Skip>, val stats: Map<String, Any>)

/**
 * Detect → read → build regions (analyze), and erase → lay out → letter (render), on the calling thread.
 *
 * [recognizerFor] gives the OCR of a language (null when it is not available). [zhUnavailable] tells whether the
 * Chinese pack can be used: null when it can, else the error a page that needs it throws (NOT_READY with the absent
 * ids, or MODEL_INVALID); by default the pack is usable exactly when [recognizerFor] has a Chinese OCR. Japanese
 * pages never depend on it.
 *
 * Threading: one instance belongs to one worker thread (`park-comic`, see [ComicEngine]); [analyze], [render] and
 * [close] must all be called from it. Another thread only signals [Cancel.cancel] and enqueues [close].
 */
class ComicPipeline(
    val detector: ComicTextDetector,
    zhUnavailable: (() -> ComicException?)? = null,
    private val recognizerFor: (Lang) -> CropRecognizer?,
) : AutoCloseable {
    private val zhUnavailable: () -> ComicException? = zhUnavailable
        ?: { if (recognizerFor(Lang.ZH) == null) zhNotReady(ModelCatalog.ZH.map { it.id }) else null }
    private val used = LinkedHashSet<CropRecognizer>()
    private val builder = RegionBuilder()
    private val classifier = RegionClassifier()
    private val eraser = TextEraser()

    /** The OCR [recognizerFor] gives for [lang] (tests and the engine's memory paths look at it). */
    fun recognizer(lang: Lang): CropRecognizer? = recognizerFor(lang)

    /** One fixed language (the API before [OcrMode]). */
    fun analyze(
        page: Raster, lang: Lang, opts: AnalyzeOptions, cancel: Cancel,
        progress: (stage: String, done: Int, total: Int) -> Unit,
    ): AnalysisResult = analyze(page, OcrMode.of(lang), null, opts, cancel, progress)

    /**
     * One target as read: [line] is null for an empty reading or a rejected free text ([rejected]). [tall] is a crop at
     * least [PpOcr.VERTICAL_RATIO] times taller than wide; [zhVertical] / [zhCapped] are PP-OCR's dropped vertical
     * lines and the boxes it left unread over its per-crop caps; [zhLines] the horizontal lines PP-OCR read.
     */
    private class Read(
        val line: TextLine?, val rejected: Boolean, val text: String, val conf: Float, val zhVertical: Int,
        val tall: Boolean, val zhCapped: Int, val zhLines: Int = 0,
    )

    /** What the AUTO probe read with the OCR of [lang]: kana / ideograph counts and the character-weighted confidence. */
    private class Probe(val lang: Lang) {
        val reads = HashMap<Int, Read>()
        var cut = false
        var crops = 0; var kana = 0; var han = 0; var zhVertical = 0; var zhCapped = 0; var zhLines = 0
        /** Some probed crop holding an ideograph is a tall column (Japanese vertical writing). */
        var tallHan = false
        private var chars = 0; private var confSum = 0.0
        val conf: Double get() = if (chars == 0) 0.0 else confSum / chars
        val ratio: Double get() = kanaRatio(kana, han)

        fun add(i: Int, r: Read) {
            crops++; zhVertical += r.zhVertical; zhCapped += r.zhCapped; zhLines += r.zhLines
            kana += r.text.count(TextNorm::isKanaLetter)
            val h = r.text.count(TextNorm::isCjkIdeograph)
            han += h
            if (h > 0 && r.tall) tallHan = true
            val n = r.text.count { !it.isWhitespace() }
            chars += n; confSum += r.conf.toDouble() * n
            reads[i] = r
        }
    }

    /**
     * Analyzes [page]. [mode] JA reads with manga-ocr, ZH with PP-OCR (pack required). AUTO uses [hint] when given (no
     * probe, not decided); otherwise it probes the first [PROBE_CROPS] OCR targets and picks the OCR by [autoPick]:
     * with the Chinese pack the probe is PP-OCR (closed again when the page turns out Japanese), without it manga-ocr,
     * whose reads are reused. A probe cut by the OCR budget reads the page as Japanese, not decided. The probe shares
     * the OCR budget.
     *
     * Hints: JA is trusted (manga-ocr, no probe, not decided). ZH reads every target with PP-OCR; when the kana share
     * of all its reads is ≥ [ZH_KANA_SHARE] with ≥ [HINT_KANA] kana the page is Japanese after all: the reads are
     * dropped, the page is read again with manga-ocr (same budget) and returned as JA, decided (stats `hintOverride`).
     * Otherwise ZH, not decided. Fixed JA and ZH modes never override.
     */
    fun analyze(
        page: Raster, mode: OcrMode, hint: Lang?, opts: AnalyzeOptions, cancel: Cancel,
        progress: (stage: String, done: Int, total: Int) -> Unit,
    ): AnalysisResult {
        checkPage(page)
        val fixed: Lang? = when (mode) {
            OcrMode.JA -> Lang.JA
            OcrMode.ZH -> Lang.ZH
            OcrMode.AUTO -> hint
        }
        val ja = if (fixed == Lang.ZH) null else recognizerFor(Lang.JA) ?: throw jaNotReady()
        // The Chinese pack is only looked at when the page may need it.
        val zhError = if (fixed == Lang.JA) null else opts.zhInvalid?.let { zhInvalid(it) } ?: zhUnavailable()
        val zh = if (fixed == Lang.JA || zhError != null) null else recognizerFor(Lang.ZH)
        if (fixed == Lang.ZH && zh == null) throw zhError ?: zhNotReady(ModelCatalog.ZH.map { it.id })
        val t0 = System.nanoTime()
        cancel.check()
        progress(STAGE_DETECT, 0, 1)
        val boxes = detector.detect(page, cancel)
        progress(STAGE_DETECT, 1, 1)
        val t1 = System.nanoTime()

        val targets = recognitionTargets(boxes)
        val ranked = ocrPriority(targets)
        val chosen = ranked.take(opts.maxOcrCrops.coerceAtLeast(0))
        val overLimit = ranked.drop(chosen.size)
        val overBudget = ArrayList<TextBox>()
        val budgetNs = opts.ocrBudgetMs.coerceAtLeast(0L).coerceAtMost(Long.MAX_VALUE / 1_000_000) * 1_000_000
        fun budgetSpent() = System.nanoTime() - t1 >= budgetNs
        var crops = 0
        var zhVertical = 0
        var zhCapped = 0

        var lang = fixed ?: Lang.JA
        var decided = false
        var reused: Map<Int, Read> = emptyMap()
        var probe: Probe? = null
        var pick: AutoPick? = null
        var zhOcr = zh
        /** PP-OCR failed to load or run during the probe (the probe fell back to manga-ocr). */
        var zhProbeError = false
        if (mode == OcrMode.AUTO && fixed == null) {
            progress(STAGE_OCR, 0, chosen.size)
            fun probeWith(rec: CropRecognizer, l: Lang): Probe {
                used += rec
                val p = Probe(l)
                for (i in 0 until min(PROBE_CROPS, chosen.size)) {
                    cancel.check()
                    if (budgetSpent()) { p.cut = true; break }
                    val read = readTarget(page, chosen[i], rec, l, opts, cancel) ?: continue
                    p.add(i, read)
                }
                return p
            }
            var unusable = zhError
            val p = zhOcr?.let { z ->
                try {
                    probeWith(z, Lang.ZH)
                } catch (e: ComicException) {
                    // A Chinese pack that fails to load or run must not block a Japanese page: probe with manga-ocr.
                    if (e.code == ComicException.OOM || e.code == ComicException.CANCELLED) throw e
                    unusable = e; zhOcr = null; zhProbeError = true
                    releaseProbeOcr(z)
                    null
                }
            } ?: probeWith(ja!!, Lang.JA)
            probe = p
            crops += p.crops; zhVertical += p.zhVertical; zhCapped += p.zhCapped
            val picked = if (p.cut) AutoPick.JA else autoPick(p.lang == Lang.ZH, p.kana, p.han, p.conf, p.zhVertical, p.zhLines, p.tallHan)
            pick = picked
            when (picked) {
                AutoPick.JA_DECIDED -> { lang = Lang.JA; decided = true }
                AutoPick.JA -> lang = Lang.JA
                AutoPick.ZH_DECIDED -> { lang = Lang.ZH; decided = true }
                AutoPick.ZH_PAGE -> lang = Lang.ZH
                AutoPick.NEED_PACK -> throw unusable ?: zhNotReady(ModelCatalog.ZH.map { it.id })
            }
            // Reads of the probe are kept only when the probe OCR is the page's OCR.
            if (p.lang == lang) reused = p.reads
            // A Japanese page frees the PP-OCR sessions opened only for the probe; they reopen on the next probe.
            if (p.lang == Lang.ZH && lang == Lang.JA) zhOcr?.let { releaseProbeOcr(it) }
        }
        val recognizer: CropRecognizer = if (lang == Lang.ZH) zhOcr!! else ja!!
        // A Chinese page frees the manga-ocr sessions (the 118 MB decoder); they reopen on demand.
        if (lang == Lang.ZH) (recognizerFor(Lang.JA) as? AutoCloseable)?.let { runCatching { it.close() } }
        used += recognizer

        val lines = ArrayList<TextLine>()
        val rejected = HashSet<TextBox>()
        var readKana = 0
        var readHan = 0
        /** Reads every chosen target with [rec] (probe reads in [reuse] are not read again) into lines / rejected. */
        fun readAll(rec: CropRecognizer, l: Lang, reuse: Map<Int, Read>) {
            var spent = false
            for ((i, target) in chosen.withIndex()) {
                cancel.check()
                var read = reuse[i]
                if (read == null) {
                    if (spent || budgetSpent()) { spent = true; overBudget += target; continue }
                    progress(STAGE_OCR, i, chosen.size)
                    read = readTarget(page, target, rec, l, opts, cancel) ?: continue
                    crops++
                    zhVertical += read.zhVertical
                    zhCapped += read.zhCapped
                }
                readKana += read.text.count(TextNorm::isKanaLetter)
                readHan += read.text.count(TextNorm::isCjkIdeograph)
                if (read.rejected) { rejected += target; continue }
                read.line?.let { lines += it }
            }
        }
        readAll(recognizer, lang, reused)
        var hintOverride = false
        if (mode == OcrMode.AUTO && hint == Lang.ZH && readKana >= HINT_KANA && kanaRatio(readKana, readHan) >= ZH_KANA_SHARE) {
            // The session's Chinese hint was wrong for this page: read it again as Japanese and decide Japanese.
            val jaRec = recognizerFor(Lang.JA) ?: throw jaNotReady()
            releaseProbeOcr(recognizer)
            lines.clear(); rejected.clear(); overBudget.clear()
            lang = Lang.JA; decided = true; hintOverride = true
            used += jaRec
            readAll(jaRec, Lang.JA, emptyMap())
        }
        progress(STAGE_OCR, chosen.size, chosen.size)
        val t2 = System.nanoTime()

        val kept = boxes.filterNot { it in rejected }
        val built = builder.build(lines, kept, lang)
            .filter { it.draft.text.any(Char::isLetter) }
            .map { RegionBuilder.seeded(classifier.classify(page, it.draft), it.seed) }
        val drafts = ReadingOrder.sort(RegionBuilder.mergeSameBalloon(RegionBuilder.dropNested(built), lang), lang.rtlReading) { it.box }
        val limit = opts.maxRegions.coerceIn(0, MAX_REGIONS)
        val read = drafts.take(limit).mapIndexed { i, d -> toRegion(i, d, opts) }
        val unreadBoxes = ReadingOrder.sort(
            (overLimit + overBudget).map { it to it.box.clamp(page.width, page.height) }.filter { (_, b) -> b.width >= 4 && b.height >= 4 },
            lang.rtlReading,
        ) { it.second }
        val unread = unreadBoxes.take(limit - read.size).mapIndexed { i, (t, b) -> unreadable(read.size + i, t, b) }
        val regions = read + unread
        val t3 = System.nanoTime()
        val stats = linkedMapOf<String, Any>(
            "detectMs" to (t1 - t0) / 1_000_000, "ocrMs" to (t2 - t1) / 1_000_000, "buildMs" to (t3 - t2) / 1_000_000,
            "totalMs" to (t3 - t0) / 1_000_000, "boxes" to boxes.size, "targets" to targets.size, "ocrCrops" to crops,
            "rejectedFree" to rejected.size, "regions" to regions.size,
            "ocrSkippedLimit" to overLimit.size, "ocrSkippedBudget" to overBudget.size,
            "ocrBudgetExceeded" to overBudget.isNotEmpty(), "unreadable" to unread.size,
            "ocrAuto" to (mode == OcrMode.AUTO), "probeCrops" to (probe?.crops ?: 0), "probeKana" to (probe?.kana ?: 0),
            "probeHan" to (probe?.han ?: 0), "probeConf" to Math.round((probe?.conf ?: 0.0) * 1000) / 1000.0,
            "probeKanaRatio" to Math.round((probe?.ratio ?: 0.0) * 1000) / 1000.0,
            "probeVertical" to (probe?.zhVertical ?: 0), "probeLines" to (probe?.zhLines ?: 0), "probeTallHan" to (probe?.tallHan ?: false),
            "probePick" to (pick?.name ?: ""), "hintOverride" to hintOverride, "zhProbeError" to zhProbeError,
            "zhVerticalLinesSkipped" to zhVertical, "zhLinesCapped" to zhCapped,
        )
        // A partial page (budget spent) never locks the language for the next pages.
        return AnalysisResult(page.width, page.height, regions, stats, lang, decided && overBudget.isEmpty())
    }

    /** Crops [target] (6 % padding) and reads it with [recognizer]; null when the crop is too small to read. */
    private fun readTarget(page: Raster, target: TextBox, recognizer: CropRecognizer, lang: Lang, opts: AnalyzeOptions, cancel: Cancel): Read? {
        val box = target.box
        val pad = (max(box.width, box.height) * CROP_PAD).toInt().coerceAtLeast(2)
        val r = box.inflate(pad).clamp(page.width, page.height)
        if (r.width < 4 || r.height < 4) return null
        val crop = page.crop(r)
        // Chinese is read as horizontal lines only (vertical columns are dropped by PP-OCR).
        val vertical = lang == Lang.JA && r.height > r.width
        val kind = if (target.kind == BoxKind.TEXT_FREE) RegionKind.FREE else RegionKind.BUBBLE
        val tall = r.height >= PpOcr.VERTICAL_RATIO * r.width
        var zhVertical = 0
        var zhCapped = 0
        var zhLines = 0
        val read = try {
            when (recognizer) {
                is PpOcr -> recognizer.readLines(crop, cancel).let {
                    zhVertical = it.verticalSkipped; zhCapped = it.capped; zhLines = it.lines.size; it.toCropText()
                }
                is CancellableCropRecognizer -> recognizer.read(crop, vertical, kind, cancel)
                else -> recognizer.read(crop, vertical, kind)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ComicException) {
            throw e
        } catch (e: Exception) {
            if (ComicException.isMemoryFailure(e)) throw ComicException(ComicException.OOM, "out of memory", cause = e)
            throw ComicException(ComicException.OCR_FAILED, "ocr failed", cause = e)
        }
        val text = read?.text?.trim().orEmpty()
        if (text.isEmpty()) return Read(null, false, "", 0f, zhVertical, tall, zhCapped, zhLines)
        val conf = read!!.conf.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        if (target.kind == BoxKind.TEXT_FREE && conf < opts.freeMinConf) return Read(null, true, text, conf, zhVertical, tall, zhCapped, zhLines)
        val chars = text.count { !it.isWhitespace() }.coerceAtLeast(1)
        val glyph = sqrt(r.width.toFloat() * r.height / chars).coerceIn(8f, max(8f, min(r.width, r.height).toFloat()))
        return Read(TextLine(r.intersect(box) ?: r, text.take(MAX_TEXT), vertical, conf, glyph), false, text, conf, zhVertical, tall, zhCapped, zhLines)
    }

    /** Closes [rec] (a probe-only OCR) and forgets it; its sessions reopen on the next use. */
    private fun releaseProbeOcr(rec: CropRecognizer) {
        (rec as? AutoCloseable)?.let { runCatching { it.close() } }
        used -= rec
    }

    /** A target the OCR never read (crop or time cap): kept so the page reports it, ignored by translate and render. */
    private fun unreadable(id: Int, t: TextBox, box: Box): Region = Region(
        id = id, kind = if (t.kind == BoxKind.TEXT_FREE) RegionKind.FREE else RegionKind.BUBBLE, box = box,
        bubble = if (t.kind == BoxKind.BUBBLE) box else null, lines = listOf(box), vertical = box.height > box.width,
        angle = 0f, text = "", conf = 0f, paper = null, ink = null, read = ReadState.UNREADABLE, polygon = null,
    )

    private fun toRegion(id: Int, d: Draft, opts: AnalyzeOptions): Region {
        val kind = when (d.kind) {
            DraftKind.ENCLOSED -> RegionKind.BUBBLE
            DraftKind.CAPTION -> RegionKind.CAPTION
            DraftKind.FREE, DraftKind.IN_SCENE -> RegionKind.FREE
            DraftKind.SFX -> RegionKind.SFX
        }
        val read = if ((kind == RegionKind.BUBBLE || kind == RegionKind.CAPTION) && d.conf < opts.lowConfMin) ReadState.LOW_CONF else ReadState.OK
        return Region(
            id = id, kind = kind, box = d.box, bubble = d.container, lines = d.lines.map { it.box }.take(RegionCodec.MAX_LINES),
            vertical = d.vertical, angle = d.angle, text = d.text.take(MAX_TEXT), conf = d.conf,
            paper = d.bg, ink = d.fg, read = read, polygon = null,
        )
    }

    private class Plan(
        val region: Region, val text: String, val box: Box, val font: Float, val target: Box, val balloon: Box?,
        val ownBalloon: Box?, val erased: Boolean, val maskColor: Int,
    ) {
        var drawBox: Box = target
        var clip: FloatArray? = null
        var widened = false
    }

    /**
     * Erases the source text of every region with a translation and letters the translation in its place. [page] is
     * modified. Regions are processed erase-all, then layout, then draw, so a neighbour's erase never wipes lettering.
     */
    fun render(
        page: Raster, regions: List<Region>, translations: Map<Int, String>, style: RenderStyle, painter: TextPainter, cancel: Cancel,
    ): RenderResult {
        checkPage(page)
        val t0 = System.nanoTime()
        val w = page.width; val h = page.height
        val skipped = ArrayList<Skip>()
        val seen = HashSet<Int>()
        val plans = ArrayList<Plan>()
        for ((i, r) in regions.withIndex()) {
            cancel.check()
            if (i >= MAX_REGIONS) { skipped += Skip(r.id, "limit"); continue }
            if (!seen.add(r.id)) { skipped += Skip(r.id, "duplicate"); continue }
            val text = translations[r.id]?.trim().orEmpty()
            when {
                text.isEmpty() -> { skipped += Skip(r.id, "no_translation"); continue }
                text.length > MAX_TEXT -> { skipped += Skip(r.id, "too_long"); continue }
                r.kind == RegionKind.SFX -> { skipped += Skip(r.id, "sfx"); continue }
                r.read != ReadState.OK -> { skipped += Skip(r.id, "not_ok"); continue }
            }
            val box = r.box.clamp(w, h)
            if (box.width < 2 || box.height < 2) { skipped += Skip(r.id, "bad_box"); continue }
            try {
                plans += erase(page, r, text, box)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                skipped += Skip(r.id, "error")
            }
        }
        val t1 = System.nanoTime()
        for (p in plans) {
            cancel.check()
            layout(page, p, style, painter)
        }
        val rendered = ArrayList<Int>()
        for (p in plans) {
            cancel.check()
            try {
                draw(page, p, style, painter)
                rendered += p.region.id
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                skipped += Skip(p.region.id, "error")
            }
        }
        val t2 = System.nanoTime()
        return RenderResult(rendered, skipped, linkedMapOf("eraseMs" to (t1 - t0) / 1_000_000, "letterMs" to (t2 - t1) / 1_000_000))
    }

    private fun erase(page: Raster, r: Region, text: String, box: Box): Plan {
        val w = page.width; val h = page.height
        val font = Render.fontSizeOf(box, r.text)
        val pad = max(8, (font * 0.4f).toInt())
        var cropRect = box.inflate(pad).clamp(w, h)
        val bubble = r.bubble?.clamp(w, h)?.takeIf { !it.isEmpty }
        val enclosed = r.kind == RegionKind.BUBBLE || r.kind == RegionKind.CAPTION
        val balloon = bubble?.takeIf { r.kind == RegionKind.BUBBLE && it.width > box.width }
        var target = box
        if (balloon != null) {
            val inset = (min(balloon.width, balloon.height) * Render.BALLOON_INSET).toInt()
            var t = balloon.inflate(-inset).union(box)
            val maxW = (box.width * Render.BALLOON_MAX_WIDTH_X).toInt()
            if (t.width > maxW) {
                val left = (box.centerX - maxW / 2f).toInt().coerceIn(t.l, max(t.l, t.r - maxW))
                t = Box(left, t.t, left + maxW, t.b)
            }
            target = t.clamp(w, h)
            cropRect = cropRect.union(target.inflate(pad)).clamp(w, h)
        }
        val ownBalloon = bubble?.takeIf { r.kind == RegionKind.BUBBLE && it.width <= box.width * Render.BALLOON_MAX_WIDTH_X }
        if (ownBalloon != null) cropRect = cropRect.union(ownBalloon.inflate(pad)).clamp(w, h)
        val paper = (r.paper ?: Colors.WHITE) or Colors.BLACK
        val ink = (r.ink ?: Colors.BLACK) or Colors.BLACK
        val crop = page.crop(cropRect)
        val result = eraser.erase(crop, cropRect, EraseTarget(box, enclosed, paper, ink, font))
        val maskColor = if (enclosed) paper else Colors.WHITE
        if (result.erased) page.put(cropRect.l, cropRect.t, result.raster)
        else Compose.fill(page, box.inflate(Render.MASK_PAD), maskColor)
        return Plan(r, text, box, font, if (balloon == null) box else target, balloon, ownBalloon, result.erased, maskColor)
    }

    private fun layout(page: Raster, p: Plan, style: RenderStyle, painter: TextPainter) {
        val r = p.region
        val ob = p.ownBalloon
        if (p.erased && ob != null && r.kind == RegionKind.BUBBLE) {
            val px = page.crop(ob)
            val s = BalloonFit.shape(px.argb, px.width, px.height, Render.BALLOON_ASPECTS, insetShare = 0f)
            if (s != null) {
                val boxes = s.boxes
                    .filter { it.width >= Render.MIN_BALLOON_BOX_PX && it.height >= Render.MIN_BALLOON_BOX_PX }
                    .map { f -> Box(ob.l + f.left.toInt(), ob.t + f.top.toInt(), ob.l + f.right.toInt(), ob.t + f.bottom.toInt()) }
                val best = boxes.filter { legibleIn(it, p, style, painter) }.maxByOrNull { fittedSize(it, p, style, painter) }
                if (best != null) {
                    p.drawBox = best
                    if (s.outline.size >= 3) p.clip = FloatArray(s.outline.size * 2).also { a ->
                        s.outline.forEachIndexed { i, (x, y) -> a[2 * i] = ob.l + x; a[2 * i + 1] = ob.t + y }
                    }
                    return
                }
            }
        }
        // A tall column of free text is a poor box for a horizontal sentence: widen it by the least that makes it legible.
        if (p.balloon == null && r.kind == RegionKind.FREE && !legibleIn(p.target, p, style, painter)) {
            var k = 1.25f
            while (k <= Render.MAX_WIDEN + 1e-3f) {
                val nw = (p.box.width * k).toInt()
                val l = (p.box.centerX - nw / 2f).toInt()
                val cand = Box(l, p.box.t, l + nw, p.box.b).clamp(page.width, page.height)
                if (legibleIn(cand, p, style, painter)) { p.drawBox = cand; p.widened = true; return }
                k += 0.25f
            }
        }
    }

    private fun inner(box: Box): Box {
        val inset = max(1, (min(box.width, box.height) * 0.04f).toInt())
        return box.inflate(-inset)
    }

    private fun maxSize(p: Plan, style: RenderStyle): Float =
        max(10f, p.font * (if (p.region.bubble != null) 1.3f else 1.2f)) * style.fontScale.coerceIn(0.5f, 2f)

    private fun fittedSize(box: Box, p: Plan, style: RenderStyle, painter: TextPainter): Float {
        val i = inner(box)
        val mx = maxSize(p, style)
        val iw = max(8, i.width); val ih = max(8, i.height)
        val lo = min(Render.MIN_LEGIBLE_PX, mx)
        val size = TextFit.fit(painter, p.text, iw, ih, mx, lo, style.bold, style.rtl)
        if (TextFit.fitsAt(painter, p.text, iw, ih, size, style.bold, style.rtl)) return size
        // HentaiPark: nothing legible fits; shrink below the legible floor rather than spill out of the box.
        return TextFit.fit(painter, p.text, iw, ih, lo, Render.MIN_ABSOLUTE_PX, style.bold, style.rtl)
    }

    private fun legibleIn(box: Box, p: Plan, style: RenderStyle, painter: TextPainter): Boolean {
        val i = inner(box)
        return TextFit.fitsAt(painter, p.text, max(8, i.width), max(8, i.height), Render.MIN_LEGIBLE_PX, style.bold, style.rtl)
    }

    private fun draw(page: Raster, p: Plan, style: RenderStyle, painter: TextPainter) {
        val i = inner(p.drawBox)
        val iw = max(8, i.width); val ih = max(8, i.height)
        val size = fittedSize(p.drawBox, p, style, painter)
        val ink = (p.region.ink ?: Colors.BLACK) or Colors.BLACK
        val ground = if (p.erased) (p.region.paper ?: Colors.WHITE) or Colors.BLACK else p.maskColor
        val color = TextFit.inkOn(ink, ground)
        val stroke = if (p.widened) (if (Colors.lum(color) < 128) Colors.WHITE else Colors.BLACK) else null
        val strokePx = (size * 0.16f).coerceIn(2f, 4.5f)
        val patch = painter.paint(p.text, size, iw, ih, style.bold, style.rtl, color, stroke, strokePx)
        Compose.drawPatch(page, patch, i.l, i.t, p.clip)
    }

    /** Worker thread only, never while [analyze] or [render] runs. Sessions reopen on the next use. */
    override fun close() {
        runCatching { detector.close() }
        for (r in used) if (r is AutoCloseable) runCatching { r.close() }
        used.clear()
    }

    companion object {
        /** Bump when analysis or rendering output changes (it is part of the Dart cache keys). */
        const val PIPELINE_VERSION = 2
        const val MAX_PIXELS = 20_000_000L
        const val MAX_ASPECT = 2.2f
        const val MAX_REGIONS = 200
        const val MAX_TEXT = 2000
        const val CROP_PAD = 0.06f
        /** Default [AnalyzeOptions.maxOcrCrops]. */
        const val MAX_OCR_CROPS = 60
        /** Default [AnalyzeOptions.ocrBudgetMs]. */
        const val OCR_BUDGET_MS = 90_000L
        const val STAGE_DETECT = "detect"
        const val STAGE_OCR = "ocr"
        /** AUTO: OCR targets read by the language probe (they share the OCR budget). */
        const val PROBE_CROPS = 3
        /** AUTO with the Chinese pack: minimum mean PP-OCR confidence of the probe to call the page Chinese. */
        const val ZH_MIN_CONF = 0.80
        /** AUTO with the pack: ideographs (at [ZH_MIN_CONF]) that decide Chinese for the session. */
        const val ZH_DECIDE_HAN = 4
        /** AUTO with the pack: ideographs (at [ZH_MIN_CONF]) that make this page Chinese without deciding. */
        const val ZH_PAGE_HAN = 2
        /**
         * Kana share (kana / (kana + ideographs)) of a PP-OCR read that makes the page Japanese: the AUTO probe with the
         * pack, and the whole page read under a Chinese hint.
         */
        const val ZH_KANA_SHARE = 0.15
        /** AUTO probe (with or without the pack): kana letters (besides the kana share) that make the page Japanese, decided. */
        const val JA_MIN_KANA = 2
        /** Chinese hint: kana (besides [ZH_KANA_SHARE]) the page must hold to be read again as Japanese. */
        const val HINT_KANA = 2
        /**
         * AUTO without the pack: kana share of the manga-ocr probe that makes the page Japanese. A share, not a count:
         * manga-ocr makes up a stray kana in Chinese text (one kana in 31 ideographs on a real Chinese page).
         */
        const val NO_PACK_KANA_SHARE = 0.20
        /** AUTO without the pack: the manga-ocr probe is Chinese only under this kana share. */
        const val NO_PACK_ZH_MAX_SHARE = 0.08
        /** AUTO without the pack: ideographs in the manga-ocr probe that make the page Chinese. */
        const val NO_PACK_HAN = 6

        /** kana / (kana + ideographs); 0 when both are 0. */
        fun kanaRatio(kana: Int, han: Int): Double = if (kana + han <= 0) 0.0 else kana.toDouble() / (kana + han)

        /**
         * The AUTO choice from a full probe (a probe cut by the budget is [AutoPick.JA]). ratio = [kanaRatio]
         * (kana = kana letters, [TextNorm.isKanaLetter]: marks such as ー and ・ do not count).
         *
         * | probe | rule (first match) | pick |
         * |---|---|---|
         * | with the pack (PP-OCR) | kana ≥ [JA_MIN_KANA] and ratio ≥ [ZH_KANA_SHARE] | [AutoPick.JA_DECIDED] |
         * | | a vertical line dropped and no more horizontal lines read ([zhVertical] > 0 and [zhVertical] ≥ [zhLines], Japanese written vertically in kanji) | [AutoPick.JA] |
         * | | ideographs ≥ [ZH_DECIDE_HAN] and mean confidence [conf] ≥ [ZH_MIN_CONF] | [AutoPick.ZH_DECIDED] |
         * | | ideographs ≥ [ZH_PAGE_HAN] and [conf] ≥ [ZH_MIN_CONF] | [AutoPick.ZH_PAGE] |
         * | | otherwise | [AutoPick.JA] |
         * | without it (manga-ocr) | kana ≥ [JA_MIN_KANA] and ratio ≥ [NO_PACK_KANA_SHARE] | [AutoPick.JA_DECIDED] |
         * | | ideographs ≥ [NO_PACK_HAN], ratio < [NO_PACK_ZH_MAX_SHARE] and no probed crop with an ideograph that is a tall column ([tallHan]) | [AutoPick.NEED_PACK] |
         * | | otherwise | [AutoPick.JA] |
         */
        internal fun autoPick(
            withPack: Boolean, kana: Int, han: Int, conf: Double, zhVertical: Int, zhLines: Int, tallHan: Boolean,
        ): AutoPick {
            val ratio = kanaRatio(kana, han)
            return if (withPack) when {
                kana >= JA_MIN_KANA && ratio >= ZH_KANA_SHARE -> AutoPick.JA_DECIDED
                zhVertical > 0 && zhVertical >= zhLines -> AutoPick.JA
                han >= ZH_DECIDE_HAN && conf >= ZH_MIN_CONF -> AutoPick.ZH_DECIDED
                han >= ZH_PAGE_HAN && conf >= ZH_MIN_CONF -> AutoPick.ZH_PAGE
                else -> AutoPick.JA
            } else when {
                kana >= JA_MIN_KANA && ratio >= NO_PACK_KANA_SHARE -> AutoPick.JA_DECIDED
                han >= NO_PACK_HAN && ratio < NO_PACK_ZH_MAX_SHARE && !tallHan -> AutoPick.NEED_PACK
                else -> AutoPick.JA
            }
        }

        /** NOT_READY for manga-ocr (the Japanese base models). */
        fun jaNotReady() = ComicException(ComicException.NOT_READY, "no recognizer", mapOf("missing" to listOf("ocr:${Lang.JA.code}")))

        /** NOT_READY for the Chinese pack: [ids] are the absent files (ModelCatalog.ZH ids). */
        fun zhNotReady(ids: List<String>) = ComicException(ComicException.NOT_READY, "zh pack missing", mapOf("missing" to ids))

        /** MODEL_INVALID for the Chinese pack file [id]. */
        fun zhInvalid(id: String) = ComicException(ComicException.MODEL_INVALID, "model invalid", mapOf("model" to id))

        /** Rejects pages the pipeline does not handle (size limits, webtoon strips). */
        fun checkPage(page: Raster) {
            if (page.width <= 0 || page.height <= 0) throw ComicException(ComicException.DECODE_FAILED, "empty image")
            if (page.width.toLong() * page.height > MAX_PIXELS) throw ComicException(ComicException.TOO_LARGE, "image too large")
            if (page.height.toFloat() / page.width > MAX_ASPECT) throw ComicException(ComicException.UNSUPPORTED, "aspect ratio")
        }

        /** Text boxes, plus every balloon that has no text box centred in it. */
        internal fun recognitionTargets(boxes: List<TextBox>): List<TextBox> {
            val text = boxes.filter { it.kind != BoxKind.BUBBLE }
            val lone = boxes.filter { b ->
                b.kind == BoxKind.BUBBLE && text.none { t -> b.box.contains(t.box.centerX.toInt(), t.box.centerY.toInt()) }
            }
            return text + lone
        }

        /** OCR order under the crop and time caps: text in balloons, then lone balloons, then free text; larger first. */
        internal fun ocrPriority(targets: List<TextBox>): List<TextBox> = targets.sortedWith(
            compareBy<TextBox>({ when (it.kind) { BoxKind.TEXT_BUBBLE -> 0; BoxKind.BUBBLE -> 1; BoxKind.TEXT_FREE -> 2 } })
                .thenByDescending { it.box.width.toLong() * it.box.height },
        )
    }
}

internal object Render {
    const val BALLOON_INSET = 0.14f
    const val BALLOON_MAX_WIDTH_X = 3.5f
    const val MASK_PAD = 2
    const val MIN_LEGIBLE_PX = 12f
    const val MIN_ABSOLUTE_PX = 7f
    const val MAX_WIDEN = 2.5f
    const val MIN_BALLOON_BOX_PX = 16f
    val BALLOON_ASPECTS: List<Float?> = listOf(null, 0.5f, 0.75f, 1f, 1.33f, 2f)

    /** Source glyph size from area per character (Panelglass's manga-ocr estimate). */
    fun fontSizeOf(box: Box, text: String): Float {
        val chars = text.count { !it.isWhitespace() }.coerceAtLeast(1)
        return sqrt(box.width.toFloat() * box.height / chars).coerceIn(8f, max(8f, min(box.width, box.height).toFloat())).coerceAtMost(200f)
    }
}
