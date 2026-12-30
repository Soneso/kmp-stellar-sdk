package com.soneso.stellar.sdk.unitTests.horizon.requests

import com.soneso.stellar.sdk.HttpTimeouts
import com.soneso.stellar.sdk.horizon.HorizonServer
import com.soneso.stellar.sdk.horizon.requests.EventListener
import com.soneso.stellar.sdk.horizon.requests.SSEStream
import com.soneso.stellar.sdk.horizon.requests.reconnectDelay
import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.utils.io.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.encoding.Decoder
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How [SSEStream] ends, reports and repeats its connections when it reads them through the HTTP
 * client. The tests that use [streamTest] run in virtual time.
 */
class SSEStreamReconnectTest {

    // Failed attempts

    @Test
    fun testRefusedRequestIsReportedOnceAndRetryAfterCountsForOneWait() = streamTest(
        refuses(HttpStatusCode.TooManyRequests, retryAfter = "10"),
        refuses(HttpStatusCode.TooManyRequests),
        refuses(HttpStatusCode.TooManyRequests, retryAfter = "Wed, 21 Oct 2026 07:28:00 GMT"),
        refuses(HttpStatusCode.NotFound, retryAfter = "1")
    ) {
        start()
        pass(100.seconds)
        assertEquals(
            listOf(
                "0 request cursor=null id=null",
                "0 failure 429 HttpResponseException: HTTP 429: refused",
                "10000 request cursor=null id=null",
                "10000 failure 429 HttpResponseException: HTTP 429: refused",
                "16000 request cursor=null id=null",
                "16000 failure 429 HttpResponseException: HTTP 429: refused",
                "28000 request cursor=null id=null",
                "28000 failure 404 HttpResponseException: HTTP 404: refused",
                "52000 request cursor=null id=null"
            ),
            log
        )
    }

    @Test
    fun testServerErrorIsOneAttemptThroughAClientThatRetries() = streamTest(
        refuses(HttpStatusCode.ServiceUnavailable)
    ) {
        start(server {
            install(HttpTimeout)
            install(HttpRequestRetry) {
                retryOnServerErrors(maxRetries = 3)
                exponentialDelay()
            }
        })
        pass(60.seconds)
        assertEquals(
            listOf(
                "0 request cursor=null id=null",
                "0 failure 503 HttpResponseException: HTTP 503: refused",
                "3000 request cursor=null id=null"
            ),
            log
        )
    }

    @Test
    fun testRefusedRequestKeepsItsStatusThroughAClientThatExpectsSuccess() = streamTest(
        refuses(HttpStatusCode.NotFound)
    ) {
        start(server {
            install(HttpTimeout)
            expectSuccess = true
        })
        pass(60.seconds)
        assertEquals(
            listOf(
                "0 request cursor=null id=null",
                "0 failure 404 HttpResponseException: HTTP 404: refused",
                "3000 request cursor=null id=null"
            ),
            log
        )
    }

    @Test
    fun testRefusedRequestKeepsItsStatusWhenItsBodyCannotBeRead() = streamTest(
        {
            val body = ByteChannel()
            body.close(IOException("reset"))
            respond(body, HttpStatusCode.BadGateway, headersOf(HttpHeaders.RetryAfter, "5"))
        },
        { respond(ByteChannel(), HttpStatusCode.BadGateway) },
        {
            val body = ByteChannel()
            body.cancel(CancellationException("lost"))
            respond(body, HttpStatusCode.BadGateway)
        }
    ) {
        start(reconnectTimeout = 20.seconds)
        pass(50.seconds)
        assertEquals(
            listOf(
                "0 request cursor=null id=null",
                "0 failure 502 HttpResponseException: HTTP 502: ",
                "5000 request cursor=null id=null",
                "25000 failure 502 HttpResponseException: HTTP 502: ",
                "31000 request cursor=null id=null",
                "31000 failure 502 HttpResponseException: HTTP 502: ",
                "43000 request cursor=null id=null"
            ),
            log
        )
    }

    @Test
    fun testUnreachableServerIsReportedWithTheOriginalException() = streamTest(
        { throw IOException("Connection refused") }
    ) {
        start()
        pass(60.seconds)
        assertEquals(
            listOf(
                "0 request cursor=null id=null",
                "0 failure null IOException: Connection refused",
                "3000 request cursor=null id=null"
            ),
            log
        )
    }

