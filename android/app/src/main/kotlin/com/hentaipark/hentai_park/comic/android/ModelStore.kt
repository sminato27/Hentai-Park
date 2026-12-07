package com.hentaipark.hentai_park.comic.android

import com.hentaipark.hentai_park.comic.core.Cancel
import com.hentaipark.hentai_park.comic.core.ComicException
import com.hentaipark.hentai_park.comic.core.ModelCatalog
import com.hentaipark.hentai_park.comic.core.ModelPaths
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The model files as the Dart downloader stores them in `noBackupFilesDir/comic/models` (ids and file names of
 * lib/comic_translate/model_catalog.dart; sizes and SHA-256 of the core [ModelCatalog]). `.part` files are ignored.
 *
 * The full SHA-256 check runs once per process and file: the result is remembered by (path, size, lastModified), so
 * the ~152 MB are not hashed again for every page. Hashing happens on the worker thread only.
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

    val paths = ModelPaths(file(detector), file(encoder), file(decoder), file(vocab))

    fun file(e: Entry) = File(dir, e.fileName)

    /** Present with the exact size and not known to be corrupt (no hashing). */
    fun ready(e: Entry): Boolean {
        val f = file(e)
        if (!f.isFile || f.length() != e.spec.bytes) return false
        return verified[f.path]?.takeIf { it.matches(f) }?.ok != false
    }

    val detectorReady: Boolean get() = ready(detector)
    val ocrJaReady: Boolean get() = ocrJa.all(::ready)

    /** Ids absent or of the wrong size. */
    fun missing(): List<String> = all.filter { e -> file(e).let { !it.isFile || it.length() != e.spec.bytes } }.map { it.id }

    /** Throws NOT_READY (missing ids) or MODEL_INVALID (first corrupt id). Worker thread: may hash the files. */
    fun requireValid(cancel: Cancel) {
        val missing = missing()
        if (missing.isNotEmpty()) throw ComicException(ComicException.NOT_READY, "models missing", mapOf("missing" to missing))
        for (e in all) {
            val f = file(e)
            val known = verified[f.path]?.takeIf { it.matches(f) }
            val ok = known?.ok ?: run {
                val stamp = Stamp(f.length(), f.lastModified(), ModelCatalog.verify(f, e.spec, cancel))
                verified[f.path] = stamp
                stamp.ok
            }
            if (!ok) throw ComicException(ComicException.MODEL_INVALID, "model invalid", mapOf("model" to e.id))
        }
    }

    /** Maps the core's model names in error details to the Dart ids. */
    fun idsFor(coreNames: List<*>): List<String> = coreNames.flatMap { n ->
        when (n) {
            "ocr:ja" -> ocrJa.map { it.id }
            else -> all.filter { it.coreName == n }.map { it.id }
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
