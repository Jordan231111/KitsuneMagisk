package com.topjohnwu.magisk.core.su

import com.topjohnwu.magisk.core.model.su.SuPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SuCallbackHandlerTest {
    private val result = mapOf<String, Any>("from.uid" to 10123L, "pid" to 42, "policy" to SuPolicy.DENY)

    @Test fun legacyActionsKeepIndependentNotificationAndHistoryChoices() {
        val logged = SuCallbackHandler.usage("log", result::get)!!
        assertTrue(logged.log)
        assertTrue(logged.notify)
        assertEquals(SuPolicy.DENY, logged.policy)
        assertEquals(10123, logged.uid)
        val silent = result + ("notify" to false)
        assertEquals(logged.copy(notify = false), SuCallbackHandler.usage("log", silent::get))
        assertEquals(logged.copy(log = false), SuCallbackHandler.usage("notify", result::get))
        assertNull(SuCallbackHandler.usage("notify", silent::get))
    }

    @Test fun combinedNotificationOnlyReadsTheDecisionAndDeliveryFlags() {
        for (log in listOf(false, true)) for (notify in listOf(false, true)) {
            val extras = result + mapOf("log" to log, "notify" to notify, "legacy_cmd" to true,
                "policy" to SuPolicy.RESTRICT.toLong())
            val usage = SuCallbackHandler.usage("notify") {
                assertFalse(it in listOf("command", "context", "gids"))
                extras[it]
            }
            if (log || notify) {
                assertEquals(SuCallbackHandler.Usage(10123, 42, SuPolicy.RESTRICT, log, notify, true), usage)
            } else assertNull(usage)
        }
    }

    @Test fun incompleteEventsCannotReportAnApproval() {
        assertNull(SuCallbackHandler.usage("request", result::get))
        assertNull(SuCallbackHandler.usage("log", (result - "policy")::get))
        for (bad in listOf(SuPolicy.QUERY, 4, "2", 0x100000002L)) {
            assertNull(SuCallbackHandler.usage("notify", (result + ("policy" to bad))::get))
        }
        for (bad in listOf(-1, "10123", Long.MAX_VALUE)) {
            assertNull(SuCallbackHandler.usage("log", (result + ("from.uid" to bad))::get))
        }
        val granted = result + ("policy" to SuPolicy.ALLOW.toLong())
        assertEquals(SuPolicy.ALLOW, SuCallbackHandler.usage("notify", granted::get)?.policy)
    }
}
