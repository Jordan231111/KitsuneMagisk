package com.topjohnwu.magisk.core.download

/** JobScheduler stops running work when a new request reuses its ID. */
internal class DownloadJobIds {
    companion object {
        // Keep transfer jobs and their progress notifications clear of the
        // periodic update job and the process-local notification counter.
        const val FIRST = 0x40000000
    }

    private var next = FIRST

    @Synchronized
    fun schedule(inUse: (Int) -> Boolean, submit: (Int) -> Boolean): Boolean {
        // A previous process can leave scheduled jobs behind.
        var id: Int
        do {
            id = next
            next = if (id == Int.MAX_VALUE) FIRST else id + 1
        } while (inUse(id))
        return submit(id)
    }
}

/** Accessed on the service main thread, including completion posted by a worker. */
internal class DownloadSessions<T : Any>(private val cancel: (T) -> Unit) {
    private val active = mutableMapOf<Int, T>()

    fun start(id: Int, session: T): Boolean {
        if (id in active) return false
        active[id] = session
        return true
    }

    fun finish(id: Int, session: T): Boolean {
        if (active[id] !== session) return false
        active.remove(id)
        return true
    }

    fun stop(id: Int) {
        active.remove(id)?.let(cancel)
    }

    fun stopAll() {
        val remaining = active.values.toList()
        active.clear()
        remaining.forEach(cancel)
    }
}
