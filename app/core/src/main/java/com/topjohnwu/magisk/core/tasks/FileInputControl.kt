package com.topjohnwu.magisk.core.tasks

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A single file operation. Cancel and the start of patching are mutually exclusive. */
class FileInputControl {
    private val reading = MutableStateFlow(false)
    val canCancel = reading.asStateFlow()

    private var reader: Job? = null

    @Volatile
    var cancelled = false
        private set

    @Volatile
    var outputName: String? = null
        internal set

    internal suspend fun <T> read(block: suspend () -> T): T = coroutineScope {
        val job = checkNotNull(currentCoroutineContext()[Job])
        synchronized(this@FileInputControl) {
            check(reader == null && !cancelled)
            reader = job
            reading.value = true
        }
        try {
            block()
        } finally {
            detach()
        }
    }

    @Synchronized
    private fun detach() {
        reader = null
        reading.value = false
    }

    @Synchronized
    internal fun beforePatch() {
        detach()
        if (cancelled) throw CancellationException("File input cancelled")
    }

    fun cancel() {
        val job = synchronized(this) {
            val active = reader ?: return
            cancelled = true
            detach()
            active
        }
        job.cancel()
    }
}
