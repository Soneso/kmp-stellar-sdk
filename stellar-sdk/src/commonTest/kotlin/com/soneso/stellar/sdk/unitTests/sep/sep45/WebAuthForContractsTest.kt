// Copyright 2025 Soneso. All rights reserved.
// Use of this source code is governed by a license that can be
// found in the LICENSE file.

package com.soneso.stellar.sdk.unitTests.sep.sep45

import com.soneso.stellar.sdk.sep.sep45.*
import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.Auth
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.StrKey
import com.soneso.stellar.sdk.contract.SorobanServerFactory
import com.soneso.stellar.sdk.requireAddressCredentials
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.rpc.exception.SorobanRpcException
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.sep.sep45.exceptions.*
import com.soneso.stellar.sdk.unitTests.assertSingleSignatureVerifies
import com.soneso.stellar.sdk.unitTests.assertSdkClientIdentification
import com.soneso.stellar.sdk.unitTests.captureFirstRequest
import com.soneso.stellar.sdk.xdr.*
import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.forms.FormDataContent
import io.ktor.http.*
import io.ktor.http.content.TextContent
import io.ktor.serialization.kotlinx.json.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.*

/**
 * Unit tests for SEP-45 WebAuthForContracts service.
 *
 * Tests cover:
 * - Success cases (complete auth flow, client domain, multiple signers)
 * - Challenge request tests (success, errors, timeouts)
 * - Token submission tests (success, errors, timeouts)
 * - Factory tests (fromDomain success and failures)
 * - Constructor validation tests
 * - Input validation tests
 * - Challenge validation tests (all security checks)
 */
class WebAuthForContractsTest {
    private var nonceCounter = 0L

    companion object {
        private const val DOMAIN = "example.stellar.org"
        private const val AUTH_SERVER = "https://auth.example.stellar.org"
        private const val SERVER_ACCOUNT_ID = "GBWMCCC3NHSKLAOJDBKKYW7SSH2PFTTNVFKWSGLWGDLEBKLOVP5JLBBP"
        private const val SERVER_SECRET_SEED = "SAWDHXQG6ROJSU4QGCW7NSTYFHPTPIVC2NC7QKVTO7PZCSO2WEBGM54W"
        private const val CLIENT_CONTRACT_ID = "CDZJIDQW5WTPAZ64PGIJGVEIDNK72LL3LKUZWG3G6GWXYQKI2JNIVFNV"
        private const val RPC_URL = "https://rpc.example.com"
        private const val WEB_AUTH_CONTRACT_ID = "CA7A3N2BB35XMTFPAYWVZEF4TEYXW7DAEWDXJNQGUPR5SWSM2UVZCJM2"
        // JWT token with sub=CDZJIDQW5WTPAZ64PGIJGVEIDNK72LL3LKUZWG3G6GWXYQKI2JNIVFNV, iss=example.stellar.org
        private const val SUCCESS_JWT_TOKEN = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiJDRFpKSURRVzVXVFBBWjY0UEdJSkdWRUlETks3MkxMM0xLVVpXRzNHNkdXWFlRS0kySk5JVkZOViIsImlzcyI6ImV4YW1wbGUuc3RlbGxhci5vcmciLCJpYXQiOjE3Mzc3NjAwMDAsImV4cCI6MTczNzc2MzYwMH0.test"
    }

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    // ============================================================================
    // Helper Functions - Build Authorization Entries
    // ============================================================================

    /**
     * Builds the args map as SCValXdr for the web_auth_verify function.
     */
    private fun buildArgsMap(
        account: String,
        homeDomain: String,
        webAuthDomain: String,
        webAuthDomainAccount: String,
        nonce: String,
        clientDomain: String? = null,
        clientDomainAccount: String? = null
    ): SCValXdr {
        val mapEntries = mutableListOf<SCMapEntryXdr>()

        mapEntries.add(SCMapEntryXdr(
            key = Scv.toSymbol("account"),
            `val` = Scv.toString(account)
        ))
        mapEntries.add(SCMapEntryXdr(
            key = Scv.toSymbol("home_domain"),
            `val` = Scv.toString(homeDomain)
        ))
        mapEntries.add(SCMapEntryXdr(
            key = Scv.toSymbol("web_auth_domain"),
            `val` = Scv.toString(webAuthDomain)
        ))
        mapEntries.add(SCMapEntryXdr(
            key = Scv.toSymbol("web_auth_domain_account"),
            `val` = Scv.toString(webAuthDomainAccount)
        ))
        mapEntries.add(SCMapEntryXdr(
            key = Scv.toSymbol("nonce"),
            `val` = Scv.toString(nonce)
        ))

        if (clientDomain != null) {
            mapEntries.add(SCMapEntryXdr(
                key = Scv.toSymbol("client_domain"),
                `val` = Scv.toString(clientDomain)
            ))
        }

        if (clientDomainAccount != null) {
            mapEntries.add(SCMapEntryXdr(
                key = Scv.toSymbol("client_domain_account"),
                `val` = Scv.toString(clientDomainAccount)
            ))
        }

        return SCValXdr.Map(SCMapXdr(mapEntries))
    }

    /**
     * Converts address string to SCAddressXdr.
     */
    private fun addressToScAddress(address: String): SCAddressXdr {
        return when {
            address.startsWith("C") -> {
                val contractBytes = StrKey.decodeContract(address)
                SCAddressXdr.ContractId(ContractIDXdr(HashXdr(contractBytes)))
            }
            address.startsWith("G") -> {
                val publicKey = StrKey.decodeEd25519PublicKey(address)
                val accountId = AccountIDXdr(PublicKeyXdr.Ed25519(Uint256Xdr(publicKey)))
                SCAddressXdr.AccountId(accountId)
            }
            else -> throw IllegalArgumentException("Invalid address: $address")
        }
    }

    /**
     * Builds an authorization entry, defaulting to the void placeholder from recording-mode simulation.
     */
    private fun buildAuthEntry(
        credentialsAddress: String,
        contractId: String,
        functionName: String,
        argsMap: SCValXdr,
        nonce: Long,
        expirationLedger: Long,
        subInvocations: List<SorobanAuthorizedInvocationXdr> = emptyList(),
        signature: SCValXdr = Scv.toVoid()
    ): SorobanAuthorizationEntryXdr {
        val address = addressToScAddress(credentialsAddress)

        val credentials = SorobanCredentialsXdr.Address(
            SorobanAddressCredentialsXdr(
                address = address,
                nonce = Int64Xdr(nonce),
                signatureExpirationLedger = Uint32Xdr(expirationLedger.toUInt()),
                signature = signature
            )
        )

        val contractAddress = Address(contractId).toSCAddress()
        val contractFn = InvokeContractArgsXdr(
            contractAddress = contractAddress,
            functionName = SCSymbolXdr(functionName),
            args = listOf(argsMap)
        )

        val function = SorobanAuthorizedFunctionXdr.ContractFn(contractFn)
        val invocation = SorobanAuthorizedInvocationXdr(
            function = function,
            subInvocations = subInvocations
        )

        return SorobanAuthorizationEntryXdr(
            credentials = credentials,
            rootInvocation = invocation
        )
    }

    /**
     * Signs an authorization entry with a keypair.
     */
    private suspend fun signEntry(
        entry: SorobanAuthorizationEntryXdr,
        keyPair: KeyPair,
        network: Network = Network.TESTNET
    ): SorobanAuthorizationEntryXdr {
        val credentials = entry.credentials
        if (credentials !is SorobanCredentialsXdr.Address) {
            return entry
        }

        return Auth.authorizeEntry(
            entry = entry,
            signer = keyPair,
            validUntilLedgerSeq = credentials.value.signatureExpirationLedger.value.toLong(),
            network = network
        )
    }

    /**
     * Encodes authorization entries to base64 XDR.
     */
    @OptIn(ExperimentalEncodingApi::class)
    private fun encodeAuthEntries(entries: List<SorobanAuthorizationEntryXdr>): String {
        val writer = XdrWriter()
        writer.writeInt(entries.size)
        entries.forEach { it.encode(writer) }
        return Base64.encode(writer.toByteArray())
    }

    /**
     * Builds a valid challenge with server and client entries.
     */
    private suspend fun buildValidChallenge(
        clientAccountId: String,
        homeDomain: String,
        webAuthDomain: String,
        webAuthDomainAccount: String,
        nonce: String,
        clientDomain: String? = null,
        clientDomainAccount: String? = null,
        signServerEntry: Boolean = true,
        clientSignature: SCValXdr = Scv.toVoid(),
        clientExpirationLedger: Long = 1000000L,
        network: Network = Network.TESTNET
    ): String {
        val serverKeyPair = KeyPair.fromSecretSeed(SERVER_SECRET_SEED)
        val entries = mutableListOf<SorobanAuthorizationEntryXdr>()

        val argsMap = buildArgsMap(
            account = clientAccountId,
            homeDomain = homeDomain,
            webAuthDomain = webAuthDomain,
            webAuthDomainAccount = webAuthDomainAccount,
            nonce = nonce,
            clientDomain = clientDomain,
            clientDomainAccount = clientDomainAccount
        )

        // Server entry
        var serverEntry = buildAuthEntry(
            credentialsAddress = SERVER_ACCOUNT_ID,
            contractId = WEB_AUTH_CONTRACT_ID,
            functionName = "web_auth_verify",
            argsMap = argsMap,
            nonce = 12345L,
            expirationLedger = 1000000L
        )
        if (signServerEntry) {
            serverEntry = signEntry(serverEntry, serverKeyPair, network)
        }
        entries.add(serverEntry)

        // Client entry
        val clientEntry = buildAuthEntry(
            credentialsAddress = clientAccountId,
            contractId = WEB_AUTH_CONTRACT_ID,
            functionName = "web_auth_verify",
            argsMap = argsMap,
            nonce = 12346L,
            expirationLedger = clientExpirationLedger,
            signature = clientSignature
        )
        entries.add(clientEntry)

        // Client domain entry (if provided)
        if (clientDomainAccount != null) {
            val clientDomainEntry = buildAuthEntry(
                credentialsAddress = clientDomainAccount,
                contractId = WEB_AUTH_CONTRACT_ID,
                functionName = "web_auth_verify",
                argsMap = argsMap,
                nonce = 12347L,
                expirationLedger = clientExpirationLedger,
                signature = clientSignature
            )
            entries.add(clientDomainEntry)
        }

        return encodeAuthEntries(entries)
    }

