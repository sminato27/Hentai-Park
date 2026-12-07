/*
 * Session options follow OrtCpu.kt of Panelglass (https://github.com/smnexstudio/Panelglass), commit
 * cb915b9eb80dd1fb94a92ca731b3526a30859001, core/ocr/src/main/kotlin/com/smnexstudio/panelglass/core/ocr/OrtCpu.kt.
 * Copyright 2026 smnexstudio. Licensed under the Apache License, Version 2.0
 * (http://www.apache.org/licenses/LICENSE-2.0). See the Panelglass NOTICE.
 *
 * Modified by the HentaiPark authors (2026): arena allocator and memory patterns off, intra-op threads min(4, cores),
 * cancellable runs through RunOptions.setTerminate. Distributed as part of HentaiPark.
 */
package com.hentaipark.hentai_park.comic.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import java.io.File
import java.util.concurrent.CancellationException

/**
 * ONNX Runtime access for the core. Touching this object is what loads the native library, so nothing calls it before
 * the first model is needed. The environment is a process singleton and is never closed.
 */
internal object Ort {
    val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }

    val defaultThreads: Int get() = minOf(4, maxOf(1, Runtime.getRuntime().availableProcessors()))

    fun options(threads: Int): OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        setCPUArenaAllocator(false)
        setMemoryPatternOptimization(false)
        setInterOpNumThreads(1)
        setIntraOpNumThreads(threads.coerceIn(1, 4))
    }

    /**
     * Opens [file]. A load failure is classified by [loadFailure]: memory → OOM, a file that is not a valid model →
     * MODEL_INVALID (only when [shaVerified] is false), anything else → INTERNAL. [create] is the session factory
     * (tests inject failures through it).
     */
    fun open(
        file: File, threads: Int, name: String, shaVerified: Boolean = false,
        create: (String, OrtSession.SessionOptions) -> OrtSession = { path, o -> env.createSession(path, o) },
    ): OrtSession {
        if (!file.isFile) throw ComicException(ComicException.NOT_READY, "model missing", mapOf("missing" to listOf(name)))
        val opts = options(threads)
        try {
            return create(file.absolutePath, opts)
        } catch (e: OrtException) {
            throw loadFailure(e, name, shaVerified)
        } catch (e: OutOfMemoryError) {
            throw loadFailure(e, name, shaVerified)
        } finally {
            opts.close()
        }
    }

    /**
     * Maps a `createSession` failure. Running out of memory (OutOfMemoryError, `std::bad_alloc`, ORT allocation
     * errors) is OOM: the files are fine and must not be downloaded again. A file ORT cannot parse as a model is
     * MODEL_INVALID unless its SHA-256 was already confirmed, in which case it is INTERNAL like every other failure.
     */
    fun loadFailure(e: Throwable, name: String, shaVerified: Boolean): ComicException {
        val details = mapOf("model" to name)
        if (ComicException.isMemoryFailure(e)) return ComicException(ComicException.OOM, "out of memory", details, e)
        val code = (e as? OrtException)?.code
        val badFile = code in BAD_FILE_CODES || BAD_FILE_TEXT.containsMatchIn(e.message.orEmpty())
        return if (badFile && !shaVerified) ComicException(ComicException.MODEL_INVALID, "model invalid", details, e)
        else ComicException(ComicException.INTERNAL, "model load failed", details, e)
    }

    private val BAD_FILE_CODES = setOf(
        OrtException.OrtErrorCode.ORT_INVALID_PROTOBUF, OrtException.OrtErrorCode.ORT_NO_MODEL,
        OrtException.OrtErrorCode.ORT_INVALID_GRAPH, OrtException.OrtErrorCode.ORT_NO_SUCHFILE,
    )
    private val BAD_FILE_TEXT = Regex("protobuf parsing failed|invalid protobuf|no graph was found", RegexOption.IGNORE_CASE)

    /** A failed `session.run`: cancellation when [cancel] was set, OOM for an allocation failure, else [e] itself. */
    fun runFailure(e: OrtException, cancel: Cancel): Exception = when {
        cancel.cancelled -> CancellationException("terminated")
        ComicException.isMemoryFailure(e) -> ComicException(ComicException.OOM, "out of memory", cause = e)
        else -> e
    }

    /**
     * One `session.run` that [cancel] can terminate. The result is closed after [read]. A run stopped by the terminate
     * flag surfaces as [CancellationException].
     */
    fun <T> run(session: OrtSession, inputs: Map<String, OnnxTensor>, cancel: Cancel, read: (OrtSession.Result) -> T): T {
        cancel.check()
        val ro = OrtSession.RunOptions()
        try {
            return cancel.whileRunning({ ro.setTerminate(true) }) {
                try {
                    session.run(inputs, ro).use(read)
                } catch (e: OrtException) {
                    throw runFailure(e, cancel)
                }
            }
        } finally {
            ro.close()
        }
    }
}
