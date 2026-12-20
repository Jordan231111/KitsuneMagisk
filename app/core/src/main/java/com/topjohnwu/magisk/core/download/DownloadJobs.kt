package com.topjohnwu.magisk.core.download

import kotlinx.coroutines.Job

/** JobScheduler stops running work when a new request reuses its ID. */
internal class DownloadJobIds {
    companion object {
        // Keep transfer jobs and their progress notifications clear of the
        // periodic update job and the process-local notification counter.
        const val FIRST = 0x40000000
    }

    private var next = FIRST

    private val queued = mutableMapOf<Int, Int>()
    private val running = mutableMapOf<Int, Job>()

    // Only manager APKs have a version key. Two modules with equal version codes
    // always get independent jobs, notifications and output files.
    @Synchronized
    fun schedule(
        managerVersion: Int?, inUse: (Int) -> Boolean, submit: (Int) -> Boolean
    ): Boolean {
        if (managerVersion != null) {
            if (isRunning(managerVersion)) return true
            // Android can drop a queued job without ever starting the service.
            val pending = queued[managerVersion]
            if (pending != null && inUse(pending)) return true
            queued.remove(managerVersion)
        }

        // A previous process can leave scheduled jobs behind.
        var id: Int
        do {
            id = next
            next = if (id == Int.MAX_VALUE) FIRST else id + 1
        } while (inUse(id))
        if (!submit(id)) return false
        if (managerVersion != null) queued[managerVersion] = id
        return true
    }

    @Synchronized
    fun isRunning(version: Int) = running[version]?.isActive == true

    @Synchronized
    fun begin(version: Int, jobId: Int?, owner: Job): Boolean {
        if (jobId != null && queued[version] == jobId) queued.remove(version)
        if (!owner.isActive || isRunning(version)) return false
        running[version] = owner
        return true
    }

    @Synchronized
    fun finish(version: Int, owner: Job) {
        if (running[version] === owner) running.remove(version)
    }

    @Synchronized
    fun cancel(owner: Job) {
        running.values.removeAll { it === owner }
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
