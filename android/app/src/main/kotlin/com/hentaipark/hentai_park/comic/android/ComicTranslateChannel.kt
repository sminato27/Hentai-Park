package com.hentaipark.hentai_park.comic.android

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.hentaipark.hentai_park.comic.core.AnalyzeOptions
import com.hentaipark.hentai_park.comic.core.Cancel
import com.hentaipark.hentai_park.comic.core.ComicEngine
import com.hentaipark.hentai_park.comic.core.ComicException
import com.hentaipark.hentai_park.comic.core.ComicPipeline
import com.hentaipark.hentai_park.comic.core.Lang
import com.hentaipark.hentai_park.comic.core.OcrMode
import com.hentaipark.hentai_park.comic.core.RegionCodec
import com.hentaipark.hentai_park.comic.core.RenderStyle
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.io.FileOutputStream

/**
 * Method channel `hentai_park/comic` (SPEC §4): init / analyze / render / cancel / release from Dart, `progress` back.
 *
 * Constructing this class only registers the handler: the [ComicEngine] (and with it every ONNX Runtime class and the
 * native library) is created on the first analyze or render. All work runs on the engine's `park-comic` thread, one
 * job at a time; replies are posted back to the main thread. [release], [trimMemory] and [shutdown] never close a
 * session here: the engine cancels the current run and enqueues the close behind it.
 *
 * Error replies carry only the code, a fixed message and non-sensitive details (model ids), never OCR text or paths.
 */
class ComicTranslateChannel(context: Context, messenger: BinaryMessenger) {
    private val app = context.applicationContext
    private val roots = listOf(app.cacheDir, app.filesDir, app.noBackupFilesDir).map { it.canonicalFile }.distinct()
    private val modelsDir = File(app.noBackupFilesDir, MODELS_DIR)
    private val store = ModelStore(modelsDir)
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var engine: ComicEngine? = null
    private var painter: AndroidTextPainter? = null
    @Volatile private var stopped = false
    private val channel = MethodChannel(messenger, CHANNEL).also { it.setMethodCallHandler(::handle) }

    private fun handle(call: MethodCall, result: MethodChannel.Result) {
        try {
            when (call.method) {
                "init" -> result.success(info())
                "analyze" -> analyze(call, result)
                "render" -> render(call, result)
                "cancel" -> {
                    val jobId = call.argument<Any?>("jobId") as? String
                    if (jobId != null) existingEngine()?.cancel(jobId)
                    result.success(null)
                }
                "release" -> {
                    existingEngine()?.release()
                    result.success(null)
                }
                else -> result.notImplemented()
            }
        } catch (e: ComicException) {
            reply(result, null, e)
        } catch (e: Exception) {
            reply(result, null, ComicException(ComicException.BAD_ARGUMENT, "bad argument"))
        }
    }

    private fun info(): Map<String, Any?> {
        modelsDir.mkdirs()
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val largeHeap = (app.applicationInfo.flags and ApplicationInfo.FLAG_LARGE_HEAP) != 0
        return mapOf(
            "pipelineVersion" to ComicPipeline.PIPELINE_VERSION,
            "modelsDir" to modelsDir.absolutePath,
            "abi" to (Build.SUPPORTED_ABIS.firstOrNull() ?: ""),
            "sdk" to Build.VERSION.SDK_INT,
            "memoryClassMb" to if (largeHeap) am.largeMemoryClass else am.memoryClass,
            "lowRam" to am.isLowRamDevice,
            "detectorReady" to store.detectorReady,
            "ocr" to mapOf("ja" to mapOf("ready" to store.ocrJaReady), "zh" to mapOf("ready" to store.ocrZhReady)),
        )
    }