    /**
     * Creates a mock HTTP client with specified responses.
     */
    private fun createMockClient(
        challengeResponse: String? = null,
        challengeStatusCode: HttpStatusCode = HttpStatusCode.OK,
        tokenResponse: String? = null,
        tokenStatusCode: HttpStatusCode = HttpStatusCode.OK,
        stellarTomlResponse: String? = null
    ): HttpClient {
        var requestCount = 0

        val mockEngine = MockEngine { request ->
            requestCount++

            when {
                // stellar.toml request
                request.url.encodedPath.contains(".well-known/stellar.toml") -> {
                    if (stellarTomlResponse != null) {
                        respond(
                            content = stellarTomlResponse,
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, "text/plain")
                        )
                    } else {
                        respond(
                            content = "",
                            status = HttpStatusCode.NotFound,
                            headers = headersOf(HttpHeaders.ContentType, "text/plain")
                        )
                    }
                }
                // Challenge request (GET)
                request.method == HttpMethod.Get -> {
                    respond(
                        content = challengeResponse ?: "",
                        status = challengeStatusCode,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
                // Token request (POST)
                request.method == HttpMethod.Post -> {
                    respond(
                        content = tokenResponse ?: "",
                        status = tokenStatusCode,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
                else -> {
                    respond(
                        content = """{"error": "Not found"}""",
                        status = HttpStatusCode.NotFound,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
            }
        }

        return HttpClient(mockEngine) {
            install(ContentNegotiation) {
                json(this@WebAuthForContractsTest.json)
            }
        }
    }

    /**
     * Builds a [SorobanServer] backed by a mock engine that answers getLatestLedger with the
     * given sequence, or with a JSON-RPC error when [errorMessage] is set. [onRequest] runs once
     * per request.
     */
    private fun createMockSorobanServer(
        latestLedgerSequence: Long = 500_000L,
        errorMessage: String? = null,
        onRequest: () -> Unit = {}
    ): SorobanServer {
        val engine = MockEngine {
            onRequest()
            val body = if (errorMessage != null) {
                """{"jsonrpc":"2.0","id":"1","error":{"code":-32603,"message":"$errorMessage"}}"""
            } else {
                """{"jsonrpc":"2.0","id":"1","result":{"id":"abc123","protocolVersion":23,""" +
                    """"sequence":$latestLedgerSequence}}"""
            }
            respond(
                content = body,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val client = HttpClient(engine) {
            install(ContentNegotiation) {
                json(this@WebAuthForContractsTest.json)
            }
        }
        return SorobanServer("https://soroban-testnet.stellar.org", client)
    }

    /**
     * Extracts the base64 authorization entries from a JSON token submission body.
     */
    private fun submittedEntriesFromJsonBody(body: String): String {
        val marker = "\"authorization_entries\":\""
        val start = body.indexOf(marker)
        assertTrue(start >= 0, "Token request body has no authorization_entries: $body")
        val valueStart = start + marker.length
        val end = body.indexOf('"', valueStart)
        assertTrue(end > valueStart, "Token request body has no authorization_entries: $body")
        return body.substring(valueStart, end)
    }

    /**
     * Decodes base64 authorization entries as submitted to the auth server.
     */
    @OptIn(ExperimentalEncodingApi::class)
    private fun decodeAuthEntries(base64Xdr: String): List<SorobanAuthorizationEntryXdr> {
        val reader = XdrReader(Base64.decode(base64Xdr))
        val count = reader.readInt()
        return List(count) { SorobanAuthorizationEntryXdr.decode(reader) }
    }

    // ============================================================================
    // Success Cases
    // ============================================================================

    @Test
    fun testDefaultSuccess() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr", "network_passphrase": "Test SDF Network ; September 2015"}""",
            tokenResponse = """{"token": "$SUCCESS_JWT_TOKEN"}"""
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        val clientSigner = KeyPair.random()
        val token = webAuth.jwtToken(
            clientAccountId = CLIENT_CONTRACT_ID,
            signers = listOf(clientSigner),
            homeDomain = DOMAIN,
            signatureExpirationLedger = 1000000L
        )

        assertEquals(SUCCESS_JWT_TOKEN, token.token)
    }

    @Test
    fun testJwtToken_signatureExpirationDerivedFromLatestLedger() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        var submittedBody: String? = null
        val mockEngine = MockEngine { request ->
            when (request.method) {
                HttpMethod.Get -> respond(
                    content = """{"authorization_entries": "$challengeXdr", "network_passphrase": "Test SDF Network ; September 2015"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                else -> {
                    submittedBody = (request.body as TextContent).text
                    respond(
                        content = """{"token": "$SUCCESS_JWT_TOKEN"}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
            }
        }
        val mockClient = HttpClient(mockEngine) {
            install(ContentNegotiation) {
                json(this@WebAuthForContractsTest.json)
            }
        }

        val latestLedgerSequence = 500_000L
        val sorobanServer = createMockSorobanServer(latestLedgerSequence = latestLedgerSequence)
        val webAuth = WebAuthForContracts.createWithServer(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            sorobanServer = sorobanServer,
            httpClient = mockClient
        )
        webAuth.useFormUrlEncoded = false

        try {
            val token = webAuth.jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                homeDomain = DOMAIN
            )

            assertEquals(SUCCESS_JWT_TOKEN, token.token)

            val body = submittedBody
            assertNotNull(body, "Token request was never submitted")
            val entries = decodeAuthEntries(submittedEntriesFromJsonBody(body))
            val clientEntry = entries.first { entry ->
                val credentials = entry.credentials
                credentials is SorobanCredentialsXdr.Address &&
                    credentials.value.address is SCAddressXdr.ContractId
            }
            val clientCredentials = clientEntry.credentials as SorobanCredentialsXdr.Address
            assertEquals(
                (latestLedgerSequence + 10).toUInt(),
                clientCredentials.value.signatureExpirationLedger.value
            )
        } finally {
            sorobanServer.close()
        }
    }

    @Test
    fun testJwtToken_emptyVectorExpirationDerivedFromLatestLedger() = runTest {
        val clientSigner = KeyPair.random()
        val domainSigner = KeyPair.random()
        val clientDomain = "client.example.com"
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce,
            clientDomain = clientDomain,
            clientDomainAccount = domainSigner.getAccountId(),
            clientSignature = SCValXdr.Vec(SCVecXdr(emptyList())),
            clientExpirationLedger = 0
        )

        var submittedBody: String? = null
        val mockEngine = MockEngine { request ->
            when (request.method) {
                HttpMethod.Get -> respond(
                    content = """{"authorization_entries": "$challengeXdr", "network_passphrase": "Test SDF Network ; September 2015"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                else -> {
                    submittedBody = (request.body as TextContent).text
                    respond(
                        content = """{"token": "$SUCCESS_JWT_TOKEN"}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
            }
        }
        val mockClient = HttpClient(mockEngine) {
            install(ContentNegotiation) {
                json(this@WebAuthForContractsTest.json)
            }
        }

        val latestLedgerSequence = 500_000L
        val sorobanServer = createMockSorobanServer(latestLedgerSequence = latestLedgerSequence)
        val webAuth = WebAuthForContracts.createWithServer(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            sorobanServer = sorobanServer,
            httpClient = mockClient
        )
        webAuth.useFormUrlEncoded = false

        try {
            val token = webAuth.jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(clientSigner),
                homeDomain = DOMAIN,
                clientDomain = clientDomain,
                clientDomainAccountKeyPair = domainSigner
            )

            assertEquals(SUCCESS_JWT_TOKEN, token.token)

            val body = submittedBody
            assertNotNull(body, "Token request was never submitted")
            val entries = decodeAuthEntries(submittedEntriesFromJsonBody(body))
            val signersByAddress = listOf(
                CLIENT_CONTRACT_ID to clientSigner,
                domainSigner.getAccountId() to domainSigner
            )
            for ((address, signer) in signersByAddress) {
                val entry = entries.single {
                    Address.fromSCAddress(it.credentials.requireAddressCredentials().address).toString() == address
                }
                assertEquals(
                    (latestLedgerSequence + 10).toUInt(),
                    entry.credentials.requireAddressCredentials().signatureExpirationLedger.value
                )
                assertSingleSignatureVerifies(entry, signer)
            }
        } finally {
            sorobanServer.close()
        }
    }

    @Test
    fun testJwtToken_latestLedgerRpcErrorPropagates() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr", "network_passphrase": "Test SDF Network ; September 2015"}""",
            tokenResponse = """{"token": "$SUCCESS_JWT_TOKEN"}"""
        )

        val sorobanServer = createMockSorobanServer(errorMessage = "ledger unavailable")
        val webAuth = WebAuthForContracts.createWithServer(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            sorobanServer = sorobanServer,
            httpClient = mockClient
        )

        try {
            val exception = assertFailsWith<SorobanRpcException> {
                webAuth.jwtToken(
                    clientAccountId = CLIENT_CONTRACT_ID,
                    signers = listOf(KeyPair.random()),
                    homeDomain = DOMAIN
                )
            }
            assertEquals(-32603, exception.errorCode)
            val message = exception.message
            assertNotNull(message)
            assertTrue(message.contains("ledger unavailable"), "Unexpected message: $message")
        } finally {
            sorobanServer.close()
        }
    }

    @Test
    fun testGetChallenge_forbidden403_throwsSep45ChallengeRequestException() = runTest {
        val mockClient = createMockClient(challengeResponse = "forbidden detail", challengeStatusCode = HttpStatusCode.Forbidden)
        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )
        val exception = assertFailsWith<Sep45ChallengeRequestException> {
            webAuth.getChallenge(CLIENT_CONTRACT_ID)
        }
        assertEquals(403, exception.statusCode)
    }

    @Test
    fun testGetChallenge_unknownStatus_throwsSep45UnknownResponseException() = runTest {
        val mockClient = createMockClient(challengeResponse = "weird", challengeStatusCode = HttpStatusCode(600, "Weird"))
        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )
        assertFailsWith<Sep45UnknownResponseException> {
            webAuth.getChallenge(CLIENT_CONTRACT_ID)
        }
    }

