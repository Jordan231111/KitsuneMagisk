package com.topjohnwu.magisk.core.tasks

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class FileInputControlTest {
    @Test
    fun cancelDuringInputWaitsForCleanupAndCannotStartAPatch() = runBlocking {
        val control = FileInputControl()
        val entered = CompletableDeferred<Unit>()
        val stalled = CompletableDeferred<Unit>()
        var cleaned = false
        var patched = false
        val task = async {
            control.read {
                try {
                    entered.complete(Unit)
                    stalled.await()
                } finally {
                    cleaned = true
                    // Even a reader returning normally after cancellation must stop here.
                    control.beforePatch()
                    patched = true
                }
            }
        }
        withTimeout(5000) {
            entered.await()
            assertTrue(control.canCancel.value)
            control.cancel()
            control.cancel()
            task.join()
        }
        assertTrue(task.isCancelled)
        assertTrue(cleaned)
        assertTrue(control.cancelled)
        assertFalse(control.canCancel.value)
        assertFalse(patched)
    }

    @Test
    fun lateCancellationCannotInterruptPatchingOrChangeSuccess() = runBlocking {
        val control = FileInputControl()
        control.cancel()
        assertTrue(control.read {
            assertTrue(control.canCancel.value)
            control.beforePatch()
            assertFalse(control.canCancel.value)
            control.cancel()
            true
        })
        assertFalse(control.cancelled)
    }

    @Test
    fun readFailureAlsoClosesTheCancellationWindow() {
        val control = FileInputControl()
        assertThrows(IOException::class.java) {
            runBlocking { control.read { throw IOException("truncated") } }
        }
        assertFalse(control.canCancel.value)
        control.cancel()
        assertFalse(control.cancelled)
    }
}
