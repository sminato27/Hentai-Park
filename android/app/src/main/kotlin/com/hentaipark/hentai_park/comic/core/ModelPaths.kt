package com.hentaipark.hentai_park.comic.core

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/** The model files the pipeline opens. All four live in one directory (`noBackupFilesDir/comic/models` on Android). */
data class ModelPaths(val detector: File, val encoder: File, val decoder: File, val vocab: File) {
    companion object {
        fun inDir(dir: File) = ModelPaths(
            File(dir, ModelCatalog.DETECTOR.fileName),
            File(dir, ModelCatalog.ENCODER.fileName),
            File(dir, ModelCatalog.DECODER.fileName),
            File(dir, ModelCatalog.VOCAB.fileName),
        )
    }
}

/**
 * Pinned model files (Hugging Face revisions fixed by commit; sizes and SHA-256 checked on download and before use).
 * - Detector: ogkalu/comic-text-and-bubble-detector (Apache-2.0), RT-DETR-v2, INT8 export.
 * - manga-ocr: l0wgear/manga-ocr-2025-onnx, Optimum ONNX export of jzhang533/manga-ocr-base-2025 (Apache-2.0),
 *   fine-tuned from kha-white/manga-ocr-base (Apache-2.0, trained on Manga109-s and synthetic data).
 */
object ModelCatalog {
    class Spec(val fileName: String, val repo: String, val commit: String, val bytes: Long, val sha256: String) {
        val url: String get() = "https://huggingface.co/$repo/resolve/$commit/$fileName"
    }

    private const val DETECTOR_REPO = "ogkalu/comic-text-and-bubble-detector"
    private const val DETECTOR_COMMIT = "16e8a622f91fabc6b5b65c96d32d1183f8843546"
    private const val OCR_REPO = "l0wgear/manga-ocr-2025-onnx"
    private const val OCR_COMMIT = "e8b27bbd3f424fe3877e0bda704d6a920e4f0a33"

    val DETECTOR = Spec("detector-v4-s_int8.onnx", DETECTOR_REPO, DETECTOR_COMMIT, 11_120_765L,
        "5fe9e4f576e49d4e7e8b0e029d6d3cdc252abd4694113e1cae120e62c931ea79")
    val ENCODER = Spec("encoder_model.onnx", OCR_REPO, OCR_COMMIT, 22_356_885L,
        "f87668ae0f62d6f032dac6b213e8c0fea84cd15895ac8cab624cc9a2f49d4a27")
    val DECODER = Spec("decoder_model.onnx", OCR_REPO, OCR_COMMIT, 118_053_454L,
        "6b1fb216d542c4b2a4fa5b9d7ae3522081eb85fb959d2cecd28055af956a8a5e")
    val VOCAB = Spec("vocab.txt", OCR_REPO, OCR_COMMIT, 24_072L,
        "344fbb6b8bf18c57839e924e2c9365434697e0227fac00b88bb4899b78aa594d")

    val ALL: List<Spec> = listOf(DETECTOR, ENCODER, DECODER, VOCAB)

    /** Files of [ALL] absent from [dir] or of the wrong size (cheap check, no hashing). */
    fun missing(dir: File): List<String> = ALL.filter { s -> File(dir, s.fileName).let { !it.isFile || it.length() != s.bytes } }.map { it.fileName }

    /** Size and SHA-256 of [file] match [spec]. Streams the file; [cancel] is checked between buffers. */
    fun verify(file: File, spec: Spec, cancel: Cancel? = null): Boolean {
        if (!file.isFile || file.length() != spec.bytes) return false
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 16)
        FileInputStream(file).use { input ->
            while (true) {
                cancel?.check()
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) } == spec.sha256
    }
}
