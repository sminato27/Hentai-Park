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

    /** Opens [file]; any failure (missing, truncated, not a model) is [ComicException.MODEL_INVALID]. */
    fun open(file: File, threads: Int, name: String): OrtSession {
        if (!file.isFile) throw ComicException(ComicException.NOT_READY, "model missing", mapOf("missing" to listOf(name)))
        val opts = options(threads)
        try {
            return env.createSession(file.absolutePath, opts)
        } catch (e: OrtException) {
            throw ComicException(ComicException.MODEL_INVALID, "model invalid", mapOf("model" to name), e)
        } finally {
            opts.close()
        }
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
                    if (cancel.cancelled) throw CancellationException("terminated") else throw e
                }
            }
        } finally {
            ro.close()
        }
    }
}
