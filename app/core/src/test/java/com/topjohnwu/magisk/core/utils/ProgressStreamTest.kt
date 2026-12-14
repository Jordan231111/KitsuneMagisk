package com.topjohnwu.magisk.core.utils

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream

class ProgressStreamTest {
    @Test
    fun readsAndSkipsCountExactlyOnce() {
        val samples = mutableListOf<Long>()
        val stream = ProgressInputStream(byteArrayOf(1, 2, 3, 4).inputStream()) { samples.add(it) }
        stream.use {
            assertEquals(1, it.read())
            assertEquals(1L, it.skip(1))
            assertEquals(2, it.read(ByteArray(5)))
            assertEquals(-1, it.read())
        }
        stream.close()
        assertEquals(4L, samples.last())
    }

    @Test
    fun allWriteOverloadsCountActualBytes() {
        val output = ByteArrayOutputStream()
        val samples = mutableListOf<Long>()
        ProgressOutputStream(output) { samples.add(it) }.use {
            it.write(1)
            it.write(byteArrayOf(2, 3))
            it.write(byteArrayOf(0, 4, 5), 1, 2)
        }
        assertEquals(5L, samples.last())
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), output.toByteArray())
    }
}
