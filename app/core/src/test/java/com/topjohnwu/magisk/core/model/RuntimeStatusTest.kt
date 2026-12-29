package com.topjohnwu.magisk.core.model

import com.topjohnwu.magisk.core.BuildConfig
import com.topjohnwu.magisk.core.RuntimeIdentity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeStatusTest {
    private val previous = RuntimeIdentity("a".repeat(64), BuildConfig.PROTOCOL_VERSION,
        31031, BuildConfig.APP_PACKAGE_NAME, "0.1.0", 31100)
    private val answer = RuntimeReply.Answered(previous)

    @Test fun receiptAndRuntimeAreIndependent() {
        for (state in ManagerDiagnostics.transactionStates + listOf("UNKNOWN", "ABSENT",
                ManagerDiagnostics.MISSING_RECEIPT, ManagerDiagnostics.UNAUTHORIZED)) {
            val record = InstallationRecord(state)
            val status = RuntimeStatus(answer, previous, record)
            assertEquals(previous, status.current)
            assertEquals(state in listOf("ABSENT", "BOOT_VERIFIED"), status.canCheckEnvironment)
            assertFalse(status.copy(reply = RuntimeReply.NoAccess).canCheckEnvironment)
            assertFalse(status.copy(reply = RuntimeReply.Unavailable).canCheckEnvironment)
            assertFalse(status.copy(reply = RuntimeReply.Answered(
                previous.copy(protocolVersion = previous.protocolVersion + 1))).canCheckEnvironment)
            if (state !in ManagerDiagnostics.transactionStates || state == "UNINSTALLED")
                assertFalse(record.canRecover)
        }
    }

    @Test fun aVerifiedBootNeverMakesAnOldAnswerCurrent() = runBlocking {
        var reply: RuntimeReply = answer
        val monitor = RuntimeMonitor(this, null, { reply }, { InstallationRecord("BOOT_VERIFIED") })
        for (result in listOf(answer, RuntimeReply.Unavailable, RuntimeReply.NoAccess, answer)) {
            reply = result
            monitor.refresh()
            assertNull(monitor.status.value.current)
            val status = withTimeout(2000) { monitor.status.first { it.reply != null && it.record != null } }
            assertEquals(previous, status.lastKnown)
            assertEquals(if (reply == answer) previous else null, status.current)
        }
        val fresh = RuntimeMonitor(this, null, { RuntimeReply.NoAccess }, { InstallationRecord("UNKNOWN") })
        assertNull(fresh.status.value.lastKnown)
    }

    @Test fun retrySupersedesLateReadsWithoutWaitingForEitherSource() = runBlocking {
        val held = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        var reads = 0
        var receipts = 0
        val monitor = RuntimeMonitor(this, previous, {
            if (++reads == 1) {
                started.complete(Unit)
                withContext(NonCancellable) { held.await() }
                answer
            } else RuntimeReply.Unavailable
        }, {
            InstallationRecord(if (++receipts == 1) "COMMITTED" else "BOOT_VERIFIED")
        })
        monitor.refresh()
        try {
            withTimeout(2000) {
                started.await()
                val pending = monitor.status.first { it.record != null }
                assertEquals("COMMITTED", pending.record?.state)
                assertNull(pending.reply)
                monitor.refresh()
                assertNull(monitor.status.value.record)
                monitor.status.first { it.reply != null && it.record != null }
            }
        } finally {
            held.complete(Unit)
        }
        kotlinx.coroutines.yield()
        val status = monitor.status.value
        assertEquals("BOOT_VERIFIED", status.record?.state)
        assertEquals(RuntimeReply.Unavailable, status.reply)
        assertNull(status.current)
        assertTrue(status.record!!.canRecover)
        assertEquals(2, receipts)
        assertEquals(2, reads)
    }
}