    @Test
    fun testCancellationThatNeitherStreamNorClientCausedIsAFailedAttempt() = streamTest(
        { throw CancellationException("lost request") },
        connection {
            writeStringUtf8(OPEN + records(1))
            delay(1.seconds)
            cancel(CancellationException("lost body"))
        }
    ) {
        start()
        pass(60.seconds)
        assertEquals(
            listOf(
                "0 request cursor=null id=null",
                "0 failure null CancellationException: lost request",
                "3000 request cursor=null id=null",
                "3000 r1",
                "4000 failure null CancellationException: lost body",
                "7000 request cursor=1 id=1"
            ),
            log
        )
    }

    @Test
    fun testServerThatDoesNotAnswerIsAFailedAttempt() = streamTest({ awaitCancellation() }) {
        start()
        pass(100.seconds)
        assertEquals(
            listOf(
                "0 request cursor=null id=null",
                "75000 failure null ConnectionErrorException: No response to the stream request within 1m 15s",
                "78000 request cursor=null id=null"
            ),
            log
        )
    }

    @Test
    fun testBrokenConnectionIsReportedAndTheCutEventDoesNotCount() = streamTest(
        connection {
            writeStringUtf8(OPEN + records(1, 2) + "id: 3\ndata: ${recordJson(3)}\n")
            delay(1.seconds)
            close(IOException("Connection reset"))
        }
    ) {
        val stream = start()
        pass(60.seconds)
        assertEquals(
            listOf(
                "0 request cursor=null id=null",
                "0 r1",
                "0 r2",
                "1000 failure null ClosedByteChannelException: Connection reset",
                "4000 request cursor=2 id=2"
            ),
            log
        )
        assertEquals("2", stream.lastPagingToken)
    }

    @Test
    fun testEndWithoutCloseEventIsAFailedAttempt() = streamTest(
        endsAfter(OPEN + records(1) + "id: 2\ndata: ${recordJson(2)}\n"),
        endsAfter("")
    ) {
        start()
        pass(60.seconds)
        assertEquals(
            listOf(
                "0 request cursor=null id=null",
                "0 r1",
                "0 failure null ConnectionErrorException: The connection ended without a close event",
                "3000 request cursor=1 id=1",
                "3000 failure null ConnectionErrorException: The connection ended without a close event",
                "9000 request cursor=1 id=1"
            ),
            log
        )
    }

    @Test
    fun testErrorEventGivesTheTextOfHorizonAndEndsTheConnection() = streamTest(
        endsAfter(OPEN + "event: error\ndata: Rate limit exceeded\n\n" + records(1))
    ) {
        start()
        pass(60.seconds)
        assertEquals(
            listOf(
                "0 request cursor=null id=null",
                "0 failure null NetworkException: Rate limit exceeded",
                "3000 request cursor=null id=null"
            ),
            log
        )
    }

    // Delays

    @Test
    fun testReconnectDelayGrowsToThirtySecondsAndGivesWayToALongerRetryAfter() {
        assertEquals(listOf(3, 6, 12, 24, 30, 30).map { it.seconds }, (1..6).map { reconnectDelay(it, null) })
        assertEquals(12.seconds, reconnectDelay(3, 11.seconds))
        assertEquals(13.seconds, reconnectDelay(3, 13.seconds))
        assertEquals(100.seconds, reconnectDelay(6, 100.seconds))
    }

    @Test
    fun testRecordAndCloseEventSetTheDelayBackButOpenDoesNot() = streamTest(
        endsAfter(OPEN),
        endsAfter(OPEN),
        endsAfter(OPEN + records(1)),
        endsAfter(OPEN),
        endsAfter(OPEN + "id: 2\ndata: unreadable\n\n"),
        endsAfter(OPEN),
        endsAfter(OPEN + CLOSE),
        endsAfter(OPEN)
    ) {
        start()
        pass(60.seconds)
        assertEquals(listOf(0, 3, 9, 12, 18, 21, 27, 27, 30), requestSeconds())
    }

    @Test
    fun testIdleConnectionKeepsTheDelay() = streamTest(endsAfter(OPEN), staysOpen(OPEN), endsAfter(OPEN)) {
        start()
        pass(100.seconds)
        assertEquals(listOf(0, 3, 78, 84), requestSeconds())
    }

    // Regular ends

    @Test
    fun testCloseEventConnectsAgainAtOnceWithoutAReport() = streamTest(staysOpen(OPEN + CLOSE + records(1))) {
        start()
        pass(60.seconds)
        assertEquals(listOf("0 request cursor=null id=null", "0 request cursor=null id=null"), log)
    }

