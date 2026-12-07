/*
 * Derived from Panelglass (https://github.com/smnexstudio/Panelglass), commit cb915b9eb80dd1fb94a92ca731b3526a30859001:
 * core/ocr/.../RegionBuilder.kt, core/ocr/.../RegionClassifier.kt and dropNested / mergeSameBalloon of
 * core/pipeline/.../DetectionStage.kt.
 * Copyright 2026 smnexstudio. Licensed under the Apache License, Version 2.0
 * (http://www.apache.org/licenses/LICENSE-2.0). See the Panelglass NOTICE.
 *
 * Modified by the HentaiPark authors (2026): core draft types, block [Raster] reads, no full-page ML Kit lines.
 * Distributed as part of HentaiPark.
 */
package com.hentaipark.hentai_park.comic.core

import kotlin.math.abs

/** A draft plus what the detector said about it; [seed] is null for free text. */
internal class BuiltRegion(val draft: Draft, val seed: BoxKind?, val boxed: Boolean)

/**
 * Regions from recognised lines and detector boxes. Lines in the same box are one translation unit and the box's class
 * seeds the kind: text in a balloon is ENCLOSED whatever the ring test says. The region box is the union of its lines.
 */
internal class RegionBuilder(private val clusterer: RegionClusterer = RegionClusterer()) {

    fun build(lines0: List<TextLine>, boxes: List<TextBox>, lang: Lang): List<BuiltRegion> {
        val lines = lines0.filter { l -> l.text.any { it.isLetterOrDigit() } && !l.box.isEmpty }
        if (boxes.isEmpty()) return clusterer.cluster(lines, lang).map { BuiltRegion(it, null, false) }
        // Tight text boxes claim lines first; balloons only take what no text box covered.
        val containers = boxes.sortedBy { if (it.kind == BoxKind.BUBBLE) 1 else 0 }
        val byBox = LinkedHashMap<TextBox, MutableList<TextLine>>()
        val loose = ArrayList<TextLine>()
        for (line in lines) {
            val cx = line.box.centerX.toInt(); val cy = line.box.centerY.toInt()
            val box = containers.firstOrNull { it.box.contains(cx, cy) }
            if (box == null) loose += line else byBox.getOrPut(box) { ArrayList() } += line
        }
        val out = ArrayList<BuiltRegion>()
        val balloons = boxes.filter { it.kind == BoxKind.BUBBLE }
        for ((box, members) in byBox) {
            val built = clusterer.build(members, lang)
            val seed = if (box.kind == BoxKind.TEXT_FREE) null else BoxKind.TEXT_BUBBLE
            val balloon = if (seed == null) null else balloons.firstOrNull { it.box.contains(box.box.centerX.toInt(), box.box.centerY.toInt()) }?.box
                ?: box.box.takeIf { box.kind == BoxKind.BUBBLE }
            out += BuiltRegion(built.copy(container = balloon), seed, boxed = true)
        }
        for (r in clusterer.cluster(loose, lang)) out += BuiltRegion(r, null, false)
        return out
    }

    companion object {
        /** Balloon text keeps the classifier's colours but is ENCLOSED. */
        fun seeded(d: Draft, seed: BoxKind?): Draft =
            if (seed == BoxKind.TEXT_BUBBLE || seed == BoxKind.BUBBLE) d.copy(kind = DraftKind.ENCLOSED) else d

        /** Regions nested in a larger one that already holds their text. */
        fun dropNested(regions: List<Draft>): List<Draft> = regions.filterIndexed { i, r ->
            val core = r.text.filter(Char::isLetterOrDigit)
            if (core.isEmpty() || r.box.area <= 0L) return@filterIndexed true
            regions.withIndex().none { (j, o) ->
                j != i && (o.box.area > r.box.area || (o.box.area == r.box.area && j < i)) &&
                    (o.box.intersect(r.box)?.area ?: 0L) >= r.box.area * NESTED_SHARE &&
                    o.text.filter(Char::isLetterOrDigit).contains(core)
            }
        }

        /** Balloon text read as several regions (columns of one balloon) becomes one region, in reading order. */
        fun mergeSameBalloon(regions: List<Draft>, lang: Lang): List<Draft> {
            val groups = regions.withIndex()
                .filter { (_, r) -> r.kind == DraftKind.ENCLOSED && r.container != null && r.text.isNotBlank() }
                .groupBy { it.value.container!! }
                .filter { (balloon, members) ->
                    members.size > 1 && members.map { it.value.box }.let { bs ->
                        val u = bs.reduce(Box::union)
                        u.width <= bs.sumOf { it.width } * ADJACENT_SPAN && u.height <= bs.sumOf { it.height } * ADJACENT_SPAN &&
                            balloon.width <= u.width * Render.BALLOON_MAX_WIDTH_X
                    }
                }
            if (groups.isEmpty()) return regions
            val merged = HashMap<Int, Draft>()
            val gone = HashSet<Int>()
            val sep = if (lang.cjk) "" else " "
            for ((_, members) in groups) {
                val ordered = ReadingOrder.sort(members.map { it.value }, lang.rtlReading) { it.box }
                val first = ordered.first()
                merged[members.minOf { it.index }] = first.copy(
                    box = ordered.map { it.box }.reduce(Box::union),
                    text = if (lang == Lang.ZH) TextNorm.joinZh(ordered.map { it.text }) else ordered.joinToString(sep) { it.text.trim() },
                    lines = ordered.flatMap { it.lines },
                    vertical = ordered.count { it.vertical } * 2 >= ordered.size,
                    conf = ordered.minOf { it.conf },
                )
                members.forEach { gone += it.index }
            }
            return regions.mapIndexedNotNull { i, r -> merged[i] ?: r.takeIf { i !in gone } }
        }

        private const val NESTED_SHARE = 0.8f
        private const val ADJACENT_SPAN = 1.5f
    }
}

