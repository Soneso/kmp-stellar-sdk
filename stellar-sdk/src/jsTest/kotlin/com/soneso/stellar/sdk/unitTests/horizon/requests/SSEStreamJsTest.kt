package com.soneso.stellar.sdk.unitTests.horizon.requests

import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.horizon.requests.addClientIdentification
import io.ktor.http.*
import kotlinx.coroutines.test.TestResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * Tests for streams that run on the browser's `EventSource`, with a stand-in for it.
 */
class SSEStreamJsTest {

    /** The `EventSource` objects a stream has created, in the order of their creation. */
    private val sources = mutableListOf<FakeEventSource>()

    /** Stand-in for one browser `EventSource`; its methods play what the browser and the server do. */
    private class FakeEventSource(val url: String) {
        val source: dynamic = js("({})")
        var isOpen = true
            private set
        private var closeListener: ((dynamic) -> Unit)? = null

        init {
            source.close = { isOpen = false }
            source.addEventListener = { type: String, listener: (dynamic) -> Unit ->
                assertEquals("close", type)
                closeListener = listener
            }
        }

        private fun message(data: String, id: String = ""): dynamic {
            val event: dynamic = js("({})")
            event.data = data
            event.lastEventId = id
            return event
        }

        fun accept() {
            source.onopen(js("({})"))
        }

        fun sendOpen() {
            source.onopen(message("\"hello\""))
        }

        fun record(number: Int) {
            source.onmessage(message(recordJson(number), "$number"))
        }

        fun endRegularly() {
            closeListener?.invoke(message("\"byebye\""))
        }

        fun sendError(text: String) {
            source.onerror(message(text))
        }

        fun fail() {
            source.onerror(js("({})"))
        }
    }

    /** Runs [body] while `globalThis.EventSource` is the stand-in. */
    private fun browserTest(body: suspend StreamFixture.() -> Unit): TestResult = streamTest {
        val create = { url: String ->
            assertEquals(0, sources.count { it.isOpen }, "Only one EventSource is open at a time")
            log("open cursor=${Url(url).parameters["cursor"]}")
            FakeEventSource(url).also { sources.add(it) }.source
        }
        withEventSource(js("(function (url) { return create(url); })")) {
            body()
            closeStreams()
            assertEquals(0, sources.count { it.isOpen }, "close() closes the EventSource")
        }
    }

    @Test
    fun testBrowserStreamGoesOnAfterItsLastRecordWhenHorizonEndsTheConnection() = browserTest {
        start()
        pass()
        sources[0].accept()
        sources[0].sendOpen()
        sources[0].record(1)
        sources[0].record(2)
        sources[0].endRegularly()
        sources[0].fail()
        pass()
        assertEquals(listOf("0 open cursor=null", "0 r1", "0 r2", "0 open cursor=2"), log)
        assertEquals("kmp-stellar-sdk", Url(sources[1].url).parameters["X-Client-Name"])
    }

    @Test
    fun testBrowserStreamReportsTheTextOfTheErrorEvent() = browserTest {
        start()
        pass()
        sources[0].accept()
        sources[0].sendOpen()
        sources[0].sendError("Rate limit exceeded")
        sources[0].fail()
        pass(60.seconds)
        assertEquals(
            listOf(
                "0 open cursor=null",
                "0 failure null NetworkException: Rate limit exceeded",
                "3000 open cursor=null"
            ),
            log
        )
    }

    @Test
    fun testBrowserStreamReportsAFailedConnectionOnceBeforeAndAfterItOpened() = browserTest {
        val failure = "failure null ConnectionErrorException: The EventSource of the browser reported a connection error"
        start()
        pass()
        sources[0].fail()
        pass(3.seconds)
        sources[1].accept()
        sources[1].sendOpen()
        sources[1].record(1)
        sources[1].fail()
        sources[1].fail()
        pass(3.seconds)
        assertEquals(
            listOf("0 open cursor=null", "0 $failure", "3000 open cursor=null", "3000 r1", "3000 $failure", "6000 open cursor=1"),
            log
        )
    }

    @Test
    fun testBrowserStreamReplacesAConnectionWithoutAnswerAndAQuietOne() = browserTest {
        start(reconnectTimeout = 20.seconds)
        pass(23.seconds)
        sources[1].accept()
        sources[1].sendOpen()
        pass(15.seconds)
        sources[1].record(1)
        pass(20.seconds)
        assertEquals(
            listOf(
                "0 open cursor=null",
                "20000 failure null ConnectionErrorException: No response to the stream request within 20s",
                "23000 open cursor=null",
                "38000 r1",
                "58000 open cursor=1"
            ),
            log
        )
    }

    @Test
    fun testOpenEventRestartsTheIdleTimeOfABrowserStream() = browserTest {
        start(reconnectTimeout = 20.seconds)
        pass()
        sources[0].accept()
        pass(15.seconds)
        sources[0].sendOpen()
        pass(20.seconds)
        assertEquals(listOf("0 open cursor=null", "35000 open cursor=null"), log)
    }

    @Test
    fun testClosedBrowserStreamDeliversNothingMore() = browserTest {
        val stream = start()
        pass()
        sources[0].accept()
        sources[0].sendOpen()
        sources[0].record(1)
        pass()
        sources[0].record(2)
        stream.close()
        sources[0].record(3)
        sources[0].fail()
        pass(60.seconds)
        assertEquals(listOf("0 open cursor=null", "0 r1"), log)
        assertEquals(listOf(false), sources.map { it.isOpen })
    }

    @Test
    fun testStreamRunsThroughTheHttpClientWithoutAnEventSource() = streamTest(staysOpen(OPEN + records(1))) {
        start()
        pass()
        assertEquals(listOf("0 request cursor=null id=null", "0 r1"), log)
    }

    /**
     * `EventSource` cannot set request headers, so the client identification travels as query
     * parameters, which Horizon reads when the headers are absent.
     */
    @Test
    fun testStreamUrlCarriesClientIdentificationQueryParameters() {
        val url = Url(addClientIdentification(Url("https://horizon.example.org/transactions?cursor=now")))

        assertEquals("/transactions", url.encodedPath)
        assertEquals("now", url.parameters["cursor"], "Existing query parameters are kept")
        assertEquals(listOf("kmp-stellar-sdk"), url.parameters.getAll("X-Client-Name"))
        assertEquals(listOf(Util.getSdkVersion()), url.parameters.getAll("X-Client-Version"))
    }
}

internal actual suspend fun withoutEventSource(block: suspend () -> Unit) = withEventSource(undefined, block)

/** Runs [block] while [eventSource] is `globalThis.EventSource`. */
private suspend fun withEventSource(eventSource: dynamic, block: suspend () -> Unit) {
    val previous = js("Object.getOwnPropertyDescriptor(globalThis, 'EventSource')")
    js("Object.defineProperty(globalThis, 'EventSource', { configurable: true, value: eventSource })")
    try {
        block()
    } finally {
        if (previous == null) js("delete globalThis.EventSource")
        else js("Object.defineProperty(globalThis, 'EventSource', previous)")
    }
}