    @Test
    fun testQuietConnectionIsReplacedAfterTheReconnectTimeout() = streamTest(
        connection {
            delay(5.seconds)
            writeStringUtf8(OPEN)
        }
    ) {
        // The limits of the client that HorizonServer builds: they do not apply to a stream.
        start(server {
            install(HttpTimeout) {
                connectTimeoutMillis = HttpTimeouts.CONNECT_TIMEOUT_MS
                requestTimeoutMillis = HttpTimeouts.REQUEST_TIMEOUT_MS
                socketTimeoutMillis = HttpTimeouts.SOCKET_TIMEOUT_MS
            }
        })
        pass(80.seconds - 1.milliseconds)
        assertEquals(listOf("0 request cursor=null id=null"), log)
        pass(1.milliseconds)
        assertEquals(listOf("0 request cursor=null id=null", "80000 request cursor=null id=null"), log)
    }

    @Test
    fun testStreamRequestHasNoTimeLimitButTheOneForConnecting() = runTest {
        withoutEventSource {
            val limits = CompletableDeferred<HttpTimeoutConfig?>()
            val client = HttpClient(MockEngine { request ->
                limits.complete(request.getCapabilityOrNull(HttpTimeoutCapability))
                awaitCancellation()
            }) {
                install(HttpTimeout) {
                    requestTimeoutMillis = HttpTimeouts.REQUEST_TIMEOUT_MS
                    socketTimeoutMillis = HttpTimeouts.SOCKET_TIMEOUT_MS
                }
            }
            val stream = HorizonServer(STREAM_SERVER, client, client).payments()
                .stream(SimpleRecord.serializer(), Recorder())
            try {
                val config = limits.await()
                assertEquals(HttpTimeoutConfig.INFINITE_TIMEOUT_MS, config?.requestTimeoutMillis)
                assertEquals(HttpTimeoutConfig.INFINITE_TIMEOUT_MS, config?.socketTimeoutMillis)
                assertEquals(HttpTimeouts.SSE_CONNECT_TIMEOUT_MS, config?.connectTimeoutMillis)
            } finally {
                stream.close()
            }
        }
    }

    @Test
    fun testBusyConnectionStaysOpenLongerThanTheReconnectTimeout() = streamTest(
        connection {
            for (number in 1..4) {
                delay(50.seconds)
                writeStringUtf8(records(number))
            }
        }
    ) {
        start()
        pass(270.seconds)
        assertEquals(
            listOf("0 request cursor=null id=null", "50000 r1", "100000 r2", "150000 r3", "200000 r4"),
            log
        )
    }

    // Records

    @Test
    fun testUnreadableRecordIsReportedOnceAndTheConnectionStaysOpen() = streamTest(
        staysOpen(OPEN + "id: 1\ndata: {broken\n\n" + "id: 2\ndata: {\"id\":\"r2\"}\n\n" + records(3))
    ) {
        val stream = start()
        pass(60.seconds)
        assertEquals(listOf("0 request cursor=null id=null", "0 failure null", "0 failure null", "0 r3"), logWithoutErrors())
        assertEquals("3", stream.lastPagingToken)
    }

    @Test
    fun testStreamGoesOnAfterAnUnreadableLastRecord() = streamTest(
        endsAfter(OPEN + records(1) + "id: 2\ndata: {broken\n\n" + CLOSE)
    ) {
        val stream = start()
        pass(60.seconds)
        assertEquals(
            listOf("0 request cursor=null id=null", "0 r1", "0 failure null", "0 request cursor=2 id=2"),
            logWithoutErrors()
        )
        assertEquals("2", stream.lastPagingToken)
    }

    @Test
    fun testStreamDeliversMoreRecordsThanOneConnectionHoldsWithoutGapOrRepetition() = streamTest(
        endsAfter(OPEN + records(*(1..10).toList().toIntArray()) + CLOSE),
        endsAfter(OPEN + records(*(11..20).toList().toIntArray()) + CLOSE),
        staysOpen(OPEN + records(*(21..25).toList().toIntArray()))
    ) {
        start()
        pass(60.seconds)
        assertEquals(
            listOf("0 request cursor=null id=null") + (1..10).map { "0 r$it" } +
                "0 request cursor=10 id=10" + (11..20).map { "0 r$it" } +
                "0 request cursor=20 id=20" + (21..25).map { "0 r$it" },
            log
        )
    }

    @Test
    fun testRecordWithoutAnIdSetsTheCursorOnly() = streamTest(
        endsAfter(OPEN + "data: ${recordJson(1)}\n\n" + "data: unreadable\n\n" + CLOSE)
    ) {
        val stream = start()
        pass(60.seconds)
        assertEquals(
            listOf("0 request cursor=null id=null", "0 r1", "0 failure null", "0 request cursor=1 id=null"),
            logWithoutErrors()
        )
        assertEquals(null, stream.lastPagingToken)
    }

