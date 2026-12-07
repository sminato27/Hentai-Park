/*
 * Derived from Panelglass (https://github.com/smnexstudio/Panelglass), commit cb915b9eb80dd1fb94a92ca731b3526a30859001,
 * core/ocr/src/main/kotlin/com/smnexstudio/panelglass/core/ocr/MangaOcrRecognizer.kt (greedy decoding, token ids,
 * 48-token cap, confidence, repeat collapse).
 * Copyright 2026 smnexstudio. Licensed under the Apache License, Version 2.0
 * (http://www.apache.org/licenses/LICENSE-2.0). See the Panelglass NOTICE.
 *
 * Modified by the HentaiPark authors (2026): no android.*, coroutines or Hilt; preprocessing is a bit-exact port of Pillow's
 * convert("L") + bilinear resize (as the Hugging Face processor does); sessions open lazily from given files; runs are cancellable.
 * Distributed as part of HentaiPark.
 */
package com.hentaipark.hentai_park.comic.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.exp
import kotlin.math.ln

/**
 * manga-ocr (ViT encoder + BERT-style decoder, `l0wgear/manga-ocr-2025-onnx`) on one crop. The crop is squashed to
 * 224×224, made grey, normalised to −1..1 and fed whole (no line splitting). Encoder: `pixel_values` [1, 3, 224, 224]
 * → `last_hidden_state` [1, 197, 192]. Decoder: `input_ids` int64 [1, n] + `encoder_hidden_states` → `logits`
 * [1, n, 6144]. Greedy decoding from `[CLS]` until `[SEP]` or [MAX_TOKENS]; the export has no KV cache, so every
 * step re-runs the decoder on the whole prefix.
 *
 * Sessions open lazily. Not thread-safe: every method, [close] included, runs on the worker thread only.
 */
