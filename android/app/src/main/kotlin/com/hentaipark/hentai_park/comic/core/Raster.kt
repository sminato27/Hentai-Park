/*
 * Derived from Panelglass (https://github.com/smnexstudio/Panelglass), commit cb915b9eb80dd1fb94a92ca731b3526a30859001,
 * file core/ocr/src/main/kotlin/com/smnexstudio/panelglass/core/ocr/raster/Raster.kt and the GlyphMask class of
 * core/model/src/main/kotlin/com/smnexstudio/panelglass/core/model/Geometry.kt.
 * Copyright 2026 smnexstudio. Licensed under the Apache License, Version 2.0
 * (http://www.apache.org/licenses/LICENSE-2.0). See the Panelglass NOTICE.
 *
 * Modified by the HentaiPark authors (2026): the page is a block-based [Raster] interface (no full-page copy),
 * the in-memory raster became [IntRaster], packages and names changed, and the code was reduced to what the
 * HentaiPark comic translation pipeline uses. Distributed as part of HentaiPark.
 */
package com.hentaipark.hentai_park.comic.core

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * A page or crop as packed ARGB pixels, read and written in blocks. The Android implementation wraps a mutable
 * Bitmap; the core never asks for the whole page at once except through small strips or crops.
 *
 * Blocks must lie inside the raster; [out] / [src] are row-major with stride [w].
 */
interface Raster {
    val width: Int
    val height: Int
    fun getPixels(x: Int, y: Int, w: Int, h: Int, out: IntArray)
    fun setPixels(x: Int, y: Int, w: Int, h: Int, src: IntArray)
}

/** A raster held in an IntArray (crops, patches, the JVM tests). */
class IntRaster(override val width: Int, override val height: Int, val argb: IntArray = IntArray(width * height)) : Raster {
    init {
        require(width >= 0 && height >= 0 && argb.size >= width * height) { "bad raster size" }
    }

    operator fun get(x: Int, y: Int): Int = argb[y * width + x]
    operator fun set(x: Int, y: Int, v: Int) { argb[y * width + x] = v }

    override fun getPixels(x: Int, y: Int, w: Int, h: Int, out: IntArray) {
        checkBlock(x, y, w, h, out.size)
        for (row in 0 until h) System.arraycopy(argb, (y + row) * width + x, out, row * w, w)
    }

    override fun setPixels(x: Int, y: Int, w: Int, h: Int, src: IntArray) {
        checkBlock(x, y, w, h, src.size)
        for (row in 0 until h) System.arraycopy(src, row * w, argb, (y + row) * width + x, w)
    }

    private fun checkBlock(x: Int, y: Int, w: Int, h: Int, size: Int) {
        require(x >= 0 && y >= 0 && w >= 0 && h >= 0 && x + w <= width && y + h <= height && size >= w * h) { "block out of bounds" }
    }

    fun copy() = IntRaster(width, height, argb.copyOf())

    fun toGray(): Gray {
        val n = width * height
        val out = ByteArray(n)
        for (i in 0 until n) out[i] = Colors.lum(argb[i]).toByte()
        return Gray(width, height, out)
    }

    companion object {
        fun solid(width: Int, height: Int, color: Int) = IntRaster(width, height, IntArray(width * height) { color })
    }
}

/** Pixels of [rect] (clamped to the raster) as a new [IntRaster]; empty when the clamp leaves nothing. */
fun Raster.crop(rect: Box): IntRaster {
    val r = rect.clamp(width, height)
    if (r.isEmpty) return IntRaster(0, 0)
    val out = IntArray(r.width * r.height)
    getPixels(r.l, r.t, r.width, r.height, out)
    return IntRaster(r.width, r.height, out)
}

/** Writes [src] back at ([x], [y]). */
fun Raster.put(x: Int, y: Int, src: IntRaster) {
    if (src.width == 0 || src.height == 0) return
    setPixels(x, y, src.width, src.height, src.argb)
}

object Colors {
    const val WHITE = 0xFFFFFFFF.toInt()
    const val BLACK = 0xFF000000.toInt()

