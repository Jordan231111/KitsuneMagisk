package com.topjohnwu.magisk.core.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkObserverTest {
    @Test
    fun overlappingActivitiesAndRotationShareTheCheckUntilAGenuineForegroundReturn() {
        val reports = mutableListOf<Boolean>()
        val changes = NetworkChanges<String> { reports.add(it) }
        changes.update("wifi")
        changes.start("wifi")
        changes.update("wifi")
        changes.start("wifi")
        changes.stop(recreating = false)
        changes.stop(recreating = true)
        changes.start("wifi")
        assertEquals(listOf(true), reports)
        changes.stop(recreating = false)
        changes.start("wifi")
        changes.update("wifi")
        assertEquals(listOf(true, true), reports)
    }

    @Test
    fun anOnlineHandoffRefreshesEvenWithoutAnOfflineGap() {
        val reports = mutableListOf<Boolean>()
        val changes = NetworkChanges<String> { reports.add(it) }
        changes.update(null)
        changes.start(null)
        changes.update("cell")
        changes.update("wifi")
        changes.update("wifi")
        changes.update(null)
        changes.update(null)
        changes.update("wifi")
        assertEquals(listOf(false, true, true, false, true), reports)
    }
}
