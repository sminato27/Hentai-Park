/*
 * Derived from Panelglass (https://github.com/smnexstudio/Panelglass), commit cb915b9eb80dd1fb94a92ca731b3526a30859001,
 * core/ocr/src/main/kotlin/com/smnexstudio/panelglass/core/ocr/RegionClusterer.kt.
 * Copyright 2026 smnexstudio. Licensed under the Apache License, Version 2.0
 * (http://www.apache.org/licenses/LICENSE-2.0). See the Panelglass NOTICE.
 *
 * Modified by the HentaiPark authors (2026): works on the core's internal line/draft types, keeps the recogniser
 * confidence and glyph size per region; Chinese lines join without spaces (TextNorm.joinZh). Distributed as part of HentaiPark.
 */
package com.hentaipark.hentai_park.comic.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Panelglass region kinds, before they are mapped to the wire [RegionKind]. */
internal enum class DraftKind { ENCLOSED, CAPTION, FREE, IN_SCENE, SFX }

/** One recognised crop in page pixels. */
internal data class TextLine(
    val box: Box,
    val text: String,
    val vertical: Boolean,
    val conf: Float,
    val fontSizePx: Float,
    val angle: Float = 0f,
)

/** A region while it is built, classified and ordered. */
internal data class Draft(
    val box: Box,
    val kind: DraftKind,
    val container: Box?,
    val vertical: Boolean,
    val text: String,
    val lines: List<TextLine>,
    val angle: Float,
    val conf: Float,
    val fontSizePx: Float,
    val bg: Int = Colors.WHITE,
    val fg: Int = Colors.BLACK,
)

/** Groups lines into regions by proximity, alignment and glyph-size similarity. */
internal class RegionClusterer(
    private val sizeRatioMax: Float = 1.6f,
    private val verticalGapFactor: Float = 1.1f,
    private val horizontalGapFactor: Float = 0.9f,
    private val minOverlap: Float = 0.2f,
) {
    fun cluster(lines: List<TextLine>, lang: Lang): List<Draft> {
        val input = distinct(lines.filter { it.text.isNotBlank() && !it.box.isEmpty })
        if (input.isEmpty()) return emptyList()
        val parent = IntArray(input.size) { it }
        fun find(i: Int): Int { var x = i; while (parent[x] != x) { parent[x] = parent[parent[x]]; x = parent[x] }; return x }
        fun union(a: Int, b: Int) { val ra = find(a); val rb = find(b); if (ra != rb) parent[ra] = rb }
        for (i in input.indices) for (j in i + 1 until input.size) if (shouldMerge(input[i], input[j])) union(i, j)
        val groups = input.indices.groupBy { find(it) }.values
        return ReadingOrder.sort(groups.map { idx -> build(idx.map { input[it] }, lang) }, lang.rtlReading) { it.box }
    }

    fun shouldMerge(a: TextLine, b: TextLine): Boolean {
        if (a.vertical != b.vertical) return false
        val ra = a.box; val rb = b.box
        return if (a.vertical) {
            val wa = ra.width.toFloat(); val wb = rb.width.toFloat()
            if (max(wa, wb) / max(1f, min(wa, wb)) > sizeRatioMax) return false
            val avgW = (wa + wb) / 2f
            val gap = max(ra.l, rb.l) - min(ra.r, rb.r)
            if (gap > verticalGapFactor * avgW) return false
            val overlap = min(ra.b, rb.b) - max(ra.t, rb.t)
            overlap >= minOverlap * min(ra.height, rb.height) || abs(ra.t - rb.t) <= avgW
        } else {
            val ha = ra.height.toFloat(); val hb = rb.height.toFloat()
            if (max(ha, hb) / max(1f, min(ha, hb)) > sizeRatioMax) return false
            val avgH = (ha + hb) / 2f
            val gap = max(ra.t, rb.t) - min(ra.b, rb.b)
            if (gap > horizontalGapFactor * avgH) return false
            val overlap = min(ra.r, rb.r) - max(ra.l, rb.l)
            val centered = abs(ra.centerX - rb.centerX) <= 0.6f * max(ra.width, rb.width)
            overlap >= minOverlap * min(ra.width, rb.width) || centered
        }
    }

    /** One region from lines known to belong together: columns right-to-left, rows top-to-bottom. */
    fun build(lines: List<TextLine>, lang: Lang): Draft {
        val group = distinct(lines)
        val vertical = group.count { it.vertical } * 2 >= group.size
        val ordered = if (vertical) group.sortedByDescending { it.box.r } else group.sortedWith(compareBy({ it.box.t }, { it.box.l }))
        val text = if (lang == Lang.ZH) TextNorm.joinZh(ordered.map { it.text }) else joinText(ordered.map { it.text }, cjk = lang == Lang.JA)
        val box = ordered.map { it.box }.reduce(Box::union)
        val sizes = ordered.map { it.fontSizePx }.sorted()
        return Draft(
            box = box, kind = DraftKind.FREE, container = null, vertical = vertical, text = text, lines = ordered,
            angle = ordered.map { it.angle }.average().toFloat(),
            conf = ordered.map { it.conf }.average().toFloat(),
            fontSizePx = sizes[sizes.size / 2],
        )
    }

    /** One copy of each line (overlapping boxes can read the same text twice). */
    fun distinct(lines: List<TextLine>): List<TextLine> {
        val out = ArrayList<TextLine>(lines.size)
        for (l in lines) if (out.none { it.text.trim() == l.text.trim() && it.box.iou(l.box) >= SAME_LINE_IOU }) out += l
        return out
    }

    private fun joinText(parts: List<String>, cjk: Boolean): String {
        val sb = StringBuilder()
        for (p in parts) {
            val t = p.trim()
            if (t.isEmpty()) continue
            if (sb.isNotEmpty()) {
                val noSpace = cjk && (TextNorm.isCjk(sb.last()) || TextNorm.isCjk(t.first()))
                if (!noSpace) sb.append(' ')
            }
            sb.append(t)
        }
        return sb.toString()
    }

    private companion object { const val SAME_LINE_IOU = 0.8f }
}
