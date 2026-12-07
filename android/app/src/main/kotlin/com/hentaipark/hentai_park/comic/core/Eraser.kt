/*
 * Derived from Panelglass (https://github.com/smnexstudio/Panelglass), commit cb915b9eb80dd1fb94a92ca731b3526a30859001,
 * core/render/src/main/kotlin/com/smnexstudio/panelglass/core/render/TextEraser.kt (container flood fill, Otsu glyph
 * mask, halo fill, ray inpainting with the smear gate).
 * Copyright 2026 smnexstudio. Licensed under the Apache License, Version 2.0
 * (http://www.apache.org/licenses/LICENSE-2.0). See the Panelglass NOTICE.
 *
 * Modified by the HentaiPark authors (2026): takes an [EraseTarget] instead of a TextRegion, works on [IntRaster],
 * allocation-free weighted median, balloon holes filled only near the text box. Distributed as part of HentaiPark.
 */
package com.hentaipark.hentai_park.comic.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** What the eraser needs to know about a region: its text [box] (page pixels), colours and glyph size. */
class EraseTarget(val box: Box, val enclosed: Boolean, val paper: Int, val ink: Int, val fontSizePx: Float)

/** A crop after an erase attempt; [raster] is untouched when [erased] is false. [glyphMask] is crop-local. */
class EraseResult(val raster: IntRaster, val erased: Boolean, val glyphMask: GlyphMask?, val method: Method) {
    enum class Method { NONE, CONTAINER_FILL, HALO_FILL, INPAINT, REJECTED_SMEAR }
}

/**
 * Removes source glyphs from a crop. Balloons / captions: flood-fill the paper from seeds around and between the
 * glyphs, fill the holes (glyphs) with the paper's own colour. Free text: Otsu glyph mask, halo test, then ray
 * inpainting, rejected when it smears.
 */
