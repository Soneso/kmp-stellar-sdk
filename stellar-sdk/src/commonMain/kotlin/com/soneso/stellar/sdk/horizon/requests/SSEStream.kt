package com.soneso.stellar.sdk.horizon.requests

import com.soneso.stellar.sdk.HttpTimeouts
import com.soneso.stellar.sdk.horizon.exceptions.ConnectionErrorException
import com.soneso.stellar.sdk.horizon.exceptions.NetworkException
import com.soneso.stellar.sdk.horizon.responses.Pageable
import com.soneso.stellar.sdk.horizon.responses.Response
import com.soneso.stellar.sdk.isFatalPlatformError
import io.ktor.client.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Manages a Server-Sent Events (SSE) stream from a Horizon API endpoint.
 *
 * The stream runs until [close] is called and reconnects by itself:
 * - Horizon ends every connection after a number of records or about 55 seconds. The stream then
 *   connects again at once and goes on after the last received record.
 * - A connection that fails is reported once to [EventListener.onFailure]. The next attempt follows
 *   after 3, 6, 12, 24 and then every 30 seconds, or, outside the browser, after the `Retry-After`
 *   of the server when that is longer. A received record sets the delay back to 3 seconds.
 *
 * An app that wants a new stream, for example with another cursor, closes the old one first: a
 * stream that is not closed keeps delivering events beside the new one.
 *
 * Close the streams before the [com.soneso.stellar.sdk.horizon.HorizonServer] or the HTTP client
 * they were created from. A stream whose client is closed ends without a report, but a stream in
 * the browser does not use that client and goes on.
 *
 * @param T The type of response objects expected from the stream
 * @property reconnectTimeout The time a connection may stay without data before it is replaced, and
 *   the time the server has to answer a request (default: 75 seconds, above the 55 seconds after
 *   which Horizon ends a connection)
 */
class SSEStream<T : Response> internal constructor(
    private val httpClient: HttpClient,
    private val requestBuilder: RequestBuilder,
    private val serializer: KSerializer<T>,
    private val listener: EventListener<T>,
    val reconnectTimeout: Duration = DEFAULT_RECONNECT_TIMEOUT,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    @Volatile
    private var lastEventIdValue: String? = null

    /** Failed attempts since the last received record or regular close by the server. */
    private var failedAttempts = 0

    private val scope = CoroutineScope(dispatcher + SupervisorJob())

    /**
     * Returns the paging token (cursor) of the last received record.
     * This can be used to resume streaming from a specific point.
     *
     * A record that could not be read and was reported to [EventListener.onFailure] counts as
     * received: a stream that starts from this token does not deliver it again.
     *
     * @return The last event ID (paging token), or null if no record with an ID has been received
     */
    val lastPagingToken: String?
        get() = lastEventIdValue

    init {
        scope.launch { keepConnected() }
    }

    /** Runs one attempt after the other until the stream is closed. */
    private suspend fun keepConnected() {
        while (true) {
            val failure = runAttempt() ?: continue
            failedAttempts++
            val refusal = failure as? HttpResponseException
            reportFailure(failure, refusal?.status?.value)
            delay(reconnectDelay(failedAttempts, refusal?.retryAfter))
        }
    }

    /**
     * Runs one connection and delivers its records.
     *
     * @return The failure that ended the connection, or null after a regular end
     */
    private suspend fun runAttempt(): Throwable? {
        var failure: Throwable? = null
        connectionRecords()
            // Holds failures of the connection only: an exception that leaves deliver() passes through.
            .catch { error ->
                val clientClosed = error is CancellationException && !httpClient.isActive
                if (clientClosed || isFatalPlatformError(error)) throw error
                failure = error
            }
            .collect { record -> deliver(record) }
        return failure
    }

    /**
     * The records of one new connection. The flow completes when the connection ends regularly, by
     * the `close` event of the server or after [reconnectTimeout] without an event, and throws when
     * the connection fails.
     */
    private fun connectionRecords(): Flow<ServerSentEvent> = flow {
        coroutineScope {
            val connection = openSseConnection(
                scope = this,
                httpClient = httpClient,
                url = requestBuilder.buildUrl(),
                lastEventId = lastEventIdValue,
                responseTimeout = reconnectTimeout
            )
            while (true) {
                val event = withTimeoutOrNull(reconnectTimeout) { connection.nextEvent() } ?: break
                when (event.type) {
                    OPEN_EVENT -> continue
                    CLOSE_EVENT -> {
                        failedAttempts = 0
                        break
                    }
                    ERROR_EVENT -> throw NetworkException(message = event.data)
                    else -> emit(event)
                }
            }
            coroutineContext.cancelChildren()
        }
    }

    /**
     * Counts [event] as received and hands its record to the listener. A record that cannot be read
     * and an exception of [EventListener.onEvent] go to [EventListener.onFailure].
     */
    private suspend fun deliver(event: ServerSentEvent) {
        // Control messages that arrive without their event name.
        if (event.data == "\"hello\"" || event.data == "\"byebye\"") {
            return
        }

        val decoded = runCatching { deserializeJson(event.data, serializer) }
            .onFailure { if (isFatalPlatformError(it)) throw it }

        // A record that a closed stream does not deliver does not count as received.
        currentCoroutineContext().ensureActive()
        failedAttempts = 0
        event.id?.let { lastEventIdValue = it }

        try {
            // The cursor of the URL serves the browser, which cannot send the Last-Event-ID header.
            event.id?.let { requestBuilder.cursor(it) }
            val record = decoded.getOrThrow()
            if (record is Pageable) {
                requestBuilder.cursor(record.pagingToken)
            }
            listener.onEvent(record)
        } catch (e: Throwable) {
            // A CancellationException here comes from the code of the app and does not cancel the stream.
            if (isFatalPlatformError(e)) throw e
            reportFailure(e, null)
        }
    }

    /** Hands [error] to the listener unless the stream has been closed. */
    private suspend fun reportFailure(error: Throwable, responseCode: Int?) {
        currentCoroutineContext().ensureActive()
        listener.onFailure(error, responseCode)
    }

    /**
     * Closes the SSE stream: its connection is closed, and no event or failure is delivered and no
     * request is sent afterwards. A listener call that is running on another thread completes.
     * The HTTP client stays open. After calling this method, the stream cannot be restarted.
     */
    fun close() {
        scope.cancel()
    }

    companion object {
        /**
         * Default time a connection may stay without data before it is replaced (75 seconds).
         */
        val DEFAULT_RECONNECT_TIMEOUT: Duration = 75.seconds

        /**
         * Creates and starts a new SSE stream.
         *
         * @param T The type of response objects expected from the stream
         * @param httpClient The HTTP client to use for the connection
         * @param requestBuilder The request builder containing URL and parameters
         * @param serializer The serializer for deserializing event data
         * @param listener The event listener for callbacks
         * @param reconnectTimeout The time a connection may stay without data before it is replaced
         * @return A new SSEStream instance
         */
        fun <T : Response> create(
            httpClient: HttpClient,
            requestBuilder: RequestBuilder,
            serializer: KSerializer<T>,
            listener: EventListener<T>,
            reconnectTimeout: Duration = DEFAULT_RECONNECT_TIMEOUT
        ): SSEStream<T> {
            return SSEStream(httpClient, requestBuilder, serializer, listener, reconnectTimeout)
        }
    }
}

