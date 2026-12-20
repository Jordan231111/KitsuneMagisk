package com.topjohnwu.magisk.core.tasks

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import com.topjohnwu.magisk.core.Info
import com.topjohnwu.magisk.core.tasks.RecoveryUsbSession.Attachment
import com.topjohnwu.magisk.core.tasks.RecoveryGptProcessor.Staged
import com.topjohnwu.magisk.core.tasks.RecoveryUsbSession.Review
import com.topjohnwu.magisk.core.tasks.RecoveryUsbSession.State
import com.topjohnwu.magisk.core.tasks.RecoveryUsbSession.Target
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Keep the same open handle from the capacity preview through readback.
 * A fresh enumeration never authorizes a replacement at a reused device path.
 */
class RecoveryDrive private constructor(
    private val context: Context,
    private val manager: UsbManager,
    private val device: UsbDevice,
    private val port: Port,
    private val handle: UsbDeviceConnection,
    private val detached: AtomicBoolean,
    private val receiver: BroadcastReceiver
) : Closeable {
    private class Port(val intf: UsbInterface, val input: UsbEndpoint, val output: UsbEndpoint)

    private val active = AtomicBoolean()
    private val closed = AtomicBoolean()
    private val session = RecoveryUsbSession(Info.isGooglebook)
    val state get() = session.state
    private val attachment = Attachment(device.deviceName, device.vendorId, device.productId)
    private var blocks = 0L

    private fun attached(): Boolean = !closed.get() && !detached.get() &&
        manager.hasPermission(device) && manager.matches(device)

    private val storage = RecoveryStorage(object : RecoveryStorage.Bulk {
        private fun exchange(endpoint: UsbEndpoint, data: ByteArray, start: Int, length: Int): Int {
            if (closed.get() || detached.get() || Thread.currentThread().isInterrupted) {
                throw IOException("USB transfer interrupted")
            }
            return handle.bulkTransfer(endpoint, data, start, length, 15_000)
        }

        override fun send(data: ByteArray, start: Int, length: Int) = exchange(port.output, data, start, length)
        override fun receive(data: ByteArray, start: Int, length: Int) = exchange(port.input, data, start, length)
    })

    private val connection = object : RecoveryUsbConnection {
        override val attachment = this@RecoveryDrive.attachment
        private var rechecked = false

        override fun targets(): List<Target> {
            if (!attached()) return emptyList()
            return listOf(Target(attachment, hasPermission = true, storageInterfaces = 1, logicalUnits = 1,
                readable = true, writable = true, blockSize = 512, blockCount = blocks))
        }

        override fun write(offset: Long, buffer: ByteArray, length: Int): Int {
            if (!rechecked) {
                storage.recheckMedium()
                if (!attached()) throw IOException("USB drive removed")
                rechecked = true
            }
            return storage.transfer(false, offset, buffer, length)
        }

        override fun flush() = storage.flush()
        override fun read(offset: Long, buffer: ByteArray, length: Int) =
            storage.transfer(true, offset, buffer, length)
    }

    /** Call on explicit selection. Permission and preview alone cannot start a transfer. */
    internal suspend fun review(staged: Staged): Review? = withContext(Dispatchers.IO) {
        if (closed.get() || active.get()) return@withContext null
        val targets = connection.targets()
        session.select(targets.singleOrNull(), targets, PatchFileClassifier.Type.RecoveryGpt, staged.image)
    }

    /** Consume this review once, after the user confirms erasing the named drive. */
    internal suspend fun confirmAndWrite(
        review: Review, staged: Staged, progress: (State, Long, Long) -> Unit
    ): Boolean {
        if (closed.get() || !active.compareAndSet(false, true)) return false
        try {
            if (review.image !== staged.image) {
                session.rejectImage(review)
                return false
            }
            return session.transfer(review, staged.file, connection, progress)
        } finally {
            close()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            context.unregisterReceiver(receiver)
        } finally {
            try {
                handle.releaseInterface(port.intf)
            } finally {
                handle.close()
            }
        }
    }

    companion object {
        fun candidates(context: Context): List<UsbDevice> {
            if (!Info.isGooglebook) return emptyList()
            val manager = context.getSystemService(UsbManager::class.java) ?: return emptyList()
            return manager.deviceList.values.filter { findPort(it) != null }
        }

        private fun findPort(device: UsbDevice): Port? {
            val storage = (0 until device.interfaceCount).map(device::getInterface)
                .filter { it.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE }.singleOrNull()
                ?: return null
            if (storage.interfaceSubclass != 6 || storage.interfaceProtocol != 0x50) return null
            val endpoints = (0 until storage.endpointCount).map(storage::getEndpoint)
                .filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
            return Port(storage, endpoints.singleOrNull { it.direction == UsbConstants.USB_DIR_IN } ?: return null,
                endpoints.singleOrNull { it.direction == UsbConstants.USB_DIR_OUT } ?: return null)
        }

        private fun UsbManager.matches(device: UsbDevice): Boolean {
            val now = deviceList[device.deviceName] ?: return false
            return now.deviceId == device.deviceId && now.vendorId == device.vendorId &&
                now.productId == device.productId && findPort(now) != null
        }

        suspend fun open(context: Context, device: UsbDevice): RecoveryDrive {
            val app = context.applicationContext
            val manager = app.getSystemService(UsbManager::class.java) ?: throw IOException("USB unavailable")
            if (!Info.isGooglebook || !manager.matches(device)) throw IOException("Unavailable recovery drive")
            val action = "${app.packageName}.USB_PERMISSION.${UUID.randomUUID()}"
            val granted = CompletableDeferred<Boolean>()
            val detached = AtomicBoolean()
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    when (intent.action) {
                        UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                            // Invalidate even if the same path is already in use again.
                            @Suppress("DEPRECATION")
                            val removed = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                            if (removed == null || removed.deviceName == device.deviceName) {
                                detached.set(true)
                                granted.complete(false)
                            }
                        }
                        action -> granted.complete(manager.hasPermission(device))
                    }
                }
            }
            val filter = IntentFilter(action).apply { addAction(UsbManager.ACTION_USB_DEVICE_DETACHED) }
            ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            var owned: UsbDeviceConnection? = null
            var success = false
            try {
                if (!manager.hasPermission(device)) {
                    val intent = Intent(action).setPackage(app.packageName)
                    val request = PendingIntent.getBroadcast(app, 0, intent,
                        PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE)
                    try {
                        manager.requestPermission(device, request)
                        if (!granted.await()) throw IOException("USB permission denied or drive removed")
                    } finally {
                        request.cancel()
                    }
                }
                val result = withContext(Dispatchers.IO) {
                    if (detached.get() || !manager.hasPermission(device) || !manager.matches(device)) {
                        throw IOException("USB drive changed")
                    }
                    val port = findPort(device) ?: throw IOException("Ambiguous USB interface")
                    val handle = manager.openDevice(device) ?: throw IOException("Cannot open USB drive")
                    owned = handle
                    if (!handle.claimInterface(port.intf, false)) throw IOException("USB drive is busy")
                    val maxLun = ByteArray(1)
                    if (handle.controlTransfer(0xa1, 0xfe, 0, port.intf.id, maxLun, 1, 5000) != 1 ||
                        maxLun[0].toInt() != 0) throw IOException("Cannot confirm a single USB logical unit")
                    val drive = RecoveryDrive(app, manager, device, port, handle, detached, receiver)
                    drive.blocks = drive.storage.probe()
                    if (!drive.attached()) throw IOException("USB drive removed")
                    drive
                }
                currentCoroutineContext().ensureActive()
                success = true
                return result
            } finally {
                if (!success) {
                    try {
                        owned?.close()
                    } finally {
                        app.unregisterReceiver(receiver)
                    }
                }
            }
        }
    }
}
