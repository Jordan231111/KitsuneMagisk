package com.topjohnwu.magisk.core.utils

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException

class DataChannelTest {
    private val image = ByteArray(40000) { (it * 13).toByte() }
    private val url = "https://example.org/firmware"

    @Test
    fun boundedStreamsDoNotChangeTheSourcePosition() {
        val file = File.createTempFile("image", ".bin")
        try {
            file.writeBytes(image)
            file.inputStream().use { input ->
                val channel = DataChannel.File(input.channel)
                channel.use {
                    val first = it.stream(8, 17)
                    val second = it.slice(500, 100).stream(7, 200)
                    assertArrayEquals(image.copyOfRange(8, 25), first.use { src -> src.readBytes() })
                    assertArrayEquals(image.copyOfRange(507, 600), second.use { src -> src.readBytes() })
                    assertEquals(0L, input.channel.position())
                    assertThrows(IllegalArgumentException::class.java) { channel.slice(1, Long.MAX_VALUE) }
                    assertThrows(IOException::class.java) { channel.stream(-1, 1) }
                    assertEquals(0, channel.read(ByteBuffer.allocate(0), channel.size()))
                    file.outputStream().use { output -> output.write(0) }
                    assertThrows(IOException::class.java) { channel.read(ByteBuffer.allocate(60)) }
                }
                assertThrows(ClosedChannelException::class.java) { channel.stream() }
            }
        } finally {
            file.delete()
        }
    }

    private fun client(response: (Request) -> Response.Builder) =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            response(request).request(request).protocol(Protocol.HTTP_1_1).message("fixture").build()
        }.build()

    private fun range(start: Int, end: Int) = Response.Builder().code(206)
        .header("Content-Range", "bytes $start-$end/${image.size}")
        .header("ETag", "\"version-one\"")
        .body(image.copyOfRange(start, end + 1).toResponseBody())

    @Test
    fun fetchesExactRangesForNestedChannels() {
        val calls = mutableListOf<String?>()
        val client = client { request ->
            calls.add(request.header("Range"))
            if (calls.size == 1) range(0, 16383) else {
                assertEquals("\"version-one\"", request.header("If-Range"))
                range(30001, 30010)
            }
        }
        DataChannel.Http(client, url).use { source ->
            val slice = source.slice(30000, 100).slice(1, 10)
            assertArrayEquals(image.copyOfRange(30001, 30011), slice.stream().use { it.readBytes() })
            assertEquals(listOf("bytes=0-16383", "bytes=30001-30010"), calls)
        }
    }

    @Test
    fun refusesMissingShiftedTruncatedAndChangedRanges() {
        for (bad in listOf(
            range(0, 16383).code(200),
            range(0, 16383).addHeader("Content-Range", "bytes 0-16383/40000"),
            range(0, 16383).addHeader("ETag", "ambiguous"),
            range(0, 16383).header("Content-Encoding", "gzip").addHeader("Content-Encoding", "identity"),
            range(0, 16383).header("Content-Type", "multipart/byteranges; boundary=fixture"),
            range(0, 16383).removeHeader("Content-Range"),
            range(0, 16383).header("Content-Range", "bytes bad"),
            range(1, 16384),
            range(0, 16383).body(byteArrayOf(0).toResponseBody())
        )) {
            assertThrows(IOException::class.java) { DataChannel.Http(client { bad }, url) }
        }
        val changed = client { request ->
            if (request.header("If-Range") == null) range(0, 16383)
            else range(30000, 30009).header("ETag", "\"changed\"")
        }
        DataChannel.Http(changed, url).use {
            assertThrows(IOException::class.java) { it.stream(30000, 10) }
        }
    }

    @Test
    fun requiresTheOriginalStrongValidatorOnLaterRequests() {
        val missing = client { request ->
            if (request.header("If-Range") == null) range(0, 16383)
            else range(30000, 30009).removeHeader("ETag")
        }
        DataChannel.Http(missing, url).use { source ->
            assertThrows(IOException::class.java) { source.stream(30000, 10) }
        }
    }

    @Test
    fun checksTheFinalByteOfUnknownLengthRangesOnReadAndSkip() {
        fun source(count: Int) = DataChannel.Http(client { request ->
            if (request.header("Range") == "bytes=0-16383") range(0, 16383).removeHeader("ETag")
            else {
                val payload = image.copyOfRange(30000, 30000 + count).toResponseBody()
                range(30000, 30009).removeHeader("ETag").body(object : ResponseBody() {
                    override fun contentLength() = -1L
                    override fun contentType() = null
                    override fun source() = payload.source()
                })
            }
        }, url)
        source(10).use { channel ->
            assertArrayEquals(image.copyOfRange(30000, 30010), channel.stream(30000, 10).use { it.readBytes() })
        }
        for (count in listOf(9, 11)) {
            source(count).use { channel ->
                assertThrows(IOException::class.java) {
                    channel.stream(30000, 10).use { it.readBytes() }
                }
            }
        }
        source(11).use { channel ->
            assertThrows(IOException::class.java) { channel.stream(30000, 10).use { it.skip(10) } }
        }
    }
}