class TextEraser(
    private val floodTolerance: Int = 28,
    private val glyphDilate: Int = 3,
    private val haloDilate: Int = 5,
    private val haloStdDevMax: Float = 18f,
    private val haloMinLum: Int = 150,
) {
    /** [crop] covers [cropRect]; [target]'s box lies inside it. */
    fun erase(crop: IntRaster, cropRect: Box, target: EraseTarget): EraseResult =
        if (target.enclosed) eraseContainer(crop, cropRect, target) else eraseFree(crop, cropRect, target)

    private fun eraseContainer(crop: IntRaster, cropRect: Box, region: EraseTarget): EraseResult {
        val gray = crop.toGray()
        val local = region.box.offset(-cropRect.l, -cropRect.t).clamp(crop.width, crop.height)
        val reached = GlyphMask.empty(0, 0, crop.width, crop.height)
        val candidates = ringSeeds(local, crop.width, crop.height) + gridSeeds(local)
        val fgLum = Colors.lum(region.ink)
        val split = (fgLum + Colors.lum(region.paper)) / 2
        val bright = candidates.map { (x, y) -> gray[x, y] }.filter { if (fgLum < split) it > split else it < split }.sorted()
        val bgLum = if (bright.isEmpty()) Colors.lum(region.paper) else bright[bright.size / 2]
        for ((sx, sy) in candidates) {
            if (reached[sx, sy]) continue
            if (abs(gray[sx, sy] - bgLum) > floodTolerance) continue
            or(reached, FloodFill.fromPoint(gray, sx, sy, floodTolerance))
        }
        if (reached.count() == 0) return eraseFree(crop, cropRect, region)

        // Complement components touching the crop border are outside the container; the rest are glyph holes.
        val notReached = invert(reached)
        val borderTouching = GlyphMask.empty(0, 0, crop.width, crop.height)
        val notReachedGray = maskToGray(notReached)
        for (x in 0 until crop.width) for (y in intArrayOf(0, crop.height - 1)) {
            if (notReached[x, y] && !borderTouching[x, y]) or(borderTouching, FloodFill.fromPoint(notReachedGray, x, y, 0))
        }
        for (y in 0 until crop.height) for (x in intArrayOf(0, crop.width - 1)) {
            if (notReached[x, y] && !borderTouching[x, y]) or(borderTouching, FloodFill.fromPoint(notReachedGray, x, y, 0))
        }
        val holes = Morphology.ring(notReached, borderTouching)
        val fillMask = Morphology.dilate(holes, (region.fontSizePx / 12f).roundToInt().coerceIn(1, 3))

        // The fill must take the lettering out; otherwise the flood found the wrong side of the outline.
        var ink = 0; var inkCovered = 0
        for (y in local.t until local.b) for (x in local.l until local.r) {
            if (abs(gray[x, y] - bgLum) <= 2 * floodTolerance) continue
            ink++
            if (fillMask[x, y]) inkCovered++
        }
        if (ink > 0 && inkCovered < ink * MIN_INK_COVERED) return eraseFree(crop, cropRect, region)

        val out = crop.copy()
        val nearBox = local.inflate(max(4, region.fontSizePx.roundToInt()))
        val bg = (if (reached.count() >= 16) meanColor(crop, reached, nearBox) else null) ?: region.paper
        var filled = 0
        val interior = local.inflate(-1)
        val fillLum = Colors.lum(bg)
        // HentaiPark: holes are filled only near the text box. Panelglass fills every hole of the crop, which also
        // whitened specks of light art caught between a balloon's box corners and its outline.
        val reach = local.inflate(max(4, (region.fontSizePx * HOLE_REACH_OF_GLYPH).roundToInt()))
        for (y in 0 until crop.height) for (x in 0 until crop.width) {
            if (borderTouching[x, y] || !reach.contains(x, y)) continue
            val edge = interior.contains(x, y) && abs(gray[x, y] - fillLum) <= 2 * floodTolerance
            if (fillMask[x, y] || edge) { out[x, y] = bg; filled++ }
        }
        if (filled == 0) return eraseFree(crop, cropRect, region)
        return EraseResult(out, true, holes, EraseResult.Method.CONTAINER_FILL)
    }

    private fun gridSeeds(local: Box): List<Pair<Int, Int>> {
        if (local.width < 4 || local.height < 4) return emptyList()
        val step = max(4, min(local.width, local.height) / 8)
        val out = ArrayList<Pair<Int, Int>>()
        var y = local.t + step / 2
        while (y < local.b) {
            var x = local.l + step / 2
            while (x < local.r) { out += x to y; x += step }
            y += step
        }
        return out
    }

    private fun ringSeeds(local: Box, w: Int, h: Int): List<Pair<Int, Int>> {
        val out = ArrayList<Pair<Int, Int>>()
        val step = max(4, min(local.width, local.height) / 6)
        for (d in intArrayOf(3, 6)) {
            val r = local.inflate(d)
            var x = r.l
            while (x <= r.r) { out += x to r.t; out += x to r.b; x += step }
            var y = r.t
            while (y <= r.b) { out += r.l to y; out += r.r to y; y += step }
        }
        return out.filter { (x, y) -> x in 0 until w && y in 0 until h }
    }

    private fun eraseFree(crop: IntRaster, cropRect: Box, region: EraseTarget): EraseResult {
        val gray = crop.toGray()
        val local = region.box.offset(-cropRect.l, -cropRect.t).clamp(crop.width, crop.height)
        val glyph = glyphMask(gray, local, region) ?: return EraseResult(crop, false, null, EraseResult.Method.NONE)
        val glyphDil = Morphology.dilate(glyph, outlineReach(region.fontSizePx))

        // Halo test: free text often has a flat bright surround. Fill it and we're done.
        val halo = Morphology.dilate(glyphDil, haloDilate)
        val ring = Morphology.ring(halo, glyphDil)
        val ringStats = maskStats(gray, ring)
        if (ringStats.count > 12 && ringStats.stdDev <= haloStdDevMax && ringStats.mean >= haloMinLum) {
            val color = meanColor(crop, ring, null) ?: Colors.WHITE
            val out = crop.copy()
            for (y in 0 until crop.height) for (x in 0 until crop.width) if (glyphDil[x, y]) out[x, y] = color
            return EraseResult(out, true, glyph, EraseResult.Method.HALO_FILL)
        }

        val out = crop.copy()
        RayInpainter.inpaint(out, glyphDil)
        // Gate: streaks (variance jumps) or flattened texture (mean drops) mean the page would look worse.
        val inside = maskStats(out.toGray().sobelMagnitude(), glyphDil)
        val around = maskStats(gray.sobelMagnitude(), ring)
        val varRatio = inside.variance / maxOf(1f, around.variance)
        val meanRatio = inside.mean / maxOf(1f, around.mean)
        val smeared = varRatio > SMEAR_RATIO_MAX || (around.mean > TEXTURED_MEAN && (meanRatio < SMEAR_RATIO_MIN || varRatio < SMEAR_VAR_LOSS))
        return if (smeared) EraseResult(crop, false, glyph, EraseResult.Method.REJECTED_SMEAR)
        else EraseResult(out, true, glyph, EraseResult.Method.INPAINT)
    }

    /** Otsu on the box; the dark (or light, on dark art) class is the ink. */
    private fun glyphMask(gray: Gray, local: Box, region: EraseTarget): GlyphMask? {
        if (local.isEmpty) return null
        val sub = ByteArray(local.width * local.height)
        for (y in 0 until local.height) System.arraycopy(gray.px, (local.t + y) * gray.width + local.l, sub, y * local.width, local.width)
        val g = Gray(local.width, local.height, sub)
        val thr = g.otsuThreshold()
        val darkText = Colors.lum(region.ink) < Colors.lum(region.paper)
        val inner = g.threshold(thr, darkText)
        val full = GlyphMask.empty(0, 0, gray.width, gray.height)
        var n = 0
        for (y in 0 until local.height) for (x in 0 until local.width) if (inner[x, y]) { full.set(local.l + x, local.t + y, true); n++ }
        val frac = n.toFloat() / (local.width * local.height)
        return if (n < 4 || frac > 0.85f) null else full
    }

    private fun or(dst: GlyphMask, src: GlyphMask) {
        for (i in dst.bits.indices) dst.bits[i] = (dst.bits[i].toInt() or src.bits[i].toInt()).toByte()
    }

    private fun invert(m: GlyphMask): GlyphMask {
        val out = GlyphMask.empty(m.left, m.top, m.width, m.height)
        for (y in 0 until m.height) for (x in 0 until m.width) if (!m[x, y]) out.set(x, y, true)
        return out
    }

    private fun maskToGray(m: GlyphMask): Gray {
        val g = Gray(m.width, m.height, ByteArray(m.width * m.height))
        for (y in 0 until m.height) for (x in 0 until m.width) if (m[x, y]) g.set(x, y, 255)
        return g
    }

    private fun maskStats(gray: Gray, mask: GlyphMask): Stats {
        var n = 0; var s = 0.0; var s2 = 0.0
        for (y in 0 until mask.height) for (x in 0 until mask.width) if (mask[x, y]) {
            val v = gray[x, y].toDouble(); n++; s += v; s2 += v * v
        }
        if (n == 0) return Stats(0f, 0f, 0)
        val mean = s / n
        return Stats(mean.toFloat(), max(0.0, s2 / n - mean * mean).toFloat(), n)
    }

    /** Mean colour of [mask] pixels (inside [within] when given, falling back to the whole mask); null when empty. */
    private fun meanColor(crop: IntRaster, mask: GlyphMask, within: Box?): Int? {
        var n = 0; var r = 0L; var g = 0L; var b = 0L
        val ys = if (within == null) 0 until mask.height else max(0, within.t) until min(mask.height, within.b)
        val xs = if (within == null) 0 until mask.width else max(0, within.l) until min(mask.width, within.r)
        for (y in ys) for (x in xs) if (mask[x, y]) {
            val c = crop[x, y]; n++; r += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF
        }
        if (n == 0 && within != null) return meanColor(crop, mask, null)
        return if (n == 0) null else Colors.rgb((r / n).toInt(), (g / n).toInt(), (b / n).toInt())
    }

    internal fun outlineReach(fontSizePx: Float): Int =
        max(glyphDilate, (fontSizePx * OUTLINE_OF_GLYPH).roundToInt()).coerceAtMost(MAX_OUTLINE_PX)

    companion object {
        const val OUTLINE_OF_GLYPH = 0.08f
        const val MAX_OUTLINE_PX = 12
        const val MIN_INK_COVERED = 0.6f
        /** How far past the text box (in glyph heights) balloon holes are still filled. */
        const val HOLE_REACH_OF_GLYPH = 0.5f
        const val SMEAR_RATIO_MAX = 2.5f
        const val SMEAR_RATIO_MIN = 0.6f
        const val SMEAR_VAR_LOSS = 0.5f
        const val TEXTURED_MEAN = 20f
    }
}

