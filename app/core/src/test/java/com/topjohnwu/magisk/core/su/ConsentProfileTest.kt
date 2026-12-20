package com.topjohnwu.magisk.core.su

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConsentProfileTest {
    @Test fun onlyTheInteractiveRequestingUserCanAnswer() {
        assertTrue(canAnswerInProfile(10, 10, unlocked = true, foreground = true))
        assertFalse(canAnswerInProfile(0, 0, unlocked = true, foreground = true))
        assertFalse(canAnswerInProfile(0, 10, unlocked = true, foreground = true))
        assertFalse(canAnswerInProfile(10, 0, unlocked = true, foreground = true))
        assertFalse(canAnswerInProfile(10, 11, unlocked = true, foreground = true))
        assertFalse(canAnswerInProfile(10, 10, unlocked = false, foreground = true))
        assertFalse(canAnswerInProfile(10, 10, unlocked = true, foreground = false))
    }
}