    /** Fast luminance used by the analysis stages (Panelglass `Raster.lum`). */
    fun lum(c: Int): Int {
        val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
        return (r * 77 + g * 151 + b * 28) shr 8
    }

    /** ITU-R 601 luma, the same as PIL's `convert("L")` (manga-ocr was trained on it). */
    fun luma601(c: Int): Int = (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000

    fun rgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
}

/** 8-bit luminance image. */
class Gray(val width: Int, val height: Int, val px: ByteArray) {
    operator fun get(x: Int, y: Int): Int = px[y * width + x].toInt() and 0xFF
    fun set(x: Int, y: Int, v: Int) { px[y * width + x] = v.toByte() }

    /** Sobel gradient magnitude, clipped to 0..255. */
    fun sobelMagnitude(): Gray {
        val out = ByteArray(width * height)
        if (width < 3 || height < 3) return Gray(width, height, out)
        for (y in 1 until height - 1) for (x in 1 until width - 1) {
            val gx = -this[x - 1, y - 1] - 2 * this[x - 1, y] - this[x - 1, y + 1] +
                this[x + 1, y - 1] + 2 * this[x + 1, y] + this[x + 1, y + 1]
            val gy = -this[x - 1, y - 1] - 2 * this[x, y - 1] - this[x + 1, y - 1] +
                this[x - 1, y + 1] + 2 * this[x, y + 1] + this[x + 1, y + 1]
            out[y * width + x] = minOf(255, (abs(gx) + abs(gy)) / 4).toByte()
        }
        return Gray(width, height, out)
    }

    /** Otsu's threshold over the histogram; pixels at or below it are the dark class. */
    fun otsuThreshold(): Int {
        val hist = IntArray(256)
        for (b in px) hist[b.toInt() and 0xFF]++
        val total = px.size.toLong()
        var sum = 0L
        for (i in 0 until 256) sum += i.toLong() * hist[i]
        var sumB = 0L; var wB = 0L; var best = 0.0; var thr = 127
        for (t in 0 until 256) {
            wB += hist[t]; if (wB == 0L) continue
            val wF = total - wB; if (wF == 0L) break
            sumB += t.toLong() * hist[t]
            val mB = sumB.toDouble() / wB; val mF = (sum - sumB).toDouble() / wF
            val between = wB.toDouble() * wF * (mB - mF) * (mB - mF)
            if (between > best) { best = between; thr = t }
        }
        return thr
    }

    /** Pixels darker (or lighter, when [darkText] is false) than [threshold]. */
    fun threshold(threshold: Int, darkText: Boolean): GlyphMask {
        val m = GlyphMask.empty(0, 0, width, height)
        for (y in 0 until height) for (x in 0 until width) {
            val v = this[x, y]
            if (if (darkText) v <= threshold else v > threshold) m.set(x, y, true)
        }
        return m
    }
}

class Stats(val mean: Float, val variance: Float, val count: Int) {
    val stdDev: Float get() = sqrt(variance)
}

/** A one-bit mask positioned at ([left], [top]); bits row-major relative to that corner. */
class GlyphMask(val left: Int, val top: Int, val width: Int, val height: Int, val bits: ByteArray) {
    operator fun get(x: Int, y: Int): Boolean {
        if (x < 0 || y < 0 || x >= width || y >= height) return false
        val i = y * width + x
        return (bits[i ushr 3].toInt() shr (i and 7)) and 1 == 1
    }

    fun set(x: Int, y: Int, v: Boolean) {
        val i = y * width + x
        val b = i ushr 3
        val m = 1 shl (i and 7)
        bits[b] = if (v) (bits[b].toInt() or m).toByte() else (bits[b].toInt() and m.inv()).toByte()
    }

    fun count(): Int {
        var c = 0
        for (b in bits) c += Integer.bitCount(b.toInt() and 0xFF)
        return c
    }