    @Test
    fun testEmptyIdCountsAsNoId() = streamTest(endsAfter(OPEN + "id:\ndata: unreadable\n\n" + CLOSE)) {
        val stream = start(cursor = "now")
        pass(60.seconds)
        assertEquals(
            listOf("0 request cursor=now id=null", "0 failure null", "0 request cursor=now id=null"),
            logWithoutErrors()
        )
        assertEquals(null, stream.lastPagingToken)
    }

    @Test
    fun testStreamFromNowStartsAtNowUntilTheFirstRecord() = streamTest(
        endsAfter(OPEN + CLOSE),
        endsAfter(OPEN + records(7) + CLOSE)
    ) {
        start(cursor = "now")
        pass(60.seconds)
        assertEquals(
            listOf(
                "0 request cursor=now id=null",
                "0 request cursor=now id=null",
                "0 r7",
                "0 request cursor=7 id=7"
            ),
            log
        )
    }

    // The listener of the app

    @Test
    fun testExceptionOfOnEventIsReportedAndTheConnectionStaysOpen() = streamTest(staysOpen(OPEN + records(1, 2, 3, 4))) {
        afterEvent = { event ->
            when (event.id) {
                "r1" -> throw IllegalStateException("app")
                "r2" -> throw NotImplementedError("app")
                "r3" -> throw CancellationException("app")
            }
        }
        start()
        pass(60.seconds)
        assertEquals(
            listOf(
                "0 request cursor=null id=null",
                "0 r1",
                "0 failure null IllegalStateException: app",
                "0 r2",
                "0 failure null NotImplementedError: app",
                "0 r3",
                "0 failure null CancellationException: app",
                "0 r4"
            ),
            log
        )
    }

    // End of the stream

    @Test
    fun testCloseInsideOnEventEndsTheStream() = endsInsideOnEvent {}

    @Test
    fun testCloseInsideOnEventThatThrowsEndsTheStream() = endsInsideOnEvent { throw IllegalStateException("app") }

    private fun endsInsideOnEvent(afterClose: () -> Unit) = streamTest(endsAfter(OPEN + records(1, 2))) {
        val stream = start()
        afterEvent = {
            stream.close()
            afterClose()
        }
        pass(200.seconds)
        assertEquals(listOf("0 request cursor=null id=null", "0 r1"), log)
    }

    @Test
    fun testCloseInsideOnFailureOfAnAttemptEndsTheStream() = endsInsideOnFailure(refuses(HttpStatusCode.NotFound), 404)

    @Test
    fun testCloseInsideOnFailureOfARecordEndsTheStream() =
        endsInsideOnFailure(staysOpen(OPEN + "id: 1\ndata: unreadable\n\n" + records(2)), null)

    private fun endsInsideOnFailure(answer: StreamAnswer, responseCode: Int?) = streamTest(answer) {
        val stream = start()
        afterFailure = { stream.close() }
        pass(200.seconds)
        assertEquals(listOf("0 request cursor=null id=null", "0 failure $responseCode"), logWithoutErrors())
    }

    @Test
    fun testRecordThatIsReadWhileTheStreamClosesIsNeitherDeliveredNorCounted() = streamTest(
        staysOpen(OPEN + records(1, 2))
    ) {
        lateinit var stream: SSEStream<SimpleRecord>
        val records = SimpleRecord.serializer()
        stream = start(serializer = object : KSerializer<SimpleRecord> by records {
            override fun deserialize(decoder: Decoder): SimpleRecord =
                records.deserialize(decoder).also { if (it.id == "r2") stream.close() }
        })
        pass(200.seconds)
        assertEquals(listOf("0 request cursor=null id=null", "0 r1"), log)
        assertEquals("1", stream.lastPagingToken)
    }

    @Test
    fun testCloseEndsAnOpenConnection() = endsWhileOpen { stream, _ -> stream.close() }

    @Test
    fun testClosedServerEndsAnOpenConnection() = endsWhileOpen { _, server -> server.close() }

    private fun endsWhileOpen(end: (SSEStream<SimpleRecord>, HorizonServer) -> Unit) = CompletableDeferred<Boolean>().let { bodyClosed ->
        streamTest(
            connection {
                writeStringUtf8(OPEN + records(1))
                delay(10.seconds)
                bodyClosed.complete(isClosedForWrite)
                runCatching { writeStringUtf8(records(2)) }
            }
        ) {
            val server = server()
            val stream = start(server)
            pass(5.seconds)
            end(stream, server)
            pass(200.seconds)
            assertEquals(listOf("0 request cursor=null id=null", "0 r1"), log)
            assertTrue(bodyClosed.await(), "The connection is closed")
        }
    }

