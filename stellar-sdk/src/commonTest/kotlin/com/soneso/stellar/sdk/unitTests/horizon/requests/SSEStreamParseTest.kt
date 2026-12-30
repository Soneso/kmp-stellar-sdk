package com.soneso.stellar.sdk.unitTests.horizon.requests

import com.soneso.stellar.sdk.horizon.exceptions.ConnectionErrorException
import com.soneso.stellar.sdk.horizon.requests.SseChannelReader
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.close
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Event framing and end of input of [SseChannelReader], which reads the streams of the HTTP client. */
@OptIn(ExperimentalCoroutinesApi::class)
class SSEStreamParseTest {

    private val events = mutableListOf<Triple<String?, String?, String>>()

    /** Reads events until the reader throws. */
    private suspend fun readAll(channel: ByteReadChannel) {
        val reader = SseChannelReader(channel)
        while (true) {
            val event = reader.nextEvent()
            events.add(Triple(event.type, event.id, event.data))
        }
    }

    @Test
    fun testEventsCarryTheLastIdAndTheirJoinedDataLines() = runTest {
        assertFailsWith<ConnectionErrorException> {
            readAll(ByteReadChannel("id: 7\ndata: first\n\n: keepalive\n\nunknown: value\ndata: second\ndata: third\n\n"))
        }
        assertEquals(listOf<Triple<String?, String?, String>>(Triple(null, "7", "first"), Triple(null, "7", "second\nthird")), events)
    }

    @Test
    fun testEventNameBelongsToOneEventOnly() = runTest {
        assertFailsWith<ConnectionErrorException> {
            readAll(ByteReadChannel("event: open\ndata: a\n\ndata: b\n\nevent: close\n\ndata: c\n\n"))
        }
        assertEquals(
            listOf<Triple<String?, String?, String>>(Triple("open", null, "a"), Triple(null, null, "b"), Triple(null, null, "c")),
            events
        )
    }

    @Test
    fun testReadFailureIsThrownWithItsCause() = runTest {
        val channel = ByteChannel(autoFlush = true)
        val failure = IOException("SSE body interrupted")
        val reading = launch {
            val thrown = assertFailsWith<IOException> { readAll(channel) }
            assertEquals(failure, generateSequence<Throwable>(thrown) { it.cause }.last())
        }
        channel.writeStringUtf8("data: first\n\ndata: cut\n")
        advanceUntilIdle() // The reader now waits for a line.
        channel.close(failure) // Ktor rethrows it wrapped in ClosedByteChannelException.
        reading.join()
        assertEquals(listOf<Triple<String?, String?, String>>(Triple(null, null, "first")), events)
    }

    @Test
    fun testCancellationEndsTheReadingOfBufferedEvents() = runTest {
        val reader = SseChannelReader(ByteReadChannel("data: first\n\ndata: second\n\n"))
        val read = mutableListOf<String>()
        launch {
            while (true) {
                read.add(reader.nextEvent().data)
                cancel()
            }
        }.join()
        assertEquals(listOf("first"), read)
    }
}
