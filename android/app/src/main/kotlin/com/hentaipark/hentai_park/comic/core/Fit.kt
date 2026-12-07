/*
 * Derived from Panelglass (https://github.com/smnexstudio/Panelglass), commit cb915b9eb80dd1fb94a92ca731b3526a30859001:
 * core/render/.../BalloonFit.kt (paper flood fill, largest centred rectangles, outline rays), core/render/.../TextFit.kt
 * (binary search on height and longest unbreakable run) and longestRun / panelInk of core/render/.../RegionRenderer.kt.
 * Copyright 2026 smnexstudio. Licensed under the Apache License, Version 2.0
 * (http://www.apache.org/licenses/LICENSE-2.0). See the Panelglass NOTICE.
 *
 * Modified by the HentaiPark authors (2026): TextFit measures through the [TextPainter] interface instead of
 * StaticLayout; only BalloonFit.shape is kept. Distributed as part of HentaiPark.
 */
package com.hentaipark.hentai_park.comic.core

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Where text fits inside a balloon whose stored shape is only its box: the paper is flood-filled from near the centre
 * on the erased pixels, and the largest centred rectangles inside it (for several width : height ratios) are the text
 * boxes; rays from the centroid give the outline the lettering is clipped to.
 */
object BalloonFit {
    const val PAPER_LUMA = 200
    const val MIN_SHARE = 0.25f

    class Shape(val boxes: List<FRect>, val outline: List<Pair<Float, Float>>)

    fun shape(pixels: IntArray, w: Int, h: Int, aspects: List<Float?>, insetShare: Float = 0.04f, points: Int = 32, grow: Float = 2f): Shape? {
        if (w < 8 || h < 8 || pixels.size < w * h) return null
        val paper = BooleanArray(w * h) { Colors.luma601(pixels[it]) >= PAPER_LUMA }
        val seed = seed(paper, w, h) ?: return null
        val inside = closeHoles(fill(paper, w, h, seed), w, h)
        var count = 0; var sx = 0L; var sy = 0L
        for (i in inside.indices) if (inside[i]) { count++; sx += i % w; sy += i / w }
        if (count < MIN_SHARE * w * h) return null
        val cx = sx.toFloat() / count
        val cy = sy.toFloat() / count
        val roomW = min(cx, w - 1 - cx)
        val roomH = min(cy, h - 1 - cy)
        val boxes = aspects.mapNotNull { aspect ->
            var hw = roomW; var hh = roomH
            if (aspect != null && roomH > 0f) { if (roomW / roomH > aspect) hw = roomH * aspect else hh = roomW / aspect }
            var lo = 0f; var hi = 1f
            repeat(16) {
                val s = (lo + hi) / 2f
                if (fits(inside, w, h, cx, cy, hw * s, hh * s)) lo = s else hi = s
            }
            if (lo <= 0.05f) null
            else FRect(cx - hw * lo, cy - hh * lo, cx + hw * lo, cy + hh * lo).let { it.inset(min(it.width, it.height) * insetShare) }
        }
        val reach = hypot(w.toFloat(), h.toFloat())
        val outline = (0 until points).map { k ->
            val a = 2.0 * Math.PI * k / points
            val dx = cos(a).toFloat(); val dy = sin(a).toFloat()
            var r = 0f
            while (r < reach) {
                val x = (cx + dx * (r + 0.5f)).toInt(); val y = (cy + dy * (r + 0.5f)).toInt()
                if (x !in 0 until w || y !in 0 until h || !inside[y * w + x]) break
                r += 0.5f
            }
            ((cx + dx * (r + grow)).coerceIn(0f, w.toFloat())) to ((cy + dy * (r + grow)).coerceIn(0f, h.toFloat()))
        }
        return Shape(boxes, outline)
    }

    private fun seed(paper: BooleanArray, w: Int, h: Int): Int? {
        val cx = w / 2; val cy = h / 2
        val reach = min(w, h) / 4
        for (r in 0..reach) for (dy in -r..r) for (dx in -r..r) {
            if (max(abs(dx), abs(dy)) != r) continue
            val x = cx + dx; val y = cy + dy
            if (x in 0 until w && y in 0 until h && paper[y * w + x]) return y * w + x
        }
        return null
    }