    @Test
    fun testJwtToken_tokenUnauthorized401_throwsSep45TokenSubmissionException() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )
        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr", "network_passphrase": "Test SDF Network ; September 2015"}""",
            tokenResponse = "unauthorized detail",
            tokenStatusCode = HttpStatusCode.Unauthorized
        )
        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )
        assertFailsWith<Sep45TokenSubmissionException> {
            webAuth.jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                homeDomain = DOMAIN,
                signatureExpirationLedger = 1000000L
            )
        }
    }

    @Test
    fun testJwtToken_tokenForbidden403_throwsSep45TokenSubmissionException() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )
        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr", "network_passphrase": "Test SDF Network ; September 2015"}""",
            tokenResponse = "forbidden detail",
            tokenStatusCode = HttpStatusCode.Forbidden
        )
        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )
        assertFailsWith<Sep45TokenSubmissionException> {
            webAuth.jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                homeDomain = DOMAIN,
                signatureExpirationLedger = 1000000L
            )
        }
    }

    /**
     * Drives a full jwtToken flow against a client with [HttpRequestRetry] installed
     * (as the default client has) and a token endpoint that always answers HTTP 500,
     * asserting the POST reaches the server exactly once: the server consumes the
     * challenge nonce on the first attempt, so a retried POST cannot succeed and
     * would mask the original error.
     */
    private suspend fun assertTokenSubmissionNotRetried(useFormUrlEncoded: Boolean) {
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        var tokenPostCount = 0
        val mockEngine = MockEngine { request ->
            when (request.method) {
                HttpMethod.Get -> respond(
                    content = """{"authorization_entries": "$challengeXdr", "network_passphrase": "Test SDF Network ; September 2015"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                else -> {
                    tokenPostCount++
                    respond(
                        content = """{"error": "Failed to simulate transaction"}""",
                        status = HttpStatusCode.InternalServerError,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
            }
        }
        val retryingClient = HttpClient(mockEngine) {
            install(ContentNegotiation) {
                json(this@WebAuthForContractsTest.json)
            }
            install(HttpRequestRetry) {
                retryOnServerErrors(maxRetries = 3)
            }
        }

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = retryingClient
        )
        webAuth.useFormUrlEncoded = useFormUrlEncoded
        val exception = assertFailsWith<Sep45UnknownResponseException> {
            webAuth.jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                homeDomain = DOMAIN,
                signatureExpirationLedger = 1000000L
            )
        }
        assertEquals(500, exception.code)
        assertEquals(1, tokenPostCount, "The token submission must not be retried")
    }

    @Test
    fun testJwtToken_tokenServerError500_isNotRetried() = runTest {
        assertTokenSubmissionNotRetried(useFormUrlEncoded = true)
    }

    /**
     * Same no-retry requirement for the JSON submission branch
     * (useFormUrlEncoded = false); both branches disable per-request retries.
     */
    @Test
    fun testJwtToken_tokenServerError500JsonBranch_isNotRetried() = runTest {
        assertTokenSubmissionNotRetried(useFormUrlEncoded = false)
    }

    @Test
    fun testDefaultHomeDomainSuccess() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr", "network_passphrase": "Test SDF Network ; September 2015"}""",
            tokenResponse = """{"token": "$SUCCESS_JWT_TOKEN"}"""
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        val clientSigner = KeyPair.random()
        // Not passing homeDomain - should default to server home domain
        val token = webAuth.jwtToken(
            clientAccountId = CLIENT_CONTRACT_ID,
            signers = listOf(clientSigner),
            signatureExpirationLedger = 1000000L
        )

        assertEquals(SUCCESS_JWT_TOKEN, token.token)
    }

    @Test
    fun testMultipleSignersSuccess() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr", "network_passphrase": "Test SDF Network ; September 2015"}""",
            tokenResponse = """{"token": "$SUCCESS_JWT_TOKEN"}"""
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        val signer1 = KeyPair.random()
        val signer2 = KeyPair.random()
        val signer3 = KeyPair.random()
        val token = webAuth.jwtToken(
            clientAccountId = CLIENT_CONTRACT_ID,
            signers = listOf(signer1, signer2, signer3),
            homeDomain = DOMAIN,
            signatureExpirationLedger = 1000000L
        )

        assertEquals(SUCCESS_JWT_TOKEN, token.token)
    }

    @Test
    fun testEmptySignersSuccess() = runTest {
        // For contracts that don't require signatures in __check_auth
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr", "network_passphrase": "Test SDF Network ; September 2015"}""",
            tokenResponse = """{"token": "$SUCCESS_JWT_TOKEN"}"""
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        val token = webAuth.jwtToken(
            clientAccountId = CLIENT_CONTRACT_ID,
            signers = emptyList(),
            homeDomain = DOMAIN
        )

        assertEquals(SUCCESS_JWT_TOKEN, token.token)
    }

    @Test
    fun testClientDomainWithKeyPairSuccess() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val clientDomainKeyPair = KeyPair.random()
        val clientDomainAccount = clientDomainKeyPair.getAccountId()
        val clientDomain = "client.example.com"

        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce,
            clientDomain = clientDomain,
            clientDomainAccount = clientDomainAccount
        )

        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr", "network_passphrase": "Test SDF Network ; September 2015"}""",
            tokenResponse = """{"token": "$SUCCESS_JWT_TOKEN"}"""
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        val clientSigner = KeyPair.random()
        val token = webAuth.jwtToken(
            clientAccountId = CLIENT_CONTRACT_ID,
            signers = listOf(clientSigner),
            homeDomain = DOMAIN,
            clientDomain = clientDomain,
            clientDomainAccountKeyPair = clientDomainKeyPair,
            signatureExpirationLedger = 1000000L
        )

        assertEquals(SUCCESS_JWT_TOKEN, token.token)
    }

    @Test
    fun testClientDomainWithDelegateSuccess() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val clientDomainKeyPair = KeyPair.random()
        val clientDomainAccount = clientDomainKeyPair.getAccountId()
        val clientDomain = "client.example.com"

        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce,
            clientDomain = clientDomain,
            clientDomainAccount = clientDomainAccount
        )

        var delegateInvoked = false
        var requestCount = 0

        val mockEngine = MockEngine { request ->
            requestCount++

            when {
                request.url.encodedPath.contains(".well-known/stellar.toml") -> {
                    respond(
                        content = """SIGNING_KEY="$clientDomainAccount"""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "text/plain")
                    )
                }
                request.method == HttpMethod.Get -> {
                    respond(
                        content = """{"authorization_entries": "$challengeXdr", "network_passphrase": "Test SDF Network ; September 2015"}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
                request.method == HttpMethod.Post -> {
                    respond(
                        content = """{"token": "$SUCCESS_JWT_TOKEN"}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
                else -> {
                    respond(
                        content = """{"error": "Not found"}""",
                        status = HttpStatusCode.NotFound,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
            }
        }

        val mockClient = HttpClient(mockEngine) {
            install(ContentNegotiation) {
                json(this@WebAuthForContractsTest.json)
            }
        }

        val delegate = Sep45ClientDomainSigningDelegate { entryXdr ->
            delegateInvoked = true
            // Sign the entry locally
            val entry = SorobanAuthorizationEntryXdr.fromXdrBase64(entryXdr)
            val signedEntry = Auth.authorizeEntry(
                entry = entry,
                signer = clientDomainKeyPair,
                validUntilLedgerSeq = 1000000L,
                network = Network.TESTNET
            )
            signedEntry.toXdrBase64()
        }

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        val clientSigner = KeyPair.random()
        val token = webAuth.jwtToken(
            clientAccountId = CLIENT_CONTRACT_ID,
            signers = listOf(clientSigner),
            homeDomain = DOMAIN,
            clientDomain = clientDomain,
            clientDomainSigningDelegate = delegate,
            signatureExpirationLedger = 1000000L
        )

        assertEquals(SUCCESS_JWT_TOKEN, token.token)
        assertTrue(delegateInvoked)
    }

    @Test
    fun testFormUrlEncodedSuccess() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        var contentTypeVerified = false
        val mockEngine = MockEngine { request ->
            when {
                request.method == HttpMethod.Get -> {
                    respond(
                        content = """{"authorization_entries": "$challengeXdr", "network_passphrase": "Test SDF Network ; September 2015"}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
                request.method == HttpMethod.Post -> {
                    val contentType = request.body.contentType?.toString() ?: ""
                    contentTypeVerified = contentType.contains("application/x-www-form-urlencoded")
                    respond(
                        content = """{"token": "$SUCCESS_JWT_TOKEN"}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
                else -> {
                    respond(
                        content = """{"error": "Not found"}""",
                        status = HttpStatusCode.NotFound,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
            }
        }

        val mockClient = HttpClient(mockEngine) {
            install(ContentNegotiation) {
                json(this@WebAuthForContractsTest.json)
            }
        }

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )
        webAuth.useFormUrlEncoded = true

        val clientSigner = KeyPair.random()
        val token = webAuth.jwtToken(
            clientAccountId = CLIENT_CONTRACT_ID,
            signers = listOf(clientSigner),
            homeDomain = DOMAIN,
            signatureExpirationLedger = 1000000L
        )

        assertEquals(SUCCESS_JWT_TOKEN, token.token)
        assertTrue(contentTypeVerified, "Content-Type should be application/x-www-form-urlencoded")
    }

    @Test
    fun testJsonContentTypeSuccess() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        var contentTypeVerified = false
        val mockEngine = MockEngine { request ->
            when {
                request.method == HttpMethod.Get -> {
                    respond(
                        content = """{"authorization_entries": "$challengeXdr", "network_passphrase": "Test SDF Network ; September 2015"}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
                request.method == HttpMethod.Post -> {
                    val contentType = request.body.contentType?.toString() ?: ""
                    contentTypeVerified = contentType.contains("application/json")
                    respond(
                        content = """{"token": "$SUCCESS_JWT_TOKEN"}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
                else -> {
                    respond(
                        content = """{"error": "Not found"}""",
                        status = HttpStatusCode.NotFound,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
            }
        }

        val mockClient = HttpClient(mockEngine) {
            install(ContentNegotiation) {
                json(this@WebAuthForContractsTest.json)
            }
        }

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )
        webAuth.useFormUrlEncoded = false

        val clientSigner = KeyPair.random()
        val token = webAuth.jwtToken(
            clientAccountId = CLIENT_CONTRACT_ID,
            signers = listOf(clientSigner),
            homeDomain = DOMAIN,
            signatureExpirationLedger = 1000000L
        )

        assertEquals(SUCCESS_JWT_TOKEN, token.token)
        assertTrue(contentTypeVerified, "Content-Type should be application/json")
    }

    // ============================================================================
    // Challenge Request Tests
    // ============================================================================

    @Test
    fun testDefaultHttpClientSendsClientIdentification() = runTest {
        // The client WebAuthForContracts builds when none is injected; the capture aborts the
        // request before any network access.
        val client = WebAuthForContracts.createDefaultHttpClient()

        try {
            assertSdkClientIdentification(captureFirstRequest(client, AUTH_SERVER))
        } finally {
            client.close()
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
    fun testGetChallenge_engineThrowable_wrappedAsSep45ChallengeRequestException() = runTest {
        // Given: an engine that reports a connectivity failure as a non-Exception
        // Throwable (the Kotlin/JS HTTP engine reports these as kotlin.Error)
        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = createThrowingMockClient(Error("Fail to fetch"))
        )

        // When/Then: the failure surfaces as the documented Sep45ChallengeRequestException.
        // The message and type are asserted instead of instance identity because the JVM
        // coroutine machinery copies exceptions for stack-trace recovery.
        val exception = assertFailsWith<Sep45ChallengeRequestException> {
            webAuth.getChallenge(CLIENT_CONTRACT_ID)
        }
        assertEquals("Fail to fetch", exception.errorMessage)
    }

    @Test
    fun testGetChallenge_engineCancellation_propagates() = runTest {
        // Given: an engine that throws a cancellation
        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = createThrowingMockClient(CancellationException("cancelled"))
        )

        // When/Then: cancellation propagates instead of being wrapped
        assertFailsWith<CancellationException> {
            webAuth.getChallenge(CLIENT_CONTRACT_ID)
        }
    }

    @Test
    fun testFromDomain_tomlFetchThrowable_wrappedAsSep45ChallengeRequestException() = runTest {
        // Given: fromDomain fetches the domain's stellar.toml with the supplied client, which
        // reports a connectivity failure as a non-Exception Throwable (Kotlin/JS reports these
        // as kotlin.Error)
        val exception = assertFailsWith<Sep45ChallengeRequestException> {
            WebAuthForContracts.fromDomain(
                domain = DOMAIN,
                network = Network.TESTNET,
                httpClient = createThrowingMockClient(Error("Fail to fetch"))
            )
        }
        // The failure is wrapped as Sep45ChallengeRequestException, preserving the message.
        assertEquals("Connection error: Fail to fetch", exception.errorMessage)
    }

    @Test
    fun testFromDomain_tomlFetchCancellation_propagates() = runTest {
        // Given: fromDomain's stellar.toml fetch is cancelled
        // When/Then: cancellation propagates instead of being wrapped
        assertFailsWith<CancellationException> {
            WebAuthForContracts.fromDomain(
                domain = DOMAIN,
                network = Network.TESTNET,
                httpClient = createThrowingMockClient(CancellationException("cancelled"))
            )
        }
    }

    // Routes the challenge request to a valid response but fails the client-domain
    // stellar.toml fetch, so jwtToken's client-domain resolution takes its failure arm.
    private fun clientDomainTomlThrowingClient(challengeXdr: String, tomlFailure: Throwable): HttpClient {
        val mockEngine = MockEngine { request ->
            when {
                request.url.encodedPath.contains(".well-known/stellar.toml") -> throw tomlFailure
                request.method == HttpMethod.Get -> respond(
                    content = """{"authorization_entries": "$challengeXdr", "network_passphrase": "Test SDF Network ; September 2015"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                else -> respond(
                    content = """{"error": "Not found"}""",
                    status = HttpStatusCode.NotFound,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
            }
        }
        return HttpClient(mockEngine) {
            install(ContentNegotiation) {
                json(this@WebAuthForContractsTest.json)
            }
        }
    }

    @Test
    fun testJwtToken_clientDomainTomlThrowable_wrappedAsSep45ChallengeRequestException() = runTest {
        // Given: the challenge is fetched successfully, but resolving the client domain's
        // SIGNING_KEY fails because the stellar.toml fetch reports a connectivity failure as a
        // non-Exception Throwable (Kotlin/JS reports these as kotlin.Error)
        val nonce = "test_nonce_${nonceCounter++}"
        val clientDomain = "client.example.com"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce,
            clientDomain = clientDomain,
            clientDomainAccount = KeyPair.random().getAccountId()
        )
        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = clientDomainTomlThrowingClient(challengeXdr, Error("Fail to fetch"))
        )

        val exception = assertFailsWith<Sep45ChallengeRequestException> {
            webAuth.jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                homeDomain = DOMAIN,
                clientDomain = clientDomain,
                clientDomainSigningDelegate = Sep45ClientDomainSigningDelegate { entryXdr -> entryXdr },
                signatureExpirationLedger = 1000000L
            )
        }
        assertTrue(exception.message?.contains(clientDomain) == true)
    }

    @Test
    fun testJwtToken_clientDomainTomlCancellation_propagates() = runTest {
        // Given: the client-domain stellar.toml fetch is cancelled
        val nonce = "test_nonce_${nonceCounter++}"
        val clientDomain = "client.example.com"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce,
            clientDomain = clientDomain,
            clientDomainAccount = KeyPair.random().getAccountId()
        )
        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = clientDomainTomlThrowingClient(challengeXdr, CancellationException("cancelled"))
        )

        assertFailsWith<CancellationException> {
            webAuth.jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                homeDomain = DOMAIN,
                clientDomain = clientDomain,
                clientDomainSigningDelegate = Sep45ClientDomainSigningDelegate { entryXdr -> entryXdr },
                signatureExpirationLedger = 1000000L
            )
        }
    }

    @Test
    fun testGetChallengeSuccess() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr", "network_passphrase": "Test SDF Network ; September 2015"}"""
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        val response = webAuth.getChallenge(CLIENT_CONTRACT_ID)

        assertNotNull(response.authorizationEntries)
        assertEquals("Test SDF Network ; September 2015", response.networkPassphrase)
    }

    @Test
    fun testGetChallengeError() = runTest {
        val mockClient = createMockClient(
            challengeResponse = """{"error": "Invalid account"}""",
            challengeStatusCode = HttpStatusCode.BadRequest
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        val exception = assertFailsWith<Sep45ChallengeRequestException> {
            webAuth.getChallenge(CLIENT_CONTRACT_ID)
        }

        assertEquals(400, exception.statusCode)
    }

    @Test
    fun testGetChallengeTimeout() = runTest {
        val mockClient = createMockClient(
            challengeResponse = "Gateway Timeout",
            challengeStatusCode = HttpStatusCode.GatewayTimeout
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        assertFailsWith<Sep45TimeoutException> {
            webAuth.getChallenge(CLIENT_CONTRACT_ID)
        }
    }

    @Test
    fun testChallengeWithClientDomain() = runTest {
        val clientDomain = "wallet.example.com"
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce,
            clientDomain = clientDomain
        )

        var clientDomainParam: String? = null
        val mockEngine = MockEngine { request ->
            if (request.method == HttpMethod.Get) {
                clientDomainParam = request.url.parameters["client_domain"]
                respond(
                    content = """{"authorization_entries": "$challengeXdr"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
            } else {
                respond(
                    content = """{"error": "Not found"}""",
                    status = HttpStatusCode.NotFound,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
            }
        }

        val mockClient = HttpClient(mockEngine) {
            install(ContentNegotiation) {
                json(this@WebAuthForContractsTest.json)
            }
        }

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        webAuth.getChallenge(CLIENT_CONTRACT_ID, clientDomain = clientDomain)

        assertEquals(clientDomain, clientDomainParam)
    }

    // ============================================================================
    // Token Submission Tests
    // ============================================================================

    @Test
    fun testSendSignedChallengeSuccess() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        val mockClient = createMockClient(
            tokenResponse = """{"token": "$SUCCESS_JWT_TOKEN"}"""
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        val entries = webAuth.decodeAuthorizationEntries(challengeXdr)
        val token = webAuth.sendSignedChallenge(entries)

        assertEquals(SUCCESS_JWT_TOKEN, token.token)
    }

    @Test
    fun testSendSignedChallenge_engineThrowable_wrappedAsSep45TokenSubmissionException() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        // Given: an engine that reports a connectivity failure as a non-Exception
        // Throwable (the Kotlin/JS HTTP engine reports these as kotlin.Error)
        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = createThrowingMockClient(Error("Fail to fetch"))
        )

        // decodeAuthorizationEntries is a local decode and does not touch the network.
        val entries = webAuth.decodeAuthorizationEntries(challengeXdr)

        // When/Then: the failure surfaces as the documented Sep45TokenSubmissionException.
        // The message and type are asserted instead of instance identity because the JVM
        // coroutine machinery copies exceptions for stack-trace recovery.
        val exception = assertFailsWith<Sep45TokenSubmissionException> {
            webAuth.sendSignedChallenge(entries)
        }
        assertEquals("Fail to fetch", exception.errorMessage)
    }

    @Test
    fun testSendSignedChallenge_engineCancellation_propagates() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        // Given: an engine that throws a cancellation
        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = createThrowingMockClient(CancellationException("cancelled"))
        )

        val entries = webAuth.decodeAuthorizationEntries(challengeXdr)

        // When/Then: cancellation propagates instead of being wrapped
        assertFailsWith<CancellationException> {
            webAuth.sendSignedChallenge(entries)
        }
    }

    @Test
    fun testSendSignedChallengeError() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        val mockClient = createMockClient(
            tokenResponse = """{"error": "Invalid signature"}""",
            tokenStatusCode = HttpStatusCode.BadRequest
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        val entries = webAuth.decodeAuthorizationEntries(challengeXdr)

        val exception = assertFailsWith<Sep45TokenSubmissionException> {
            webAuth.sendSignedChallenge(entries)
        }

        assertEquals(400, exception.statusCode)
    }

    @Test
    fun testSendSignedChallengeTimeout() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        val mockClient = createMockClient(
            tokenResponse = "Gateway Timeout",
            tokenStatusCode = HttpStatusCode.GatewayTimeout
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        val entries = webAuth.decodeAuthorizationEntries(challengeXdr)

        assertFailsWith<Sep45TimeoutException> {
            webAuth.sendSignedChallenge(entries)
        }
    }

    // ============================================================================
    // Factory Tests
    // ============================================================================

    @Test
    fun testFromDomainSuccess() = runTest {
        val stellarToml = """
            WEB_AUTH_FOR_CONTRACTS_ENDPOINT="https://auth.example.com/auth"
            WEB_AUTH_CONTRACT_ID="$WEB_AUTH_CONTRACT_ID"
            SIGNING_KEY="$SERVER_ACCOUNT_ID"
        """.trimIndent()

        val mockClient = createMockClient(stellarTomlResponse = stellarToml)

        val webAuth = WebAuthForContracts.fromDomain(
            domain = "example.com",
            network = Network.TESTNET,
            httpClient = mockClient
        )

        assertNotNull(webAuth)
        assertEquals("https://auth.example.com/auth", webAuth.authEndpoint)
        assertEquals(WEB_AUTH_CONTRACT_ID, webAuth.webAuthContractId)
        assertEquals(SERVER_ACCOUNT_ID, webAuth.serverSigningKey)
        assertNull(webAuth.sorobanRpcUrl)
    }

    @Test
    fun testFromDomainPassesSorobanRpcUrl() = runTest {
        val stellarToml = """
            WEB_AUTH_FOR_CONTRACTS_ENDPOINT="https://auth.example.com/auth"
            WEB_AUTH_CONTRACT_ID="$WEB_AUTH_CONTRACT_ID"
            SIGNING_KEY="$SERVER_ACCOUNT_ID"
        """.trimIndent()

        val webAuth = WebAuthForContracts.fromDomain(
            domain = "example.com",
            network = Network.PUBLIC,
            httpClient = createMockClient(stellarTomlResponse = stellarToml),
            sorobanRpcUrl = RPC_URL
        )

        assertEquals(RPC_URL, webAuth.sorobanRpcUrl)
    }

    @Test
    fun testFromDomainNoEndpoint() = runTest {
        val stellarToml = """
            WEB_AUTH_CONTRACT_ID="$WEB_AUTH_CONTRACT_ID"
            SIGNING_KEY="$SERVER_ACCOUNT_ID"
        """.trimIndent()

        val mockClient = createMockClient(stellarTomlResponse = stellarToml)

        assertFailsWith<Sep45NoEndpointException> {
            WebAuthForContracts.fromDomain(
                domain = "example.com",
                network = Network.TESTNET,
                httpClient = mockClient
            )
        }
    }

    @Test
    fun testFromDomainNoContractId() = runTest {
        val stellarToml = """
            WEB_AUTH_FOR_CONTRACTS_ENDPOINT="https://auth.example.com/auth"
            SIGNING_KEY="$SERVER_ACCOUNT_ID"
        """.trimIndent()

        val mockClient = createMockClient(stellarTomlResponse = stellarToml)

        assertFailsWith<Sep45NoContractIdException> {
            WebAuthForContracts.fromDomain(
                domain = "example.com",
                network = Network.TESTNET,
                httpClient = mockClient
            )
        }
    }

    @Test
    fun testFromDomainNoSigningKey() = runTest {
        val stellarToml = """
            WEB_AUTH_FOR_CONTRACTS_ENDPOINT="https://auth.example.com/auth"
            WEB_AUTH_CONTRACT_ID="$WEB_AUTH_CONTRACT_ID"
        """.trimIndent()

        val mockClient = createMockClient(stellarTomlResponse = stellarToml)

        assertFailsWith<Sep45NoSigningKeyException> {
            WebAuthForContracts.fromDomain(
                domain = "example.com",
                network = Network.TESTNET,
                httpClient = mockClient
            )
        }
    }

    // ============================================================================
    // Constructor Validation Tests
    // ============================================================================

    @Test
    fun testInvalidContractIdFormat() {
        assertFailsWith<IllegalArgumentException> {
            WebAuthForContracts(
                authEndpoint = AUTH_SERVER,
                webAuthContractId = SERVER_ACCOUNT_ID, // G... instead of C...
                serverSigningKey = SERVER_ACCOUNT_ID,
                serverHomeDomain = DOMAIN,
                network = Network.TESTNET
            )
        }
    }

    @Test
    fun testInvalidSigningKeyFormat() {
        assertFailsWith<IllegalArgumentException> {
            WebAuthForContracts(
                authEndpoint = AUTH_SERVER,
                webAuthContractId = WEB_AUTH_CONTRACT_ID,
                serverSigningKey = WEB_AUTH_CONTRACT_ID, // C... instead of G...
                serverHomeDomain = DOMAIN,
                network = Network.TESTNET
            )
        }
    }

    @Test
    fun testInvalidAuthEndpoint() {
        // "not-a-url" may be accepted by Url parser as a relative URL,
        // so use a URL without a host to trigger validation failure
        assertFailsWith<IllegalArgumentException> {
            WebAuthForContracts(
                authEndpoint = "://invalid",
                webAuthContractId = WEB_AUTH_CONTRACT_ID,
                serverSigningKey = SERVER_ACCOUNT_ID,
                serverHomeDomain = DOMAIN,
                network = Network.TESTNET
            )
        }
    }

    @Test
    fun testEmptyHomeDomain() {
        assertFailsWith<IllegalArgumentException> {
            WebAuthForContracts(
                authEndpoint = AUTH_SERVER,
                webAuthContractId = WEB_AUTH_CONTRACT_ID,
                serverSigningKey = SERVER_ACCOUNT_ID,
                serverHomeDomain = "",
                network = Network.TESTNET
            )
        }
    }

    // ============================================================================
    // Input Validation Tests
    // ============================================================================

    @Test
    fun testInvalidClientAccountFormat() = runTest {
        val mockClient = createMockClient()

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        assertFailsWith<IllegalArgumentException> {
            webAuth.jwtToken(
                clientAccountId = SERVER_ACCOUNT_ID, // G... instead of C...
                signers = listOf(KeyPair.random()),
                signatureExpirationLedger = 1000000L
            )
        }
    }

    @Test
    fun testClientDomainWithoutSigningMechanism() = runTest {
        val mockClient = createMockClient()

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        assertFailsWith<Sep45MissingClientDomainException> {
            webAuth.jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                clientDomain = "wallet.example.com",
                // Missing both clientDomainAccountKeyPair and clientDomainSigningDelegate
                signatureExpirationLedger = 1000000L
            )
        }
    }

    @Test
    fun testBothKeyPairAndDelegateProvided() = runTest {
        val mockClient = createMockClient()

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        val delegate = Sep45ClientDomainSigningDelegate { it }

        assertFailsWith<Sep45MissingClientDomainException> {
            webAuth.jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                clientDomain = "wallet.example.com",
                clientDomainAccountKeyPair = KeyPair.random(),
                clientDomainSigningDelegate = delegate,
                signatureExpirationLedger = 1000000L
            )
        }
    }

    // ============================================================================
    // Challenge Validation Tests
    // ============================================================================

    @Test
    fun testInvalidContractAddress() = runTest {
        val wrongContractId = "CCJCTOZFKPNTFLMORB7RBNKDQU42PBKGVTI4DIWVEMUCXRHWCYXGRRV7"
        val nonce = "test_nonce_${nonceCounter++}"

        val serverKeyPair = KeyPair.fromSecretSeed(SERVER_SECRET_SEED)
        val argsMap = buildArgsMap(
            account = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        var serverEntry = buildAuthEntry(
            credentialsAddress = SERVER_ACCOUNT_ID,
            contractId = wrongContractId, // Wrong contract!
            functionName = "web_auth_verify",
            argsMap = argsMap,
            nonce = 12345L,
            expirationLedger = 1000000L
        )
        serverEntry = signEntry(serverEntry, serverKeyPair)

        val clientEntry = buildAuthEntry(
            credentialsAddress = CLIENT_CONTRACT_ID,
            contractId = wrongContractId,
            functionName = "web_auth_verify",
            argsMap = argsMap,
            nonce = 12346L,
            expirationLedger = 1000000L
        )

        val challengeXdr = encodeAuthEntries(listOf(serverEntry, clientEntry))

        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr"}"""
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        assertFailsWith<Sep45InvalidContractAddressException> {
            webAuth.jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                homeDomain = DOMAIN,
                signatureExpirationLedger = 1000000L
            )
        }
    }

    @Test
    fun testInvalidFunctionName() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"

        val serverKeyPair = KeyPair.fromSecretSeed(SERVER_SECRET_SEED)
        val argsMap = buildArgsMap(
            account = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        var serverEntry = buildAuthEntry(
            credentialsAddress = SERVER_ACCOUNT_ID,
            contractId = WEB_AUTH_CONTRACT_ID,
            functionName = "wrong_function", // Wrong function!
            argsMap = argsMap,
            nonce = 12345L,
            expirationLedger = 1000000L
        )
        serverEntry = signEntry(serverEntry, serverKeyPair)

        val clientEntry = buildAuthEntry(
            credentialsAddress = CLIENT_CONTRACT_ID,
            contractId = WEB_AUTH_CONTRACT_ID,
            functionName = "wrong_function",
            argsMap = argsMap,
            nonce = 12346L,
            expirationLedger = 1000000L
        )

        val challengeXdr = encodeAuthEntries(listOf(serverEntry, clientEntry))

        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr"}"""
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        assertFailsWith<Sep45InvalidFunctionNameException> {
            webAuth.jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                homeDomain = DOMAIN,
                signatureExpirationLedger = 1000000L
            )
        }
    }

    @Test
    fun testMissingServerEntry() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"

        val argsMap = buildArgsMap(
            account = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        // Only client entry, no server entry
        val clientEntry = buildAuthEntry(
            credentialsAddress = CLIENT_CONTRACT_ID,
            contractId = WEB_AUTH_CONTRACT_ID,
            functionName = "web_auth_verify",
            argsMap = argsMap,
            nonce = 12346L,
            expirationLedger = 1000000L
        )

        val challengeXdr = encodeAuthEntries(listOf(clientEntry))

        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr"}"""
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        assertFailsWith<Sep45MissingServerEntryException> {
            webAuth.jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                homeDomain = DOMAIN,
                signatureExpirationLedger = 1000000L
            )
        }
    }

    @Test
    fun testMissingClientEntry() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"

        val serverKeyPair = KeyPair.fromSecretSeed(SERVER_SECRET_SEED)
        val argsMap = buildArgsMap(
            account = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        // Only server entry, no client entry
        var serverEntry = buildAuthEntry(
            credentialsAddress = SERVER_ACCOUNT_ID,
            contractId = WEB_AUTH_CONTRACT_ID,
            functionName = "web_auth_verify",
            argsMap = argsMap,
            nonce = 12345L,
            expirationLedger = 1000000L
        )
        serverEntry = signEntry(serverEntry, serverKeyPair)

        val challengeXdr = encodeAuthEntries(listOf(serverEntry))

        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr"}"""
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        assertFailsWith<Sep45MissingClientEntryException> {
            webAuth.jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                homeDomain = DOMAIN,
                signatureExpirationLedger = 1000000L
            )
        }
    }

    @Test
    fun testInvalidServerSignature() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"

        // Build challenge without signing server entry
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce,
            signServerEntry = false // No server signature
        )

        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr"}"""
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        assertFailsWith<Sep45InvalidServerSignatureException> {
            webAuth.jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                homeDomain = DOMAIN,
                signatureExpirationLedger = 1000000L
            )
        }
    }

    @Test
    fun testInvalidNonce() = runTest {
        val serverKeyPair = KeyPair.fromSecretSeed(SERVER_SECRET_SEED)

        val argsMap1 = buildArgsMap(
            account = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = "nonce_1"
        )

        val argsMap2 = buildArgsMap(
            account = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = "nonce_2" // Different nonce!
        )

        // Server entry with nonce_1
        var serverEntry = buildAuthEntry(
            credentialsAddress = SERVER_ACCOUNT_ID,
            contractId = WEB_AUTH_CONTRACT_ID,
            functionName = "web_auth_verify",
            argsMap = argsMap1,
            nonce = 12345L,
            expirationLedger = 1000000L
        )
        serverEntry = signEntry(serverEntry, serverKeyPair)

        // Client entry with nonce_2 (different!)
        val clientEntry = buildAuthEntry(
            credentialsAddress = CLIENT_CONTRACT_ID,
            contractId = WEB_AUTH_CONTRACT_ID,
            functionName = "web_auth_verify",
            argsMap = argsMap2,
            nonce = 12346L,
            expirationLedger = 1000000L
        )

        val challengeXdr = encodeAuthEntries(listOf(serverEntry, clientEntry))

        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr"}"""
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        assertFailsWith<Sep45InvalidNonceException> {
            webAuth.jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                homeDomain = DOMAIN,
                signatureExpirationLedger = 1000000L
            )
        }
    }

    @Test
    fun testInvalidHomeDomain() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val serverKeyPair = KeyPair.fromSecretSeed(SERVER_SECRET_SEED)

        val argsMap = buildArgsMap(
            account = CLIENT_CONTRACT_ID,
            homeDomain = "wrong.domain.com", // Wrong domain!
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        var serverEntry = buildAuthEntry(
            credentialsAddress = SERVER_ACCOUNT_ID,
            contractId = WEB_AUTH_CONTRACT_ID,
            functionName = "web_auth_verify",
            argsMap = argsMap,
            nonce = 12345L,
            expirationLedger = 1000000L
        )
        serverEntry = signEntry(serverEntry, serverKeyPair)

        val clientEntry = buildAuthEntry(
            credentialsAddress = CLIENT_CONTRACT_ID,
            contractId = WEB_AUTH_CONTRACT_ID,
            functionName = "web_auth_verify",
            argsMap = argsMap,
            nonce = 12346L,
            expirationLedger = 1000000L
        )

        val challengeXdr = encodeAuthEntries(listOf(serverEntry, clientEntry))

        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr"}"""
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        assertFailsWith<Sep45InvalidHomeDomainException> {
            webAuth.jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                homeDomain = DOMAIN,
                signatureExpirationLedger = 1000000L
            )
        }
    }

    @Test
    fun testInvalidWebAuthDomain() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val serverKeyPair = KeyPair.fromSecretSeed(SERVER_SECRET_SEED)

        val argsMap = buildArgsMap(
            account = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "wrong.auth.stellar.org", // Wrong web auth domain!
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        var serverEntry = buildAuthEntry(
            credentialsAddress = SERVER_ACCOUNT_ID,
            contractId = WEB_AUTH_CONTRACT_ID,
            functionName = "web_auth_verify",
            argsMap = argsMap,
            nonce = 12345L,
            expirationLedger = 1000000L
        )
        serverEntry = signEntry(serverEntry, serverKeyPair)

        val clientEntry = buildAuthEntry(
            credentialsAddress = CLIENT_CONTRACT_ID,
            contractId = WEB_AUTH_CONTRACT_ID,
            functionName = "web_auth_verify",
            argsMap = argsMap,
            nonce = 12346L,
            expirationLedger = 1000000L
        )

        val challengeXdr = encodeAuthEntries(listOf(serverEntry, clientEntry))

        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr"}"""
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        assertFailsWith<Sep45InvalidWebAuthDomainException> {
            webAuth.jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                homeDomain = DOMAIN,
                signatureExpirationLedger = 1000000L
            )
        }
    }

    @Test
    fun testInvalidAccount() = runTest {
        val wrongClientAccount = "CBMKBASJGUKV26JB55OKZW3G3PGQ4C7PLRH6L2RW74PYUTE22Y4KFW56"
        val nonce = "test_nonce_${nonceCounter++}"
        val serverKeyPair = KeyPair.fromSecretSeed(SERVER_SECRET_SEED)

        val argsMap = buildArgsMap(
            account = wrongClientAccount, // Wrong client account in args!
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        var serverEntry = buildAuthEntry(
            credentialsAddress = SERVER_ACCOUNT_ID,
            contractId = WEB_AUTH_CONTRACT_ID,
            functionName = "web_auth_verify",
            argsMap = argsMap,
            nonce = 12345L,
            expirationLedger = 1000000L
        )
        serverEntry = signEntry(serverEntry, serverKeyPair)

        val clientEntry = buildAuthEntry(
            credentialsAddress = CLIENT_CONTRACT_ID,
            contractId = WEB_AUTH_CONTRACT_ID,
            functionName = "web_auth_verify",
            argsMap = argsMap,
            nonce = 12346L,
            expirationLedger = 1000000L
        )

        val challengeXdr = encodeAuthEntries(listOf(serverEntry, clientEntry))

        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr"}"""
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        assertFailsWith<Sep45InvalidAccountException> {
            webAuth.jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                homeDomain = DOMAIN,
                signatureExpirationLedger = 1000000L
            )
        }
    }

    @Test
    fun testSubInvocationsFound() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val serverKeyPair = KeyPair.fromSecretSeed(SERVER_SECRET_SEED)

        val argsMap = buildArgsMap(
            account = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        // Create a sub-invocation
        val subContractFn = InvokeContractArgsXdr(
            contractAddress = Address(WEB_AUTH_CONTRACT_ID).toSCAddress(),
            functionName = SCSymbolXdr("some_other_function"),
            args = emptyList()
        )
        val subFunction = SorobanAuthorizedFunctionXdr.ContractFn(subContractFn)
        val subInvocation = SorobanAuthorizedInvocationXdr(
            function = subFunction,
            subInvocations = emptyList()
        )

        // Server entry with sub-invocations (invalid)
        var serverEntry = buildAuthEntry(
            credentialsAddress = SERVER_ACCOUNT_ID,
            contractId = WEB_AUTH_CONTRACT_ID,
            functionName = "web_auth_verify",
            argsMap = argsMap,
            nonce = 12345L,
            expirationLedger = 1000000L,
            subInvocations = listOf(subInvocation)
        )
        serverEntry = signEntry(serverEntry, serverKeyPair)

        val challengeXdr = encodeAuthEntries(listOf(serverEntry))

        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr"}"""
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        assertFailsWith<Sep45SubInvocationsFoundException> {
            webAuth.jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                homeDomain = DOMAIN,
                signatureExpirationLedger = 1000000L
            )
        }
    }

    @Test
    fun testInvalidClientDomainAccount() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val clientDomain = "client.example.com"
        val wrongClientDomainAccount = KeyPair.random().getAccountId()
        val actualClientDomainKeyPair = KeyPair.random()

        // Challenge has wrong client domain account
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce,
            clientDomain = clientDomain,
            clientDomainAccount = wrongClientDomainAccount
        )

        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr", "network_passphrase": "Test SDF Network ; September 2015"}"""
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        assertFailsWith<Sep45InvalidArgsException> {
            webAuth.jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                homeDomain = DOMAIN,
                clientDomain = clientDomain,
                clientDomainAccountKeyPair = actualClientDomainKeyPair,
                signatureExpirationLedger = 1000000L
            )
        }
    }

    @Test
    fun testInvalidNetworkPassphrase() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr", "network_passphrase": "Wrong Network Passphrase"}"""
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        assertFailsWith<Sep45InvalidNetworkPassphraseException> {
            webAuth.jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                homeDomain = DOMAIN,
                signatureExpirationLedger = 1000000L
            )
        }
    }

    // ============================================================================
    // Helper Method Tests
    // ============================================================================

    @Test
    fun testEncodeDecodeAuthorizationEntries() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val argsMap = buildArgsMap(
            account = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        val entry = buildAuthEntry(
            credentialsAddress = SERVER_ACCOUNT_ID,
            contractId = WEB_AUTH_CONTRACT_ID,
            functionName = "web_auth_verify",
            argsMap = argsMap,
            nonce = 12345L,
            expirationLedger = 1000000L
        )

        val mockClient = createMockClient()
        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        val encoded = webAuth.encodeAuthorizationEntries(listOf(entry))
        val decoded = webAuth.decodeAuthorizationEntries(encoded)

        assertEquals(1, decoded.size)
    }

    @Test
    fun testDecodeEmptyAuthorizationEntries() {
        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET
        )

        // "AAAAAA==" is the count 0 with no entries following
        assertEquals(emptyList(), webAuth.decodeAuthorizationEntries("AAAAAA=="))
    }

    @Test
    fun testDecodeAuthorizationEntriesRejectsHostileCount() {
        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET
        )

        // "QAAAAA==" is the count 0x40000000 with no entries following
        val exception = assertFailsWith<Sep45InvalidArgsException> {
            webAuth.decodeAuthorizationEntries("QAAAAA==")
        }
        assertTrue(
            exception.message.orEmpty().contains("XDR array count 1073741824"),
            "Message should name the rejected count, got: ${exception.message}"
        )
    }

    @Test
    fun testAuthTokenParsing() {
        val token = Sep45AuthToken.parse(SUCCESS_JWT_TOKEN)

        assertEquals(SUCCESS_JWT_TOKEN, token.token)
        assertEquals(CLIENT_CONTRACT_ID, token.account)
        assertEquals(DOMAIN, token.issuer)
        assertTrue(token.issuedAt > 0)
        assertTrue(token.expiresAt > token.issuedAt)
    }

    @Test
    fun testChallengeResponseParsing() {
        val jsonString = """{"authorization_entries": "AAAA", "network_passphrase": "Test SDF Network ; September 2015"}"""
        val response = Sep45ChallengeResponse.fromJson(jsonString)

        assertEquals("AAAA", response.authorizationEntries)
        assertEquals("Test SDF Network ; September 2015", response.networkPassphrase)
    }

    @Test
    fun testChallengeResponseParsingCamelCase() {
        // Test camelCase field names
        val jsonString = """{"authorizationEntries": "BBBB", "networkPassphrase": "Public Global Stellar Network ; September 2015"}"""
        val response = Sep45ChallengeResponse.fromJson(jsonString)

        assertEquals("BBBB", response.authorizationEntries)
        assertEquals("Public Global Stellar Network ; September 2015", response.networkPassphrase)
    }

    // ============================================================================
    // Additional Edge Case Tests
    // ============================================================================

    @Test
    fun testUnknownResponseCode() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr"}""",
            tokenResponse = "Internal Server Error",
            tokenStatusCode = HttpStatusCode.InternalServerError
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        assertFailsWith<Sep45UnknownResponseException> {
            webAuth.jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                homeDomain = DOMAIN,
                signatureExpirationLedger = 1000000L
            )
        }
    }

    @Test
    fun testEmptyAuthorizationEntries() = runTest {
        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": null}"""
        )

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

        // When authorization_entries is null, the SDK throws Sep45InvalidArgsException
        // because it cannot decode empty/null entries
        assertFailsWith<Sep45InvalidArgsException> {
            webAuth.jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                homeDomain = DOMAIN,
                signatureExpirationLedger = 1000000L
            )
        }
    }

    @Test
    fun testPublicNetworkConstruction() {
        // Test that WebAuthForContracts can be constructed with PUBLIC network
        // The full flow is tested in integration tests
        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.PUBLIC
        )

        assertNotNull(webAuth)
    }

    @Test
    fun testCustomHttpHeaders() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        var customHeaderReceived = false
        val mockEngine = MockEngine { request ->
            if (request.headers["X-Custom-Header"] == "test-value") {
                customHeaderReceived = true
            }

            when {
                request.method == HttpMethod.Get -> {
                    respond(
                        content = """{"authorization_entries": "$challengeXdr", "network_passphrase": "Test SDF Network ; September 2015"}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
                request.method == HttpMethod.Post -> {
                    respond(
                        content = """{"token": "$SUCCESS_JWT_TOKEN"}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
                else -> {
                    respond(
                        content = """{"error": "Not found"}""",
                        status = HttpStatusCode.NotFound,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
            }
        }

        val mockClient = HttpClient(mockEngine) {
            install(ContentNegotiation) {
                json(this@WebAuthForContractsTest.json)
            }
        }

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient,
            httpRequestHeaders = mapOf("X-Custom-Header" to "test-value")
        )

        val token = webAuth.jwtToken(
            clientAccountId = CLIENT_CONTRACT_ID,
            signers = listOf(KeyPair.random()),
            homeDomain = DOMAIN,
            signatureExpirationLedger = 1000000L
        )

        assertEquals(SUCCESS_JWT_TOKEN, token.token)
        assertTrue(customHeaderReceived, "Custom header should have been sent")
    }

    private fun webAuthWith(mockClient: HttpClient? = null): WebAuthForContracts =
        WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient
        )

    @Test
    fun testChallengeResponseWithoutAuthorizationEntriesRejected() = runTest {
        // A 200 response that omits authorization_entries entirely
        val mockClient = createMockClient(
            challengeResponse = """{"network_passphrase": "Test SDF Network ; September 2015"}""",
            tokenResponse = """{"token": "$SUCCESS_JWT_TOKEN"}"""
        )

        val exception = assertFailsWith<Sep45ChallengeRequestException> {
            webAuthWith(mockClient).jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                homeDomain = DOMAIN,
                signatureExpirationLedger = 1000000L
            )
        }

        assertTrue(exception.message?.contains("authorization_entries") == true)
    }

    @Test
    fun testChallengeResponseWithMalformedJsonRejected() = runTest {
        val mockClient = createMockClient(challengeResponse = "{ not valid json")

        val exception = assertFailsWith<Sep45ChallengeRequestException> {
            webAuthWith(mockClient).getChallenge(CLIENT_CONTRACT_ID)
        }

        assertEquals(200, exception.statusCode)
        assertTrue(exception.message?.contains("Failed to parse challenge response") == true)
    }

    @Test
    fun testGetChallengeNotFoundReportsEndpoint() = runTest {
        val mockClient = createMockClient(
            challengeResponse = "",
            challengeStatusCode = HttpStatusCode.NotFound
        )

        val exception = assertFailsWith<Sep45ChallengeRequestException> {
            webAuthWith(mockClient).getChallenge(CLIENT_CONTRACT_ID)
        }

        assertEquals(404, exception.statusCode)
        assertTrue(exception.errorMessage?.contains(AUTH_SERVER) == true)
    }

    @Test
    fun testGetChallengeBadRequestReportsServerDetail() = runTest {
        val mockClient = createMockClient(
            challengeResponse = """{"error": "account is required"}""",
            challengeStatusCode = HttpStatusCode.BadRequest
        )

        val exception = assertFailsWith<Sep45ChallengeRequestException> {
            webAuthWith(mockClient).getChallenge(CLIENT_CONTRACT_ID)
        }

        assertEquals(400, exception.statusCode)
        assertEquals("account is required", exception.errorMessage)
    }

    @Test
    fun testGetChallengeRefusalReportsErrorStringOrWholeBody() = runTest {
        val expectedByBody = mapOf(
            """{"error": "account not allowed"}""" to "account not allowed",
            """{"error": "a \"quoted\" text", "code": 7}""" to "a \"quoted\" text",
            """{"error": 42}""" to """{"error": 42}""",
            """{"error": null}""" to """{"error": null}""",
            """{"error": {"message": "nested"}}""" to """{"error": {"message": "nested"}}""",
            """{"message": "no error field"}""" to """{"message": "no error field"}""",
            """["error"]""" to """["error"]""",
            """{"error": "account not allowed"""" to """{"error": "account not allowed"""",
            """{error: "unquoted key"}""" to """{error: "unquoted key"}""",
            "plain text" to "plain text",
            "" to ""
        )

        for (status in listOf(HttpStatusCode.BadRequest, HttpStatusCode.Forbidden)) {
            for ((body, expected) in expectedByBody) {
                val exception = assertFailsWith<Sep45ChallengeRequestException> {
                    webAuthWith(createMockClient(challengeResponse = body, challengeStatusCode = status))
                        .getChallenge(CLIENT_CONTRACT_ID)
                }
                assertEquals(status.value, exception.statusCode)
                assertEquals(expected, exception.errorMessage, "HTTP ${status.value} with body: $body")
            }
        }
    }

    @Test
    fun testClientDomainTomlWithoutSigningKeyRejected() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val clientDomainKeyPair = KeyPair.random()
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce,
            clientDomain = "client.example.com",
            clientDomainAccount = clientDomainKeyPair.getAccountId()
        )

        // The client domain's stellar.toml is reachable but publishes no SIGNING_KEY
        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr", "network_passphrase": "Test SDF Network ; September 2015"}""",
            tokenResponse = """{"token": "$SUCCESS_JWT_TOKEN"}""",
            stellarTomlResponse = """WEB_AUTH_ENDPOINT="https://client.example.com/auth""""
        )

        val delegate = Sep45ClientDomainSigningDelegate { it }

        val exception = assertFailsWith<Sep45NoSigningKeyException> {
            webAuthWith(mockClient).jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                homeDomain = DOMAIN,
                clientDomain = "client.example.com",
                clientDomainSigningDelegate = delegate,
                signatureExpirationLedger = 1000000L
            )
        }

        assertTrue(exception.message?.contains("client.example.com") == true)
    }

    @Test
    fun testTokenResponseWithMalformedJsonRejected() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr", "network_passphrase": "Test SDF Network ; September 2015"}""",
            tokenResponse = "{ not valid json"
        )

        val exception = assertFailsWith<Sep45TokenSubmissionException> {
            webAuthWith(mockClient).jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                homeDomain = DOMAIN,
                signatureExpirationLedger = 1000000L
            )
        }

        assertEquals(200, exception.statusCode)
        assertTrue(exception.message?.contains("Failed to parse token response") == true)
    }

    @Test
    fun testTokenResponseWithoutTokenFieldRejected() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        // Neither token nor error is present in the 200 body
        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr", "network_passphrase": "Test SDF Network ; September 2015"}""",
            tokenResponse = """{"status": "ok"}"""
        )

        val exception = assertFailsWith<Sep45TokenSubmissionException> {
            webAuthWith(mockClient).jwtToken(
                clientAccountId = CLIENT_CONTRACT_ID,
                signers = listOf(KeyPair.random()),
                homeDomain = DOMAIN,
                signatureExpirationLedger = 1000000L
            )
        }

        assertEquals(200, exception.statusCode)
        assertTrue(exception.message?.contains("Response missing token field") == true)
    }

    @Test
    fun testJsonSubmissionIncludesCustomHeaders() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        var postHeaderValue: String? = null
        val mockEngine = MockEngine { request ->
            when {
                request.method == HttpMethod.Get -> respond(
                    content = """{"authorization_entries": "$challengeXdr", "network_passphrase": "Test SDF Network ; September 2015"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
                else -> {
                    postHeaderValue = request.headers["X-Custom-Header"]
                    respond(
                        content = """{"token": "$SUCCESS_JWT_TOKEN"}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json")
                    )
                }
            }
        }

        val mockClient = HttpClient(mockEngine) {
            install(ContentNegotiation) {
                json(this@WebAuthForContractsTest.json)
            }
        }

        val webAuth = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = mockClient,
            httpRequestHeaders = mapOf("X-Custom-Header" to "json-submission")
        )
        webAuth.useFormUrlEncoded = false

        val token = webAuth.jwtToken(
            clientAccountId = CLIENT_CONTRACT_ID,
            signers = listOf(KeyPair.random()),
            homeDomain = DOMAIN,
            signatureExpirationLedger = 1000000L
        )

        assertEquals(SUCCESS_JWT_TOKEN, token.token)
        assertEquals("json-submission", postHeaderValue)
    }

    @Test
    fun testJwtTokenDefaultsToNoSigners() = runTest {
        val nonce = "test_nonce_${nonceCounter++}"
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = nonce
        )

        val mockClient = createMockClient(
            challengeResponse = """{"authorization_entries": "$challengeXdr", "network_passphrase": "Test SDF Network ; September 2015"}""",
            tokenResponse = """{"token": "$SUCCESS_JWT_TOKEN"}"""
        )

        // signers is omitted entirely and the client entry carries a ledger, so none is looked up
        val token = webAuthWith(mockClient).jwtToken(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN
        )

        assertEquals(SUCCESS_JWT_TOKEN, token.token)
    }

    // ============================================================================
    // Authorization Entry Signing Tests
    // ============================================================================

    private fun clientEntryFor(nonce: String, credentialsAddress: String): SorobanAuthorizationEntryXdr =
        buildAuthEntry(
            credentialsAddress = credentialsAddress,
            contractId = WEB_AUTH_CONTRACT_ID,
            functionName = "web_auth_verify",
            argsMap = buildArgsMap(
                account = CLIENT_CONTRACT_ID,
                homeDomain = DOMAIN,
                webAuthDomain = "auth.example.stellar.org",
                webAuthDomainAccount = SERVER_ACCOUNT_ID,
                nonce = nonce
            ),
            nonce = 12346L,
            expirationLedger = 1000000L
        )

    private fun addressCredentialsOf(entry: SorobanAuthorizationEntryXdr): SorobanAddressCredentialsXdr =
        assertIs<SorobanCredentialsXdr.Address>(entry.credentials).value

    private fun signatureCountOf(entry: SorobanAuthorizationEntryXdr): Int =
        assertIs<SCValXdr.Vec>(addressCredentialsOf(entry).signature).value?.value?.size ?: 0

    @Test
    fun testSignClientEntryWithoutExpirationLedgerKeepsLedgerOfEntry() = runTest {
        val entry = clientEntryFor("test_nonce_${nonceCounter++}", CLIENT_CONTRACT_ID)

        val signed = webAuthWith().signAuthorizationEntries(
            authEntries = listOf(entry),
            clientAccountId = CLIENT_CONTRACT_ID,
            signers = listOf(KeyPair.random()),
            signatureExpirationLedger = null
        )

        assertEquals(1000000u, addressCredentialsOf(signed[0]).signatureExpirationLedger.value)
        assertEquals(1, signatureCountOf(signed[0]))
    }

    @Test
    fun testSignClientDomainEntryWithKeyPairWithoutExpirationLedgerKeepsLedgerOfEntry() = runTest {
        val clientDomainKeyPair = KeyPair.random()
        val entry = clientEntryFor("test_nonce_${nonceCounter++}", clientDomainKeyPair.getAccountId())

        val signed = webAuthWith().signAuthorizationEntries(
            authEntries = listOf(entry),
            clientAccountId = CLIENT_CONTRACT_ID,
            signers = emptyList(),
            signatureExpirationLedger = null,
            clientDomainKeyPair = clientDomainKeyPair
        )

        assertEquals(1000000u, addressCredentialsOf(signed[0]).signatureExpirationLedger.value)
        assertEquals(1, signatureCountOf(signed[0]))
    }

    @Test
    fun testDelegateReceivesUnchangedEntryWhenNoExpirationLedgerGiven() = runTest {
        val clientDomainKeyPair = KeyPair.random()
        val entry = clientEntryFor("test_nonce_${nonceCounter++}", clientDomainKeyPair.getAccountId())

        var receivedExpirationLedger: UInt? = null
        val delegate = Sep45ClientDomainSigningDelegate { entryXdr ->
            val received = SorobanAuthorizationEntryXdr.fromXdrBase64(entryXdr)
            receivedExpirationLedger = addressCredentialsOf(received).signatureExpirationLedger.value
            Auth.authorizeEntry(
                entry = received,
                signer = clientDomainKeyPair,
                validUntilLedgerSeq = 1000000L,
                network = Network.TESTNET
            ).toXdrBase64()
        }

        val signed = webAuthWith().signAuthorizationEntries(
            authEntries = listOf(entry),
            clientAccountId = CLIENT_CONTRACT_ID,
            signers = emptyList(),
            signatureExpirationLedger = null,
            clientDomainAccountId = clientDomainKeyPair.getAccountId(),
            clientDomainSigningDelegate = delegate
        )

        // Without an expiration ledger the entry is handed to the delegate untouched
        assertEquals(1000000u, receivedExpirationLedger)
        assertEquals(1, signatureCountOf(signed[0]))
    }

    @Test
    fun testDelegateNotUsedWithoutResolvedClientDomainAccount() = runTest {
        val clientDomainKeyPair = KeyPair.random()
        val entry = clientEntryFor("test_nonce_${nonceCounter++}", clientDomainKeyPair.getAccountId())

        var delegateInvoked = false
        val delegate = Sep45ClientDomainSigningDelegate { entryXdr ->
            delegateInvoked = true
            entryXdr
        }

        val signed = webAuthWith().signAuthorizationEntries(
            authEntries = listOf(entry),
            clientAccountId = CLIENT_CONTRACT_ID,
            signers = emptyList(),
            signatureExpirationLedger = 1000L,
            clientDomainSigningDelegate = delegate
        )

        // Without a resolved client domain account the entry is passed through unsigned
        assertFalse(delegateInvoked)
        assertEquals(entry, signed[0])
    }

    @Test
    fun testSignWithoutSignersReturnsSignedClientEntryUnchanged() = runTest {
        val entry = signEntry(clientEntryFor("test_nonce_${nonceCounter++}", CLIENT_CONTRACT_ID), KeyPair.random())

        val signed = webAuthWith().signAuthorizationEntries(
            authEntries = listOf(entry),
            clientAccountId = CLIENT_CONTRACT_ID,
            signers = emptyList(),
            signatureExpirationLedger = 2000L
        )

        assertEquals(entry.toXdrBase64(), signed.single().toXdrBase64())
    }

    // ============================================================================
    // Expiration Ledger and RPC Server Tests
    // ============================================================================

    private val privateNetwork = Network("Private Network ; December 2026")
    private val testnetRpcUrl = "https://soroban-testnet.stellar.org"
    private val derivedLedger = 500_010u

    /**
     * Runs logins against a mock auth server and records the traffic. Every RPC server the SDK
     * creates is a mock whose latest ledger is 500,000, or that answers with [rpcError].
     */
    private inner class LoginRecorder(
        val network: Network,
        val sorobanRpcUrl: String? = null,
        val clientExpirationLedger: Long = 0L,
        val rpcError: String? = null
    ) {
        val authRequests = mutableListOf<HttpMethod>()
        val rpcUrls = mutableListOf<String>()
        var rpcRequests = 0
        var challengeEntries = emptyList<SorobanAuthorizationEntryXdr>()
        var submittedEntries = emptyList<SorobanAuthorizationEntryXdr>()

        suspend fun login(
            signers: List<KeyPair> = emptyList(),
            signatureExpirationLedger: Long? = null,
            clientAccountId: String = CLIENT_CONTRACT_ID,
            clientDomain: String? = null,
            clientDomainAccount: String? = null,
            clientDomainKeyPair: KeyPair? = null,
            clientDomainDelegate: Sep45ClientDomainSigningDelegate? = null
        ) {
            val challengeXdr = buildValidChallenge(
                clientAccountId = CLIENT_CONTRACT_ID,
                homeDomain = DOMAIN,
                webAuthDomain = "auth.example.stellar.org",
                webAuthDomainAccount = SERVER_ACCOUNT_ID,
                nonce = "test_nonce_${nonceCounter++}",
                clientDomain = clientDomain,
                clientDomainAccount = clientDomainAccount,
                clientExpirationLedger = clientExpirationLedger,
                network = network
            )
            challengeEntries = decodeAuthEntries(challengeXdr)

            val engine = MockEngine { request ->
                val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
                if (request.url.encodedPath.endsWith("stellar.toml")) {
                    respond("""SIGNING_KEY="$clientDomainAccount"""")
                } else {
                    authRequests += request.method
                    if (request.method == HttpMethod.Get) {
                        respond("""{"authorization_entries": "$challengeXdr"}""", headers = jsonHeaders)
                    } else {
                        val form = assertIs<FormDataContent>(request.body).formData
                        submittedEntries = decodeAuthEntries(assertNotNull(form["authorization_entries"]))
                        respond("""{"token": "$SUCCESS_JWT_TOKEN"}""", headers = jsonHeaders)
                    }
                }
            }
            val webAuth = WebAuthForContracts(
                authEndpoint = AUTH_SERVER,
                webAuthContractId = WEB_AUTH_CONTRACT_ID,
                serverSigningKey = SERVER_ACCOUNT_ID,
                serverHomeDomain = DOMAIN,
                network = network,
                httpClient = HttpClient(engine),
                sorobanRpcUrl = sorobanRpcUrl
            )
            val rpcServers = SorobanServerFactory { url ->
                rpcUrls += url
                createMockSorobanServer(errorMessage = rpcError, onRequest = { rpcRequests++ })
            }

            val token = withContext(rpcServers) {
                webAuth.jwtToken(
                    clientAccountId = clientAccountId,
                    signers = signers,
                    clientDomain = clientDomain,
                    clientDomainAccountKeyPair = clientDomainKeyPair,
                    clientDomainSigningDelegate = clientDomainDelegate,
                    signatureExpirationLedger = signatureExpirationLedger
                )
            }
            assertEquals(SUCCESS_JWT_TOKEN, token.token)
        }

        fun assertRpcTraffic(vararg urls: String) {
            assertEquals(urls.toList(), rpcUrls, "RPC servers on $network")
            assertEquals(urls.size, rpcRequests, "RPC requests on $network")
        }

        /** Asserts that the entry at [index] was sent as received, except for [ledger]. */
        fun assertSubmittedUnsigned(index: Int, ledger: UInt) {
            val received = challengeEntries[index]
            val expected = received.copy(
                credentials = SorobanCredentialsXdr.Address(
                    addressCredentialsOf(received).copy(signatureExpirationLedger = Uint32Xdr(ledger))
                )
            )
            assertEquals(ledger, addressCredentialsOf(submittedEntries[index]).signatureExpirationLedger.value)
            assertEquals(expected.toXdrBase64(), submittedEntries[index].toXdrBase64())
        }

        suspend fun assertSubmittedSigned(index: Int, ledger: UInt, signer: KeyPair) {
            assertEquals(ledger, addressCredentialsOf(submittedEntries[index]).signatureExpirationLedger.value)
            assertSingleSignatureVerifies(submittedEntries[index], signer, network)
        }

        fun assertServerEntryUnchanged() =
            assertEquals(challengeEntries[0].toXdrBase64(), submittedEntries[0].toXdrBase64())
    }

    @Test
    fun testSignersWithoutLedgerUseLatestLedgerOfRpcServer() = runTest {
        val cases = listOf(
            LoginRecorder(Network.TESTNET) to testnetRpcUrl,
            LoginRecorder(Network.TESTNET, RPC_URL) to RPC_URL,
            LoginRecorder(Network.PUBLIC, RPC_URL) to RPC_URL,
            LoginRecorder(privateNetwork, RPC_URL) to RPC_URL
        )
        for ((recorder, rpcUrl) in cases) {
            val signer = KeyPair.random()
            recorder.login(signers = listOf(signer))

            recorder.assertRpcTraffic(rpcUrl)
            recorder.assertServerEntryUnchanged()
            recorder.assertSubmittedSigned(1, derivedLedger, signer)
        }
    }

    @Test
    fun testSignersWithoutLedgerUseGivenServerOnNetworkWithoutDefault() = runTest {
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = "test_nonce_${nonceCounter++}",
            network = Network.PUBLIC
        )
        var submittedEntries = emptyList<SorobanAuthorizationEntryXdr>()
        val engine = MockEngine { request ->
            if (request.method == HttpMethod.Get) {
                respond("""{"authorization_entries": "$challengeXdr"}""")
            } else {
                val form = assertIs<FormDataContent>(request.body).formData
                submittedEntries = decodeAuthEntries(assertNotNull(form["authorization_entries"]))
                respond("""{"token": "$SUCCESS_JWT_TOKEN"}""")
            }
        }
        var rpcRequests = 0
        val signer = KeyPair.random()

        createMockSorobanServer(onRequest = { rpcRequests++ }).use { sorobanServer ->
            val token = WebAuthForContracts.createWithServer(
                authEndpoint = AUTH_SERVER,
                webAuthContractId = WEB_AUTH_CONTRACT_ID,
                serverSigningKey = SERVER_ACCOUNT_ID,
                serverHomeDomain = DOMAIN,
                network = Network.PUBLIC,
                sorobanServer = sorobanServer,
                httpClient = HttpClient(engine)
            ).jwtToken(clientAccountId = CLIENT_CONTRACT_ID, signers = listOf(signer))
            assertEquals(SUCCESS_JWT_TOKEN, token.token)
        }

        assertEquals(1, rpcRequests)
        assertEquals(derivedLedger, addressCredentialsOf(submittedEntries[1]).signatureExpirationLedger.value)
        assertSingleSignatureVerifies(submittedEntries[1], signer, Network.PUBLIC)
    }

    @Test
    fun testSignersWithoutLedgerAndRpcServerAreRejectedBeforeAnyRequest() = runTest {
        for (network in listOf(Network.PUBLIC, privateNetwork)) {
            val recorder = LoginRecorder(network)
            val exception = assertFailsWith<IllegalArgumentException> {
                recorder.login(signers = listOf(KeyPair.random()))
            }

            assertEquals(
                "No RPC server is known for the network '${network.networkPassphrase}' to derive the signature " +
                    "expiration from. Set sorobanRpcUrl or pass signatureExpirationLedger.",
                exception.message
            )
            assertEquals(emptyList(), recorder.authRequests)
            recorder.assertRpcTraffic()
        }
    }

    @Test
    fun testArgumentChecksPrecedeRpcServerCheck() = runTest {
        val signers = listOf(KeyPair.random())

        val accountException = assertFailsWith<IllegalArgumentException> {
            LoginRecorder(Network.PUBLIC).login(signers = signers, clientAccountId = SERVER_ACCOUNT_ID)
        }
        assertTrue(accountException.message?.startsWith("clientAccountId must be a contract address") == true)

        assertFailsWith<Sep45MissingClientDomainException> {
            LoginRecorder(Network.PUBLIC).login(signers = signers, clientDomain = "client.example.com")
        }
    }

    @Test
    fun testSignersWithLedgerNeedNoRpcServer() = runTest {
        for (network in listOf(Network.TESTNET, Network.PUBLIC, privateNetwork)) {
            val recorder = LoginRecorder(network)
            val signer = KeyPair.random()
            recorder.login(signers = listOf(signer), signatureExpirationLedger = 600_000L)

            recorder.assertRpcTraffic()
            recorder.assertSubmittedSigned(1, 600_000u, signer)
        }
    }

    @Test
    fun testNoSignersWithLedgerWritesItIntoClientEntry() = runTest {
        for (network in listOf(Network.TESTNET, Network.PUBLIC, privateNetwork)) {
            for (receivedLedger in listOf(0L, 1_000_000L)) {
                val recorder = LoginRecorder(network, clientExpirationLedger = receivedLedger)
                recorder.login(signatureExpirationLedger = 600_000L)

                recorder.assertRpcTraffic()
                recorder.assertServerEntryUnchanged()
                recorder.assertSubmittedUnsigned(1, 600_000u)
            }
        }
    }

    @Test
    fun testNoSignersWithoutLedgerUseLatestLedgerWhenServerLeftZero() = runTest {
        val cases = listOf(
            LoginRecorder(Network.TESTNET) to testnetRpcUrl,
            LoginRecorder(Network.PUBLIC, RPC_URL) to RPC_URL,
            LoginRecorder(privateNetwork, RPC_URL) to RPC_URL
        )
        for ((recorder, rpcUrl) in cases) {
            recorder.login()

            recorder.assertRpcTraffic(rpcUrl)
            recorder.assertServerEntryUnchanged()
            recorder.assertSubmittedUnsigned(1, derivedLedger)
        }
    }

    @Test
    fun testNoSignersWithoutLedgerKeepLedgerOfServer() = runTest {
        for (network in listOf(Network.TESTNET, Network.PUBLIC, privateNetwork)) {
            val recorder = LoginRecorder(network, RPC_URL, clientExpirationLedger = 1_000_000L)
            recorder.login()

            recorder.assertRpcTraffic()
            recorder.assertSubmittedUnsigned(1, 1_000_000u)
        }
    }

    @Test
    fun testNoSignersWithoutLedgerAndRpcServerKeepZero() = runTest {
        for (network in listOf(Network.PUBLIC, privateNetwork)) {
            val recorder = LoginRecorder(network)
            recorder.login()

            recorder.assertRpcTraffic()
            recorder.assertSubmittedUnsigned(1, 0u)
        }
    }

    @Test
    fun testNoSignersRpcErrorFailsLogin() = runTest {
        val recorder = LoginRecorder(Network.TESTNET, rpcError = "ledger unavailable")
        val exception = assertFailsWith<SorobanRpcException> { recorder.login() }

        assertEquals(-32603, exception.errorCode)
        assertEquals(listOf(HttpMethod.Get), recorder.authRequests)
    }

    @Test
    fun testNoSignersWithClientDomainUseOneLedgerForBothEntries() = runTest {
        class Case(val recorder: LoginRecorder, val givenLedger: Long?, val sentLedger: UInt, vararg val rpcUrls: String)

        for (withDelegate in listOf(false, true)) {
            val cases = listOf(
                Case(LoginRecorder(Network.TESTNET), null, derivedLedger, testnetRpcUrl),
                Case(LoginRecorder(Network.PUBLIC, RPC_URL), null, derivedLedger, RPC_URL),
                Case(LoginRecorder(Network.TESTNET, clientExpirationLedger = 1_000_000L), null, 1_000_000u),
                Case(LoginRecorder(Network.PUBLIC), 600_000L, 600_000u),
                Case(LoginRecorder(Network.PUBLIC), null, 0u)
            )
            for (case in cases) {
                val recorder = case.recorder
                val domainSigner = KeyPair.random()
                val delegate = Sep45ClientDomainSigningDelegate { entryXdr ->
                    val received = SorobanAuthorizationEntryXdr.fromXdrBase64(entryXdr)
                    signEntry(received, domainSigner, recorder.network).toXdrBase64()
                }
                recorder.login(
                    signatureExpirationLedger = case.givenLedger,
                    clientDomain = "client.example.com",
                    clientDomainAccount = domainSigner.getAccountId(),
                    clientDomainKeyPair = domainSigner.takeUnless { withDelegate },
                    clientDomainDelegate = delegate.takeIf { withDelegate }
                )

                recorder.assertRpcTraffic(*case.rpcUrls)
                recorder.assertServerEntryUnchanged()
                recorder.assertSubmittedUnsigned(1, case.sentLedger)
                recorder.assertSubmittedSigned(2, case.sentLedger, domainSigner)
            }
        }
    }

    @Test
    fun testJwtTokenLeavesTheClientOfTheAppOpen() = runTest {
        val challengeXdr = buildValidChallenge(
            clientAccountId = CLIENT_CONTRACT_ID,
            homeDomain = DOMAIN,
            webAuthDomain = "auth.example.stellar.org",
            webAuthDomainAccount = SERVER_ACCOUNT_ID,
            nonce = "test_nonce_${nonceCounter++}"
        )
        val challenge = """{"authorization_entries": "$challengeXdr"}"""
        suspend fun login(httpClient: HttpClient) = WebAuthForContracts(
            authEndpoint = AUTH_SERVER,
            webAuthContractId = WEB_AUTH_CONTRACT_ID,
            serverSigningKey = SERVER_ACCOUNT_ID,
            serverHomeDomain = DOMAIN,
            network = Network.TESTNET,
            httpClient = httpClient
        ).jwtToken(
            clientAccountId = CLIENT_CONTRACT_ID,
            signers = listOf(KeyPair.random()),
            signatureExpirationLedger = 1000000L
        )

        createMockClient(challenge, tokenResponse = """{"token": "$SUCCESS_JWT_TOKEN"}""").use { appClient ->
            assertEquals(SUCCESS_JWT_TOKEN, login(appClient).token)
            assertTrue(appClient.isActive)
        }
        createMockClient(challenge, challengeStatusCode = HttpStatusCode.BadRequest).use { appClient ->
            assertFailsWith<Sep45ChallengeRequestException> { login(appClient) }
            assertTrue(appClient.isActive)
        }
        createMockClient(challenge, tokenStatusCode = HttpStatusCode.Unauthorized).use { appClient ->
            assertFailsWith<Sep45TokenSubmissionException> { login(appClient) }
            assertTrue(appClient.isActive)
        }
    }
}
