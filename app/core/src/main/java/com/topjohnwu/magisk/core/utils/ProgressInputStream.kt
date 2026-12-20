package com.topjohnwu.magisk.core.utils

import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream

private const val RATE_WINDOW_MS = 2_000L

/** One direction of a transfer. Times are monotonic milliseconds. */
internal class TransferMeter(start: Long) {
    var bytes = 0L
        private set
    private var sampledBytes = 0L
    private var sampledAt = start
    private var smoothed: Double? = null

    fun update(count: Long, now: Long): Boolean {
        if (count == bytes) return false
        val restarted = count < bytes || now < sampledAt
        bytes = count
        if (restarted) {
            sampledBytes = count
            sampledAt = now
            smoothed = null
            return true
        }
        val elapsed = now - sampledAt
        if (elapsed > 0) {
            val instantaneous = (count - sampledBytes) * 1000.0 / elapsed / 1048576
            smoothed = smoothed?.takeIf { elapsed <= RATE_WINDOW_MS }
                ?.let { 0.3 * instantaneous + 0.7 * it } ?: instantaneous
            sampledAt = now
            sampledBytes = count
        }
        return true
    }

    fun rate(now: Long): Double =
        if (now - sampledAt in 0L..RATE_WINDOW_MS) smoothed ?: 0.0 else 0.0

    fun expiresAt(now: Long): Long =
        if (rate(now) > 0.0) sampledAt + RATE_WINDOW_MS + 1 else Long.MAX_VALUE
}

class ProgressInputStream(
    base: InputStream,
    val progressEmitter: (Long) -> Unit
) : FilterInputStream(base) {

    private var bytesRead = 0L
    private var lastUpdate = System.nanoTime() / 1_000_000L
    private var closed = false

    private fun emitProgress() {
        val cur = System.nanoTime() / 1_000_000L
        if (cur - lastUpdate > 1000) {
            lastUpdate = cur
            progressEmitter(bytesRead)
        }
    }

    override fun read(): Int {
        val b = super.read()
        if (b >= 0) {
            bytesRead++
            emitProgress()
        }
        return b
    }

    override fun read(b: ByteArray): Int {
        return read(b, 0, b.size)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val sz = super.read(b, off, len)
        if (sz > 0) {
            bytesRead += sz
            emitProgress()
        }
        return sz
    }

    override fun skip(n: Long): Long {
        val sz = super.skip(n)
        if (sz > 0) {
            bytesRead += sz
            emitProgress()
        }
        return sz
    }

    override fun close() {
        if (closed) return
        closed = true
        super.close()
        progressEmitter(bytesRead)
    }
}

class ProgressOutputStream(
    base: OutputStream,
    val progressEmitter: (Long) -> Unit
) : FilterOutputStream(base) {

    private var bytesWritten = 0L
    private var lastUpdate = System.nanoTime() / 1_000_000L
    private var closed = false

    private fun emitProgress() {
        val cur = System.nanoTime() / 1_000_000L
        if (cur - lastUpdate > 1000) {
            lastUpdate = cur
            progressEmitter(bytesWritten)
        }
    }

    override fun write(b: Int) {
        out.write(b)
        bytesWritten++
        emitProgress()
    }

    override fun write(b: ByteArray) {
        write(b, 0, b.size)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        out.write(b, off, len)
        if (len > 0) {
            bytesWritten += len
            emitProgress()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        super.close()
        progressEmitter(bytesWritten)
    }
}
