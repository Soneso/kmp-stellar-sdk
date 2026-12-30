// Copyright 2025 Soneso. All rights reserved.
// Use of this source code is governed by a license that can be
// found in the LICENSE file.

package com.soneso.stellar.sdk.unitTests.sep.sep10

import com.soneso.stellar.sdk.sep.sep10.*
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.horizon.exceptions.ConnectionErrorException
import com.soneso.stellar.sdk.sep.sep10.exceptions.ChallengeRequestException
import com.soneso.stellar.sdk.sep.sep10.exceptions.GenericChallengeValidationException
import com.soneso.stellar.sdk.sep.sep10.exceptions.NoMemoForMuxedAccountsException
import com.soneso.stellar.sdk.unitTests.assertSdkClientIdentification
import com.soneso.stellar.sdk.unitTests.captureFirstRequest
import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.*

/**
 * Unit tests for WebAuth.getChallenge() method.
 * Tests HTTP request handling, parameter validation, and error cases.
 */
class WebAuthChallengeTest {

    private val testServerKey = "GCZHXL5HXQX5ABDM26LHYRCQZ5OJFHLOPLZX47WEBP3V2PF5AVFK2A5D"
    private val testHomeDomain = "testanchor.stellar.org"
    private val testAuthEndpoint = "https://testanchor.stellar.org/auth"

    // Valid test account IDs (from StrKeyTest.kt)
    private val validAccountId = "GCZHXL5HXQX5ABDM26LHYRCQZ5OJFHLOPLZX47WEBP3V2PF5AVFK2A5D"
    private val validMuxedAccountId = "MA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVAAAAAAAAAAAAAJLK"

    // Sample challenge transaction XDR (base64)
    private val sampleChallengeXdr = "AAAAAgAAAADR5OSmtwp5KUzH0LjPuNiW3P5VNKRXvhT7jBMlZqOqAwAAAGQAAAAAAAAAAQAAAAEAAAAAZk0TCQAAAABWTRMMAAAAAAAAAA=="

    private fun createMockClient(responseContent: String, statusCode: HttpStatusCode = HttpStatusCode.OK): HttpClient {
        val mockEngine = MockEngine { request ->
            respond(
                content = responseContent,
                status = statusCode,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }

        return HttpClient(mockEngine) {
            install(ContentNegotiation) {
                json(Json {
                    ignoreUnknownKeys = true
                    isLenient = true
                })
            }
        }
    }

    private fun createThrowingMockClient(failure: Throwable): HttpClient {
        val mockEngine = MockEngine { throw failure }
        return HttpClient(mockEngine) {
            install(ContentNegotiation) {
                json(Json {
                    ignoreUnknownKeys = true
                    isLenient = true
                })
            }
        }
    }

    @Test
    fun testGetChallenge_engineThrowable_wrappedAsChallengeRequestException() = runTest {
        // Given: an engine that reports a connectivity failure as a non-Exception
        // Throwable (the Kotlin/JS HTTP engine reports these as kotlin.Error)
        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = createThrowingMockClient(Error("Fail to fetch"))
        )

        // When/Then: the failure surfaces as the documented ChallengeRequestException.
        // Type and message are asserted instead of instance identity because the JVM
        // coroutine machinery copies exceptions for stack-trace recovery.
        val exception = assertFailsWith<ChallengeRequestException> {
            webAuth.getChallenge(clientAccountId = validAccountId)
        }
        val cause = assertIs<Error>(exception.cause)
        assertEquals("Fail to fetch", cause.message)
    }

    @Test
    fun testGetChallenge_engineCancellation_propagates() = runTest {
        // Given: an engine that throws a cancellation
        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = createThrowingMockClient(CancellationException("cancelled"))
        )

