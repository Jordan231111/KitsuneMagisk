package com.topjohnwu.magisk.core.utils

import com.topjohnwu.magisk.core.tasks.FileInputControl
import com.topjohnwu.magisk.core.tasks.copyProviderInput
import com.topjohnwu.magisk.core.tasks.withInputCancellation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
    fun rejectedRangeRemainsCancellableWhileItsResponseCloses() {
        val requests = DataChannel.Http.Requests()
        var cancelled = 0
        var closed = 0
        val body = object : ResponseBody() {
            private val content = object : ForwardingSource(Buffer().writeUtf8("wrong range")) {
                override fun close() {
                    closed++
                    requests.cancel()
                    super.close()
                }
            }.buffer()

            override fun contentType() = null
            override fun contentLength() = -1L
            override fun source() = content
        }
        val http = OkHttpClient.Builder().eventListener(object : EventListener() {
            override fun canceled(call: Call) { cancelled++ }
        }).addInterceptor { chain ->
            range(0, 16383).request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body).build()
        }.build()
        assertThrows(IOException::class.java) { DataChannel.Http(http, url, requests) }
        assertEquals(1, closed)
        assertEquals(1, cancelled)
    }

    @Test
    fun cancellationStopsAnInitialProbeAndABlockedNestedBody() = runBlocking {
        cancelStalledRequest(nested = false)
        cancelStalledRequest(nested = true)
    }

    @Test
    fun cancelButtonStopsARequestWaitingForHeaders() = runBlocking {
        val control = FileInputControl()
        cancelStalledRequest(nested = false, control = control)
        assertTrue(control.cancelled)
        assertTrue(!control.canCancel.value)
    }

    private suspend fun cancelStalledRequest(nested: Boolean, control: FileInputControl? = null) = coroutineScope {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 10000
            val blocked = CompletableDeferred<Unit>()
            val cancelledOn = CompletableDeferred<Thread>()
            val caller = Thread.currentThread()
            val requests = DataChannel.Http.Requests()
            val connections = mutableListOf<Socket>()
            val http = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).eventListener(object : EventListener() {
                override fun connectionAcquired(call: Call, connection: Connection) {
                    connections.add(connection.socket())
                }
            }).build()

            fun Socket.readRequest() {
                soTimeout = 10000
                val headers = getInputStream().bufferedReader(Charsets.US_ASCII)
                while (checkNotNull(headers.readLine()).isNotEmpty()) Unit
            }
            fun Socket.respond(start: Int, length: Int, send: Int) {
                val end = start + length - 1
                val header = "HTTP/1.1 206 Partial Content\r\nConnection: close\r\n" +
                    "Content-Range: bytes $start-$end/${image.size}\r\nContent-Length: $length\r\n\r\n"
                getOutputStream().apply {
                    write(header.toByteArray(Charsets.US_ASCII))
                    write(image, start, send)
                    flush()
                }
            }
            val peer = async(Dispatchers.IO) {
                if (nested) server.accept().use {
                    it.readRequest()
                    it.respond(0, 16384, 16384)
                    // Finish the probe before closing the server socket. An
                    // immediate close can reset the Windows client mid-body.
                    it.shutdownOutput()
                    assertEquals("Completed probe must close its socket", -1, it.getInputStream().read())
                }
                server.accept().use {
                    it.readRequest()
                    // Withhold headers on the probe, or the rest of a slice's body.
                    if (nested) it.respond(30001, 10, 1) else blocked.complete(Unit)
                    try {
                        assertEquals("Cancelled read must close its socket", -1, it.getInputStream().read())
                    } catch (e: SocketException) {
                        // Windows can report a reset instead of EOF when the
                        // reader cancels a pending receive. A reset before
                        // cancellation or during the completed probe is a failure.
                        if (File.separatorChar != '\\' || e.message != "Connection reset" ||
                            !cancelledOn.isCompleted) throw e
                    }
                }
            }
            suspend fun read() {
                withInputCancellation({
                    cancelledOn.complete(Thread.currentThread())
                    requests.cancel()
                }) {
                    DataChannel.Http(http, "http://127.0.0.1:${server.localPort}/firmware", requests).use {
                        check(nested) { "A stalled probe returned" }
                        val slice = it.slice(30000, 100).slice(1, 10)
                        slice.stream().use { body ->
                            assertEquals(image[30001].toInt() and 0xff, body.read())
                            blocked.complete(Unit)
                            body.read()
                            error("A stalled body returned")
                        }
                    }
                }
            }
            val reader = launch(Dispatchers.IO) {
                if (control == null) read() else control.read { read() }
            }
            withTimeout(5000) {
                blocked.await()
                if (control == null) {
                    reader.cancelAndJoin()
                } else {
                    assertTrue(control.canCancel.value)
                    control.cancel()
                    reader.join()
                }
                peer.await()
                assertTrue(cancelledOn.await() !== caller)
            }
            assertTrue(reader.isCancelled)
            assertEquals(if (nested) 2 else 1, connections.size)
            assertTrue("Every client socket must be closed", connections.all { it.isClosed })
            assertThrows(InterruptedIOException::class.java) { DataChannel.Http(http, url, requests) }
        }
        Unit
    }

    @Test
    fun closingASliceLeavesItsSiblingUsableAndCancellationStopsCachedReads() {
        val requests = DataChannel.Http.Requests()
        val http = client { range(0, 16383) }
        DataChannel.Http(http, url, requests).use { source ->
            source.slice(0, 512).close()
            assertEquals(4, source.read(ByteBuffer.allocate(4)))
            val nested = source.slice(0, 512).slice(0, 128)
            requests.cancel()
            requests.cancel()
            assertThrows(InterruptedIOException::class.java) { source.read(ByteBuffer.allocate(4)) }
            assertThrows(InterruptedIOException::class.java) { nested.stream() }
        }
    }

    @Test
    fun idleProviderCanBeCancelledWithoutReadingOrPublishingBytes() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        val idle = CountDownLatch(1)
        val output = ByteArrayOutputStream()
        val worker = launch(Dispatchers.IO) {
            copyProviderInput(image.inputStream(), output) { timeout ->
                assertTrue(timeout in 1..1000)
                waiting.complete(Unit)
                idle.await(timeout.toLong(), TimeUnit.MILLISECONDS)
            }
        }
        withTimeout(3000) {
            waiting.await()
            worker.cancelAndJoin()
        }
        assertTrue(worker.isCancelled)
        assertEquals(0, output.size())
        copyProviderInput(image.inputStream(), output) { true }
        assertArrayEquals(image, output.toByteArray())
    }

    @Test
    fun interruptedReadFailsBeforeStartingAnotherCallAndKeepsTheFlag() {
        val http = client { error("Unexpected HTTP call") }
        val thread = Thread.currentThread()
        try {
            thread.interrupt()
            assertThrows(InterruptedIOException::class.java) { DataChannel.Http(http, url) }
            assertTrue(thread.isInterrupted)
        } finally {
            Thread.interrupted()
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