/** Name of the event Horizon sends when a connection opens. */
internal const val OPEN_EVENT = "open"

/** Name of the event Horizon sends before it ends a connection regularly. */
internal const val CLOSE_EVENT = "close"

/** Name of the event with which Horizon stops an open connection; its data is plain text. */
internal const val ERROR_EVENT = "error"

/** Delays in seconds before the attempts that follow failed ones; the last one repeats. */
private val RECONNECT_DELAYS_SECONDS = listOf(3, 6, 12, 24, 30)

/**
 * Returns the delay before the next attempt after [failedAttempts] failed ones in a row, one or
 * more. [retryAfter] is the delay the server asked for, if any, and counts when it is longer.
 */
internal fun reconnectDelay(failedAttempts: Int, retryAfter: Duration?): Duration {
    val delay = RECONNECT_DELAYS_SECONDS.getOrElse(failedAttempts - 1) { RECONNECT_DELAYS_SECONDS.last() }.seconds
    return maxOf(delay, retryAfter ?: Duration.ZERO)
}

/**
 * One complete event of an SSE connection.
 *
 * @property type The event name, or null for an event without one
 * @property id The last event ID the server has sent on this connection, or null if there is none
 * @property data The data lines of the event, joined by line breaks
 */
internal class ServerSentEvent(val type: String?, val id: String?, val data: String)

/** An SSE connection the server has accepted. */
internal interface SseConnection {
    /**
     * Suspends until the next event is complete and returns it. Throws the cause when the
     * connection breaks and [ConnectionErrorException] when it ends.
     */
    suspend fun nextEvent(): ServerSentEvent
}

/**
 * Opens an SSE connection to [url] that lives until [scope] completes or its children are
 * cancelled. Suspends until the server has accepted the request.
 *
 * @throws HttpResponseException If the server answers with a status outside 200 to 299
 * @throws ConnectionErrorException If the server does not answer within [responseTimeout]
 */
internal expect suspend fun openSseConnection(
    scope: CoroutineScope,
    httpClient: HttpClient,
    url: Url,
    lastEventId: String?,
    responseTimeout: Duration
): SseConnection

/**
 * Opens an SSE connection through [httpClient], as [openSseConnection] describes. When the client
 * is closed, [scope] is cancelled.
 *
 * The client identification headers `X-Client-Name` and `X-Client-Version` come from the
 * client's `DefaultRequest` configuration, as for every other Horizon request.
 */