    private fun analyze(call: MethodCall, result: MethodChannel.Result) {
        val jobId = jobId(call)
        val input = inputFile(call)
        val mode = OcrMode.fromCode(call.argument<Any?>("sourceLang") as? String)
            ?: throw ComicException(ComicException.BAD_ARGUMENT, "bad argument")
        val rawHint = call.argument<Any?>("langHint")
        val hint = if (rawHint == null) null else Lang.fromCode(rawHint as? String) ?: throw ComicException(ComicException.BAD_ARGUMENT, "bad argument")
        // The hint only matters in AUTO; with one the page uses that OCR and nothing else.
        val effectiveHint = if (mode == OcrMode.AUTO) hint else null
        val needs = if (effectiveHint != null) OcrMode.of(effectiveHint) else mode
        engine().submit(jobId, { scope ->
            val zhInvalid = store.requireValid(scope.cancel, needs)
            progress(jobId, STAGE_DECODE, 0, 1)
            val bitmap = PageDecoder.decode(input)
            try {
                scope.cancel.check()
                progress(jobId, STAGE_DECODE, 1, 1)
                // requireValid confirmed every SHA-256 the page may use: a load failure now is never a corrupt download,
                // except the Chinese file it reported bad (AUTO), which the core names when the page turns out Chinese.
                val analysis = try {
                    scope.pipeline().analyze(
                        BitmapRaster(bitmap), mode, effectiveHint, AnalyzeOptions(zhInvalid = zhInvalid), scope.cancel,
                    ) { stage, done, total ->
                        progress(jobId, stage, done, total)
                    }
                } catch (e: ComicException) {
                    val reported = zhInvalid != null && e.code == ComicException.MODEL_INVALID && e.details?.get("model") == zhInvalid
                    throw if (reported) e else ComicException.afterModelsVerified(e)
                }
                mapOf(
                    "width" to analysis.width,
                    "height" to analysis.height,
                    "pipelineVersion" to ComicPipeline.PIPELINE_VERSION,
                    "regions" to RegionCodec.toMapList(analysis.regions),
                    "stats" to analysis.stats,
                    "ocrLang" to analysis.ocrLang.code,
                    "ocrDecided" to analysis.ocrDecided,
                )
            } finally {
                bitmap.recycle()
            }
        }, { value, error -> reply(result, value, error) })
    }

    private fun render(call: MethodCall, result: MethodChannel.Result) {
        val jobId = jobId(call)
        val input = inputFile(call)
        val output = outputFile(call)
        val outputArg = call.argument<Any?>("outputPath") as String
        val quality = (call.argument<Any?>("quality") as? Number ?: DEFAULT_QUALITY).toInt()
        if (quality !in 1..100) throw ComicException(ComicException.BAD_ARGUMENT, "bad argument")
        val rtl = (call.argument<Any?>("rtl") ?: false) as? Boolean ?: throw ComicException(ComicException.BAD_ARGUMENT, "bad argument")
        val style = call.argument<Any?>("style") as? Map<*, *>
        val fontScale = (style?.get("fontScale") as? Number)?.toFloat()?.takeIf { it.isFinite() }?.coerceIn(0.5f, 2f) ?: 1f
        val bold = style?.get("bold") as? Boolean ?: true
        val rawRegions = call.argument<Any?>("regions") ?: emptyList<Any?>()
        engine().submit(jobId, { scope ->
            progress(jobId, STAGE_DECODE, 0, 1)
            val bitmap = PageDecoder.decode(input)
            try {
                scope.cancel.check()
                progress(jobId, STAGE_DECODE, 1, 1)
                val regions = RegionCodec.fromList(rawRegions, bitmap.width, bitmap.height)
                val translations = HashMap<Int, String>()
                for ((i, m) in (rawRegions as List<*>).withIndex()) {
                    RegionCodec.translationOf(m as Map<*, *>)?.let { translations[regions[i].id] = it }
                }
                progress(jobId, STAGE_RENDER, 0, 1)
                val painter = painterOnWorker()
                val outcome = scope.pipeline().render(
                    BitmapRaster(bitmap), regions, translations, RenderStyle(fontScale, bold, rtl), painter, scope.cancel,
                )
                scope.cancel.check()
                val bytes = writeJpeg(bitmap, output, quality, scope.cancel)
                progress(jobId, STAGE_RENDER, 1, 1)
                mapOf(
                    "outputPath" to outputArg,
                    "width" to bitmap.width,
                    "height" to bitmap.height,
                    "bytes" to bytes,
                    "rendered" to outcome.rendered,
                    "skipped" to outcome.skipped.map { mapOf("id" to it.id, "reason" to it.reason) },
                )
            } finally {
                bitmap.recycle()
            }
        }, { value, error -> reply(result, value, error) })
    }

    /** JPEG to a temporary file next to [output], synced, then renamed over it. Returns the size in bytes. */
    private fun writeJpeg(bitmap: Bitmap, output: File, quality: Int, cancel: Cancel): Long {
        val dir = output.parentFile ?: throw ComicException(ComicException.BAD_ARGUMENT, "bad argument")
        if (!dir.isDirectory && !dir.mkdirs()) throw ComicException(ComicException.INTERNAL, "write failed")
        val tmp = File(dir, output.name + ".w")
        try {
            FileOutputStream(tmp).use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                    throw ComicException(ComicException.INTERNAL, "encode failed")
                }
                out.flush()
                out.fd.sync()
            }
            cancel.check()
            if (!tmp.renameTo(output)) throw ComicException(ComicException.INTERNAL, "write failed")
            return output.length()
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun painterOnWorker(): AndroidTextPainter = painter ?: AndroidTextPainter().also { painter = it }

