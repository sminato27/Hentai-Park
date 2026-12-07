package com.hentaipark.hentai_park.comic.android

import com.hentaipark.hentai_park.comic.core.Cancel
import com.hentaipark.hentai_park.comic.core.ComicException
import com.hentaipark.hentai_park.comic.core.ModelCatalog
import com.hentaipark.hentai_park.comic.core.ModelPaths
import com.hentaipark.hentai_park.comic.core.OcrMode
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The model files as the Dart downloader stores them in `noBackupFilesDir/comic/models` (ids and file names of
 * lib/comic_translate/model_catalog.dart; sizes and SHA-256 of the core [ModelCatalog]). `.part` files are ignored.
 *
 * The full SHA-256 check runs once per process and file: the result is remembered by (path, size, lastModified), so
 * the ~152 MB are not hashed again for every page. Hashing happens on the worker thread only.
 *
 * The Chinese pack ([zh], PP-OCRv5) is separate from [all]: it is never required, and hashed only when a page may use it.
 */
class ModelStore(val dir: File) {
    class Entry(val id: String, val fileName: String, val spec: ModelCatalog.Spec) {
        /** Name the core uses for this model in NOT_READY / MODEL_INVALID details. */
        val coreName: String get() = spec.fileName
    }

    val detector = Entry("detector", "detector-v4-s_int8.onnx", ModelCatalog.DETECTOR)
    val encoder = Entry("ocr_ja_encoder", "manga-ocr-encoder.onnx", ModelCatalog.ENCODER)
    val decoder = Entry("ocr_ja_decoder", "manga-ocr-decoder.onnx", ModelCatalog.DECODER)
    val vocab = Entry("ocr_ja_vocab", "manga-ocr-vocab.txt", ModelCatalog.VOCAB)
    val all = listOf(detector, encoder, decoder, vocab)
    private val ocrJa = listOf(encoder, decoder, vocab)

    val zhDet = Entry("ocr_zh_det", "ppocr-v5-det.onnx", ModelCatalog.ZH_DET)
    val zhRec = Entry("ocr_zh_rec", "ppocr-v5-rec.onnx", ModelCatalog.ZH_REC)
    val zhDict = Entry("ocr_zh_dict", "ppocr-v5-dict.txt", ModelCatalog.ZH_DICT)
    /** The optional Chinese pack; not in [all], so it never blocks the Japanese path. */
    val zh = listOf(zhDet, zhRec, zhDict)

    val paths = ModelPaths(file(detector), file(encoder), file(decoder), file(vocab), file(zhDet), file(zhRec), file(zhDict))

    fun file(e: Entry) = File(dir, e.fileName)

    /** Present with the exact size and not known to be corrupt (no hashing). */
    fun ready(e: Entry): Boolean {
        val f = file(e)
        if (!f.isFile || f.length() != e.spec.bytes) return false
        return verified[f.path]?.takeIf { it.matches(f) }?.ok != false
    }

    val detectorReady: Boolean get() = ready(detector)
    val ocrJaReady: Boolean get() = ocrJa.all(::ready)
    val ocrZhReady: Boolean get() = zh.all(::ready)

    /** Ids absent or of the wrong size. */
    fun missing(): List<String> = all.filter { e -> file(e).let { !it.isFile || it.length() != e.spec.bytes } }.map { it.id }

    /**
     * Throws NOT_READY (missing ids) or MODEL_INVALID (first corrupt id) for the base models. Worker thread: may hash
     * the files. The Chinese pack is checked by [mode] (the OCR the page may use):
     * - [OcrMode.JA]: not looked at.
     * - [OcrMode.ZH]: required; absent files → NOT_READY (only those ids), wrong size or SHA-256 → MODEL_INVALID.
     * - [OcrMode.AUTO]: optional. When every file is present it is verified, and the id of a bad one is returned (not
     *   thrown: only a page that turns out to be Chinese fails, see AnalyzeOptions.zhInvalid). Absent files return null
     *   (the core reports them if the page needs them).
     */
    fun requireValid(cancel: Cancel, mode: OcrMode = OcrMode.JA): String? {
        val missing = missing()
        if (missing.isNotEmpty()) throw ComicException(ComicException.NOT_READY, "models missing", mapOf("missing" to missing))
        for (e in all) {
            if (!valid(e, cancel)) throw ComicException(ComicException.MODEL_INVALID, "model invalid", mapOf("model" to e.id))
        }
        when (mode) {
            OcrMode.JA -> return null
            OcrMode.ZH -> {
                val absent = zh.filter { !file(it).isFile }.map { it.id }
                if (absent.isNotEmpty()) throw ComicException(ComicException.NOT_READY, "models missing", mapOf("missing" to absent))
                for (e in zh) {
                    if (!valid(e, cancel)) throw ComicException(ComicException.MODEL_INVALID, "model invalid", mapOf("model" to e.id))
                }
                return null
            }
            OcrMode.AUTO -> {
                if (zh.any { !file(it).isFile }) return null
                return zh.firstOrNull { !valid(it, cancel) }?.id
            }
        }
    }

    /** Exact size and SHA-256 (remembered per path, size and modification time). */
    private fun valid(e: Entry, cancel: Cancel): Boolean {
        val f = file(e)
        if (f.length() != e.spec.bytes) return false
        val known = verified[f.path]?.takeIf { it.matches(f) }
        return known?.ok ?: run {
            val stamp = Stamp(f.length(), f.lastModified(), ModelCatalog.verify(f, e.spec, cancel))
            verified[f.path] = stamp
            stamp.ok
        }
    }

    /** Maps the core's model names in error details to the Dart ids. */
    fun idsFor(coreNames: List<*>): List<String> = coreNames.flatMap { n ->
        when (n) {
            "ocr:ja" -> ocrJa.map { it.id }
            else -> (all + zh).filter { it.coreName == n || it.id == n }.map { it.id }
        }
    }.distinct()

    private class Stamp(val length: Long, val modified: Long, val ok: Boolean) {
        fun matches(f: File) = f.length() == length && f.lastModified() == modified
    }

    companion object {
        /** Process-wide: a new store (or channel) does not hash again. */
        private val verified = ConcurrentHashMap<String, Stamp>()
    }
}
