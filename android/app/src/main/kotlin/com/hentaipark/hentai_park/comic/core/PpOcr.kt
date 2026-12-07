/*
 * Chinese OCR with the PaddleOCR PP-OCRv5 mobile models (det + rec, Apache-2.0, PaddlePaddle authors; ONNX conversion
 * by the third-party repo webnn/PP-OCRv5-ONNX).
 *
 * This file is HentaiPark's own, independent reimplementation of the published PaddleOCR inference algorithm (DB text
 * detection with a probability threshold and box unclip, CTC greedy decoding over the character dictionary). No code
 * was copied from PaddleOCR or Panelglass.
 * Distributed as part of HentaiPark.
 */
package com.hentaipark.hentai_park.comic.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** One recognised horizontal line; [box] is in the coordinates of the crop given to [PpOcr.readLines]. */
data class ZhLine(val box: Box, val text: String, val conf: Float, val chars: Int)

/**
 * What PP-OCR read in one crop: horizontal lines in reading order, how many vertical columns were dropped, and how many
 * detected boxes were left unread over the per-crop caps ([PpOcr.MAX_COMPONENTS] boxes, [PpOcr.MAX_LINES] lines).
 */
data class ZhRead(val lines: List<ZhLine>, val verticalSkipped: Int, val capped: Int = 0) {
    /** Lines joined without spaces (one space only between ASCII letters/digits); confidence weighted by characters. */
    fun toCropText(): CropText? {
        val text = TextNorm.joinZh(lines.map { it.text })
        if (text.isBlank()) return null
        val n = lines.sumOf { it.chars }
        val conf = if (n == 0) 0f else (lines.sumOf { it.conf.toDouble() * it.chars } / n).toFloat()
        return CropText(text, conf)
    }
}

/**
 * PP-OCRv5 on one crop: the detector finds text lines, lines taller than 1.5× their width (vertical columns) are dropped,
 * the rest are recognised one by one and ordered by visual row, then x.
 *
 * - det: input NCHW float32 `[1, 3, h, w]` (h, w multiples of 32, longest side ≤ [DET_LIMIT]), ImageNet mean/std;
 *   output `[1, 1, h, w]` text probability.
 * - rec: input `[1, 3, 48, W]` ((x/255 − 0.5)/0.5), output `[1, T, V]` softmax; V = dictionary lines + 2 (blank, space).
 *
 * Input names come from the sessions. Sessions open lazily. Not thread-safe: every method, [close] included, runs on
 * the worker thread only.
 */