    @Test
    fun testCloseEndsAConnectionThatIsNotAnsweredYet() = endsWhileConnecting { stream, _ -> stream.close() }

    @Test
    fun testClosedServerEndsAConnectionThatIsNotAnsweredYet() = endsWhileConnecting { _, server -> server.close() }

    private fun endsWhileConnecting(end: (SSEStream<SimpleRecord>, HorizonServer) -> Unit) = streamTest(
        {
            delay(10.seconds)
            respond(records(1))
        }
    ) {
        val server = server()
        val stream = start(server)
        pass(5.seconds)
        end(stream, server)
        pass(200.seconds)
        assertEquals(listOf("0 request cursor=null id=null"), log)
    }

    @Test
    fun testCloseEndsTheWaitForTheNextAttempt() = endsWhileWaiting { stream, _ -> stream.close() }

    @Test
    fun testClosedServerEndsTheWaitForTheNextAttempt() = endsWhileWaiting { _, server -> server.close() }

    private fun endsWhileWaiting(end: (SSEStream<SimpleRecord>, HorizonServer) -> Unit) = streamTest(
        refuses(HttpStatusCode.NotFound)
    ) {
        val server = server()
        val stream = start(server)
        pass(1.seconds)
        val beforeTheEnd = listOf("0 request cursor=null id=null", "0 failure 404 HttpResponseException: HTTP 404: refused")
        assertEquals(beforeTheEnd, log)
        end(stream, server)
        pass(2.seconds)
        assertEquals(beforeTheEnd, log, "At the end of the wait")
        pass(200.seconds)
        assertEquals(beforeTheEnd, log)
    }

    @Test
    fun testCloseLeavesTheClientOpen() = streamTest(staysOpen(OPEN), { respond("answer") }) {
        val server = server()
        val stream = start(server)
        pass()
        stream.close()
        pass()
        assertEquals(HttpStatusCode.OK, server.httpClient.get(STREAM_SERVER).status)
    }

    // The public way, in real time

    @Test
    fun testStreamThroughHorizonServerSendsTheIdentificationOfItsClient() = runTest {
        withoutEventSource {
            for (identification in listOf(mapOf("X-Client-Name" to "my-app", "X-Client-Version" to "1.0"), emptyMap())) {
                val requests = mutableListOf<HttpRequestData>()
                val client = HttpClient(MockEngine {
                    requests.add(it)
                    respond(ByteChannel(autoFlush = true).apply { writeStringUtf8(OPEN + records(1, 2)) })
                }) {
                    install(HttpTimeout)
                    install(DefaultRequest) { identification.forEach { (name, value) -> header(name, value) } }
                }
                val listener = Recorder(expectedRecords = 2)
                val stream = HorizonServer(STREAM_SERVER, client, client).payments()
                    .stream(SimpleRecord.serializer(), listener)
                try {
                    listener.complete.await()
                    assertEquals(listOf("r1", "r2"), listener.received)
                    val headers = requests.single().headers
                    assertEquals("text/event-stream", headers[HttpHeaders.Accept])
                    assertEquals(
                        identification,
                        headers.names().filter { it.startsWith("X-Client") }.associateWith { headers[it] }
                    )
                } finally {
                    stream.close()
                }
            }
        }
    }

    /** Collects what a stream delivers; [complete] ends when [expectedRecords] have arrived. */
    private class Recorder(private val expectedRecords: Int = 0) : EventListener<SimpleRecord> {
        val received = mutableListOf<String>()
        val complete = CompletableDeferred<Unit>()

        override fun onEvent(event: SimpleRecord) {
            received.add(event.id)
            if (received.size == expectedRecords) complete.complete(Unit)
        }

        override fun onFailure(error: Throwable?, responseCode: Int?) {
            complete.completeExceptionally(AssertionError("Unexpected failure: $error"))
        }
    }

    /** The virtual times of the requests, in seconds. */
    private fun StreamFixture.requestSeconds() =
        log.filter { " request " in it }.map { it.substringBefore(' ').toInt() / 1000 }

    /** The log without the exceptions, whose texts belong to the JSON library. */
    private fun StreamFixture.logWithoutErrors() =
        log.map { if (" failure " in it) it.split(' ').take(3).joinToString(" ") else it }
}