internal suspend fun openKtorSseConnection(
    scope: CoroutineScope,
    httpClient: HttpClient,
    url: Url,
    lastEventId: String?,
    responseTimeout: Duration
): SseConnection {
    val clientClosed = httpClient.coroutineContext.job.invokeOnCompletion {
        scope.cancel("The HTTP client of the stream is closed")
    }
    scope.coroutineContext.job.invokeOnCompletion { clientClosed.dispose() }

    val answer = CompletableDeferred<HttpResponse>()
    scope.launch {
        try {
            httpClient.prepareGet(url) { configureSseRequest(lastEventId) }.execute { response ->
                answer.complete(response)
                // The response can be read until this block ends.
                awaitCancellation()
            }
        } catch (e: Throwable) {
            answer.completeExceptionally(e)
        }
    }

    val response = answer.awaitAnswer(responseTimeout)
    if (!response.status.isSuccess()) {
        val body = withTimeoutOrNull(responseTimeout) {
            try {
                response.bodyAsText()
            } catch (e: Throwable) {
                if (isFatalPlatformError(e)) throw e
                // The status is reported without the body, unless this coroutine itself is cancelled.
                currentCoroutineContext().ensureActive()
                null
            }
        }
        val retryAfter = response.headers[HttpHeaders.RetryAfter]?.toLongOrNull()?.seconds
        throw HttpResponseException(response.status, body.orEmpty(), retryAfter)
    }
    // bodyAsChannel() copies the body in a coroutine of the client, and the job of a closed client
    // does not complete while one of its coroutines runs.
    @OptIn(InternalAPI::class)
    return SseChannelReader(response.rawContent)
}

/** Sets the headers of a stream request and takes the limits off that would end a quiet connection. */
private fun HttpRequestBuilder.configureSseRequest(lastEventId: String?) {
    headers {
        append(HttpHeaders.Accept, "text/event-stream")
        append(HttpHeaders.CacheControl, "no-cache")
        if (lastEventId != null) {
            append("Last-Event-ID", lastEventId)
        }
    }
    timeout {
        // Null means the timeout the client is configured with.
        requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
        connectTimeoutMillis = HttpTimeouts.SSE_CONNECT_TIMEOUT_MS
        socketTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
    }
    // The stream reports and repeats a failed attempt itself, and it needs the refused response.
    retry { noRetry() }
    expectSuccess = false
}

/**
 * Waits for the answer of the server to a stream request.
 *
 * @throws ConnectionErrorException If it does not arrive within [timeout]
 */
internal suspend fun <T : Any> Deferred<T>.awaitAnswer(timeout: Duration): T =
    withTimeoutOrNull(timeout) { await() }
        ?: throw ConnectionErrorException(message = "No response to the stream request within $timeout")

/** Reads the events of an SSE response body from [channel]. */
internal class SseChannelReader(private val channel: ByteReadChannel) : SseConnection {
    private var lastEventId: String? = null

    override suspend fun nextEvent(): ServerSentEvent {
        // Reading buffered lines does not suspend, so a long body would neither notice a
        // cancellation nor let other coroutines run on a single-threaded platform.
        yield()

        var type: String? = null
        val data = StringBuilder()
        while (true) {
            // A broken channel can end like a complete one and tells its cause only here.
            val line = channel.readUTF8Line() ?: throw channel.closedCause
                ?: ConnectionErrorException(message = "The connection ended without a close event")
            when {
                line.isEmpty() -> {
                    if (data.isNotEmpty()) {
                        return ServerSentEvent(type, lastEventId, data.toString().trimEnd())
                    }
                    type = null
                }
                line.startsWith("id:") -> lastEventId = line.removePrefix("id:").trim().ifEmpty { null }
                line.startsWith("event:") -> type = line.removePrefix("event:").trim()
                line.startsWith("data:") -> {
                    if (data.isNotEmpty()) {
                        data.append('\n')
                    }
                    data.append(line.removePrefix("data:").trimStart())
                }
                // Comments and the retry field have no effect: the stream has delays of its own.
            }
        }
    }
}

/**
 * Decodes the data of an SSE event with [serializer]. Unknown keys are ignored, the input is
 * read leniently, and a null for a non-nullable property or an unknown enum value takes the
 * property's default where one is declared.
 */
internal fun <T> deserializeJson(json: String, serializer: KSerializer<T>): T {
    val jsonConfig = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        encodeDefaults = true
    }
    return jsonConfig.decodeFromString(serializer, json)
}

/**
 * Reports an SSE response whose status is outside 200 to 299, with the response [body].
 *
 * @property retryAfter The delay the server asked for with a `Retry-After` in seconds
 */
private class HttpResponseException(
    val status: HttpStatusCode,
    body: String,
    val retryAfter: Duration?
) : Exception("HTTP ${status.value}: $body")