    private fun jobId(call: MethodCall): String {
        val id = call.argument<Any?>("jobId") as? String
        if (id == null || !JOB_ID.matches(id)) throw ComicException(ComicException.BAD_ARGUMENT, "bad argument")
        return id
    }

    private fun inputFile(call: MethodCall): File {
        val f = local(call.argument<Any?>("inputPath") as? String)
        if (!f.isFile) throw ComicException(ComicException.BAD_ARGUMENT, "bad argument")
        return f
    }

    private fun outputFile(call: MethodCall): File {
        val f = local(call.argument<Any?>("outputPath") as? String)
        if (f.isDirectory) throw ComicException(ComicException.BAD_ARGUMENT, "bad argument")
        return f
    }

    /** Canonical file strictly inside cacheDir, filesDir or noBackupFilesDir. */
    private fun local(path: String?): File {
        if (path.isNullOrEmpty() || path.length > 4096 || path.indexOf('\u0000') >= 0) {
            throw ComicException(ComicException.BAD_ARGUMENT, "bad argument")
        }
        val f = runCatching { File(path).canonicalFile }.getOrNull()
            ?: throw ComicException(ComicException.BAD_ARGUMENT, "bad argument")
        if (roots.none { f.path.startsWith(it.path + File.separator) }) {
            throw ComicException(ComicException.BAD_ARGUMENT, "bad argument")
        }
        return f
    }

    private fun engine(): ComicEngine = synchronized(lock) {
        if (stopped) throw ComicException(ComicException.INTERNAL, "engine shut down")
        engine ?: ComicEngine(store.paths, ocrMaxTokens = OCR_MAX_TOKENS).also { engine = it }
    }

    private fun existingEngine(): ComicEngine? = synchronized(lock) { engine }

    private fun progress(jobId: String, stage: String, done: Int, total: Int) {
        if (stopped) return
        val args = mapOf("jobId" to jobId, "stage" to stage, "done" to done, "total" to total)
        main.post { if (!stopped) runCatching { channel.invokeMethod("progress", args) } }
    }

    /** Posts the reply to the main thread; failures become PlatformExceptions with a fixed message. */
    private fun reply(result: MethodChannel.Result, value: Any?, error: ComicException?) {
        val send = Runnable {
            runCatching {
                if (error == null) result.success(value)
                else result.error(error.code, "comic ${error.code.lowercase()}", details(error))
            }
        }
        if (Looper.myLooper() === Looper.getMainLooper()) send.run() else main.post(send)
    }

    private fun details(e: ComicException): Map<String, Any?>? {
        val d = e.details ?: return null
        return when (e.code) {
            ComicException.NOT_READY -> {
                val raw = d["missing"] as? List<*> ?: emptyList<Any?>()
                // Names that are already Dart ids pass through; the core's file names are mapped.
                val ids = raw.filterIsInstance<String>().filter { n -> (store.all + store.zh).any { it.id == n } } + store.idsFor(raw)
                mapOf("missing" to ids.distinct())
            }
            ComicException.MODEL_INVALID -> {
                val model = d["model"] as? String
                val id = (store.all + store.zh).firstOrNull { it.id == model }?.id ?: store.idsFor(listOf(model)).firstOrNull()
                if (id == null) null else mapOf("model" to id)
            }
            else -> null
        }
    }

    /** Memory pressure: cancel the current run and enqueue the close of the sessions (never closes here). */
    fun trimMemory() {
        existingEngine()?.release()
    }

    /** Engine teardown: unregisters the handler, cancels, enqueues the close and stops the worker. Never blocks. */
    fun shutdown() {
        channel.setMethodCallHandler(null)
        val e = synchronized(lock) {
            stopped = true
            engine.also { engine = null }
        }
        e?.shutdown()
    }

    companion object {
        const val CHANNEL = "hentai_park/comic"
        const val MODELS_DIR = "comic/models"
        /** Owner decision: 48 (Panelglass) cut long balloons. */
        const val OCR_MAX_TOKENS = 96
        private const val DEFAULT_QUALITY = 92
        private const val STAGE_DECODE = "decode"
        private const val STAGE_RENDER = "render"
        private val JOB_ID = Regex("^[A-Za-z0-9_-]{1,64}$")
    }
}
