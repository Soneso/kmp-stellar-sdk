package com.soneso.stellar.sdk.horizon.requests

/**
 * Listener interface for Server-Sent Events (SSE) streams.
 * Implement this interface to handle events and failures from streaming endpoints.
 *
 * @param T The type of event objects that will be received
 */
interface EventListener<T> {
    /**
     * Called when a new event is received from the stream.
     *
     * @param event The deserialized event object
     */
    fun onEvent(event: T)

    /**
     * Called when a connection of the stream fails, when a record cannot be read and when
     * [onEvent] throws.
     *
     * The stream goes on by itself, so no action is needed. Each failed connection is reported
     * once, before the wait for the next attempt that [SSEStream] describes. An app that wants a
     * new stream closes the old one first.
     *
     * An exception thrown here is not caught by the SDK and ends the stream.
     *
     * @param error The exception that caused the failure, if available
     * @param responseCode The HTTP status code when the server refused the request, or null for
     *   every other failure. In the browser it is always null, because the browser does not tell it.
     */
    fun onFailure(error: Throwable?, responseCode: Int?)
}