        // When/Then: cancellation propagates instead of being wrapped
        assertFailsWith<CancellationException> {
            webAuth.getChallenge(clientAccountId = validAccountId)
        }
    }

    @Test
    fun testFromDomain_tomlFetchThrowable_wrappedAsChallengeRequestException() = runTest {
        // Given: fromDomain fetches the domain's stellar.toml with the supplied client, which
        // reports a connectivity failure as a non-Exception Throwable (Kotlin/JS reports these
        // as kotlin.Error)
        val exception = assertFailsWith<ChallengeRequestException> {
            WebAuth.fromDomain(
                domain = "example.com",
                network = Network.TESTNET,
                httpClient = createThrowingMockClient(Error("Fail to fetch"))
            )
        }
        // The failure is wrapped as ChallengeRequestException, preserving the cause (asserted
        // by type and message, not instance identity, since coroutines copy exceptions).
        val connectionError = assertIs<ConnectionErrorException>(exception.cause)
        val cause = assertIs<Error>(connectionError.cause)
        assertEquals("Fail to fetch", cause.message)
    }

    @Test
    fun testFromDomain_tomlFetchCancellation_propagates() = runTest {
        // Given: fromDomain's stellar.toml fetch is cancelled
        // When/Then: cancellation propagates instead of being wrapped as ChallengeRequestException
        assertFailsWith<CancellationException> {
            WebAuth.fromDomain(
                domain = "example.com",
                network = Network.TESTNET,
                httpClient = createThrowingMockClient(CancellationException("cancelled"))
            )
        }
    }

    // Routes the challenge request to a valid response but fails the client-domain
    // stellar.toml fetch, so jwtToken's client-domain resolution takes its failure arm.
    private fun createClientDomainTomlThrowingClient(tomlFailure: Throwable): HttpClient {
        val responseJson = """
            {
                "transaction": "$sampleChallengeXdr",
                "network_passphrase": "Test SDF Network ; September 2015"
            }
        """.trimIndent()
        val mockEngine = MockEngine { request ->
            if (request.url.encodedPath.contains(".well-known/stellar.toml")) {
                throw tomlFailure
            }
            respond(
                content = responseJson,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        return HttpClient(mockEngine) {
            install(ContentNegotiation) {
                json(Json {
                    ignoreUnknownKeys = true
                    isLenient = true
                })
            }
        }
    }

    @Test
    fun testJwtToken_clientDomainTomlThrowable_wrappedAsGenericChallengeValidationException() = runTest {
        // Given: the challenge is fetched successfully, but the client-domain stellar.toml
        // fetch reports a connectivity failure as a non-Exception Throwable (Kotlin/JS reports
        // these as kotlin.Error)
        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = createClientDomainTomlThrowingClient(Error("Fail to fetch"))
        )

        // When/Then: the client-domain toml failure surfaces as the documented
        // GenericChallengeValidationException instead of escaping unwrapped
        val exception = assertFailsWith<GenericChallengeValidationException> {
            webAuth.jwtToken(
                clientAccountId = validAccountId,
                signers = listOf(KeyPair.random()),
                clientDomain = "client.example.com",
                clientDomainKeyPair = KeyPair.random()
            )
        }
        assertTrue(exception.message?.contains("client.example.com") == true)
    }

    @Test
    fun testJwtToken_clientDomainTomlCancellation_propagates() = runTest {
        // Given: the client-domain stellar.toml fetch is cancelled
        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = createClientDomainTomlThrowingClient(CancellationException("cancelled"))
        )

        // When/Then: cancellation propagates instead of being wrapped
        assertFailsWith<CancellationException> {
            webAuth.jwtToken(
                clientAccountId = validAccountId,
                signers = listOf(KeyPair.random()),
                clientDomain = "client.example.com",
                clientDomainKeyPair = KeyPair.random()
            )
        }
    }

    // Serves a stellar.toml body for the .well-known request and a challenge for anything else.
    private fun createTomlServingClient(tomlBody: String): HttpClient {
        val mockEngine = MockEngine { request ->
            if (request.url.encodedPath.contains(".well-known/stellar.toml")) {
                respond(
                    content = tomlBody,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "text/plain")
                )
            } else {
                respond(
                    content = """{"transaction": "$sampleChallengeXdr"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
            }
        }
        return HttpClient(mockEngine) {
            install(ContentNegotiation) {
                json(Json {
                    ignoreUnknownKeys = true
                    isLenient = true
                })
            }
        }
    }

    @Test
    fun testFromDomainReadsEndpointAndSigningKeyFromToml() = runTest {
        val toml = """
            WEB_AUTH_ENDPOINT="https://api.example.com/webauth"
            SIGNING_KEY="$testServerKey"
        """.trimIndent()

        val webAuth = WebAuth.fromDomain(
            domain = "example.com",
            network = Network.TESTNET,
            httpClient = createTomlServingClient(toml)
        )

        assertEquals("https://api.example.com/webauth", webAuth.authEndpoint)
        assertEquals(testServerKey, webAuth.serverSigningKey)
        assertEquals("example.com", webAuth.serverHomeDomain)
        assertEquals(Network.TESTNET, webAuth.network)
        assertNull(webAuth.clientDomainSigningDelegate)
    }

    @Test
    fun testFromDomainMissingWebAuthEndpointRejected() = runTest {
        // stellar.toml publishes a signing key but no SEP-10 endpoint
        val toml = """SIGNING_KEY="$testServerKey""""

        val exception = assertFailsWith<ChallengeRequestException> {
            WebAuth.fromDomain(
                domain = "example.com",
                network = Network.TESTNET,
                httpClient = createTomlServingClient(toml)
            )
        }

        assertTrue(exception.message?.contains("WEB_AUTH_ENDPOINT") == true)
        assertTrue(exception.message?.contains("example.com") == true)
    }

    @Test
    fun testFromDomainMissingSigningKeyRejected() = runTest {
        // Without SIGNING_KEY the client cannot verify the server's challenge signature
        val toml = """WEB_AUTH_ENDPOINT="https://api.example.com/webauth""""

        val exception = assertFailsWith<ChallengeRequestException> {
            WebAuth.fromDomain(
                domain = "example.com",
                network = Network.TESTNET,
                httpClient = createTomlServingClient(toml)
            )
        }

        assertTrue(exception.message?.contains("SIGNING_KEY") == true)
        assertTrue(exception.message?.contains("example.com") == true)
    }

    @Test
    fun testFromDomainKeepsClientDomainSigningDelegate() = runTest {
        val toml = """
            WEB_AUTH_ENDPOINT="https://api.example.com/webauth"
            SIGNING_KEY="$testServerKey"
        """.trimIndent()
        val delegate = ClientDomainSigningDelegate { it }

        val webAuth = WebAuth.fromDomain(
            domain = "example.com",
            network = Network.PUBLIC,
            httpClient = createTomlServingClient(toml),
            httpRequestHeaders = mapOf("X-Custom-Header" to "CustomValue"),
            clientDomainSigningDelegate = delegate
        )

        assertSame(delegate, webAuth.clientDomainSigningDelegate)
        assertEquals(Network.PUBLIC, webAuth.network)
    }

    @Test
    fun testGetChallengeServerErrorWithoutBody() = runTest {
        // A 5xx with an empty body must still report the status without a trailing detail
        val mockClient = createMockClient("", HttpStatusCode.BadGateway)
        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = mockClient
        )

        val exception = assertFailsWith<ChallengeRequestException> {
            webAuth.getChallenge(clientAccountId = validAccountId)
        }

        assertEquals(502, exception.statusCode)
        assertEquals("Server error (502): Bad Gateway", exception.errorMessage)
    }

    @Test
    fun testChallengeResponseSerializesSepFieldNames() = runTest {
        val response = ChallengeResponse(
            transaction = sampleChallengeXdr,
            networkPassphrase = "Test SDF Network ; September 2015"
        )

        assertEquals(sampleChallengeXdr, response.transaction)
        assertEquals("Test SDF Network ; September 2015", response.networkPassphrase)

        val encoded = Json.encodeToString(ChallengeResponse.serializer(), response)
        assertTrue(encoded.contains("\"transaction\""))
        assertTrue(encoded.contains("\"network_passphrase\""))

        val decoded = Json.decodeFromString(ChallengeResponse.serializer(), encoded)
        assertEquals(response, decoded)
    }

    @Test
    fun testChallengeResponseOmittedNetworkPassphraseDefaultsToNull() = runTest {
        val response = ChallengeResponse(transaction = sampleChallengeXdr)

        assertNull(response.networkPassphrase)

        val decoded = Json.decodeFromString(
            ChallengeResponse.serializer(),
            """{"transaction":"$sampleChallengeXdr"}"""
        )
        assertEquals(response, decoded)
    }

    @Test
    fun testGetChallengeSuccess() = runTest {
        val responseJson = """
            {
                "transaction": "$sampleChallengeXdr",
                "network_passphrase": "Test SDF Network ; September 2015"
            }
        """.trimIndent()

        val mockClient = createMockClient(responseJson)
        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = mockClient
        )

        val response = webAuth.getChallenge(clientAccountId = validAccountId)

        assertEquals(sampleChallengeXdr, response.transaction)
        assertEquals("Test SDF Network ; September 2015", response.networkPassphrase)
    }

    @Test
    fun testGetChallengeWithMemo() = runTest {
        val responseJson = """
            {
                "transaction": "$sampleChallengeXdr"
            }
        """.trimIndent()

        val mockClient = createMockClient(responseJson)
        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = mockClient
        )

        val response = webAuth.getChallenge(
            clientAccountId = validAccountId,
            memo = 12345
        )

        assertEquals(sampleChallengeXdr, response.transaction)
        assertNull(response.networkPassphrase)
    }

    @Test
    fun testGetChallengeWithClientDomain() = runTest {
        val responseJson = """
            {
                "transaction": "$sampleChallengeXdr"
            }
        """.trimIndent()

        val mockClient = createMockClient(responseJson)
        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = mockClient
        )

        val response = webAuth.getChallenge(
            clientAccountId = validAccountId,
            clientDomain = "wallet.example.com"
        )

        assertEquals(sampleChallengeXdr, response.transaction)
    }

    @Test
    fun testGetChallengeWithHomeDomain() = runTest {
        val responseJson = """
            {
                "transaction": "$sampleChallengeXdr"
            }
        """.trimIndent()

        val mockClient = createMockClient(responseJson)
        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = mockClient
        )

        val response = webAuth.getChallenge(
            clientAccountId = validAccountId,
            homeDomain = "custom.stellar.org"
        )

        assertEquals(sampleChallengeXdr, response.transaction)
    }

    @Test
    fun testGetChallengeMuxedAccount() = runTest {
        val responseJson = """
            {
                "transaction": "$sampleChallengeXdr"
            }
        """.trimIndent()

        val mockClient = createMockClient(responseJson)
        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = mockClient
        )

        // Muxed account without memo should work
        val response = webAuth.getChallenge(clientAccountId = validMuxedAccountId)

        assertEquals(sampleChallengeXdr, response.transaction)
    }

    @Test
    fun testGetChallengeMemoWithMuxedAccountThrows() = runTest {
        val responseJson = """
            {
                "transaction": "$sampleChallengeXdr"
            }
        """.trimIndent()

        val mockClient = createMockClient(responseJson)
        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = mockClient
        )

        // Muxed account with memo should throw NoMemoForMuxedAccountsException
        assertFailsWith<NoMemoForMuxedAccountsException> {
            webAuth.getChallenge(
                clientAccountId = validMuxedAccountId,
                memo = 12345
            )
        }
    }

    @Test
    fun testGetChallengeInvalidAccountId() = runTest {
        val responseJson = """
            {
                "transaction": "$sampleChallengeXdr"
            }
        """.trimIndent()

        val mockClient = createMockClient(responseJson)
        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = mockClient
        )

        // Invalid account format should throw IllegalArgumentException
        assertFailsWith<IllegalArgumentException> {
            webAuth.getChallenge(clientAccountId = "INVALID_ACCOUNT_ID")
        }
    }

    @Test
    fun testGetChallengeInvalidAccountIdNotGOrM() = runTest {
        val responseJson = """
            {
                "transaction": "$sampleChallengeXdr"
            }
        """.trimIndent()

        val mockClient = createMockClient(responseJson)
        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = mockClient
        )

        // Account starting with S (secret seed) should fail
        assertFailsWith<IllegalArgumentException> {
            webAuth.getChallenge(clientAccountId = "SDJHRQF4GCMIIKAAAQ6IHY42X73FQFLHUULAPSKKD4DFDM7UXWWCRHBE")
        }
    }

    @Test
    fun testGetChallenge401Unauthorized() = runTest {
        val responseJson = """{"error": "Unauthorized"}"""

        val mockClient = createMockClient(responseJson, HttpStatusCode.Unauthorized)
        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = mockClient
        )

        val exception = assertFailsWith<ChallengeRequestException> {
            webAuth.getChallenge(clientAccountId = validAccountId)
        }

        assertEquals(401, exception.statusCode)
        assertTrue(exception.errorMessage?.contains("Unauthorized") == true || exception.errorMessage == """{"error": "Unauthorized"}""")
    }

    @Test
    fun testGetChallenge403Forbidden() = runTest {
        val responseJson = """{"error": "Account not allowed"}"""

        val mockClient = createMockClient(responseJson, HttpStatusCode.Forbidden)
        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = mockClient
        )

        val exception = assertFailsWith<ChallengeRequestException> {
            webAuth.getChallenge(clientAccountId = validAccountId)
        }

        assertEquals(403, exception.statusCode)
        assertTrue(exception.errorMessage?.contains("Account not allowed") == true || exception.errorMessage == """{"error": "Account not allowed"}""")
    }

    @Test
    fun testGetChallenge400BadRequest() = runTest {
        val responseJson = """{"error": "Invalid account parameter"}"""

        val mockClient = createMockClient(responseJson, HttpStatusCode.BadRequest)
        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = mockClient
        )

        val exception = assertFailsWith<ChallengeRequestException> {
            webAuth.getChallenge(clientAccountId = validAccountId)
        }

        assertEquals(400, exception.statusCode)
        assertNotNull(exception.errorMessage)
    }

    @Test
    fun testGetChallenge404NotFound() = runTest {
        val responseJson = ""

        val mockClient = createMockClient(responseJson, HttpStatusCode.NotFound)
        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = mockClient
        )

        val exception = assertFailsWith<ChallengeRequestException> {
            webAuth.getChallenge(clientAccountId = validAccountId)
        }

        assertEquals(404, exception.statusCode)
        assertTrue(exception.errorMessage?.contains("not found") == true)
    }

    @Test
    fun testGetChallenge500ServerError() = runTest {
        val responseJson = """{"error": "Internal server error"}"""

        val mockClient = createMockClient(responseJson, HttpStatusCode.InternalServerError)
        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = mockClient
        )

        val exception = assertFailsWith<ChallengeRequestException> {
            webAuth.getChallenge(clientAccountId = validAccountId)
        }

        assertEquals(500, exception.statusCode)
        assertNotNull(exception.errorMessage)
    }

    @Test
    fun testGetChallengeMissingTransactionField() = runTest {
        // Response missing transaction field
        val responseJson = """
            {
                "network_passphrase": "Test SDF Network ; September 2015"
            }
        """.trimIndent()

        val mockClient = createMockClient(responseJson)
        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = mockClient
        )

        val exception = assertFailsWith<ChallengeRequestException> {
            webAuth.getChallenge(clientAccountId = validAccountId)
        }

        assertEquals(200, exception.statusCode)
        assertTrue(exception.errorMessage?.contains("transaction") == true)
    }

    @Test
    fun testGetChallengeEmptyTransactionField() = runTest {
        // Response with empty transaction field
        val responseJson = """
            {
                "transaction": "",
                "network_passphrase": "Test SDF Network ; September 2015"
            }
        """.trimIndent()

        val mockClient = createMockClient(responseJson)
        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = mockClient
        )

        val exception = assertFailsWith<ChallengeRequestException> {
            webAuth.getChallenge(clientAccountId = validAccountId)
        }

        assertEquals(200, exception.statusCode)
        assertTrue(exception.errorMessage?.contains("transaction") == true)
    }

    @Test
    fun testGetChallengeInvalidJsonResponse() = runTest {
        // Invalid JSON
        val responseJson = """{"transaction": "incomplete"""

        val mockClient = createMockClient(responseJson)
        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = mockClient
        )

        val exception = assertFailsWith<ChallengeRequestException> {
            webAuth.getChallenge(clientAccountId = validAccountId)
        }

        assertEquals(200, exception.statusCode)
        assertTrue(exception.errorMessage?.contains("parse") == true || exception.errorMessage?.contains("JSON") == true)
    }

    @Test
    fun testGetChallengeNetworkError() = runTest {
        // Create a mock client that throws a network exception
        val mockEngine = MockEngine { request ->
            throw Exception("Network connection failed")
        }

        val mockClient = HttpClient(mockEngine) {
            install(ContentNegotiation) {
                json(Json {
                    ignoreUnknownKeys = true
                    isLenient = true
                })
            }
        }

        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = mockClient
        )

        val exception = assertFailsWith<ChallengeRequestException> {
            webAuth.getChallenge(clientAccountId = validAccountId)
        }

        assertEquals(0, exception.statusCode)
        assertTrue(exception.errorMessage?.contains("Network error") == true)
    }

    @Test
    fun testGetChallengeWithAllParameters() = runTest {
        val responseJson = """
            {
                "transaction": "$sampleChallengeXdr",
                "network_passphrase": "Test SDF Network ; September 2015"
            }
        """.trimIndent()

        val mockClient = createMockClient(responseJson)
        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = mockClient
        )

        val response = webAuth.getChallenge(
            clientAccountId = validAccountId,
            memo = 99999,
            homeDomain = "custom.stellar.org",
            clientDomain = "wallet.example.com"
        )

        assertEquals(sampleChallengeXdr, response.transaction)
        assertEquals("Test SDF Network ; September 2015", response.networkPassphrase)
    }

    @Test
    fun testGetChallengeUrlBuilding() = runTest {
        // Test that URL parameters are properly encoded
        var capturedUrl = ""

        val mockEngine = MockEngine { request ->
            capturedUrl = request.url.toString()
            respond(
                content = """{"transaction": "$sampleChallengeXdr"}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }

        val mockClient = HttpClient(mockEngine) {
            install(ContentNegotiation) {
                json(Json {
                    ignoreUnknownKeys = true
                    isLenient = true
                })
            }
        }

        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = mockClient
        )

        webAuth.getChallenge(
            clientAccountId = validAccountId,
            memo = 12345
        )

        assertTrue(capturedUrl.contains("account=$validAccountId"))
        assertTrue(capturedUrl.contains("memo=12345"))
    }

    @Test
    fun testDefaultHttpClientSendsClientIdentification() = runTest {
        // The client WebAuth builds when none is injected; the capture aborts the request
        // before any network access.
        val client = WebAuth.createDefaultHttpClient()

        try {
            assertSdkClientIdentification(captureFirstRequest(client, testAuthEndpoint))
        } finally {
            client.close()
        }
    }

    @Test
    fun testGetChallengeCustomHeaders() = runTest {
        // Test that custom headers are included in request
        var capturedCustomHeader: String? = null

        val mockEngine = MockEngine { request ->
            capturedCustomHeader = request.headers["X-Custom-Header"]
            respond(
                content = """{"transaction": "$sampleChallengeXdr"}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }

        val mockClient = HttpClient(mockEngine) {
            install(ContentNegotiation) {
                json(Json {
                    ignoreUnknownKeys = true
                    isLenient = true
                })
            }
        }

        val customHeaders = mapOf("X-Custom-Header" to "CustomValue")

        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = mockClient,
            httpRequestHeaders = customHeaders
        )

        webAuth.getChallenge(clientAccountId = validAccountId)

        assertEquals("CustomValue", capturedCustomHeader)
    }

    @Test
    fun testGetChallengeAlwaysSendsHomeDomain() = runTest {
        val urls = mutableListOf<String>()
        val webAuth = WebAuth(
            authEndpoint = testAuthEndpoint,
            network = Network.TESTNET,
            serverSigningKey = testServerKey,
            serverHomeDomain = testHomeDomain,
            httpClient = HttpClient(MockEngine { request ->
                urls += request.url.toString()
                respond("""{"transaction": "$sampleChallengeXdr"}""")
            })
        )

        webAuth.getChallenge(clientAccountId = validAccountId)
        webAuth.getChallenge(clientAccountId = validAccountId, homeDomain = "custom.stellar.org")
        webAuth.getChallenge(clientAccountId = validAccountId, memo = 7, clientDomain = "wallet.example.com")

        assertEquals(
            listOf(
                "$testAuthEndpoint?account=$validAccountId&home_domain=testanchor.stellar.org",
                "$testAuthEndpoint?account=$validAccountId&home_domain=custom.stellar.org",
                "$testAuthEndpoint?account=$validAccountId&memo=7&home_domain=testanchor.stellar.org" +
                    "&client_domain=wallet.example.com"
            ),
            urls
        )
    }
}
