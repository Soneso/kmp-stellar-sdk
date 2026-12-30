// Copyright 2026 Soneso. All rights reserved.
// Use of this source code is governed by a license that can be
// found in the LICENSE file.

package com.soneso.stellar.sdk.unitTests.sep.common

import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.horizon.HorizonServer
import com.soneso.stellar.sdk.horizon.exceptions.ConnectionErrorException
import com.soneso.stellar.sdk.sep.common.convertConnectionError
import com.soneso.stellar.sdk.sep.common.useHttpClient
import com.soneso.stellar.sdk.sep.sep01.StellarToml
import com.soneso.stellar.sdk.sep.sep02.FederationService
import com.soneso.stellar.sdk.sep.sep06.Sep06Service
import com.soneso.stellar.sdk.sep.sep08.Sep08Service
import com.soneso.stellar.sdk.sep.sep12.GetCustomerInfoRequest
import com.soneso.stellar.sdk.sep.sep12.KYCService
import com.soneso.stellar.sdk.sep.sep24.Sep24Service
import com.soneso.stellar.sdk.sep.sep30.Sep30Service
import com.soneso.stellar.sdk.sep.sep31.Sep31Service
import com.soneso.stellar.sdk.sep.sep38.QuoteService
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondOk
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Unit tests for [useHttpClient] and [convertConnectionError], and for the requests that use them.
 */
class HttpClientsTest {

    private val serviceUrl = "https://anchor.example.com"
    private val jwt = "test-jwt"

    /** A loopback address without a server. Fetch opens connections to port 2, but blocks port 1. */
    private val closedPortUrl = "http://127.0.0.1:2"

    private fun okClient() = HttpClient(MockEngine { respondOk("answer") })

    /** A client that reports a failed connection the way the Kotlin/JS HTTP engine does. */
    private fun unreachableClient() = HttpClient(MockEngine { throw Error("Fail to fetch") }) {
        install(ContentNegotiation) { json() }
    }

    private suspend fun assertConnectionError(request: suspend (HttpClient) -> Unit) {
        val exception = unreachableClient().use { client ->
            assertFailsWith<ConnectionErrorException> { request(client) }
        }
        assertEquals("Fail to fetch", assertIs<Error>(exception.cause).message)
    }

    /**
     * Asserts that [request], sent to [closedPortUrl] by a client of the SDK, fails with the
     * [IOException] of the platform's HTTP engine or, on Kotlin/JS, a [ConnectionErrorException].
     */
    private suspend fun assertOwnClientConnectionError(request: suspend () -> Unit) {
        val exception = assertFailsWith<Exception> { request() }
        assertTrue(exception is IOException || exception is ConnectionErrorException, "$exception")
    }

    private fun sep08Service(horizonClient: HttpClient, httpClient: HttpClient?) = Sep08Service(
        tomlData = StellarToml.parse(""),
        regulatedAssets = emptyList(),
        network = Network.TESTNET,
        horizonServer = HorizonServer("https://horizon.example.com", horizonClient, horizonClient),
        httpClient = httpClient
    )

    // ==================== useHttpClient ====================

    @Test
    fun useHttpClient_appClient_staysOpenAfterSuccess() = runTest {
        okClient().use { appClient ->
            val answer = useHttpClient(appClient, { error("createClient must not be called") }) { client ->
                assertSame(appClient, client)
                client.get(serviceUrl).bodyAsText()
            }

            assertEquals("answer", answer)
            assertTrue(appClient.isActive)
        }
    }

    @Test
    fun useHttpClient_appClient_staysOpenAfterFailure() = runTest {
        okClient().use { appClient ->
            val failure = assertFailsWith<IllegalStateException> {
                useHttpClient(appClient, { error("createClient must not be called") }) { error("failed") }
            }

            assertEquals("failed", failure.message)
            assertTrue(appClient.isActive)
        }
    }

    @Test
    fun useHttpClient_ownClient_isClosedAfterSuccess() = runTest {
        val ownClient = okClient()

        val answer = useHttpClient(null, { ownClient }) { client ->
            assertSame(ownClient, client)
            client.get(serviceUrl).bodyAsText()
        }

        assertEquals("answer", answer)
        assertFalse(ownClient.isActive)
    }

    @Test
    fun useHttpClient_ownClient_isClosedAfterFailure() = runTest {
        val ownClient = okClient()

        val failure = assertFailsWith<IllegalStateException> {
            useHttpClient(null, { ownClient }) { error("failed") }
        }

        assertEquals("failed", failure.message)
        assertFalse(ownClient.isActive)
    }

    @Test
    fun useHttpClient_ownClient_isClosedAfterCancellation() = runTest {
        val ownClient = okClient()
        var failure: Throwable? = null

        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            failure = runCatching { useHttpClient(null, { ownClient }) { awaitCancellation() } }.exceptionOrNull()
        }
        assertTrue(ownClient.isActive)
        job.cancel(CancellationException("cancelled"))
        job.join()

