package com.hentaipark.hentai_park.comic.core

import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * One worker thread (`park-comic`) that owns the ONNX sessions and runs jobs strictly in order: analyze, render and
 * close are all commands on the same queue, so a session is never closed while a run is in progress and never on the
 * caller's (main) thread.
 *
 * - [submit] queues a job; its block runs on the worker with a [Scope] giving the lazily built [ComicPipeline].
 * - [cancel] / [cancelAll] may be called from any thread: they set the job's [Cancel] flag and terminate the model
 *   run in progress (`RunOptions.setTerminate`). They never close anything.
 * - [release] (memory pressure, leaving the reader) cancels and then *enqueues* the close behind the current job.
 * - [shutdown] (engine teardown) does the same and stops the thread once the close ran.
 *
 * Constructing the engine loads no ONNX Runtime class and no native library; that happens on the worker at the first
 * job that asks for the pipeline.
 */
class ComicEngine(
    private val models: ModelPaths,
    private val threads: Int = minOf(4, maxOf(1, Runtime.getRuntime().availableProcessors())),
    threadName: String = THREAD_NAME,
    /** manga-ocr decoder step cap (see [MangaOcr]); the Android channel passes 96 so long balloons are not cut. */
    private val ocrMaxTokens: Int = MangaOcr.MAX_TOKENS,
) {
    /** What a job sees on the worker thread. */
    inner class Scope internal constructor(val jobId: String, val cancel: Cancel) {
        /** The pipeline, created on first use (sessions themselves open lazily on the first model call). */
        fun pipeline(): ComicPipeline = pipelineOnWorker()
    }

    @Volatile private var worker: Thread? = null
    private val executor = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue<Runnable>()) { r ->
        Thread(r, threadName).also { t ->
            t.isDaemon = true
            t.priority = Thread.NORM_PRIORITY - 1
            worker = t
        }
    }
    private val jobs = ConcurrentHashMap<String, Cancel>()
    private var pipeline: ComicPipeline? = null

    /** Models absent or of the wrong size (no hashing; the downloader verified SHA-256). */
    fun missingModels(): List<String> = listOf(
        models.detector to ModelCatalog.DETECTOR, models.encoder to ModelCatalog.ENCODER,
        models.decoder to ModelCatalog.DECODER, models.vocab to ModelCatalog.VOCAB,
    ).filter { (f, s) -> !f.isFile || f.length() != s.bytes }.map { it.second.fileName }

    /**
     * Why the Chinese pack cannot be used (no hashing): NOT_READY with the absent ids, MODEL_INVALID for a file of the
     * wrong size, or null when it is usable. Never part of [missingModels]: the Japanese path does not need it.
     */
    fun zhPackError(): ComicException? {
        val absent = models.zh.filter { (f, _) -> f == null || !f.isFile }.map { it.second.id }
        if (absent.isNotEmpty()) return ComicPipeline.zhNotReady(absent)
        val short = models.zh.firstOrNull { (f, s) -> f!!.length() != s.bytes } ?: return null
        return ComicPipeline.zhInvalid(short.second.id)
    }

    val isShutdown: Boolean get() = executor.isShutdown

    /**
     * Queues [work] under [jobId] (unique among queued and running jobs). [done] (optional) is called once on the
     * worker thread with the result or the coded failure; the returned future completes the same way. A job cancelled
     * before it starts never runs its block.
     */
    fun <T> submit(jobId: String, work: (Scope) -> T, done: ((T?, ComicException?) -> Unit)? = null): Future<T> {
        val cancel = Cancel()
        if (jobs.putIfAbsent(jobId, cancel) != null) {
            return failed(ComicException(ComicException.BAD_ARGUMENT, "duplicate job"), done)
        }
        val task = FutureTask(Callable {
            var value: T? = null
            var error: ComicException? = null
            try {
                cancel.check()
                value = work(Scope(jobId, cancel))
            } catch (t: Throwable) {
                error = ComicException.from(t)
                // After an OOM (JVM heap or a native allocation inside ORT) the sessions are the largest thing we can give back.
                if (t is OutOfMemoryError || error.code == ComicException.OOM) closeNow()
            } finally {
                jobs.remove(jobId, cancel)
            }
            runCatching { done?.invoke(value, error) }
            if (error != null) throw error
            @Suppress("UNCHECKED_CAST")
            value as T
        })
        try {
            executor.execute(task)
        } catch (e: RejectedExecutionException) {
            jobs.remove(jobId, cancel)
            return failed(ComicException(ComicException.INTERNAL, "engine shut down"), done)
        }
        return task
    }

    /** Signals cancellation of [jobId] (queued or running). Any thread. */
    fun cancel(jobId: String) {
        jobs[jobId]?.cancel()
    }

    /** Signals cancellation of every queued and running job. Any thread. */
    fun cancelAll() {
        for (c in jobs.values) c.cancel()
    }

    /**
     * Cancels the jobs (when [cancelJobs]) and enqueues the closing of the sessions after the current job. Any thread;
     * never blocks. The pipeline is rebuilt by the next job that needs it.
     */
    fun release(cancelJobs: Boolean = true): Future<*> {
        if (cancelJobs) cancelAll()
        return try {
            executor.submit { closeNow() }
        } catch (e: RejectedExecutionException) {
            FutureTask<Unit> {}.also { it.run() }
        }
    }

    /** [release], then stops the worker after the close ran. Any thread; never blocks. */
    fun shutdown(): Future<*> {
        val f = release(cancelJobs = true)
        executor.shutdown()
        return f
    }

    private fun pipelineOnWorker(): ComicPipeline {
        check(Thread.currentThread() === worker) { "pipeline used off the worker thread" }
        pipeline?.let { return it }
        val ocr = MangaOcr(models.encoder, models.decoder, models.vocab, threads, ocrMaxTokens)
        // PP-OCR sessions open on the first Chinese read and close with the pipeline (OOM, release, trim memory).
        val zh = if (models.zhDet != null && models.zhRec != null && models.zhDict != null) {
            PpOcr(models.zhDet, models.zhRec, models.zhDict, threads)
        } else null
        return ComicPipeline(ComicTextDetector(models.detector, threads), zhUnavailable = ::zhPackError) { lang ->
            when (lang) {
                Lang.JA -> ocr
                Lang.ZH -> zh
            }
        }.also { pipeline = it }
    }

    /** Worker thread only (it is only ever run as a queued command or from a job's failure path). */
    private fun closeNow() {
        if (Thread.currentThread() !== worker) return
        val p = pipeline
        pipeline = null
        runCatching { p?.close() }
    }

    private fun <T> failed(e: ComicException, done: ((T?, ComicException?) -> Unit)?): Future<T> {
        runCatching { done?.invoke(null, e) }
        return FutureTask<T> { throw e }.also { it.run() }
    }

    companion object {
        const val THREAD_NAME = "park-comic"
    }
}
