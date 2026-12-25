package com.topjohnwu.magisk.core.tasks

import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Serialize cancellation with ordinary patching, recovery publication or confirmed drive writes. */
class FileInputControl(internal val interactiveRecovery: Boolean = false) {
    companion object {
        const val ERASE = "ERASE"
    }

    private val reading = MutableStateFlow(false)
    val canCancel = reading.asStateFlow()

    // Neither a URI nor a restored route is consent. Keep each decision bound
    // to one live operation, and the erase decision to one reviewed attachment.
    class RecoveryPrompt internal constructor(
        val image: RecoveryUsbSession.Image,
        val usbAvailable: Boolean,
        val review: RecoveryUsbSession.Review?
    ) {
        internal val answer = CompletableDeferred<Output>()
    }

    internal sealed interface Output {
        data object Download : Output
        class Folder(val uri: Uri) : Output
        data object ReviewDrive : Output
        data object Erase : Output
    }

    private val prompt = MutableStateFlow<RecoveryPrompt?>(null)
    val recoveryPrompt = prompt.asStateFlow()

    internal suspend fun chooseOutput(image: RecoveryUsbSession.Image, usb: Boolean): Output =
        ask(RecoveryPrompt(image, usb, null))

    internal suspend fun confirmErase(review: RecoveryUsbSession.Review) {
        check(ask(RecoveryPrompt(review.image, true, review)) == Output.Erase)
    }

    private suspend fun ask(request: RecoveryPrompt): Output {
        check(interactiveRecovery && prompt.compareAndSet(null, request))
        return try {
            request.answer.await()
        } finally {
            prompt.compareAndSet(request, null)
        }
    }

    fun chooseOutput(request: RecoveryPrompt, usb: Boolean) {
        if (prompt.value === request && request.review == null && (!usb || request.usbAvailable)) {
            request.answer.complete(if (usb) Output.ReviewDrive else Output.Download)
        }
    }

    fun chooseFolder(request: RecoveryPrompt, uri: Uri) {
        if (prompt.value === request && request.review == null) {
            request.answer.complete(Output.Folder(uri))
        }
    }

    fun confirmErase(request: RecoveryPrompt, confirmation: String) {
        if (prompt.value === request && request.review != null && confirmation == ERASE) {
            request.answer.complete(Output.Erase)
        }
    }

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