    private fun fill(paper: BooleanArray, w: Int, h: Int, seed: Int): BooleanArray {
        val inside = BooleanArray(w * h)
        val stack = IntArray(w * h)
        var top = 0
        stack[top++] = seed; inside[seed] = true
        while (top > 0) {
            val i = stack[--top]
            val x = i % w; val y = i / w
            if (x > 0 && paper[i - 1] && !inside[i - 1]) { inside[i - 1] = true; stack[top++] = i - 1 }
            if (x < w - 1 && paper[i + 1] && !inside[i + 1]) { inside[i + 1] = true; stack[top++] = i + 1 }
            if (y > 0 && paper[i - w] && !inside[i - w]) { inside[i - w] = true; stack[top++] = i - w }
            if (y < h - 1 && paper[i + w] && !inside[i + w]) { inside[i + w] = true; stack[top++] = i + w }
        }
        return inside
    }

    /** The balloon with its holes filled: what the box border cannot reach through non-paper is inside. */
    private fun closeHoles(inside: BooleanArray, w: Int, h: Int): BooleanArray {
        val outside = BooleanArray(w * h)
        val stack = IntArray(w * h)
        var top = 0
        fun seed(i: Int) { if (!inside[i] && !outside[i]) { outside[i] = true; stack[top++] = i } }
        for (x in 0 until w) { seed(x); seed((h - 1) * w + x) }
        for (y in 0 until h) { seed(y * w); seed(y * w + w - 1) }
        while (top > 0) {
            val i = stack[--top]
            val x = i % w; val y = i / w
            if (x > 0) seed(i - 1)
            if (x < w - 1) seed(i + 1)
            if (y > 0) seed(i - w)
            if (y < h - 1) seed(i + w)
        }
        return BooleanArray(w * h) { !outside[it] }
    }

    private fun fits(inside: BooleanArray, w: Int, h: Int, cx: Float, cy: Float, hw: Float, hh: Float): Boolean {
        for (i in 0..8) for (j in 0..8) {
            val x = (cx - hw + 2 * hw * i / 8f).toInt()
            val y = (cy - hh + 2 * hh * j / 8f).toInt()
            if (x !in 0 until w || y !in 0 until h || !inside[y * w + x]) return false
        }
        return true
    }
}

/**
 * The largest size at which wrapped text fits a box, by binary search on two tests that only get harder as the size
 * grows: the layout height fits, and the widest unbreakable run fits the width.
 */
object TextFit {
    const val LINE_SPACING = 0.95f

    /** Largest size in [minSize]..[maxSize] whose layout fits [w] × [h]; [minSize] when none does. */
    fun fit(painter: TextPainter, text: String, w: Int, h: Int, maxSize: Float, minSize: Float, bold: Boolean, rtl: Boolean): Float {
        if (maxSize <= minSize) return minSize
        var lo = minSize; var hi = maxSize
        var found = false
        repeat(8) {
            val mid = (lo + hi) / 2f
            if (fitsAt(painter, text, w, h, mid, bold, rtl)) { lo = mid; found = true } else hi = mid
        }
        if (!found && fitsAt(painter, text, w, h, minSize, bold, rtl)) return minSize
        return if (found) lo else minSize
    }

    fun fitsAt(painter: TextPainter, text: String, w: Int, h: Int, size: Float, bold: Boolean, rtl: Boolean): Boolean {
        val m = painter.measure(text, size, w, bold, rtl)
        return m.longestWord <= w && m.height <= h
    }

    /**
     * The widest run a line break may not split, by [width] of `[start, end)`: words between whitespace, and each
     * kanji / kana / fullwidth mark alone. A hyphen ends a run. Shared by the painters.
     */
    fun longestRun(text: String, width: (Int, Int) -> Float): Float {
        var best = 0f
        var start = -1
        for (i in text.indices) {
            val c = text[i]
            val cjk = breaksAnywhere(c)
            if (c.isWhitespace() || cjk) {
                if (start >= 0) { best = max(best, width(start, i)); start = -1 }
                if (cjk) best = max(best, width(i, i + 1))
            } else {
                if (start < 0) start = i
                if (c == '-') { best = max(best, width(start, i + 1)); start = -1 }
            }
        }
        if (start >= 0) best = max(best, width(start, text.length))
        return best
    }

    fun breaksAnywhere(c: Char): Boolean {
        val b = Character.UnicodeBlock.of(c) ?: return false
        return b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS || b == Character.UnicodeBlock.HIRAGANA ||
            b == Character.UnicodeBlock.KATAKANA || b == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION ||
            b == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS || b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A
    }

    /** [fg] when it stands out from [bg]; otherwise black on light, white on dark. */
    fun inkOn(fg: Int, bg: Int): Int =
        if (abs(Colors.lum(fg) - Colors.lum(bg)) >= 100) fg else if (Colors.lum(bg) < 128) Colors.WHITE else Colors.BLACK
}
