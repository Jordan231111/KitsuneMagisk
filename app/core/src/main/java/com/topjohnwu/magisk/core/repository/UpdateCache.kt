package com.topjohnwu.magisk.core.repository

import com.topjohnwu.magisk.core.model.UpdateInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

internal class UpdateCache {
    private class Selection(val revision: Long) {
        val mutex = Mutex()
        @Volatile var result: UpdateInfo? = null
        @Volatile var failures = 0L
        var rejection: Exception? = null
        val valid get() = result?.takeIf { it.expiresAt > System.currentTimeMillis() / 1000 }
    }

    @Volatile private var selection = Selection(0)
    private val changes = MutableStateFlow(selection.revision)
    val revision = changes.asStateFlow()
    val current get() = selection.valid

    @Synchronized
    fun clear() {
        selection = Selection(selection.revision + 1)
        changes.value = selection.revision
    }

    suspend fun fetch(
        refresh: Boolean,
        expectedRevision: Long? = null,
        onFailure: (Exception) -> Unit = {},
        request: suspend () -> UpdateInfo?
    ): UpdateInfo? {
        while (true) {
            val selected = selection
            // A visible Home owns its replacement lookup. An old request must
            // not follow a change in the background or retry a rejected feed.
            if (expectedRevision != null && expectedRevision != selected.revision) return null
            val failures = selected.failures
            var rejection: Exception? = null
            val result = selected.mutex.withLock {
                if (selected !== selection) return@withLock null
                if (!refresh) {
                    selected.valid?.let { return@withLock it }
                    // Share a failed lookup only with callers already waiting
                    // for it. A later attempt can retry immediately.
                    if (failures != selected.failures) {
                        rejection = selected.rejection
                        return@withLock null
                    }
                }
                val update = try {
                    request()
                } catch (e: IOException) {
                    rejection = e
                    null
                }
                if (update == null) {
                    selected.rejection = rejection
                    selected.failures++
                } else {
                    selected.result = update
                    selected.rejection = null
                }
                update
            }
            // Settings can switch channels while the network request is in flight.
            if (selected === selection) {
                rejection?.let(onFailure)
                return result
            }
        }
    }
}
