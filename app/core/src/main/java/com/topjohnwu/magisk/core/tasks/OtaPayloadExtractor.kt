package com.topjohnwu.magisk.core.tasks

import chromeos_update_engine.DeltaArchiveManifest
import chromeos_update_engine.InstallOperation
import chromeos_update_engine.PartitionUpdate
import com.topjohnwu.magisk.core.utils.DataChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

class OtaPayloadExtractor(
    private val outFile: File,
    private val console: MutableList<String>,
    private val logs: MutableList<String>,
) {
    @Throws(IOException::class)
    suspend fun extract(channel: DataChannel) {
        channel.use {
            val manifest = readPayloadHeader(it)
            val dataBase = channel.position()

            val partition = findPartition(manifest)
            console.add("- Found partition ${partition.partition_name}")

            val actualHash = extractPartition(it, manifest, dataBase, partition)

            val newPartitionInfo = partition.new_partition_info
            if (newPartitionInfo?.hash == null) {
                logs.add("Hash verification skipped")
                return
            }

            fun toHex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

            val expectedHash = newPartitionInfo.hash.toByteArray()
            if (!expectedHash.contentEquals(actualHash)) {
                throw IOException(
                    "Hash mismatch, expected ${toHex(expectedHash)}, but got ${toHex(actualHash)}"
                )
            }
            logs.add("Hash verification passed")
        }
    }

    @Throws(IOException::class)
    private fun readPayloadHeader(channel: DataChannel): DeltaArchiveManifest {
        val header = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN)
        if (channel.read(header) != header.capacity()) throw EOFException("Truncated OTA header")
        header.flip()
        if (header.int != 0x43724155 || header.long != 2L) throw IOException("Unsupported OTA payload")
        val length = header.long
        val signature = header.int
        // Bound allocations before converting the unsigned on-disk lengths to Int.
        if (length !in 1L..64L * 1024 * 1024 || signature <= 0 ||
            length + signature > channel.size() - header.capacity()
        ) throw IOException("Invalid OTA manifest length")
        val data = ByteBuffer.allocate(length.toInt())
        if (channel.read(data) != data.capacity()) throw EOFException("Truncated OTA manifest")
        channel.position(channel.position() + signature)
        return DeltaArchiveManifest.ADAPTER.decode(data.array())
    }

    @Throws(IOException::class)
    private fun findPartition(manifest: DeltaArchiveManifest): PartitionUpdate {
        return manifest.partitions.find { it.partition_name == "init_boot" }
            ?: manifest.partitions.find { it.partition_name == "boot" }
            ?: throw IOException("boot partition not found in payload")
    }

    @Throws(IOException::class)
    private suspend fun extractPartition(
        channel: DataChannel,
        manifest: DeltaArchiveManifest,
        dataBase: Long,
        partition: PartitionUpdate
    ): ByteArray {
        val size = partition.new_partition_info?.size ?: 0L
        val block = (manifest.block_size ?: 4096).toLong()
        if (block <= 0 || size <= 0 || size % block != 0L || partition.operations.isEmpty())
            throw IOException("Invalid partition geometry")
        val buffer = ByteArray(64 * 1024)
        val count = partition.operations.size
        RandomAccessFile(outFile, "rw").use { output ->
            output.setLength(0)
            output.setLength(size)
            partition.operations.forEachIndexed { index, operation ->
                currentCoroutineContext().ensureActive()
                console.add("\r- Extracting ${index + 1}/$count")
                val zero = operation.type == InstallOperation.Type.ZERO
                if (operation.dst_extents.isEmpty()) throw IOException("Missing destination extent")
                if (zero) buffer.fill(0)
                operationInput(channel, operation, dataBase).use { input ->
                    for (extent in operation.dst_extents) {
                        val start = extent.start_block ?: -1L
                        val blocks = extent.num_blocks ?: 0L
                        if (start < 0 || blocks <= 0 || blocks > size / block - start)
                            throw IOException("Invalid destination extent")
                        output.seek(start * block)
                        var remaining = blocks * block
                        while (remaining > 0) {
                            currentCoroutineContext().ensureActive()
                            val len = minOf(buffer.size.toLong(), remaining).toInt()
                            val n = input?.read(buffer, 0, len) ?: len
                            if (n <= 0) throw EOFException("Truncated OTA operation")
                            output.write(buffer, 0, n)
                            remaining -= n
                        }
                    }
                    if (input != null && input.read() != -1) throw IOException("Oversized OTA operation")
                }
            }

            val digest = MessageDigest.getInstance("SHA-256")
            output.seek(0)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = output.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
            return digest.digest()
        }
    }

    private fun operationInput(channel: DataChannel, op: InstallOperation, dataBase: Long): InputStream? {
        if (op.type == InstallOperation.Type.ZERO) return null
        val offset = op.data_offset ?: 0L
        val length = op.data_length ?: 0L
        if (offset < 0 || length <= 0 || length > channel.size() - dataBase - offset)
            throw IOException("Invalid OTA operation range")
        val input = channel.stream(dataBase + offset, length)
        try {
            return when (op.type) {
                InstallOperation.Type.REPLACE -> input
                InstallOperation.Type.REPLACE_BZ -> BZip2CompressorInputStream(input)
                InstallOperation.Type.REPLACE_XZ -> XZCompressorInputStream(input)
                else -> throw IOException("Unsupported operation type: ${op.type}")
            }
        } catch (e: Exception) {
            input.close()
            throw e
        }
    }
}
