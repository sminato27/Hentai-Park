package com.hentaipark.hentai_park.comic.core

import java.util.concurrent.CancellationException

/**
 * Cooperative cancellation of one job. Any thread may call [cancel]; the worker calls [check] between stages and
 * crops. A model call in progress is interrupted through the hook installed with [whileRunning] (the ONNX
 * `RunOptions.setTerminate(true)` of the current run), so cancelling never waits for a whole decoder pass.
 *
 * The hook is installed, invoked and removed under one lock: [cancel] can never touch a RunOptions that the worker
 * has already closed.
 */
class Cancel {
    @Volatile
    var cancelled: Boolean = false
        private set

    private val lock = Any()
    private var hook: (() -> Unit)? = null

    fun cancel() {
        cancelled = true
        synchronized(lock) { runCatching { hook?.invoke() } }
    }

    /** Throws [CancellationException] once [cancel] was called. */
    fun check() {
        if (cancelled) throw CancellationException("cancelled")
    }

    /** Runs [block] with [onCancel] as the interrupt hook; if already cancelled, throws before running. */
    fun <T> whileRunning(onCancel: () -> Unit, block: () -> T): T {
        synchronized(lock) {
            check()
            hook = onCancel
        }
        try {
            return block()
        } finally {
            synchronized(lock) { hook = null }
        }
    }
}

/**
 * A failure with one of the channel's error codes (SPEC §4). [details] carries only non-sensitive values
 * (e.g. the names of missing model files), never OCR text or paths.
 */
class ComicException(val code: String, message: String, val details: Map<String, Any?>? = null, cause: Throwable? = null) :
    Exception(message, cause) {

    companion object {
        const val BAD_ARGUMENT = "BAD_ARGUMENT"
        const val NOT_READY = "NOT_READY"
        const val TOO_LARGE = "TOO_LARGE"
        const val DECODE_FAILED = "DECODE_FAILED"
        const val UNSUPPORTED = "UNSUPPORTED"
        const val OOM = "OOM"
        const val CANCELLED = "CANCELLED"
        const val MODEL_INVALID = "MODEL_INVALID"
        const val OCR_FAILED = "OCR_FAILED"
        const val INTERNAL = "INTERNAL"

        /** Maps anything thrown by a job to a coded failure. */
        fun from(t: Throwable): ComicException = when (t) {
            is ComicException -> t
            is CancellationException -> ComicException(CANCELLED, "cancelled", cause = t)
            is OutOfMemoryError -> ComicException(OOM, "out of memory", cause = t)
            is IllegalArgumentException -> ComicException(BAD_ARGUMENT, t.message ?: "bad argument", cause = t)
            else -> ComicException(INTERNAL, t.javaClass.simpleName, cause = t)
        }

        /**
         * For a failure raised after every model file passed its SHA-256 check in the same call: the files are intact,
         * so MODEL_INVALID (which makes Dart delete and re-download them) becomes INTERNAL, or OOM when memory was
         * the cause. Other codes pass through.
         */
        fun afterModelsVerified(t: Throwable): ComicException {
            val e = from(t)
            if (e.code != MODEL_INVALID) return e
            return if (isMemoryFailure(e)) ComicException(OOM, "out of memory", e.details, e)
            else ComicException(INTERNAL, "model load failed", e.details, e)
        }

        /** True for an OutOfMemoryError or a native allocation failure (`std::bad_alloc`, ORT) in the cause chain. */
        fun isMemoryFailure(e: Throwable): Boolean {
            var t: Throwable? = e
            var depth = 0
            while (t != null && depth++ < 8) {
                if (t is OutOfMemoryError) return true
                if (MEMORY_TEXT.containsMatchIn(t.message.orEmpty())) return true
                t = t.cause
            }
            return false
        }

        private val MEMORY_TEXT = Regex(
            "bad_alloc|bad allocation|out of memory|failed to allocate|allocation fail|cannot allocate|unable to allocate|" +
                "not enough memory|insufficient memory|ENOMEM",
            RegexOption.IGNORE_CASE,
        )
    }
}