class MangaOcr(
    private val encoderFile: File,
    private val decoderFile: File,
    private val vocabFile: File,
    private val threads: Int = Ort.defaultThreads,
    /** Decoder step cap; Panelglass uses [MAX_TOKENS] (48), which cuts long balloons (see WP-A report). */
    private val maxTokens: Int = MAX_TOKENS,
) : CancellableCropRecognizer, AutoCloseable {
    private var encoder: OrtSession? = null
    private var decoder: OrtSession? = null
    private var vocab: List<String> = emptyList()

    val isLoaded: Boolean get() = encoder != null && decoder != null

    private fun ensureLoaded() {
        if (encoder != null && decoder != null) return
        close()
        val words = try {
            vocabFile.readLines(Charsets.UTF_8)
        } catch (e: java.io.IOException) {
            throw ComicException(ComicException.NOT_READY, "vocab missing", mapOf("missing" to listOf(ModelCatalog.VOCAB.fileName)), e)
        }
        if (words.size <= MASK_ID || words[CLS_ID] != "[CLS]" || words[SEP_ID] != "[SEP]") {
            throw ComicException(ComicException.MODEL_INVALID, "unexpected vocab", mapOf("model" to ModelCatalog.VOCAB.fileName))
        }
        val enc = Ort.open(encoderFile, threads, ModelCatalog.ENCODER.fileName)
        try {
            decoder = Ort.open(decoderFile, threads, ModelCatalog.DECODER.fileName)
        } catch (t: Throwable) {
            runCatching { enc.close() }
            throw t
        }
        encoder = enc
        vocab = words
    }

    override fun read(crop: Raster, vertical: Boolean, kind: RegionKind, cancel: Cancel): CropText? {
        if (crop.width < 2 || crop.height < 2) return null
        ensureLoaded()
        val (text, conf) = readTensor(preprocess(crop, cancel), maxTokens.coerceIn(1, 300), cancel)
        return if (text.isBlank()) null else CropText(text, conf)
    }

    /** Encoder once, then greedy decoding for at most [maxSteps] tokens. Returns the text and its confidence. */
    fun readTensor(pixels: FloatBuffer, maxSteps: Int, cancel: Cancel): Pair<String, Float> {
        ensureLoaded()
        val enc = encoder!!; val dec = decoder!!
        val env = Ort.env
        val ids = IntArray(maxSteps + 1); ids[0] = CLS_ID; var len = 1
        var logProb = 0.0; var tokens = 0
        pixels.rewind()
        OnnxTensor.createTensor(env, pixels, longArrayOf(1, 3, IMG.toLong(), IMG.toLong())).use { pv ->
            cancel.check()
            val ro = OrtSession.RunOptions()
            try {
                // The encoder output stays native and goes straight back in as the decoder input each step.
                val encOut = cancel.whileRunning({ ro.setTerminate(true) }) {
                    try { enc.run(mapOf(ENC_IN to pv), ro) } catch (e: ai.onnxruntime.OrtException) {
                        if (cancel.cancelled) throw java.util.concurrent.CancellationException("terminated") else throw e
                    }
                }
                encOut.use {
                    val hs = encOut.get(0) as OnnxTensor
                    while (len <= maxSteps) {
                        cancel.check()
                        val (next, p) = step(dec, hs, ids, len, cancel)
                        logProb += ln(p.coerceAtLeast(1e-9)); tokens++
                        if (next == SEP_ID) break
                        ids[len++] = next
                    }
                }
            } finally {
                ro.close()
            }
        }
        val confidence = if (tokens == 0) 0f else exp(logProb / tokens).toFloat()
        return collapseRepeats(decode(ids, 1, len), truncated = len > maxSteps) to confidence
    }

    /** One decoder call over the prefix; argmax of the last position with its softmax probability. */
    private fun step(dec: OrtSession, hidden: OnnxTensor, ids: IntArray, len: Int, cancel: Cancel): Pair<Int, Double> {
        val buf = LongBuffer.allocate(len)
        for (i in 0 until len) buf.put(ids[i].toLong())
        buf.rewind()
        return OnnxTensor.createTensor(Ort.env, buf, longArrayOf(1, len.toLong())).use { inputIds ->
            Ort.run(dec, mapOf(DEC_IDS to inputIds, DEC_HIDDEN to hidden), cancel) { out ->
                val logits = out.get(0) as OnnxTensor
                val shape = logits.info.shape
                val vocabSize = shape[shape.size - 1].toInt()
                val rows = shape[shape.size - 2].toInt()
                val fb = logits.floatBuffer
                val base = (rows - 1) * vocabSize
                var best = 0; var bestV = Float.NEGATIVE_INFINITY
                for (i in 0 until vocabSize) { val v = fb.get(base + i); if (v > bestV) { bestV = v; best = i } }
                var sum = 0.0
                for (i in 0 until vocabSize) sum += exp((fb.get(base + i) - bestV).toDouble())
                best to 1.0 / sum
            }
        }
    }

    /** Tokens after `[CLS]`, special ids dropped, WordPiece `##` continuations glued on. */
    private fun decode(ids: IntArray, from: Int, to: Int): String = buildString {
        for (i in from until to) {
            val id = ids[i]
            if (id <= MASK_ID || id >= vocab.size) continue
            val tok = vocab[id]
            append(if (tok.startsWith("##")) tok.substring(2) else tok)
        }
    }.trim()

    /** Worker thread only, never during [read]. Sessions reopen on the next read. */
    override fun close() {
        val e = encoder; val d = decoder
        encoder = null; decoder = null; vocab = emptyList()
        runCatching { e?.close() }; runCatching { d?.close() }
    }

    companion object {
        const val IMG = 224
        /** Panelglass's cap (the HF generation_config says 300, for beam search; 48 covers a balloon). */
        const val MAX_TOKENS = 48
        const val MIN_REPEAT = 4
        const val CLS_ID = 2
        const val SEP_ID = 3
        const val MASK_ID = 4
        const val ENC_IN = "pixel_values"
        const val DEC_IDS = "input_ids"
        const val DEC_HIDDEN = "encoder_hidden_states"

        /**
         * [crop] the way manga-ocr's processor sees it: Pillow `convert("L")`, bilinear resize to 224² (bit-exact port,
         * [Resample.pilBilinear]), normalised to −1..1, the grey value in all three channels, NCHW.
         */
        fun preprocess(crop: Raster, cancel: Cancel? = null): FloatBuffer {
            val plane = IMG * IMG
            val w = crop.width; val h = crop.height
            val px = IntArray(w * h)
            crop.getPixels(0, 0, w, h, px)
            val gray = ByteArray(w * h)
            for (i in px.indices) gray[i] = Resample.pilLuma(px[i]).toByte()
            cancel?.check()
            val small = Resample.pilBilinear(gray, w, h, IMG, IMG)
            val out = ByteBuffer.allocateDirect(3 * plane * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            for (i in 0 until plane) {
                val v = ((small[i].toInt() and 0xFF) / 255f - 0.5f) / 0.5f
                out.put(i, v); out.put(plane + i, v); out.put(2 * plane + i, v)
            }
            return out
        }

        /**
         * Greedy decoding can loop and re-emit the sentence until the cap. Trailing repeats of [MIN_REPEAT]+ chars are
         * dropped; when the cap cut the output ([truncated]) a final partial repeat goes too. Shorter periods
         * ("ハハハ", "そうそう") stay.
         */
        fun collapseRepeats(text: String, truncated: Boolean = false): String {
            var t = text
            var changed = true
            while (changed) {
                changed = false
                for (p in MIN_REPEAT..t.length / 2) {
                    if (t.regionMatches(t.length - p, t, t.length - 2 * p, p)) { t = t.dropLast(p); changed = true; break }
                }
            }
            if (!truncated) return t
            for (k in t.length / 2 downTo MIN_REPEAT) {
                if (t.regionMatches(t.length - k, t, 0, k)) return t.dropLast(k)
            }
            return t
        }
    }
}