    companion object {
        fun empty(left: Int, top: Int, width: Int, height: Int) =
            GlyphMask(left, top, width, height, ByteArray((width * height + 7) / 8))
    }
}

object Morphology {
    /** Separable square dilation by [radius]. */
    fun dilate(mask: GlyphMask, radius: Int): GlyphMask {
        if (radius <= 0) return mask
        val w = mask.width; val h = mask.height
        val out = GlyphMask.empty(mask.left, mask.top, w, h)
        val tmp = GlyphMask.empty(0, 0, w, h)
        for (y in 0 until h) {
            var run = -1
            for (x in 0 until w) {
                if (mask[x, y]) run = x
                if (run >= 0 && x - run <= radius) tmp.set(x, y, true)
            }
            run = -1
            for (x in w - 1 downTo 0) {
                if (mask[x, y]) run = x
                if (run >= 0 && run - x <= radius) tmp.set(x, y, true)
            }
        }
        for (x in 0 until w) {
            var run = -1
            for (y in 0 until h) {
                if (tmp[x, y]) run = y
                if (run >= 0 && y - run <= radius) out.set(x, y, true)
            }
            run = -1
            for (y in h - 1 downTo 0) {
                if (tmp[x, y]) run = y
                if (run >= 0 && run - y <= radius) out.set(x, y, true)
            }
        }
        return out
    }

    /** Pixels in [outer] that are not in [inner]; both share geometry. */
    fun ring(outer: GlyphMask, inner: GlyphMask): GlyphMask {
        val out = GlyphMask.empty(outer.left, outer.top, outer.width, outer.height)
        for (y in 0 until outer.height) for (x in 0 until outer.width) if (outer[x, y] && !inner[x, y]) out.set(x, y, true)
        return out
    }
}

object FloodFill {
    /** 4-connected flood from ([sx], [sy]) through pixels within [tolerance] of the seed's luminance. */
    fun fromPoint(gray: Gray, sx: Int, sy: Int, tolerance: Int): GlyphMask {
        val w = gray.width; val h = gray.height
        val mask = GlyphMask.empty(0, 0, w, h)
        if (sx !in 0 until w || sy !in 0 until h) return mask
        val seed = gray[sx, sy]
        val stack = IntArray(w * h)
        var sp = 0
        stack[sp++] = sy * w + sx
        mask.set(sx, sy, true)
        while (sp > 0) {
            val i = stack[--sp]
            val x = i % w; val y = i / w
            if (x > 0) sp = push(gray, mask, x - 1, y, seed, tolerance, stack, sp)
            if (x < w - 1) sp = push(gray, mask, x + 1, y, seed, tolerance, stack, sp)
            if (y > 0) sp = push(gray, mask, x, y - 1, seed, tolerance, stack, sp)
            if (y < h - 1) sp = push(gray, mask, x, y + 1, seed, tolerance, stack, sp)
        }
        return mask
    }

    private fun push(gray: Gray, mask: GlyphMask, x: Int, y: Int, seed: Int, tol: Int, stack: IntArray, sp: Int): Int {
        if (mask[x, y]) return sp
        if (abs(gray[x, y] - seed) > tol) return sp
        mask.set(x, y, true)
        stack[sp] = y * gray.width + x
        return sp + 1
    }
}

/** Area-average resampling, read from a [Raster] in row strips. */
internal object Resample {
    /**
     * Pillow's `Image.resize(..., BILINEAR)` on an 8-bit single-channel image, bit for bit (antialiased triangle filter
     * with support scaled by the downscale factor, 22-bit fixed-point coefficients, horizontal pass first). manga-ocr's
     * Hugging Face processor resizes this way, so the model sees what it was trained on.
     */
    fun pilBilinear(src: ByteArray, w: Int, h: Int, outW: Int, outH: Int): ByteArray {
        val (hBounds, hK, hN) = coeffs(w, outW)
        val tmp = ByteArray(outW * h)
        for (y in 0 until h) for (x in 0 until outW) {
            val xmin = hBounds[2 * x]; val n = hBounds[2 * x + 1]
            var ss = 1 shl (PRECISION - 1)
            for (k in 0 until n) ss += (src[y * w + xmin + k].toInt() and 0xFF) * hK[x * hN + k]
            tmp[y * outW + x] = clip8(ss).toByte()
        }
        val (vBounds, vK, vN) = coeffs(h, outH)
        val out = ByteArray(outW * outH)
        for (y in 0 until outH) {
            val ymin = vBounds[2 * y]; val n = vBounds[2 * y + 1]
            for (x in 0 until outW) {
                var ss = 1 shl (PRECISION - 1)
                for (k in 0 until n) ss += (tmp[(ymin + k) * outW + x].toInt() and 0xFF) * vK[y * vN + k]
                out[y * outW + x] = clip8(ss).toByte()
            }
        }
        return out
    }

