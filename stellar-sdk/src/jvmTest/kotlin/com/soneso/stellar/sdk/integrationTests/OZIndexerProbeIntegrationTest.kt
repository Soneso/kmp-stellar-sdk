package com.soneso.stellar.sdk.integrationTests

import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

class OZIndexerProbeIntegrationTest {
    @Test
    fun errorStatusIsReachable() {
        assertNull(classifyIndexerProbeOutcome(Result.success(500)))
    }

    @Test
    fun connectionFailuresAreUnreachable() {
        for (error in listOf(ConnectException(), UnknownHostException(), NoRouteToHostException(), SocketTimeoutException())) {
            assertEquals(error.toString(), classifyIndexerProbeOutcome(Result.failure(error)))
        }
    }

    @Test
    fun probeDeadlineIsUnreachable() {
        assertEquals("no response headers after 5 s", classifyIndexerProbeOutcome(Result.failure(IndexerProbeDeadline())))
    }

    @Test
    fun otherFailuresAreRethrownUnchanged() {
        for (error in listOf(SSLHandshakeException("TLS failure"), IllegalStateException("unexpected"))) {
            assertSame(error, assertFailsWith<Exception> { classifyIndexerProbeOutcome(Result.failure(error)) })
        }
    }
}
