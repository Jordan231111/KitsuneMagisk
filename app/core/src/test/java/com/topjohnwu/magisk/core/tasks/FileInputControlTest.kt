package com.topjohnwu.magisk.core.tasks

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class FileInputControlTest {
    @Test
    fun selectionPermissionAndStaleResponsesNeverAuthorizeErasure() = runBlocking {
        val control = FileInputControl(interactiveRecovery = true)
        val image = RecoveryUsbSession.Image(51200, "a".repeat(64))
        val target = RecoveryUsbSession.Target(
            RecoveryUsbSession.Attachment("guest", 1, 2), true, 1, 1, true, true, 512, 100
        )
        val review = RecoveryUsbSession.Review(target, image)
        withTimeout(5000) {
            val flow = control.recoveryPrompt.filterNotNull()
            val choice = async { control.read { control.chooseOutput(image, false) } }
            val fileOnly = flow.first()
            control.chooseOutput(fileOnly, true)
            assertFalse(fileOnly.answer.isCompleted)
            control.chooseOutput(fileOnly, false)
            assertTrue(choice.await() == FileInputControl.Output.Download)
            val write = async {
                control.read {
                    assertTrue(control.chooseOutput(image, true) == FileInputControl.Output.ReviewDrive)
                    control.confirmErase(review)
                    control.beforePatch()
                }
            }
            val output = flow.first()
            control.chooseOutput(fileOnly, false)
            control.confirmErase(output, "ERASE")
            assertFalse(output.answer.isCompleted)
            control.chooseOutput(output, true)
            val erase = flow.first { it.review != null }
            assertTrue(erase.review === review)
            control.chooseOutput(erase, true)
            control.confirmErase(erase, "erase")
            assertFalse(erase.answer.isCompleted)
            control.confirmErase(erase, "ERASE")
            write.await()
            assertTrue(control.recoveryPrompt.value == null)
            assertFalse(control.canCancel.value)
        }
    }

    @Test
    fun cancellationRevokesTheOpenRecoveryDialog() = runBlocking {
        val control = FileInputControl(interactiveRecovery = true)
        withTimeout(5000) {
            val action = async {
                control.read { control.chooseOutput(RecoveryUsbSession.Image(51200, "a".repeat(64)), true) }
            }
            val dialog = control.recoveryPrompt.filterNotNull().first()
            control.cancel()
            action.join()
            control.chooseOutput(dialog, true)
            assertTrue(action.isCancelled)
            assertFalse(dialog.answer.isCompleted)
            assertTrue(control.recoveryPrompt.value == null)
        }
    }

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
