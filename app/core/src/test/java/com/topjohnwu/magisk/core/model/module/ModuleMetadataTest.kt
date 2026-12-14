package com.topjohnwu.magisk.core.model.module

import com.topjohnwu.magisk.core.model.ModuleJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class ModuleMetadataTest {
    @Test
    fun brokenUpdatesDoNotStopTheNextLookup() = runBlocking {
        assertNull(fetchModuleUpdate("") { throw AssertionError("empty URL was requested") })
        for (failure in listOf(IllegalArgumentException("invalid URL"), IOException("bad response"))) {
            assertNull(fetchModuleUpdate("bad") { throw failure })
        }
        val valid = ModuleJson("v2", 2, "https://example.org/module.zip", "")
        assertEquals(valid, fetchModuleUpdate("https://example.org/module.json") { valid })
    }

    @Test
    fun cancelledFetchIsNotAnOfflineResult() {
        assertThrows(CancellationException::class.java) {
            runBlocking { fetchModuleUpdate("url") { throw CancellationException() } }
        }
    }
}
