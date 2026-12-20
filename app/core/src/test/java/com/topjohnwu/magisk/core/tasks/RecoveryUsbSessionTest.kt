package com.topjohnwu.magisk.core.tasks

import com.topjohnwu.magisk.core.tasks.PatchFileClassifier.Type
import com.topjohnwu.magisk.core.tasks.RecoveryUsbSession.Attachment
import com.topjohnwu.magisk.core.tasks.RecoveryUsbSession.Image
import com.topjohnwu.magisk.core.tasks.RecoveryUsbSession.State
import com.topjohnwu.magisk.core.tasks.RecoveryUsbSession.Target
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryUsbSessionTest {
    private val session = RecoveryUsbSession(isGooglebook = true)
    private val image = Image(19_230_966_272L, "a".repeat(64))
    private val target = Target(
        Attachment("/dev/bus/usb/001/002", 1, 2), hasPermission = true,
        storageInterfaces = 1, logicalUnits = 1, writable = true, readable = true,
        blockSize = 512, blockCount = image.size / 512
    )
    private val devices = listOf(target)
    private fun select() = session.select(target, devices, Type.RecoveryGpt, image)!!

    @Test fun requiresExplicitChoiceAndFreshConfirmation() {
        val other = target.copy(attachment = Attachment("/dev/bus/usb/001/003", 1, 2))
        val both = listOf(other, target)
        assertNull(session.select(null, both, Type.RecoveryGpt, image))
        assertEquals(State.IDLE, session.state)
        val previous = select()
        val selected = session.select(target, both, Type.RecoveryGpt, image)!!
        assertFalse(session.confirm(previous, both, image))
        session.cancel(previous)
        assertEquals(State.AWAITING_CONFIRMATION, session.checkTarget(selected, both))
        assertTrue(session.confirm(selected, both, image))
        assertFalse(session.confirm(selected, both, image))
        assertNull(session.select(other, both, Type.RecoveryGpt, image))
        assertEquals(State.WRITING, session.state)
    }

    @Test fun refusesUnsupportedDevicesAndInvalidOrOversizeImages() {
        assertNull(RecoveryUsbSession(false).select(target, devices, Type.RecoveryGpt, image))
        for (invalid in listOf(
            target.copy(hasPermission = false), target.copy(writable = false), target.copy(readable = false),
            target.copy(storageInterfaces = 0), target.copy(storageInterfaces = 2),
            target.copy(logicalUnits = 2), target.copy(blockSize = 4096),
            target.copy(blockCount = 0), target.copy(blockCount = Long.MAX_VALUE)
        )) {
            assertNull(session.select(invalid, listOf(invalid), Type.RecoveryGpt, image))
            assertEquals(State.UNSUPPORTED, session.state)
        }
        assertNull(session.select(target, devices, Type.RawFile, image))
        assertNull(session.select(target, devices, Type.RecoveryGpt, image.copy(size = 0)))
        assertNull(session.select(target, devices, Type.RecoveryGpt, image.copy(size = image.size - 1)))
        assertNull(session.select(target, devices, Type.RecoveryGpt, image.copy(sha256 = "short")))
        assertEquals(State.INVALID_IMAGE, session.state)
        assertNull(session.select(target, devices, Type.RecoveryGpt, image.copy(size = image.size + 512)))
        assertEquals(State.TOO_SMALL, session.state)
    }

    @Test fun replacementCannotInheritConsentEvenWithIdenticalDeviceProperties() {
        val replaced = target.copy(attachment = Attachment(target.attachment.deviceName, 1, 2))
        for (changed in listOf(
            emptyList(), listOf(replaced), listOf(target, replaced),
            listOf(target.copy(blockCount = target.blockCount + 1)), listOf(target.copy(hasPermission = false))
        )) {
            val pending = select()
            assertFalse(session.confirm(pending, changed, image))
            assertEquals(State.TARGET_CHANGED, session.state)
            assertFalse(session.confirm(pending, devices, image))
        }
        val pending = select()
        assertFalse(session.confirm(pending, devices, image.copy(sha256 = "b".repeat(64))))
        assertEquals(State.INVALID_IMAGE, session.state)
    }

    @Test fun cancellationAndDisconnectInvalidateLateCallbacks() {
        val pending = select()
        session.cancel(pending)
        assertEquals(State.CANCELLED, session.state)
        assertFalse(session.confirm(pending, devices, image))
        val active = select()
        assertTrue(session.confirm(active, devices, image))
        session.cancel(active)
        session.onWriteComplete(active, devices, image)
        assertEquals(State.INTERRUPTED, session.state)
        val next = select()
        assertTrue(session.confirm(next, devices, image))
        session.onWriteComplete(active, devices, image)
        assertEquals(State.WRITING, session.state)
        session.onWriteComplete(next, devices, image)
        assertEquals(State.INTERRUPTED, session.checkTarget(next, emptyList()))
        session.onReadbackComplete(next, devices, image)
        assertEquals(State.INTERRUPTED, session.state)
        val disconnected = select()
        assertTrue(session.confirm(disconnected, devices, image))
        session.onWriteComplete(disconnected, emptyList(), image)
        assertEquals(State.INTERRUPTED, session.state)
    }

    @Test fun successRequiresCompleteSynchronizedOutputAndMatchingReadback() {
        for (bad in listOf(null, image.copy(size = image.size - 512), image.copy(sha256 = "b".repeat(64)))) {
            val first = select()
            assertTrue(session.confirm(first, devices, image))
            session.onWriteComplete(first, devices, bad)
            assertEquals(State.WRITE_FAILED, session.state)
            val second = select()
            assertTrue(session.confirm(second, devices, image))
            session.onReadbackComplete(second, devices, image)
            assertEquals(State.WRITING, session.state)
            session.onWriteComplete(second, devices, image)
            assertEquals(State.VERIFYING, session.state)
            session.onReadbackComplete(second, devices, bad)
            assertEquals(State.VERIFY_FAILED, session.state)
        }
        val review = select()
        assertTrue(session.confirm(review, devices, image))
        session.onWriteComplete(review, devices, image)
        session.onReadbackComplete(review, devices, image)
        session.cancel(review)
        assertEquals(State.VERIFIED, session.state)
        assertFalse(session.confirm(review, devices, image))
    }
}