class PpOcr(
    private val detFile: File,
    private val recFile: File,
    private val dictFile: File,
    private val threads: Int = Ort.defaultThreads,
    /** Session factory (tests inject failures through it); the default opens through [Ort.open]. */
    private val open: (File, String) -> OrtSession = { f, id -> Ort.open(f, threads, id) },
) : CancellableCropRecognizer, AutoCloseable {
    private var det: OrtSession? = null
    private var rec: OrtSession? = null
    private var chars: Array<String> = emptyArray()

    val isLoaded: Boolean get() = det != null && rec != null

    private fun ensureLoaded() {
        if (det != null && rec != null) return
        close()
        val dict = try {
            loadDict(dictFile)
        } catch (e: IOException) {
            throw ComicException(ComicException.NOT_READY, "dict missing", mapOf("missing" to listOf(ModelCatalog.ZH_DICT.id)), e)
        }
        val d = open(detFile, ModelCatalog.ZH_DET.id)
        val r = try {
            open(recFile, ModelCatalog.ZH_REC.id)
        } catch (t: Throwable) {
            runCatching { d.close() }
            throw t
        }
        val v = runCatching { (r.outputInfo.values.first().info as TensorInfo).shape.last() }.getOrDefault(-1L)
        if (v > 0 && v != dict.size.toLong()) {
            runCatching { d.close() }; runCatching { r.close() }
            throw ComicException(ComicException.INTERNAL, "dict mismatch", mapOf("model" to ModelCatalog.ZH_DICT.id))
        }
        det = d; rec = r; chars = dict
    }

    override fun read(crop: Raster, vertical: Boolean, kind: RegionKind, cancel: Cancel): CropText? =
        readLines(crop, cancel).toCropText()

    /** Detects and reads the horizontal lines of [crop]. */
    fun readLines(crop: Raster, cancel: Cancel): ZhRead {
        if (crop.width < 2 || crop.height < 2) return ZhRead(emptyList(), 0)
        ensureLoaded()
        val px = IntArray(crop.width * crop.height)
        crop.getPixels(0, 0, crop.width, crop.height, px)
        val img = IntRaster(crop.width, crop.height, px)
        val found = detect(img, cancel)
        // Caps before the O(n²) row ordering: the first boxes in scan order, then the first lines in reading order.
        val boxes = found.take(MAX_COMPONENTS)
        val horizontal = ArrayList<Box>()
        var vertical = 0
        for (b in boxes) {
            if (b.width < 1 || b.height < 1) continue
            if (b.height >= VERTICAL_RATIO * b.width) vertical++ else horizontal += b
        }
        val ordered = orderLines(horizontal)
        val capped = (found.size - boxes.size) + max(0, ordered.size - MAX_LINES)
        val lines = ArrayList<ZhLine>()
        for (b in ordered.take(MAX_LINES)) {
            cancel.check()
            val (text, conf, n) = recognize(img.crop(b), cancel)
            if (text.isBlank()) continue
            lines += ZhLine(b, text, conf, n)
        }
        return ZhRead(lines, vertical, capped)
    }

    /** Line boxes in [img] pixels, in detection (row-major) order. */
    fun detect(img: IntRaster, cancel: Cancel): List<Box> {
        ensureLoaded()
        val d = det!!
        val (w, h) = detSize(img.width, img.height)
        val input = detInput(img, w, h)
        cancel.check()
        val prob = OnnxTensor.createTensor(Ort.env, input, longArrayOf(1, 3, h.toLong(), w.toLong())).use { x ->
            Ort.run(d, mapOf(d.inputNames.first() to x), cancel) { out ->
                val t = out.get(0) as OnnxTensor
                val shape = t.info.shape
                if (shape.size != 4 || shape[2] != h.toLong() || shape[3] != w.toLong()) {
                    throw ComicException(ComicException.INTERNAL, "det shape")
                }
                val fb = t.floatBuffer
                FloatArray(w * h).also { fb.get(it) }
            }
        }
        cancel.check()
        return components(prob, w, h).map { b -> scaleBack(b, w, h, img.width, img.height) }
    }

    /** Text, mean probability of the emitted characters and their count, for one line crop. */
    fun recognize(line: IntRaster, cancel: Cancel): Triple<String, Float, Int> {
        ensureLoaded()
        val r = rec!!
        val wr = recWidth(line.width, line.height)
        val input = recInput(line, wr)
        return OnnxTensor.createTensor(Ort.env, input, longArrayOf(1, 3, REC_H.toLong(), wr.toLong())).use { x ->
            Ort.run(r, mapOf(r.inputNames.first() to x), cancel) { out ->
                val t = out.get(0) as OnnxTensor
                val shape = t.info.shape
                if (shape.size != 3 || shape[2] != chars.size.toLong()) {
                    throw ComicException(ComicException.INTERNAL, "dict mismatch", mapOf("model" to ModelCatalog.ZH_DICT.id))
                }
                ctcDecode(t.floatBuffer, shape[1].toInt(), shape[2].toInt(), chars)
            }
        }
    }

    /** Worker thread only, never during a read. Sessions reopen on the next read. */
    override fun close() {
        val d = det; val r = rec
        det = null; rec = null; chars = emptyArray()
        runCatching { d?.close() }; runCatching { r?.close() }
    }

    companion object {
        const val DET_LIMIT = 960
        const val DET_THRESHOLD = 0.3f
        const val BOX_THRESHOLD = 0.6
        const val MIN_PIXELS = 20
        const val UNCLIP = 1.5
        const val REC_H = 48
        const val REC_MIN_W = 16
        const val REC_MAX_W = 1600
        /** A line at least this many times taller than wide is a vertical column (not read). */
        const val VERTICAL_RATIO = 1.5f
        /** Cost cap per crop (a balloon or caption rarely holds more lines). */
        const val MAX_LINES = 64
        /** Detected boxes kept per crop, in scan order, before vertical filtering and ordering (bounds [orderLines]). */
        const val MAX_COMPONENTS = 200
        private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        private val STD = floatArrayOf(0.229f, 0.224f, 0.225f)

        /**
         * Index 0 = CTC blank, 1..N = the dictionary lines (split on '\n', a final empty line dropped), N+1 = space.
         */
        fun loadDict(f: File): Array<String> {
            val lines = f.readText(Charsets.UTF_8).split('\n').toMutableList()
            if (lines.isNotEmpty() && lines.last().isEmpty()) lines.removeAt(lines.size - 1)
            return Array(lines.size + 2) { i -> when (i) { 0 -> ""; lines.size + 1 -> " "; else -> lines[i - 1] } }
        }

        /** Detector input size: scale s = min(1, 960 / longest side), each side rounded (half-even) to 32, at least 32. */
        fun detSize(w: Int, h: Int): Pair<Int, Int> {
            val s = min(1.0, DET_LIMIT.toDouble() / max(w, h))
            fun side(v: Int) = max(32, Math.rint(v * s / 32).toInt() * 32)
            return side(w) to side(h)
        }

        /** Line crop width for the recogniser: ceil(48 · W / H) clamped to 16..1600. */
        fun recWidth(w: Int, h: Int): Int = ceil(REC_H.toDouble() * w / h).toInt().coerceIn(REC_MIN_W, REC_MAX_W)

        /** Three byte planes (R, G, B) of [img], each resized with Pillow's bilinear filter to [w] × [h]. */
        private fun planes(img: IntRaster, w: Int, h: Int): Array<ByteArray> {
            val n = img.width * img.height
            val r = ByteArray(n); val g = ByteArray(n); val b = ByteArray(n)
            for (i in 0 until n) {
                val c = img.argb[i]
                r[i] = (c shr 16).toByte(); g[i] = (c shr 8).toByte(); b[i] = c.toByte()
            }
            return arrayOf(r, g, b).map { Resample.pilBilinear(it, img.width, img.height, w, h) }.toTypedArray()
        }

        /** NCHW float32 detector tensor: PIL bilinear to [w] × [h], (x/255 − mean)/std. */
        fun detInput(img: IntRaster, w: Int, h: Int): FloatBuffer {
            val p = planes(img, w, h)
            val plane = w * h
            val out = ByteBuffer.allocateDirect(3 * plane * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            for (c in 0 until 3) {
                val src = p[c]; val m = MEAN[c]; val s = STD[c]
                for (i in 0 until plane) out.put(c * plane + i, ((src[i].toInt() and 0xFF) / 255f - m) / s)
            }
            return out
        }

        /** NCHW float32 recogniser tensor: PIL bilinear to [wr] × 48, (x/255 − 0.5)/0.5. */
        fun recInput(line: IntRaster, wr: Int): FloatBuffer {
            val p = planes(line, wr, REC_H)
            val plane = wr * REC_H
            val out = ByteBuffer.allocateDirect(3 * plane * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            for (c in 0 until 3) {
                val src = p[c]
                for (i in 0 until plane) out.put(c * plane + i, ((src[i].toInt() and 0xFF) / 255f - 0.5f) / 0.5f)
            }
            return out
        }

        /**
         * DB post-processing on a [w] × [h] probability map: pixels > 0.3, 4-neighbour components (iterative BFS),
         * components under 20 px or of mean probability < 0.6 dropped, each kept one as its axis-aligned box grown by
         * d = round(area · 1.5 / (2 · (bw + bh))) (half-even) and clamped. Boxes are in map pixels, [r]/[b] exclusive,
         * in the order their first pixel appears in a row-major scan.
         */
        fun components(
            prob: FloatArray, w: Int, h: Int, threshold: Float = DET_THRESHOLD,
            minPixels: Int = MIN_PIXELS, boxThreshold: Double = BOX_THRESHOLD, unclip: Double = UNCLIP,
        ): List<Box> {
            require(prob.size >= w * h)
            val seen = BooleanArray(w * h)
            val queue = IntArray(w * h)
            val out = ArrayList<Box>()
            for (start in 0 until w * h) {
                if (seen[start] || !(prob[start] > threshold)) continue
                var head = 0; var tail = 0
                queue[tail++] = start; seen[start] = true
                var sum = 0.0
                var minX = w; var minY = h; var maxX = -1; var maxY = -1
                while (head < tail) {
                    val p = queue[head++]
                    val x = p % w; val y = p / w
                    sum += prob[p]
                    if (x < minX) minX = x; if (x > maxX) maxX = x
                    if (y < minY) minY = y; if (y > maxY) maxY = y
                    if (y + 1 < h) { val q = p + w; if (!seen[q] && prob[q] > threshold) { seen[q] = true; queue[tail++] = q } }
                    if (y > 0) { val q = p - w; if (!seen[q] && prob[q] > threshold) { seen[q] = true; queue[tail++] = q } }
                    if (x + 1 < w) { val q = p + 1; if (!seen[q] && prob[q] > threshold) { seen[q] = true; queue[tail++] = q } }
                    if (x > 0) { val q = p - 1; if (!seen[q] && prob[q] > threshold) { seen[q] = true; queue[tail++] = q } }
                }
                val n = tail
                if (n < minPixels) continue
                if (sum / n < boxThreshold) continue
                val bw = maxX - minX + 1; val bh = maxY - minY + 1
                val d = Math.rint(bw.toDouble() * bh * unclip / (2.0 * (bw + bh))).toInt()
                out += Box(max(0, minX - d), max(0, minY - d), min(w, maxX + 1 + d), min(h, maxY + 1 + d))
            }
            return out
        }

        /** A box of the [w] × [h] map in [imgW] × [imgH] image pixels (x · W / w, truncated). */
        fun scaleBack(b: Box, w: Int, h: Int, imgW: Int, imgH: Int): Box = Box(
            (b.l.toLong() * imgW).toDouble().div(w).toInt(), (b.t.toLong() * imgH).toDouble().div(h).toInt(),
            (b.r.toLong() * imgW).toDouble().div(w).toInt(), (b.b.toLong() * imgH).toDouble().div(h).toInt(),
        )

        /**
         * Greedy CTC over [t] steps of [v] probabilities: argmax per step (first maximum), repeats collapsed, blank (0)
         * dropped. Returns the text, the mean probability of the emitted characters and how many were emitted.
         */
        fun ctcDecode(probs: FloatBuffer, t: Int, v: Int, dict: Array<String>): Triple<String, Float, Int> {
            val sb = StringBuilder()
            var last = 0
            var sum = 0.0
            var n = 0
            for (step in 0 until t) {
                val base = step * v
                var best = 0
                var bestP = Float.NEGATIVE_INFINITY
                for (i in 0 until v) {
                    val p = probs.get(base + i)
                    if (p > bestP) { bestP = p; best = i }
                }
                if (best != 0 && best != last) {
                    sb.append(if (best < dict.size) dict[best] else "?")
                    sum += bestP; n++
                }
                last = best
            }
            return Triple(sb.toString(), if (n == 0) 0f else (sum / n).toFloat(), n)
        }

        /** Lines by visual row (centre y within half the median line height of the row), then left to right. */
        fun orderLines(boxes: List<Box>): List<Box> {
            if (boxes.size < 2) return boxes
            val heights = boxes.map { it.height }.sorted()
            val half = heights[heights.size / 2] * 0.5f
            val rows = ArrayList<MutableList<Box>>()
            for (b in boxes.sortedBy { it.centerY }) {
                val row = rows.lastOrNull()
                if (row != null && abs(b.centerY - row.map { it.centerY }.average().toFloat()) <= half) row += b
                else rows += mutableListOf(b)
            }
            return rows.flatMap { r -> r.sortedBy { it.l } }
        }
    }
}