/**
 * Samples a ring 8–12 px outside a region: low variance + light → ENCLOSED, low variance + mid/dark → CAPTION, busy →
 * FREE / SFX (onomatopoeia-like text) / IN_SCENE (rotated). Paper and ink colours come from an Otsu split inside the
 * text box (the larger class is the paper).
 */
internal class RegionClassifier(
    private val ringInner: Int = 8,
    private val ringOuter: Int = 12,
    private val lowVarianceStdDev: Float = 20f,
    private val highLuminance: Int = 200,
) {
    fun classify(page: Raster, d: Draft): Draft {
        val ring = ringStats(page, d.box)
        val inner = page.crop(d.box)
        val split = innerSplit(inner)
        val bg = split?.first ?: ring?.meanColor ?: Colors.WHITE
        val fg = split?.second ?: foregroundColor(inner, Colors.lum(bg))
        val lowVar = ring != null && ring.lum.stdDev <= lowVarianceStdDev
        val sfxLike = TextNorm.looksLikeSfx(d.text) && d.fontSizePx >= 0.03f * minOf(page.width, page.height)
        val kind = when {
            ring == null -> DraftKind.FREE
            lowVar && ring.lum.mean >= highLuminance -> DraftKind.ENCLOSED
            lowVar -> DraftKind.CAPTION
            sfxLike -> DraftKind.SFX
            abs(d.angle) >= IN_SCENE_ANGLE -> DraftKind.IN_SCENE
            else -> DraftKind.FREE
        }
        return d.copy(kind = kind, bg = bg, fg = fg)
    }

    class RingStats(val lum: Stats, val meanColor: Int)

    fun ringStats(page: Raster, box: Box): RingStats? {
        val outer = box.inflate(ringOuter).clamp(page.width, page.height)
        if (outer.isEmpty) return null
        val innerRect = box.inflate(ringInner)
        val crop = page.crop(outer)
        var n = 0; var s = 0.0; var s2 = 0.0
        var r = 0L; var g = 0L; var b = 0L
        for (y in 0 until crop.height) {
            val ay = outer.t + y
            for (x in 0 until crop.width) {
                if (innerRect.contains(outer.l + x, ay)) continue
                val c = crop[x, y]
                val l = Colors.lum(c).toDouble()
                n++; s += l; s2 += l * l
                r += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF
            }
        }
        if (n < 16) return null
        val mean = s / n
        return RingStats(Stats(mean.toFloat(), maxOf(0.0, s2 / n - mean * mean).toFloat(), n),
            Colors.rgb((r / n).toInt(), (g / n).toInt(), (b / n).toInt()))
    }

    private fun innerSplit(crop: IntRaster): Pair<Int, Int>? {
        val n = crop.width * crop.height
        if (n < 64) return null
        val gray = crop.toGray()
        val thr = gray.otsuThreshold()
        var nd = 0; var rd = 0L; var gd = 0L; var bd = 0L
        var nl = 0; var rl = 0L; var gl = 0L; var bl = 0L
        for (i in 0 until n) {
            val c = crop.argb[i]
            val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
            if (gray.px[i].toInt() and 0xFF <= thr) { nd++; rd += r; gd += g; bd += b } else { nl++; rl += r; gl += g; bl += b }
        }
        if (minOf(nd, nl) < n * MIN_CLASS_FRACTION) return null
        val dark = Colors.rgb((rd / nd).toInt(), (gd / nd).toInt(), (bd / nd).toInt())
        val light = Colors.rgb((rl / nl).toInt(), (gl / nl).toInt(), (bl / nl).toInt())
        return if (nd >= nl) dark to light else light to dark
    }

    private fun foregroundColor(crop: IntRaster, bgLum: Int): Int {
        val darkText = bgLum >= 128
        var n = 0; var r = 0L; var g = 0L; var b = 0L
        for (i in 0 until crop.width * crop.height) {
            val c = crop.argb[i]
            val l = Colors.lum(c)
            val ink = if (darkText) l < bgLum - 60 else l > bgLum + 60
            if (ink) { n++; r += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF }
        }
        if (n == 0) return if (darkText) Colors.BLACK else Colors.WHITE
        return Colors.rgb((r / n).toInt(), (g / n).toInt(), (b / n).toInt())
    }

    companion object {
        const val IN_SCENE_ANGLE = 8f
        const val MIN_CLASS_FRACTION = 0.03f
    }
}
