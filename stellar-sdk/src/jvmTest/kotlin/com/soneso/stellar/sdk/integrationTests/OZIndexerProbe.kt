package com.soneso.stellar.sdk.integrationTests

import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assumptions.assumeTrue

internal class IndexerProbeDeadline : Exception()

internal fun classifyIndexerProbeOutcome(outcome: Result<Int>): String? = when (val error = outcome.exceptionOrNull()) {
    null -> null
    is IndexerProbeDeadline -> "no response headers after 5 s"
    is ConnectException, is UnknownHostException, is NoRouteToHostException, is SocketTimeoutException -> error.toString()
    else -> throw error
}

internal actual suspend fun assumeIndexerReachable(url: String) {
    withContext(Dispatchers.IO) {
        val uri = URI.create(url)
        val outcome = withTimeoutOrNull(5_000) {
            runInterruptible(Dispatchers.IO) {
                runCatching {
                    val connection = uri.toURL().openConnection() as HttpURLConnection
                    try {
                        connection.instanceFollowRedirects = false
                        connection.connectTimeout = 5_000
                        connection.readTimeout = 5_000
                        connection.responseCode // Headers suffice; never consume the response body.
                    } finally {
                        connection.disconnect()
                    }
                }
            }
        } ?: Result.failure(IndexerProbeDeadline())
        val cause = classifyIndexerProbeOutcome(outcome)
        assumeTrue(cause == null, "Mercury testnet indexer unreachable (${uri.host}: $cause); live indexer test skipped")
    }
}
