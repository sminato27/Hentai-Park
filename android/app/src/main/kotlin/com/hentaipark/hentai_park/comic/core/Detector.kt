/*
 * Derived from Panelglass (https://github.com/smnexstudio/Panelglass), commit cb915b9eb80dd1fb94a92ca731b3526a30859001,
 * core/ocr/src/main/kotlin/com/smnexstudio/panelglass/core/ocr/ComicTextDetector.kt (inference, thresholds, duplicate
 * collapse) and TextDetector.kt (BoxKind, TextBox).
 * Copyright 2026 smnexstudio. Licensed under the Apache License, Version 2.0
 * (http://www.apache.org/licenses/LICENSE-2.0). See the Panelglass NOTICE.
 *
 * Modified by the HentaiPark authors (2026): no android.*, no ML Kit backstop, no second-pass detector, no Hilt or
 * coroutines; the model is opened from a downloaded file, the 640×640 input is area-averaged straight from a block
 * [Raster], and runs are cancellable. Distributed as part of HentaiPark.
 */
package com.hentaipark.hentai_park.comic.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer

/** What the detector saw: a balloon, the text inside a balloon, or text on open art. */
enum class BoxKind { BUBBLE, TEXT_BUBBLE, TEXT_FREE }

/** A detector box in page pixels. */
data class TextBox(val box: Box, val kind: BoxKind, val score: Float)

/**
 * `ogkalu/comic-text-and-bubble-detector` (RT-DETR-v2, INT8 ONNX). Input `images` float32 [1, 3, 640, 640], RGB in
 * 0..1 (no mean/std), plus `orig_target_sizes` int64 [1, 2] = (width, height); outputs `labels` int64 [1, 300]
 * (0 bubble, 1 text_bubble, 2 text_free), `boxes` float32 [1, 300, 4] xyxy in original pixels, `scores` [1, 300].
 * No NMS: near-duplicates are collapsed by IoU.
 *
 * The session opens lazily on the first [detect]. Not thread-safe: every method, [close] included, must run on the
 * pipeline's worker thread. Another thread that wants it gone only cancels the job and enqueues the close
 * ([ComicEngine.release]).
 */
class ComicTextDetector(private val modelFile: File, private val threads: Int = Ort.defaultThreads) : AutoCloseable {
    private var session: OrtSession? = null

    val isLoaded: Boolean get() = session != null

    private fun session(): OrtSession = session ?: Ort.open(modelFile, threads, ModelCatalog.DETECTOR.fileName).also { session = it }

    /** Boxes on [page], in its pixels: score ≥ [CONFIDENCE], sides ≥ [MIN_SIDE], same-kind duplicates collapsed. */
    fun detect(page: Raster, cancel: Cancel): List<TextBox> {
        if (page.width <= 0 || page.height <= 0) return emptyList()
        val input = preprocess(page, cancel)
        return infer(input, page.width, page.height, cancel)
    }

    /** The page squashed to 640×640 by area averaging, NCHW float in 0..1. */
    fun preprocess(page: Raster, cancel: Cancel? = null): FloatBuffer {
        val plane = INPUT * INPUT
        val out = ByteBuffer.allocateDirect(3 * plane * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        Resample.areaAverage(page, INPUT, INPUT, cancel) { i, c ->
            out.put(i, ((c shr 16) and 0xFF) / 255f)
            out.put(plane + i, ((c shr 8) and 0xFF) / 255f)
            out.put(2 * plane + i, (c and 0xFF) / 255f)
        }
        return out
    }

    /** Runs the model on a prepared [input] for a page of [w] × [h]. */
    fun infer(input: FloatBuffer, w: Int, h: Int, cancel: Cancel): List<TextBox> {
        val s = session()
        val env = Ort.env
        input.rewind()
        val out = ArrayList<TextBox>()
        OnnxTensor.createTensor(env, input, longArrayOf(1, 3, INPUT.toLong(), INPUT.toLong())).use { images ->
            OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(w.toLong(), h.toLong())), longArrayOf(1, 2)).use { sizes ->
                Ort.run(s, mapOf(IMAGES to images, SIZES to sizes), cancel) { result ->
                    val labels = (result.get(LABELS).get() as OnnxTensor).longBuffer
                    val boxes = (result.get(BOXES).get() as OnnxTensor).floatBuffer
                    val scores = (result.get(SCORES).get() as OnnxTensor).floatBuffer
                    val n = minOf(labels.remaining(), scores.remaining(), boxes.remaining() / 4)
                    for (i in 0 until n) {
                        val score = scores.get(i)
                        if (!score.isFinite() || score < CONFIDENCE) continue
                        val kind = when (labels.get(i)) { 0L -> BoxKind.BUBBLE; 1L -> BoxKind.TEXT_BUBBLE; 2L -> BoxKind.TEXT_FREE; else -> continue }
                        val x0 = boxes.get(4 * i); val y0 = boxes.get(4 * i + 1); val x1 = boxes.get(4 * i + 2); val y1 = boxes.get(4 * i + 3)
                        if (!x0.isFinite() || !y0.isFinite() || !x1.isFinite() || !y1.isFinite()) continue
                        val rect = Box(x0.toInt(), y0.toInt(), x1.toInt(), y1.toInt()).clamp(w, h)
                        if (rect.width < MIN_SIDE || rect.height < MIN_SIDE) continue
                        out += TextBox(rect, kind, score)
                    }
                }
            }
        }
        return collapseDuplicates(out)
    }

    /** Must be called on the worker thread, never while [detect] runs. */
    override fun close() {
        val s = session
        session = null
        runCatching { s?.close() }
    }

    companion object {
        const val INPUT = 640
        const val IMAGES = "images"
        const val SIZES = "orig_target_sizes"
        const val LABELS = "labels"
        const val BOXES = "boxes"
        const val SCORES = "scores"
        const val CONFIDENCE = 0.30f
        const val DUPLICATE_IOU = 0.90f
        const val MIN_SIDE = 4

        /** Same-kind boxes that almost coincide are one detection; the higher score is kept. */
        fun collapseDuplicates(boxes: List<TextBox>): List<TextBox> {
            val kept = ArrayList<TextBox>()
            for (b in boxes.sortedByDescending { it.score }) {
                if (kept.none { k -> k.kind == b.kind && k.box.iou(b.box) >= DUPLICATE_IOU }) kept += b
            }
            return kept
        }
    }
}
