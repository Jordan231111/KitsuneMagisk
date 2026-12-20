package com.topjohnwu.magisk.core.repository

import com.topjohnwu.magisk.core.model.UpdateInfo
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class UpdateCache {
    private class Selection {
        val mutex = Mutex()
        @Volatile var result: UpdateInfo? = null
        @Volatile var failures = 0L
        val valid get() = result?.takeIf { it.expiresAt > System.currentTimeMillis() / 1000 }
    }

    @Volatile private var selection = Selection()
    val current get() = selection.valid

    fun clear() {
        selection = Selection()
    }

    suspend fun fetch(refresh: Boolean, request: suspend () -> UpdateInfo?): UpdateInfo? {
        while (true) {
            val selected = selection
            val failures = selected.failures
            val result = selected.mutex.withLock {
                if (selected !== selection) return@withLock null
                if (!refresh) {
                    selected.valid?.let { return@withLock it }
                    // Share a failed lookup only with callers already waiting
                    // for it. A later attempt can retry immediately.
                    if (failures != selected.failures) return@withLock null
                }
                val update = request()
                if (update == null) selected.failures++ else selected.result = update
                update
            }
            // Settings can switch channels while the network request is in flight.
            if (selected === selection) return result
        }
    }
}
