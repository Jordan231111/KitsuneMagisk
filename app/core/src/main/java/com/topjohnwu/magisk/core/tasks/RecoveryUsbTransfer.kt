package com.topjohnwu.magisk.core.tasks

import com.topjohnwu.magisk.core.tasks.RecoveryUsbSession.Attachment
import com.topjohnwu.magisk.core.tasks.RecoveryUsbSession.Image
import com.topjohnwu.magisk.core.tasks.RecoveryUsbSession.Review
import com.topjohnwu.magisk.core.tasks.RecoveryUsbSession.State
import com.topjohnwu.magisk.core.tasks.RecoveryUsbSession.Target
import com.topjohnwu.magisk.update.UpdateMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

/** One held attachment. Operations must be bounded and throw on transport or sync errors. */
interface RecoveryUsbConnection {
    val attachment: Attachment
    fun targets(): List<Target>
    fun write(offset: Long, buffer: ByteArray, length: Int): Int
    fun flush()
    fun read(offset: Long, buffer: ByteArray, length: Int): Int
}

/** A single, already claimed bulk transport. Never carry its review to a new handle. */
internal class RecoveryStorageConnection(
    override val attachment: Attachment,
    private val storage: RecoveryStorage,
    private val attached: () -> Boolean
) : RecoveryUsbConnection {
    private val blocks = storage.probe()
    private var rechecked = false

    init {
        requireAttached()
    }

    private fun requireAttached() {
        if (!attached()) throw IOException("USB drive removed")
    }

    override fun targets(): List<Target> {
        if (!attached()) return emptyList()
        return listOf(Target(attachment, hasPermission = true, storageInterfaces = 1, logicalUnits = 1,
            readable = true, writable = true, blockSize = 512, blockCount = blocks))
    }

    override fun write(offset: Long, buffer: ByteArray, length: Int): Int {
        if (!rechecked) {
            storage.recheckMedium()
            requireAttached()
            rechecked = true
        }
        return storage.transfer(false, offset, buffer, length)
    }

    override fun flush() = storage.flush()
    override fun read(offset: Long, buffer: ByteArray, length: Int) =
        storage.transfer(true, offset, buffer, length)
}

/**
 * Invoke only from the explicit erase action, instead of calling confirm separately.
 * The caller owns the private staged file and the connection throughout both passes.
 * A failed or cancelled write may leave incomplete media. Never retry automatically.
 */
suspend fun RecoveryUsbSession.transfer(
    review: Review,
    staged: File,
    connection: RecoveryUsbConnection,
    progress: (State, Long, Long) -> Unit = { _, _, _ -> }
): Boolean {
    val context = currentCoroutineContext()
    var phase = State.AWAITING_CONFIRMATION
    var devices = emptyList<Target>()
    fun probe(): List<Target> {
        context.ensureActive()
        devices = if (connection.attachment === review.target.attachment) connection.targets() else emptyList()
        context.ensureActive()
        return devices
    }
    try {
        return withContext(Dispatchers.IO) {
            if (checkTarget(review, probe()) != phase) return@withContext false
            val size = review.image.size
            // Bound retained hashes to at most 8 MiB of raw digests (256 GiB image).
            if (size > 256L * 1024 * 1024 * 1024 || staged.length() != size) {
                rejectImage(review)
                return@withContext false
            }
            val buffer = ByteArray(1024 * 1024)
            val digest = MessageDigest.getInstance("SHA-256")
            val chunk = MessageDigest.getInstance("SHA-256")
            // Keep 32 bytes of hash per MiB so a later edit cannot substitute an unchecked block.
            val hashes = ArrayList<ByteArray>()
            RandomAccessFile(staged, "r").use { source ->
                // Validate geometry, both tables, length and digest on the same open file
                // that supplies the bytes. A matching filename or digest alone is insufficient.
                val input = object : InputStream() {
                    override fun read() = source.read()
                    override fun read(b: ByteArray, off: Int, len: Int) = source.read(b, off, len)
                }
                var offset = 0L
                val verifier = object : OutputStream() {
                    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        context.ensureActive()
                        if (checkTarget(review, devices) != phase) throw IOException("Selection expired")
                        digest.update(b, off, len)
                        var consumed = 0
                        while (consumed < len) {
                            val space = buffer.size - (offset % buffer.size).toInt()
                            val n = minOf(space, len - consumed)
                            chunk.update(b, off + consumed, n)
                            consumed += n
                            offset += n
                            if (n == space || offset == size) hashes.add(chunk.digest())
                        }
                    }
                }
                try {
                    RecoveryGptProcessor(input, size).copyVerified(verifier)
                } catch (_: IOException) {
                    context.ensureActive()
                    rejectImage(review)
                    return@withContext false
                }
                val measured = Image(offset, UpdateMetadata.toHex(digest.digest()))
                if (!confirm(review, probe(), measured)) return@withContext false
                phase = State.WRITING
                source.seek(0)
                offset = 0L
                for (expected in hashes) {
                    context.ensureActive()
                    val n = minOf(size - offset, buffer.size.toLong()).toInt()
                    source.readFully(buffer, 0, n)
                    chunk.update(buffer, 0, n)
                    if (!chunk.digest().contentEquals(expected)) throw IOException("Staged recovery image changed")
                    if (checkTarget(review, probe()) != phase) return@withContext false
                    if (runInterruptible { connection.write(offset, buffer, n) } != n) throw IOException("Incomplete USB write")
                    offset += n
                    progress(phase, offset, size)
                }
                if (offset != size || source.length() != size) throw IOException("Recovery image size changed")
            }
            if (checkTarget(review, probe()) != phase) return@withContext false
            runInterruptible { connection.flush() }
            onWriteComplete(review, probe(), review.image)
            phase = State.VERIFYING
            var offset = 0L
            while (offset < size) {
                if (checkTarget(review, probe()) != phase) return@withContext false
                val n = minOf(size - offset, buffer.size.toLong()).toInt()
                if (runInterruptible { connection.read(offset, buffer, n) } != n) throw IOException("Incomplete USB readback")
                digest.update(buffer, 0, n)
                offset += n
                progress(phase, offset, size)
            }
            val readback = Image(offset, UpdateMetadata.toHex(digest.digest()))
            val attached = probe()
            synchronized(this@transfer) {
                if (checkTarget(review, attached) != phase) return@withContext false
                onReadbackComplete(review, attached, readback)
                state == State.VERIFIED
            }
        }
    } catch (failure: Throwable) {
        synchronized(this) {
            if (state == phase) {
                when {
                    failure is CancellationException || !context.isActive -> cancel(review)
                    phase == State.WRITING -> onWriteComplete(review, devices, null)
                    phase == State.VERIFYING -> onReadbackComplete(review, devices, null)
                    else -> cancel(review)
                }
            }
        }
        throw failure
    }
}
