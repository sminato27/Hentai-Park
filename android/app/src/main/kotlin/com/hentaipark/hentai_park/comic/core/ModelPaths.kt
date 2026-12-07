package com.hentaipark.hentai_park.comic.core

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/**
 * The model files the pipeline opens. All live in one directory (`noBackupFilesDir/comic/models` on Android).
 * [zhDet] / [zhRec] / [zhDict] are the optional Chinese pack (PP-OCRv5); null means the caller has no such pack. They
 * never gate the Japanese path.
 */
data class ModelPaths(
    val detector: File, val encoder: File, val decoder: File, val vocab: File,
    val zhDet: File? = null, val zhRec: File? = null, val zhDict: File? = null,
) {
    /** The Chinese pack files paired with their specs (null file = not configured). */
    val zh: List<Pair<File?, ModelCatalog.Spec>> get() = listOf(zhDet to ModelCatalog.ZH_DET, zhRec to ModelCatalog.ZH_REC, zhDict to ModelCatalog.ZH_DICT)

    companion object {
        fun inDir(dir: File) = ModelPaths(
            File(dir, ModelCatalog.DETECTOR.fileName),
            File(dir, ModelCatalog.ENCODER.fileName),
            File(dir, ModelCatalog.DECODER.fileName),
            File(dir, ModelCatalog.VOCAB.fileName),
            File(dir, ModelCatalog.ZH_DET.fileName),
            File(dir, ModelCatalog.ZH_REC.fileName),
            File(dir, ModelCatalog.ZH_DICT.fileName),
        )
    }
}

/**
 * Pinned model files (Hugging Face revisions fixed by commit; sizes and SHA-256 checked on download and before use).
 * - Detector: ogkalu/comic-text-and-bubble-detector (Apache-2.0), RT-DETR-v2, INT8 export.
 * - manga-ocr: l0wgear/manga-ocr-2025-onnx, Optimum ONNX export of jzhang533/manga-ocr-base-2025 (Apache-2.0),
 *   fine-tuned from kha-white/manga-ocr-base (Apache-2.0, trained on Manga109-s and synthetic data).
 * - Chinese pack (optional, [ZH]): PaddleOCR PP-OCRv5 mobile det + rec (Apache-2.0), ONNX conversion by the third-party
 *   repo webnn/PP-OCRv5-ONNX. Not part of [ALL]: a missing or bad Chinese file never blocks the Japanese path.
 */
object ModelCatalog {
    /** [id] is the name used in error details (the Dart id for the Chinese pack; the file name otherwise). */
    class Spec(val fileName: String, val repo: String, val commit: String, val bytes: Long, val sha256: String, val id: String = fileName) {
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

    private const val ZH_REPO = "webnn/PP-OCRv5-ONNX"
    private const val ZH_COMMIT = "006b4419a415072fbb16a1d7d0d8548f789a8fae"

    val ZH_DET = Spec("ch_PP-OCRv5_det.onnx", ZH_REPO, ZH_COMMIT, 4_748_769L,
        "d7fe3ea74652890722c0f4d02458b7261d9f5ae6c92904d05707c9eb155c7924", id = "ocr_zh_det")
    val ZH_REC = Spec("ch_PP-OCRv5_rec.onnx", ZH_REPO, ZH_COMMIT, 16_517_247L,
        "bf66820f48fa99f779974c4df78e5274a9d8e0458c4137e8c5357e40e2c3faf2", id = "ocr_zh_rec")
    val ZH_DICT = Spec("ch_PP-OCRv5_dict.txt", ZH_REPO, ZH_COMMIT, 74_012L,
        "d1979e9f794c464c0d2e0b70a7fe14dd978e9dc644c0e71f14158cdf8342af1b", id = "ocr_zh_dict")

    /** The optional Chinese pack (21,340,028 bytes), separate from [ALL]. */
    val ZH: List<Spec> = listOf(ZH_DET, ZH_REC, ZH_DICT)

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
