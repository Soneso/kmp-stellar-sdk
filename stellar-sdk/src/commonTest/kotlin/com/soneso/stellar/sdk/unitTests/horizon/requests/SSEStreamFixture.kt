package com.soneso.stellar.sdk.unitTests.horizon.requests

import com.soneso.stellar.sdk.horizon.HorizonServer
import com.soneso.stellar.sdk.horizon.requests.EventListener
import com.soneso.stellar.sdk.horizon.requests.SSEStream
import com.soneso.stellar.sdk.horizon.responses.Pageable
import com.soneso.stellar.sdk.horizon.responses.Response
import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.utils.io.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Payload of the streams under test. */
@Serializable
internal data class SimpleRecord(
    @SerialName("id") val id: String,
    @SerialName("paging_token") override val pagingToken: String
) : Response(), Pageable

internal const val STREAM_SERVER = "https://horizon.example.org"

/** The first event of every Horizon connection. */
internal const val OPEN = "retry: 1000\nevent: open\ndata: \"hello\"\n\n"

/** The last event of a Horizon connection that ends regularly. */
internal const val CLOSE = "retry: 10\nevent: close\ndata: \"byebye\"\n\n"

internal fun recordJson(number: Int) = """{"id":"r$number","paging_token":"$number"}"""

/** The events of the records [numbers], each with its paging token as event ID. */
internal fun records(vararg numbers: Int) =
    numbers.joinToString("") { "id: $it\ndata: ${recordJson(it)}\n\n" }

/** Answers one stream request of a [StreamFixture]. */
internal typealias StreamAnswer = suspend MockRequestHandleScope.(TestScope) -> HttpResponseData

/** Accepts the request and runs [script], which writes and closes the response body. */
internal fun connection(script: suspend ByteChannel.() -> Unit): StreamAnswer = { test ->
    val body = ByteChannel(autoFlush = true)
    test.backgroundScope.launch { body.script() }
    respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
}

/** Accepts the request, sends [text] and keeps the connection open. */
internal fun staysOpen(text: String): StreamAnswer = connection { writeStringUtf8(text) }

/** Accepts the request, sends [text] and ends the response. */
internal fun endsAfter(text: String): StreamAnswer = connection {
    writeStringUtf8(text)
    flushAndClose()
}

/** Refuses the request with [status], a short body and [retryAfter] as `Retry-After`. */
internal fun refuses(status: HttpStatusCode, retryAfter: String? = null): StreamAnswer = {
    respond("refused", status, if (retryAfter == null) headersOf() else headersOf(HttpHeaders.RetryAfter, retryAfter))
}

/**
 * Runs streams against a mock Horizon in virtual time. The first request gets the first of
 * [answers] and so on; every request after the last answer gets an open connection without records.
 *
 * [log] holds the requests that went out and what the listener received, in their order and with
 * the virtual time in milliseconds.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class StreamFixture(
    private val test: TestScope,
    private val answers: List<StreamAnswer>
) : EventListener<SimpleRecord> {
    val log = mutableListOf<String>()

    /** Runs at the end of every [onEvent]. */
    var afterEvent: (SimpleRecord) -> Unit = {}

    /** Runs at the end of every [onFailure]. */
    var afterFailure: () -> Unit = {}

    private val dispatcher = StandardTestDispatcher(test.testScheduler)
    private val streams = mutableListOf<SSEStream<SimpleRecord>>()
    private var requestCount = 0

    fun log(entry: String) {
        log.add("${test.testScheduler.currentTime} $entry")
    }

    override fun onEvent(event: SimpleRecord) {
        log(event.id)
        afterEvent(event)
    }

    override fun onFailure(error: Throwable?, responseCode: Int?) {
        log("failure $responseCode ${error?.let { it::class.simpleName }}: ${error?.message}")
        afterFailure()
    }

    fun server(configure: HttpClientConfig<*>.() -> Unit = { install(HttpTimeout) }): HorizonServer {
        val engine = MockEngine(MockEngineConfig().apply {
            dispatcher = this@StreamFixture.dispatcher
            addHandler { request ->
                val lastEventId = request.headers["Last-Event-ID"]
                log("request cursor=${request.url.parameters["cursor"]} id=$lastEventId")
                val answer = answers.getOrElse(requestCount) { staysOpen(OPEN) }
                requestCount++
                val response = answer(test)
                // As in a real engine, a request that a timeout of the client cancels loses its body.
                request.executionContext.invokeOnCompletion { cause ->
                    if (cause != null) (response.body as ByteReadChannel).cancel(cause)
                }
                response
            }
        })
        val client = HttpClient(engine) { configure() }
        return HorizonServer(STREAM_SERVER, client, client)
    }

    fun start(
        server: HorizonServer = server(),
        cursor: String? = null,
        serializer: KSerializer<SimpleRecord> = SimpleRecord.serializer(),
        reconnectTimeout: Duration = SSEStream.DEFAULT_RECONNECT_TIMEOUT
    ): SSEStream<SimpleRecord> {
        val builder = server.payments()
        if (cursor != null) builder.cursor(cursor)
        val stream = SSEStream(
            server.httpClient, builder, serializer, this, reconnectTimeout, dispatcher
        )
        streams.add(stream)
        return stream
    }

    /** Lets [duration] of virtual time pass, with everything that is due at its end. */
    fun pass(duration: Duration = 0.seconds) {
        test.advanceTimeBy(duration)
        test.runCurrent()
    }

    fun closeStreams() {
        streams.forEach { it.close() }
        pass()
    }
}

/**
 * Runs [block] while the platform has no global `EventSource`, so that streams use the HTTP client
 * in a browser too.
 */
internal expect suspend fun withoutEventSource(block: suspend () -> Unit)

/** Runs [body] with a [StreamFixture] that gives [answers]. */
internal fun streamTest(vararg answers: StreamAnswer, body: suspend StreamFixture.() -> Unit): TestResult = runTest {
    withoutEventSource {
        val fixture = StreamFixture(this, answers.toList())
        try {
            fixture.body()
        } finally {
            fixture.closeStreams()
        }
    }
}