/** For each masked pixel cast 8 rays, take the nearest unmasked value along each, per-channel weighted median. */
object RayInpainter {
    private val DX = intArrayOf(1, -1, 0, 0, 1, 1, -1, -1)
    private val DY = intArrayOf(0, 0, 1, -1, 1, -1, 1, -1)

    fun inpaint(raster: IntRaster, mask: GlyphMask, maxRay: Int = 64) {
        val w = raster.width; val h = raster.height
        val src = raster.argb.copyOf()
        val vals = IntArray(8); val weights = FloatArray(8)
        val chan = IntArray(8); val order = IntArray(8)
        for (y in 0 until h) for (x in 0 until w) {
            if (!mask[x, y]) continue
            var n = 0
            for (d in 0 until 8) {
                var cx = x; var cy = y; var dist = 0
                while (dist < maxRay) {
                    cx += DX[d]; cy += DY[d]; dist++
                    if (cx < 0 || cy < 0 || cx >= w || cy >= h) { dist = -1; break }
                    if (!mask[cx, cy]) break
                }
                if (dist <= 0 || dist >= maxRay) continue
                vals[n] = src[cy * w + cx]; weights[n] = 1f / dist; n++
            }
            if (n == 0) continue
            var total = 0f
            for (i in 0 until n) total += weights[i]
            var out = 0xFF shl 24
            for (shift in intArrayOf(16, 8, 0)) {
                for (i in 0 until n) { chan[i] = (vals[i] shr shift) and 0xFF; order[i] = i }
                // Insertion sort of at most 8 indices by channel value.
                for (i in 1 until n) {
                    val k = order[i]; var j = i - 1
                    while (j >= 0 && chan[order[j]] > chan[k]) { order[j + 1] = order[j]; j-- }
                    order[j + 1] = k
                }
                var acc = 0f; var pick = order[n - 1]
                for (i in 0 until n) { val k = order[i]; acc += weights[k]; if (acc >= total / 2f) { pick = k; break } }
                out = out or (chan[pick] shl shift)
            }
            raster.argb[y * w + x] = out
        }
    }
}
