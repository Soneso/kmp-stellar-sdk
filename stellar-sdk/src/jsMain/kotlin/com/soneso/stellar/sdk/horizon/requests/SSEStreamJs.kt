package com.soneso.stellar.sdk.horizon.requests

import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.horizon.exceptions.ConnectionErrorException
import io.ktor.client.*
import io.ktor.http.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.job
import org.w3c.dom.events.Event
import kotlin.time.Duration

/**
 * JS implementation: the browser's `EventSource` where it exists, and the HTTP client where it
 * does not, as on Node.
 */
internal actual suspend fun openSseConnection(
    scope: CoroutineScope,
    httpClient: HttpClient,
    url: Url,
    lastEventId: String?,
    responseTimeout: Duration
): SseConnection {
    if (js("typeof EventSource === 'undefined'") as Boolean) {
        return openKtorSseConnection(scope, httpClient, url, lastEventId, responseTimeout)
    }
    val connection = EventSourceConnection(EventSource(addClientIdentification(url)))
    scope.coroutineContext.job.invokeOnCompletion { connection.close() }
    connection.answer.awaitAnswer(responseTimeout)
    return connection
}

/**
 * The events of the browser's [source].
 *
 * The signal that ends the connection closes [source] in the same callback, because the browser
 * would otherwise connect again by itself.
 */
private class EventSourceConnection(private val source: EventSource) : SseConnection {
    /** Completes when the server has accepted the request. */
    val answer = CompletableDeferred<Unit>()

    private val events = Channel<ServerSentEvent>(Channel.UNLIMITED)

    init {
        // The browser calls onopen for the connection and again for Horizon's event of that name.
        source.onopen = { event ->
            answer.complete(Unit)
            forward(OPEN_EVENT, event)
        }
        source.onmessage = { event -> forward(null, event) }
        source.unsafeCast<NamedEventTarget>().addEventListener(CLOSE_EVENT) { event ->
            close()
            forward(CLOSE_EVENT, event)
        }
        // The browser calls onerror for a failed connection and for Horizon's event of that name.
        source.onerror = { event ->
            close()
            if (!forward(ERROR_EVENT, event)) {
                val failure = ConnectionErrorException(message = "The EventSource of the browser reported a connection error")
                answer.completeExceptionally(failure)
                events.close(failure)
            }
        }
    }

    /** Queues [event] when the server sent it. Returns false for an event of the browser, which has no data. */
    private fun forward(type: String?, event: Event): Boolean {
        val message = event.unsafeCast<MessageEventData>()
        val data = message.data as? String ?: return false
        events.trySend(ServerSentEvent(type, message.lastEventId?.takeIf { it.isNotEmpty() }, data))
        return true
    }

    override suspend fun nextEvent(): ServerSentEvent = events.receive()

    fun close() {
        source.close()
    }
}

/** Listener registration of the browser's `EventTarget`, for events that have no handler property. */
private external interface NamedEventTarget {
    fun addEventListener(type: String, listener: (Event) -> Unit)
}

/**
 * Returns [url] with the client identification as the query parameters `X-Client-Name` and
 * `X-Client-Version`. The browser `EventSource` API cannot set request headers, and Horizon
 * reads both values from the query string when the headers are absent.
 */
internal fun addClientIdentification(url: Url): String {
    return URLBuilder(url).apply {
        parameters.append("X-Client-Name", Util.CLIENT_NAME)
        parameters.append("X-Client-Version", Util.getSdkVersion())
    }.buildString()
}

/**
 * External declaration for browser EventSource API.
 */
external class EventSource(url: String, eventSourceInitDict: EventSourceInit = definedExternally) {
    val url: String
    val readyState: Short
    val withCredentials: Boolean

    var onopen: ((Event) -> Unit)?
    var onmessage: ((Event) -> Unit)?
    var onerror: ((Event) -> Unit)?

    fun close()

    companion object {
        val CONNECTING: Short
        val OPEN: Short
        val CLOSED: Short
    }
}

external interface EventSourceInit {
    var withCredentials: Boolean?
}

/**
 * External declaration for MessageEvent data structure.
 */
external interface MessageEventData {
    val data: Any?
    val origin: String?
    val lastEventId: String?
    val source: Any?
    val ports: Array<Any>?
}