    private const val PRECISION = 22

    private fun clip8(ss: Int): Int { val v = ss shr PRECISION; return if (v < 0) 0 else if (v > 255) 255 else v }

    /** Pillow's precompute_coeffs + normalize_coeffs_8bpc for the bilinear filter. */
    private fun coeffs(inSize: Int, outSize: Int): Triple<IntArray, IntArray, Int> {
        val scale = inSize.toDouble() / outSize
        val filterScale = maxOf(1.0, scale)
        val support = 1.0 * filterScale
        val ksize = kotlin.math.ceil(support).toInt() * 2 + 1
        val bounds = IntArray(outSize * 2)
        val kk = IntArray(outSize * ksize)
        val pre = DoubleArray(ksize)
        for (xx in 0 until outSize) {
            val center = (xx + 0.5) * scale
            val ss = 1.0 / filterScale
            var xmin = (center - support + 0.5).toInt(); if (xmin < 0) xmin = 0
            var xmax = (center + support + 0.5).toInt(); if (xmax > inSize) xmax = inSize
            xmax -= xmin
            var ww = 0.0
            for (x in 0 until xmax) {
                val t = kotlin.math.abs((x + xmin - center + 0.5) * ss)
                val wgt = if (t < 1.0) 1.0 - t else 0.0
                pre[x] = wgt; ww += wgt
            }
            for (x in 0 until xmax) {
                val k = if (ww != 0.0) pre[x] / ww else pre[x]
                kk[xx * ksize + x] = if (k < 0) (k * (1 shl PRECISION) - 0.5).toInt() else (k * (1 shl PRECISION) + 0.5).toInt()
            }
            bounds[2 * xx] = xmin; bounds[2 * xx + 1] = xmax
        }
        return Triple(bounds, kk, ksize)
    }

    /** Pillow's `convert("L")`: (R·19595 + G·38470 + B·7471 + 0x8000) >> 16. */
    fun pilLuma(c: Int): Int = (((c shr 16) and 0xFF) * 19595 + ((c shr 8) and 0xFF) * 38470 + (c and 0xFF) * 7471 + 0x8000) shr 16

    /**
     * [src] squashed to [outW] × [outH] by averaging each output pixel's source cell (at least one source pixel);
     * the result is handed to [sink] as (index, argb). Reads one strip of source rows per output row.
     */
    inline fun areaAverage(src: Raster, outW: Int, outH: Int, cancel: Cancel?, sink: (Int, Int) -> Unit) {
        val w = src.width; val h = src.height
        val x0 = IntArray(outW); val x1 = IntArray(outW)
        for (ox in 0 until outW) {
            val a = (ox.toLong() * w / outW).toInt()
            x0[ox] = a
            x1[ox] = maxOf(a + 1, ((ox + 1).toLong() * w / outW).toInt()).coerceAtMost(w)
        }
        var strip = IntArray(0)
        for (oy in 0 until outH) {
            if (oy and 31 == 0) cancel?.check()
            val y0 = (oy.toLong() * h / outH).toInt()
            val y1 = maxOf(y0 + 1, ((oy + 1).toLong() * h / outH).toInt()).coerceAtMost(h)
            val rows = y1 - y0
            if (strip.size < rows * w) strip = IntArray(rows * w)
            src.getPixels(0, y0, w, rows, strip)
            for (ox in 0 until outW) {
                var r = 0L; var g = 0L; var b = 0L; var n = 0
                for (yy in 0 until rows) {
                    val base = yy * w
                    for (xx in x0[ox] until x1[ox]) {
                        val c = strip[base + xx]
                        r += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF; n++
                    }
                }
                sink(oy * outW + ox, Colors.rgb(((r + n / 2) / n).toInt(), ((g + n / 2) / n).toInt(), ((b + n / 2) / n).toInt()))
            }
        }
    }
}
