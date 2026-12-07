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
)

data class AnalysisResult(val width: Int, val height: Int, val regions: List<Region>, val stats: Map<String, Any>)

data class RenderStyle(val fontScale: Float = 1f, val bold: Boolean = true, val rtl: Boolean = false)

data class Skip(val id: Int, val reason: String)

data class RenderResult(val rendered: List<Int>, val skipped: List<Skip>, val stats: Map<String, Any>)

/**
 * Detect → read → build regions (analyze), and erase → lay out → letter (render), on the calling thread.
 *
 * Threading: one instance belongs to one worker thread (`park-comic`, see [ComicEngine]); [analyze], [render] and
 * [close] must all be called from it. Another thread only signals [Cancel.cancel] and enqueues [close].
 */
class ComicPipeline(
    val detector: ComicTextDetector,
    private val recognizerFor: (Lang) -> CropRecognizer?,
) : AutoCloseable {
    private val used = LinkedHashSet<CropRecognizer>()
    private val builder = RegionBuilder()
    private val classifier = RegionClassifier()
    private val eraser = TextEraser()

    fun analyze(
        page: Raster, lang: Lang, opts: AnalyzeOptions, cancel: Cancel,
        progress: (stage: String, done: Int, total: Int) -> Unit,
    ): AnalysisResult {
        checkPage(page)
        val recognizer = recognizerFor(lang)
            ?: throw ComicException(ComicException.NOT_READY, "no recognizer", mapOf("missing" to listOf("ocr:${lang.code}")))
        used += recognizer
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
        val lines = ArrayList<TextLine>()
        val rejected = HashSet<TextBox>()
        var crops = 0
        for ((i, target) in chosen.withIndex()) {
            cancel.check()
            if (System.nanoTime() - t1 >= budgetNs) { overBudget += chosen.subList(i, chosen.size); break }
            progress(STAGE_OCR, i, chosen.size)
            val box = target.box
            val pad = (max(box.width, box.height) * CROP_PAD).toInt().coerceAtLeast(2)
            val r = box.inflate(pad).clamp(page.width, page.height)
            if (r.width < 4 || r.height < 4) continue
            val crop = page.crop(r)
            val vertical = r.height > r.width
            val kind = if (target.kind == BoxKind.TEXT_FREE) RegionKind.FREE else RegionKind.BUBBLE
            crops++
            val read = try {
                if (recognizer is CancellableCropRecognizer) recognizer.read(crop, vertical, kind, cancel) else recognizer.read(crop, vertical, kind)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ComicException) {
                throw e
            } catch (e: Exception) {
                if (ComicException.isMemoryFailure(e)) throw ComicException(ComicException.OOM, "out of memory", cause = e)
                throw ComicException(ComicException.OCR_FAILED, "ocr failed", cause = e)
            }
            val text = read?.text?.trim().orEmpty()
            if (text.isEmpty()) continue
            val conf = read!!.conf.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
            if (target.kind == BoxKind.TEXT_FREE && conf < opts.freeMinConf) { rejected += target; continue }
            val chars = text.count { !it.isWhitespace() }.coerceAtLeast(1)
            val glyph = sqrt(r.width.toFloat() * r.height / chars).coerceIn(8f, max(8f, min(r.width, r.height).toFloat()))
            lines += TextLine(r.intersect(box) ?: r, text.take(MAX_TEXT), vertical, conf, glyph)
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
        )
        return AnalysisResult(page.width, page.height, regions, stats)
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
        const val PIPELINE_VERSION = 1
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
