/*
 * Box is derived from IntRect in Panelglass (https://github.com/smnexstudio/Panelglass), commit
 * cb915b9eb80dd1fb94a92ca731b3526a30859001, core/model/src/main/kotlin/com/smnexstudio/panelglass/core/model/Geometry.kt;
 * the character tests come from TextNorm.kt of the same module.
 * Copyright 2026 smnexstudio. Licensed under the Apache License, Version 2.0
 * (http://www.apache.org/licenses/LICENSE-2.0). See the Panelglass NOTICE.
 *
 * Modified by the HentaiPark authors (2026): renamed to Box (l, t, r, b), serialization removed, and the HentaiPark
 * region contract (Region, RegionKind, ReadState, CropRecognizer, TextPainter) added. Distributed as part of HentaiPark.
 */
package com.hentaipark.hentai_park.comic.core

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Source languages the pipeline reads: Japanese (manga-ocr) and Chinese (PP-OCRv5, horizontal lines only). */
enum class Lang(val code: String) {
    JA("ja"),
    ZH("zh");

    /**
     * Reading order of balloons in a row. Chinese is left-to-right (JMComic pages are mostly webtoon slices); it only
     * affects the order of the translation context.
     */
    val rtlReading: Boolean get() = this == JA

    /** Lines and balloon parts join without spaces (CJK script). */
    val cjk: Boolean get() = this == JA || this == ZH

    companion object {
        fun fromCode(code: String?): Lang? = entries.firstOrNull { it.code == code }
    }
}

/** Which OCR reads a page: a fixed language or [AUTO] (chosen per page by a short probe, see ComicPipeline.analyze). */
enum class OcrMode(val code: String) {
    AUTO("auto"),
    JA("ja"),
    ZH("zh");

    companion object {
        fun fromCode(code: String?): OcrMode? = entries.firstOrNull { it.code == code }
        fun of(lang: Lang): OcrMode = when (lang) { Lang.JA -> JA; Lang.ZH -> ZH }
    }
}

enum class RegionKind(val wire: String) {
    BUBBLE("bubble"), CAPTION("caption"), FREE("free"), SFX("sfx");

    companion object {
        fun fromWire(s: String?): RegionKind? = entries.firstOrNull { it.wire == s }
    }
}

enum class ReadState(val wire: String) {
    OK("ok"), UNREADABLE("unreadable"), LOW_CONF("low_conf");

    companion object {
        fun fromWire(s: String?): ReadState? = entries.firstOrNull { it.wire == s }
    }
}

/** Integer rectangle in page pixels; [r] and [b] are exclusive. */
data class Box(val l: Int, val t: Int, val r: Int, val b: Int) {
    val width: Int get() = r - l
    val height: Int get() = b - t
    val centerX: Float get() = (l + r) / 2f
    val centerY: Float get() = (t + b) / 2f
    val area: Long get() = max(0, width).toLong() * max(0, height)
    val isEmpty: Boolean get() = width <= 0 || height <= 0

    fun union(o: Box) = Box(min(l, o.l), min(t, o.t), max(r, o.r), max(b, o.b))
    fun intersect(o: Box): Box? {
        val x = Box(max(l, o.l), max(t, o.t), min(r, o.r), min(b, o.b))
        return if (x.isEmpty) null else x
    }
    fun inflate(dx: Int, dy: Int = dx) = Box(l - dx, t - dy, r + dx, b + dy)
    fun offset(dx: Int, dy: Int) = Box(l + dx, t + dy, r + dx, b + dy)
    fun clamp(w: Int, h: Int) = Box(l.coerceIn(0, w), t.coerceIn(0, h), r.coerceIn(0, w), b.coerceIn(0, h))
    fun scale(f: Float) = Box((l * f).toInt(), (t * f).toInt(), (r * f).roundToInt(), (b * f).roundToInt())
    fun contains(x: Int, y: Int) = x in l until r && y in t until b

    /** Fraction of this box covered by [o]. */
    fun overlapFraction(o: Box): Float {
        val i = intersect(o) ?: return 0f
        return if (area == 0L) 0f else i.area.toFloat() / area
    }

    fun iou(o: Box): Float {
        val inter = intersect(o)?.area ?: 0L
        val union = area + o.area - inter
        return if (union <= 0L) 0f else inter.toFloat() / union
    }
}

/** Float rectangle (balloon interiors). */
data class FRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    fun inset(d: Float) = FRect(left + d, top + d, right - d, bottom - d)
}

/**
 * One translation unit on the page. Coordinates are page pixels. [box] is the text (the erase area), [bubble] the
 * balloon it sits in (where the translation may spread), [lines] the recognised crops. [paper] / [ink] are ARGB
 * sampled around and inside the text. [polygon] is reserved (always null in the MVP).
 */