        assertEquals("cancelled", assertIs<CancellationException>(failure).message)
        assertFalse(ownClient.isActive)
    }

    // ==================== convertConnectionError ====================

    @Test
    fun convertConnectionError_error_becomesCauseOfConnectionErrorException() {
        val error = Error("Fail to fetch")

        val exception = assertFailsWith<ConnectionErrorException> {
            convertConnectionError { throw error }
        }

        assertSame(error, exception.cause)
    }

    @Test
    fun convertConnectionError_otherThrowables_areRethrownUnchanged() {
        listOf(
            IllegalStateException("failed"),
            CancellationException("cancelled"),
            AssertionError("wrong")
        ).forEach { throwable ->
            assertSame(throwable, assertFailsWith<Throwable> { convertConnectionError { throw throwable } })
        }
    }

    // ==================== Requests over a failed connection ====================

    @Test
    fun stellarTomlFromDomain_failedConnection_throwsConnectionErrorException() = runTest {
        assertConnectionError { client -> StellarToml.fromDomain("example.com", client) }
    }

    @Test
    fun stellarTomlCurrencyFromUrl_failedConnection_throwsConnectionErrorException() = runTest {
        assertConnectionError { client -> StellarToml.currencyFromUrl("$serviceUrl/USDC.toml", client) }
    }

    @Test
    fun federationService_failedConnection_throwsConnectionErrorException() = runTest {
        assertConnectionError { client ->
            FederationService(serviceUrl, client).resolveStellarAddress("bob*example.com")
        }
    }

    @Test
    fun sep06Service_failedConnection_throwsConnectionErrorException() = runTest {
        assertConnectionError { client -> Sep06Service.fromUrl(serviceUrl, client).info() }
    }

    @Test
    fun sep08Service_failedConnection_throwsConnectionErrorException() = runTest {
        assertConnectionError { client ->
            sep08Service(client, client).postTransaction(tx = "AAAA", approvalServer = "$serviceUrl/approve")
        }
    }

    @Test
    fun kycService_failedConnection_throwsConnectionErrorException() = runTest {
        assertConnectionError { client ->
            KYCService(serviceUrl, client).getCustomerInfo(GetCustomerInfoRequest(jwt))
        }
    }

    @Test
    fun sep24Service_failedConnection_throwsConnectionErrorException() = runTest {
        assertConnectionError { client -> Sep24Service(serviceUrl, client).info() }
    }

    @Test
    fun sep30Service_failedConnection_throwsConnectionErrorException() = runTest {
        assertConnectionError { client -> Sep30Service(serviceUrl, client).accounts(jwt) }
    }

    @Test
    fun sep31Service_failedConnection_throwsConnectionErrorException() = runTest {
        assertConnectionError { client -> Sep31Service(serviceUrl, client).info(jwt) }
    }

    @Test
    fun quoteService_failedConnection_throwsConnectionErrorException() = runTest {
        assertConnectionError { client -> QuoteService(serviceUrl, client).info() }
    }

    // ==================== Requests over a failed connection, without a client of the app ====================

    @Test
    fun federationService_ownClientFailedConnection_throwsException() = runTest {
        assertOwnClientConnectionError { FederationService(closedPortUrl).resolveStellarAddress("bob*example.com") }
    }

    @Test
    fun sep06Service_ownClientFailedConnection_throwsException() = runTest {
        assertOwnClientConnectionError { Sep06Service.fromUrl(closedPortUrl).info() }
    }

    @Test
    fun sep08Service_ownClientFailedConnection_throwsException() = runTest {
        okClient().use { horizonClient ->
            assertOwnClientConnectionError {
                sep08Service(horizonClient, httpClient = null).postTransaction(tx = "AAAA", approvalServer = closedPortUrl)
            }
        }
    }

    @Test
    fun kycService_ownClientFailedConnection_throwsException() = runTest {
        assertOwnClientConnectionError { KYCService(closedPortUrl).getCustomerInfo(GetCustomerInfoRequest(jwt)) }
    }

    @Test
    fun sep24Service_ownClientFailedConnection_throwsException() = runTest {
        assertOwnClientConnectionError { Sep24Service(closedPortUrl).info() }
    }

    @Test
    fun sep30Service_ownClientFailedConnection_throwsException() = runTest {
        assertOwnClientConnectionError { Sep30Service(closedPortUrl).accounts(jwt) }
    }

    @Test
    fun sep31Service_ownClientFailedConnection_throwsException() = runTest {
        assertOwnClientConnectionError { Sep31Service(closedPortUrl).info(jwt) }
    }

    @Test
    fun quoteService_ownClientFailedConnection_throwsException() = runTest {
        assertOwnClientConnectionError { QuoteService(closedPortUrl).info() }
    }
}
