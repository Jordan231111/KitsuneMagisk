package com.topjohnwu.magisk.core.download

import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

// Notification progress is Int-sized, while HTTP lengths may exceed 2 GiB.
internal fun transferPermille(bytes: Long, total: Long): Int = when {
    total <= 0 || bytes <= 0 -> 0
    bytes >= total -> 1000
    else -> (bytes.toDouble() * 1000 / total).toInt().coerceAtMost(999)
}

/** Home follows the newest active manager download, including after recreation. */
internal class ManagerDownloadProgress {
    private class Transfer(val owner: Job, var percent: Int = 0)

    private val active = mutableListOf<Transfer>()
    private val current = MutableStateFlow<Int?>(null)
    val percent = current.asStateFlow()

    suspend fun track(owner: Job, download: suspend ((Long, Long) -> Unit) -> Unit) {
        val transfer = Transfer(owner)
        synchronized(this) {
            owner.ensureActive()
            active.add(transfer)
            current.value = 0
        }
        try {
            download { bytes, total ->
                synchronized(this) {
                    transfer.percent = transferPermille(bytes, total) / 10
                    if (active.lastOrNull() === transfer) current.value = transfer.percent
                }
            }
        } finally {
            synchronized(this) {
                active.remove(transfer)
                current.value = active.lastOrNull()?.percent
            }
        }
    }

    @Synchronized
    fun cancel(owner: Job) {
        // A blocked read can outlive its Android service.
        active.removeAll { it.owner === owner }
        current.value = active.lastOrNull()?.percent
    }
}