data class Region(
    val id: Int,
    val kind: RegionKind,
    val box: Box,
    val bubble: Box?,
    val lines: List<Box>,
    val vertical: Boolean,
    val angle: Float,
    val text: String,
    val conf: Float,
    val paper: Int?,
    val ink: Int?,
    val read: ReadState,
    val polygon: FloatArray?,
)

data class CropText(val text: String, val conf: Float)

/** Reads the text of one crop. manga-ocr for Japanese; other languages may plug another engine later. */
fun interface CropRecognizer {
    fun read(crop: Raster, vertical: Boolean, kind: RegionKind): CropText?
}

/** A [CropRecognizer] whose model calls can be interrupted through [Cancel]; the pipeline prefers this entry point. */
interface CancellableCropRecognizer : CropRecognizer {
    fun read(crop: Raster, vertical: Boolean, kind: RegionKind, cancel: Cancel): CropText?
    override fun read(crop: Raster, vertical: Boolean, kind: RegionKind): CropText? = read(crop, vertical, kind, Cancel())
}

/**
 * Size of [text] wrapped to a width: [width] / [height] of the laid-out block, [lines] its line count and
 * [longestWord] the widest run a line break may not split ([TextFit.longestRun]).
 */
data class TextMetricsInfo(val width: Float, val height: Float, val lines: Int, val longestWord: Float)

/**
 * Lays out and draws text for the renderer. Android: StaticLayout with Typeface.SANS_SERIF; JVM tests: Graphics2D.
 * Implementations wrap at word boundaries (CJK anywhere), centre each line, and must be called from one thread.
 */
interface TextPainter {
    /** [text] at [sizePx] wrapped to [maxW]. */
    fun measure(text: String, sizePx: Float, maxW: Int, bold: Boolean, rtl: Boolean): TextMetricsInfo

    /**
     * [text] at [sizePx] wrapped to [w] and centred in a transparent [w] × [h] patch (clipped to it), in [color],
     * with an outline of [strokePx] in [stroke] when [stroke] is not null. Non-premultiplied ARGB.
     */
    fun paint(text: String, sizePx: Float, w: Int, h: Int, bold: Boolean, rtl: Boolean, color: Int, stroke: Int?, strokePx: Float): IntRaster
}

internal object TextNorm {
    fun isKatakana(c: Char) = c.code in 0x30A0..0x30FF || c.code in 0x31F0..0x31FF
    fun isHiragana(c: Char) = c.code in 0x3040..0x309F
    fun isHangul(c: Char) = c.code in 0xAC00..0xD7AF || c.code in 0x1100..0x11FF || c.code in 0x3130..0x318F
    fun isCjkIdeograph(c: Char) = c.code in 0x4E00..0x9FFF || c.code in 0x3400..0x4DBF
    fun isCjk(c: Char) = isKatakana(c) || isHiragana(c) || isHangul(c) || isCjkIdeograph(c)
    fun isKana(c: Char) = isKatakana(c) || isHiragana(c)
    /**
     * Kana letters only: hiragana U+3041..3096, katakana U+30A1..30FA and U+31F0..31FF. Leaves out the marks
     * (ー ・ ゝ ゞ ヽ ヾ, the combining sound marks) that PP-OCR also emits for Chinese 一, —— or ….
     */
    fun isKanaLetter(c: Char) = c.code in 0x3041..0x3096 || c.code in 0x30A1..0x30FA || c.code in 0x31F0..0x31FF
    /** CJK symbols and punctuation (U+3000..303F) and half/full-width forms (U+FF00..FFEF). */
    fun isCjkPunct(c: Char) = c.code in 0x3000..0x303F || c.code in 0xFF00..0xFFEF
    fun isAsciiAlnum(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'

    /** Chinese line join: no separator, except one space between two ASCII letters/digits. */
    fun joinZh(parts: List<String>): String {
        val sb = StringBuilder()
        for (p in parts) {
            val t = p.trim()
            if (t.isEmpty()) continue
            if (sb.isNotEmpty() && isAsciiAlnum(sb.last()) && isAsciiAlnum(t.first())) sb.append(' ')
            sb.append(t)
        }
        return sb.toString()
    }

    /** Short, mostly katakana → onomatopoeia (Panelglass heuristic; punctuation and width folded out first). */
    fun looksLikeSfx(text: String): Boolean {
        val t = text.filter { it.isLetterOrDigit() || it == 'ー' || it == '〜' }
        if (t.isEmpty() || t.length > 6) return false
        val kana = t.count { isKatakana(it) || isHangul(it) || it == 'ー' || it == '〜' }
        return kana.toFloat() / t.length >= 0.7f
    }
}
