package com.soneso.stellar.sdk.horizon.requests

import io.ktor.client.*
import io.ktor.http.*
import kotlinx.coroutines.CoroutineScope
import kotlin.time.Duration

/** Native (iOS and macOS) implementation: every stream reads its events through the HTTP client. */
internal actual suspend fun openSseConnection(
    scope: CoroutineScope,
    httpClient: HttpClient,
    url: Url,
    lastEventId: String?,
    responseTimeout: Duration
): SseConnection = openKtorSseConnection(scope, httpClient, url, lastEventId, responseTimeout)
