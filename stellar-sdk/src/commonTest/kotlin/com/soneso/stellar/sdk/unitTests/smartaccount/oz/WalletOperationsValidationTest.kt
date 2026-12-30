//
//  WalletOperationsValidationTest.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.unitTests.smartaccount.oz

import com.soneso.stellar.sdk.smartaccount.oz.requireStellarAddress
import com.soneso.stellar.sdk.unitTests.smartaccount.yieldingStorage
import com.soneso.stellar.sdk.unitTests.smartaccount.assertCancellationBoundaries
import com.soneso.stellar.sdk.unitTests.smartaccount.assertCallerCancellation
import com.soneso.stellar.sdk.unitTests.smartaccount.TEST_ACCOUNT_WASM
import com.soneso.stellar.sdk.unitTests.smartaccount.KeyPairDeployerSigner
import com.soneso.stellar.sdk.unitTests.smartaccount.MockWebAuthnProvider
import com.soneso.stellar.sdk.unitTests.smartaccount.buildAccountEntryXdr
import com.soneso.stellar.sdk.unitTests.smartaccount.buildConstantResponseMockServer
import com.soneso.stellar.sdk.unitTests.smartaccount.buildMinimalSorobanData
import com.soneso.stellar.sdk.unitTests.smartaccount.buildNoRpcMockServer
import com.soneso.stellar.sdk.unitTests.smartaccount.contractInstanceEntriesResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.emptyLedgerEntriesResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.latestLedgerResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.ledgerEntriesResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.ConnectWorld
import com.soneso.stellar.sdk.unitTests.smartaccount.CreationTx
import com.soneso.stellar.sdk.unitTests.smartaccount.contextRuleScVal
import com.soneso.stellar.sdk.unitTests.smartaccount.creationTx
import com.soneso.stellar.sdk.unitTests.smartaccount.passkeySignerScVal
import com.soneso.stellar.sdk.unitTests.smartaccount.relayerSuccessWithoutHashJson
import com.soneso.stellar.sdk.AbstractTransaction
import com.soneso.stellar.sdk.FeeBumpTransactionBuilder
import com.soneso.stellar.sdk.InvokeHostFunctionOperation
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.StrKey
import com.soneso.stellar.sdk.Transaction
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.currentTimeMillis
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.rpc.exception.SorobanRpcException
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.smartaccount.core.*
import com.soneso.stellar.sdk.smartaccount.oz.*
import com.soneso.stellar.sdk.xdr.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CopyableThrowable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

private const val PREVIOUS_DEPLOYMENT_ERROR = "previous attempt failed"
private const val MALFORMED_LOOKUP_RESPONSE = """{"jsonrpc":"2.0","id":1,"result":{"entries":"x"}}"""

/**
 * Unit tests for [OZWalletOperations]: the wallet lifecycle end to end, its result types, and the
 * kit connection state it maintains.
 *
 * The wallet lifecycle is exercised against a Ktor [MockEngine]-backed [SorobanServer] injected
 * through [OZSmartAccountKit.createWithServer], with a [MockWebAuthnProvider] standing in for the
 * platform passkey ceremony. No test touches the network.
 *
 * Behaviour pinned here:
 * - [OZWalletOperations.createWallet]: pre-ceremony validation, the passkey ceremony, contract
 *   address derivation, pending-credential storage, connection state and session, the signed
 *   deploy envelope, optional submission with confirmation polling, relayer submission with its
 *   response arms, and failure handling (registration failure, storage failure, build failure
 *   marking the credential FAILED).
 * - [OZWalletOperations.connectWallet]: silent session restore, expired-session handling, stale
 *   session clearing, the WebAuthn prompt path, and the storage / derivation / indexer resolution
 *   cascade including the ambiguous multi-contract outcome.
 * - [OZWalletOperations.authenticatePasskey]: challenge selection, `allowCredentials` enrichment
 *   from stored transports, signature normalization (DER to compact, low-S), and the public-key
 *   lookup with its empty-array fallback.
 * - [OZWalletOperations.deployPendingCredential]: input and credential validation, deferred build,
 *   submission, and credential cleanup.
 * - The deploy build and submit internals: relayer versus RPC fee construction, simulation
 *   failures, submission failures, and confirmation timeout.
 * - [OZWalletOperations.ConnectWalletOptions], [CreateWalletResult], [ConnectWalletResult],
 *   [DeployPendingResult] and [AuthenticatePasskeyResult] construction, equality and hashCode.
 * - [OZSmartAccountKit.disconnect], [OZSmartAccountKit.isConnected],
 *   [OZSmartAccountKit.credentialId], [OZSmartAccountKit.contractId] and
 *   [OZSmartAccountKit.requireConnected].
 *
 * The relayer and indexer clients are injected the same way: each is constructed over its own
 * Ktor [MockEngine] and handed to [OZSmartAccountKit.createWithServer], so the deploy relayer
 * arms and the indexer cascade arms run against scripted responses.
 */
class WalletOperationsValidationTest {
    @Test
    fun testCreateWallet_completedCancelledRegistration_savesPendingBeforeStopping() = runTest {
        var cancel: () -> Unit = {}
        val backing = InMemoryStorageAdapter()
        val yielding = yieldingStorage(backing)
        var writes = 0
        val counting = object : StorageAdapter by yielding {
            override suspend fun save(credential: StoredCredential) { writes++; yielding.save(credential) }
            override suspend fun update(credentialId: String, updates: StoredCredentialUpdate) { writes++; yielding.update(credentialId, updates) }
        }
        val delegate = registeringProvider()
        val provider = object : WebAuthnProvider by delegate {
            override suspend fun register(challenge: ByteArray, userId: ByteArray, userName: String): WebAuthnRegistrationResult {
                val result = delegate.register(challenge, userId, userName)
                cancel()
                return result
            }
        }
        val rpc = MockRpc { index, _ -> unexpected(index, "cancelled registration must not deploy") }
        val kit = mockKit(rpc.server, provider, KeyPair.random(), counting)
        assertCallerCancellation { cancelCall -> cancel = cancelCall; kit.walletOperations.createWallet() }
        val stored = assertNotNull(backing.get(credentialIdB64))
        assertEquals(CredentialDeploymentStatus.PENDING, stored.deploymentStatus)
        assertTrue(stored.isPrimary, "the record is written primary in its single write")
        assertEquals(1, writes)
        assertFalse(kit.isConnected)
        assertTrue(rpc.calls.isEmpty())
        rpc.assertNoUnexpectedRequests()
        kit.close()
    }


    @Test
    fun testAuthentication_plainProviderFailure_staysWrapped() = runTest {
        // Guards: ordinary provider failures retain their authentication wrapper.
        for (connect in listOf(false, true)) {
            val failure = IllegalStateException("provider failed")
            val provider = object : WebAuthnProvider by authenticatingProvider() {
                override suspend fun authenticate(challenge: ByteArray, allowCredentials: List<AllowCredential>?): WebAuthnAuthenticationResult = throw failure
            }
            val kit = mockKit(buildNoRpcMockServer(), provider)
            val caught = assertFailsWith<WebAuthnException.AuthenticationFailed> {
                if (connect) kit.walletOperations.connectWallet(OZWalletOperations.ConnectWalletOptions(prompt = true))
                else kit.walletOperations.authenticatePasskey()
            }
            assertSame(failure, caught.cause)
            kit.close()
        }
    }

    @Test
    fun testAuthentication_providerCancellation_passesThroughUnchanged() = runTest {
        for (connect in listOf(false, true)) {
            val cancellation = CancellationException("provider cancelled")
            val provider = object : WebAuthnProvider by authenticatingProvider() {
                override suspend fun authenticate(challenge: ByteArray, allowCredentials: List<AllowCredential>?): WebAuthnAuthenticationResult = throw cancellation
            }
            val kit = mockKit(buildNoRpcMockServer(), provider)
            val caught = assertFailsWith<CancellationException> {
                if (connect) kit.walletOperations.connectWallet(OZWalletOperations.ConnectWalletOptions(prompt = true))
                else kit.walletOperations.authenticatePasskey()
            }
            assertSame(cancellation, caught)
            kit.close()
        }
    }


    /** A kit with an approved record and a connected session for the passkey's wallet at the derived address. */
    private suspend fun approvedConnection(server: SorobanServer, storage: StorageAdapter, provider: WebAuthnProvider? = null): Pair<OZSmartAccountKit, StoredSession> {
        val deployer = KeyPair.random()
        val kit = mockKit(server, provider, deployer, storage)
        val contract = derivedContractId(deployer)
        kit.getStorage().save(approvedRecord(contract))
        kit.setConnectedState(credentialIdB64, contract)
        return kit to saveSessionFor(kit, contract)
    }

    private suspend fun assertConnectionKept(kit: OZSmartAccountKit, session: StoredSession) {
        assertEquals(session.contractId, kit.contractId)
        assertEquals(session, kit.getStorage().getSession())
    }

    @Test
    fun testConnectWallet_cancelledRecordRead_keepsSessionAndConnection() = runTest {
        for (approved in listOf(true, false)) {
            var cancel: () -> Unit = {}
            val backing = InMemoryStorageAdapter()
            val storage = object : StorageAdapter by backing {
                override suspend fun get(credentialId: String): StoredCredential? = backing.get(credentialId).also { cancel() }
            }
            val (kit, session) = approvedConnection(buildNoRpcMockServer(), storage)
            if (!approved) backing.save(StoredCredential(credentialIdB64, registrationPublicKey(), session.contractId))
            val endings = recordEndings(kit)
            assertCallerCancellation { cancelCall -> cancel = cancelCall; kit.walletOperations.connectWallet() }
            assertConnectionKept(kit, session)
            assertTrue(endings.isEmpty(), "approved=$approved")
            kit.close()
        }
    }

    @Test
    fun testConnectWallet_cancelledMissingReply_keepsSessionAndConnection() = runTest {
        assertCancelledLookupKeepsConnection(refused = false)
    }

    @Test
    fun testConnectWallet_cancelledRefusal_keepsSessionAndConnection() = runTest {
        assertCancelledLookupKeepsConnection(refused = true)
    }

    private suspend fun assertCancelledLookupKeepsConnection(refused: Boolean) {
        var cancel: () -> Unit = {}
        var reads = 0
        val backing = InMemoryStorageAdapter()
        val storage = object : StorageAdapter by backing {
            override suspend fun getSession(): StoredSession? {
                reads++
                return backing.getSession()
            }
        }
        val server = buildConstantResponseMockServer(
            if (refused) contractInstanceEntriesResponseJson(
                otherContractAddress, ContractExecutableXdr.WasmHash(HashXdr(Util.hexToBytes("f".repeat(64))))
            ) else emptyLedgerEntriesResponseJson()
        ) { cancel() }
        val (kit, session) = approvedConnection(server, storage)
        reads = 0
        assertCallerCancellation { cancelCall -> cancel = cancelCall; kit.walletOperations.connectWallet() }
        assertEquals(1, reads, "cancelled lookup must stop before cleanup rereads the session")
        assertConnectionKept(kit, session)
        kit.close()
    }

    @Test
    fun testConnectWallet_explicitCancelledVerification_keepsPreviousConnection() = runTest {
        assertCancelledVerificationKeepsConnection(prompt = false)
    }

    @Test
    fun testConnectWallet_promptCancelledVerification_keepsPreviousConnection() = runTest {
        assertCancelledVerificationKeepsConnection(prompt = true)
    }

    private suspend fun assertCancelledVerificationKeepsConnection(prompt: Boolean) {
        var cancel: () -> Unit = {}
        val deployer = KeyPair.random()
        val contract = derivedContractId(deployer)
        val kit = mockKit(buildConstantResponseMockServer(contractInstanceEntriesResponseJson(contract)) { cancel() },
            authenticatingProvider(), deployer)
        kit.getStorage().save(approvedRecord(contract))
        val previous = seedPreviousConnection(kit)
        val connected = recordConnections(kit)
        assertCallerCancellation { cancelCall ->
            cancel = cancelCall
            kit.walletOperations.connectWallet(if (prompt) OZWalletOperations.ConnectWalletOptions(fresh = true)
            else OZWalletOperations.ConnectWalletOptions(credentialId = credentialIdB64, contractId = contract))
        }
        assertPreviousConnection(kit, previous, connected)
        kit.close()
    }

    @Test
    fun testConnectWallet_cancelledConnectedEvent_keepsSessionAndConnection() = runTest {
        var cancel: () -> Unit = {}
        val (world, creation) = connectWorld()
        val kit = connectKit(world)
        kit.getStorage().save(approvedRecord(creation.contractId))
        kit.events.on<SmartAccountEvent.WalletConnected> { cancel() }
        assertCallerCancellation { cancelCall ->
            cancel = cancelCall
            kit.walletOperations.connectWallet(explicit(creation.contractId))
        }
        assertEquals(creation.contractId, kit.contractId)
        assertEquals(credentialIdB64, kit.credentialId)
        val session = assertNotNull(kit.getStorage().getSession())
        assertEquals(creation.contractId to credentialIdB64, session.contractId to session.credentialId)
        kit.close()
    }

    @Test
    fun testConnectWallet_failedSessionWrite_keepsPreviousConnection() = runTest {
        val failure = StorageException.writeFailed("session")
        var armed = false
        val backing = InMemoryStorageAdapter()
        val storage = object : StorageAdapter by backing {
            override suspend fun saveSession(session: StoredSession) = if (armed) throw failure else backing.saveSession(session)
        }
        val (world, creation) = connectWorld()
        val kit = connectKit(world, storage = storage)
        kit.getStorage().save(approvedRecord(creation.contractId))
        val previous = seedPreviousConnection(kit)
        val connected = recordConnections(kit)
        armed = true
        val error = assertFailsWith<StorageException.WriteFailed> {
            kit.walletOperations.connectWallet(explicit(creation.contractId))
        }
        assertSame(failure, error)
        assertPreviousConnection(kit, previous, connected)
        kit.close()
    }


    @Test
    fun testConnectPrompt_cancelledByStorage_isNotShown() = runTest {
        assertPromptNotShown(authenticateOnly = false)
    }

    @Test
    fun testAuthenticatePrompt_cancelledByStorage_isNotShown() = runTest {
        assertPromptNotShown(authenticateOnly = true)
    }

    private suspend fun assertPromptNotShown(authenticateOnly: Boolean) {
        var cancel: () -> Unit = {}
        val storage = object : StorageAdapter by InMemoryStorageAdapter() {
            override suspend fun getSession(): StoredSession? { cancel(); return null }
            override suspend fun get(credentialId: String): StoredCredential? { cancel(); return null }
        }
        val provider = registeringProvider()
        val kit = mockKit(buildNoRpcMockServer(), provider, storage = storage)
        assertCallerCancellation { cancelCall ->
            cancel = cancelCall
            if (authenticateOnly) kit.walletOperations.authenticatePasskey(credentialIds = listOf(credentialIdB64))
            else kit.walletOperations.connectWallet(OZWalletOperations.ConnectWalletOptions(prompt = true))
        }
        assertEquals(0, provider.authenticateCallCount)
        assertFalse(kit.isConnected)
        kit.close()
    }

    @Test
    fun testCallerCancellationBoundaries() = runTest {
        assertCancellationBoundaries(
            "connectWallet" to { f -> f.kit.walletOperations.connectWallet() },
            "authenticatePasskey" to { f -> f.kit.walletOperations.authenticatePasskey() },
            "connectToContract" to { f -> f.kit.walletOperations.connectToContract(f.contract) }
        )
    }

    // MARK: - Test Fixtures

    private val validContractAddress = "CAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD2KM"

    private val otherContractAddress = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC"

    private val rpcUrl = "https://soroban-testnet.stellar.org"

    private fun createKit(): OZSmartAccountKit {
        val config = OZSmartAccountConfig(
            rpcUrl = rpcUrl,
            networkPassphrase = Network.TESTNET.networkPassphrase,
            accountWasmHash = "1b5f4534a76322da2ad7c745f6900857a6802b0ca79850c35a03561df997785a",
            webauthnVerifierAddress = validContractAddress
        )
        return OZSmartAccountKit.create(config)
    }

    private fun testPublicKey(fill: Byte = 0x42): ByteArray {
        val key = ByteArray(65)
        key[0] = SmartAccountConstants.UNCOMPRESSED_PUBKEY_PREFIX
        for (i in 1 until 65) key[i] = fill
        return key
    }

    // MARK: - WebAuthn Fixtures

    /** Credential ID the mocked registration and authentication ceremonies return. */
    private val credentialIdBytes = ByteArray(16) { it.toByte() }

    private val credentialIdB64 = Util.base64urlEncode(credentialIdBytes)

    private fun hexBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /**
     * Uncompressed secp256r1 public key formed from the curve's generator point. Registration
     * public-key extraction validates that the point lies on the curve, so an arbitrary 65-byte
     * array would be rejected.
     */
    private fun registrationPublicKey(): ByteArray =
        byteArrayOf(0x04) +
            hexBytes("6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296") +
            hexBytes("4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5")

    /**
     * DER signature (r = 0x0102..32, s = 5) whose s is already below the curve half-order, so
     * normalization only re-encodes it into the 64-byte compact form.
     */
    private fun lowSDerSignature(): ByteArray = hexBytes(
        "30250220" +
            "0102030405060708091011121314151617181920212223242526272829303132" +
            "020105"
    )

    /**
     * DER signature with r = 1 and s = n - 5, where n is the secp256r1 group order. s is above the
     * half-order, so low-S normalization must map it to 5.
     */
    private fun highSDerSignature(): ByteArray = hexBytes(
        "3026020101022100" +
            "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc63254c"
    )

    private fun registeringProvider(
        credentialId: ByteArray = credentialIdBytes
    ): MockWebAuthnProvider = MockWebAuthnProvider().apply {
        registrationResult = WebAuthnRegistrationResult(
            credentialId = credentialId,
            publicKey = registrationPublicKey(),
            attestationObject = ByteArray(0),
            transports = listOf("internal"),
            deviceType = "multiDevice",
            backedUp = true
        )
    }

    private fun authenticatingProvider(
        signature: ByteArray = lowSDerSignature(),
        credentialId: ByteArray = credentialIdBytes
    ): MockWebAuthnProvider = MockWebAuthnProvider().apply {
        authenticationResult = WebAuthnAuthenticationResult(
            credentialId = credentialId,
            authenticatorData = ByteArray(37) { it.toByte() },
            clientDataJSON = """{"type":"webauthn.get","challenge":"unit-test"}""".encodeToByteArray(),
            signature = signature
        )
    }

    // MARK: - Soroban RPC Mocking

    /**
     * A single mocked Soroban RPC reply: the response body and the HTTP status it is served with.
     * A non-2xx status with a non-JSON body models a transport / server failure, which the RPC
     * client surfaces to the caller as an exception.
     */
    private data class RpcReply(val body: String, val status: HttpStatusCode = HttpStatusCode.OK)

    /**
     * A [SorobanServer] backed by a Ktor [MockEngine] that answers every JSON-RPC request from
     * [reply], which receives the zero-based request index and the JSON-RPC method name. The
     * method sequence is recorded so tests can assert which round-trips a flow actually made.
     *
     * [unconfinedDispatch] runs the engine's request handler on
     * [kotlinx.coroutines.Dispatchers.Unconfined] instead of the engine default. The
     * contract-visibility poll wraps its RPC round-trip in a `withTimeoutOrNull`, and under
     * `runTest`'s virtual clock a handler dispatched off the test scheduler races the automatic
     * advance to the timeout deadline. Running the handler unconfined keeps the round-trip on the
     * coroutine already suspended under the test scheduler, so the probe's success is observable.
     */
    private class MockRpc(
        unconfinedDispatch: Boolean = false,
        reply: suspend MockRpc.(index: Int, method: String) -> RpcReply
    ) {

        val calls = mutableListOf<String>()
        val requestBodies = mutableListOf<String>()

        /** Requests the script did not expect, recorded for assertion after the call returns. */
        val unexpectedRequests = mutableListOf<String>()

        val server: SorobanServer

        init {
            val handler: MockRequestHandler = { request ->
                val body = request.body.toByteArray().decodeToString()
                val method = METHOD_PATTERN
                    .find(body)
                    ?.groupValues?.get(1) ?: ""
                // Record before replying so a request is visible in [calls] even when the
                // handler itself raises.
                val index = calls.size
                calls.add(method)
                requestBodies.add(body)
                val response = reply(this@MockRpc, index, method)
                respond(
                    content = ByteReadChannel(response.body),
                    status = response.status,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
            }
            val engine = if (unconfinedDispatch) {
                MockEngine(MockEngineConfig().apply {
                    dispatcher = Dispatchers.Unconfined
                    addHandler(handler)
                })
            } else {
                MockEngine(handler)
            }
            server = SorobanServer(
                "https://soroban-testnet.stellar.org",
                HttpClient(engine) {
                    install(ContentNegotiation) {
                        json(
                            Json {
                                ignoreUnknownKeys = true
                                isLenient = true
                                encodeDefaults = false
                            }
                        )
                    }
                }
            )
        }

        fun callCount(method: String): Int = calls.count { it == method }

        fun submittedEnvelope(): String =
            Json.parseToJsonElement(requestBodies[calls.indexOf("sendTransaction")])
                .jsonObject.getValue("params").jsonObject.getValue("transaction").jsonPrimitive.content

        /**
         * Records an out-of-script request and answers it with an empty result.
         *
         * `kotlin.test.fail` must not be used inside a handler: [SorobanServer] wraps any
         * non-[Exception] [Throwable] raised by the engine into a connection error, so an
         * `AssertionError` thrown here is swallowed by the production error handling and the
         * test still passes. Tests assert on [assertNoUnexpectedRequests] after the call
         * under test returns, where an assertion failure cannot be intercepted.
         */
        fun unexpected(index: Int, reason: String): RpcReply {
            unexpectedRequests.add("request $index: $reason")
            return RpcReply(EMPTY_ENTRIES_BODY)
        }

        fun assertNoUnexpectedRequests() {
            assertTrue(
                unexpectedRequests.isEmpty(),
                "The flow made RPC requests it must not make: $unexpectedRequests (full " +
                    "sequence: $calls)"
            )
        }

        private companion object {
            val METHOD_PATTERN = Regex("\"method\"\\s*:\\s*\"([^\"]+)\"")

            const val EMPTY_ENTRIES_BODY =
                """{"jsonrpc":"2.0","id":"test","result":{"entries":[],"latestLedger":100}}"""
        }
    }

    // MARK: - Relayer and Indexer Mocking

    /**
     * An [OZRelayerClient] over a Ktor [MockEngine] that answers with [responseBody] or
     * derives the reply from the request using [reply]. Each request payload is recorded so
     * tests can assert which submission mode the deploy used and what it sent.
     */
    private class MockRelayer(
        responseBody: String,
        status: HttpStatusCode = HttpStatusCode.OK,
        reply: (suspend (String) -> String)? = null
    ) {
        constructor(reply: suspend (String) -> String) : this(responseBody = "", reply = reply)

        val requestBodies = mutableListOf<String>()

        val client: OZRelayerClient

        init {
            val engine = MockEngine { request ->
                requestBodies.add(request.body.toByteArray().decodeToString())
                respond(
                    content = ByteReadChannel(reply?.invoke(requestBodies.last()) ?: responseBody),
                    status = status,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
            }
            client = OZRelayerClient(
                relayerUrl = "https://relayer.example.com",
                injectedClient = HttpClient(engine) {
                    install(ContentNegotiation) {
                        json(Json { ignoreUnknownKeys = true; isLenient = true })
                    }
                }
            )
        }

        /** The single recorded payload, parsed as a JSON object. */
        fun singleRequestJson() = Json.parseToJsonElement(requestBodies.single()).jsonObject
    }

    /**
     * An [OZIndexerClient] over a Ktor [MockEngine] that answers every lookup with [responseBody].
     * Requested URLs are recorded so tests can assert the lookup key the SDK derived.
     */
    private class MockIndexer(
        responseBody: String,
        status: HttpStatusCode = HttpStatusCode.OK
    ) {
        val requestedUrls = mutableListOf<String>()

        val client: OZIndexerClient

        init {
            val engine = MockEngine { request ->
                requestedUrls.add(request.url.toString())
                respond(
                    content = ByteReadChannel(responseBody),
                    status = status,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
            }
            client = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = HttpClient(engine) {
                    install(ContentNegotiation) {
                        json(Json { ignoreUnknownKeys = true; isLenient = true })
                    }
                }
            )
        }
    }

    /** A relayer success body carrying [hash], matching the nested `data` wrapper the service uses. */
    private fun relayerSuccessJson(hash: String = deployTxHash): String =
        """{"success":true,"data":{"transactionId":"relayer-tx-1","hash":"$hash","status":"PENDING"}}"""

    private fun relayerErrorJson(error: String, code: String): String =
        """{"success":false,"error":"$error","code":"$code"}"""

    /** A `lookupByCredentialId` body listing [contractIds] as the contracts holding the passkey. */
    private fun indexerLookupJson(credentialId: String, contractIds: List<String>): String {
        val contracts = contractIds.joinToString(",") { contractId ->
            """
            {
              "contract_id": "$contractId",
              "context_rule_count": 1,
              "external_signer_count": 1,
              "delegated_signer_count": 0,
              "native_signer_count": 0,
              "first_seen_ledger": 100,
              "last_seen_ledger": 200,
              "context_rule_ids": [0]
            }
            """.trimIndent()
        }
        return """{"credentialId":"$credentialId","contracts":[$contracts],"count":${contractIds.size}}"""
    }

    /** Resource fee the mocked simulation reports; distinct from the base fee so fees are unambiguous. */
    private val simulatedMinResourceFee = 12_345L

    private val deployTxHash = "b1721e2a61e9a6b3c6c2e5c0d4c0a5f3e2d1c0b9a8f7e6d5c4b3a2f1e0d9c8b7"

    private val transportFailure = RpcReply("upstream unavailable", HttpStatusCode.InternalServerError)

    private fun deployerAccountJson(deployer: KeyPair): String =
        ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())

    private fun deploySimulationJson(minResourceFee: Long? = simulatedMinResourceFee): String {
        val feeField = minResourceFee?.let { "\"minResourceFee\": $it," } ?: ""
        return """
        {
          "jsonrpc": "2.0",
          "id": "test-id",
          "result": {
            "transactionData": "${buildMinimalSorobanData().toXdrBase64()}",
            $feeField
            "results": [ { "auth": [], "xdr": null } ],
            "latestLedger": 100
          }
        }
        """.trimIndent()
    }

    /** The balance read of the funding: 1005 XLM, which leaves 1000 XLM less the fee above the reserve. */
    private fun fundingBalanceSimulationJson(): String = deploySimulationJson().replace(
        "\"xdr\": null",
        "\"xdr\":\"${Scv.toInt128(com.ionspin.kotlin.bignum.integer.BigInteger.fromLong(1005L * Util.STROOPS_PER_XLM)).toXdrBase64()}\""
    )

    private fun simulationErrorJson(error: String): String =
        """{"jsonrpc":"2.0","id":"test-id","result":{"error":"$error","latestLedger":100}}"""

    private val instanceReadErrorJson =
        """{"jsonrpc":"2.0","id":"test","error":{"code":-32603,"message":"instance read failed"}}"""

    private fun sendPendingJson(hash: String = deployTxHash): String =
        """{"jsonrpc":"2.0","id":"test-id","result":{"status":"PENDING","hash":"$hash",""" +
            """"latestLedger":1001,"latestLedgerCloseTime":1700000000}}"""

    private fun sendErrorResultJson(errorResultXdr: String): String =
        """{"jsonrpc":"2.0","id":"test-id","result":{"status":"ERROR",""" +
            """"errorResultXdr":"$errorResultXdr","latestLedger":1001,"latestLedgerCloseTime":1700000000}}"""

    private fun sendWithoutHashJson(): String =
        """{"jsonrpc":"2.0","id":"test-id","result":{"status":"PENDING",""" +
            """"latestLedger":1001,"latestLedgerCloseTime":1700000000}}"""

    private fun transactionSuccessJson(envelope: String? = null): String {
        val envelopeField = envelope?.let { "\"envelopeXdr\":\"$it\"," } ?: ""
        return """{"jsonrpc":"2.0","id":"test-id","result":{"status":"SUCCESS",$envelopeField"latestLedger":1002,""" +
            """"latestLedgerCloseTime":1700000010,"oldestLedger":900,"oldestLedgerCloseTime":1699990000,""" +
            """"ledger":1001,"createdAt":1700000000}}"""
    }

    private fun transactionNotFoundJson(): String =
        """{"jsonrpc":"2.0","id":"test-id","result":{"status":"NOT_FOUND","latestLedger":1002,""" +
            """"latestLedgerCloseTime":1700000010,"oldestLedger":900,"oldestLedgerCloseTime":1699990000}}"""

    private fun transactionFailedJson(resultXdr: String? = null): String {
        val resultField = resultXdr?.let { "\"resultXdr\":\"$it\"," } ?: ""
        return """{"jsonrpc":"2.0","id":"test-id","result":{"status":"FAILED",$resultField""" +
            """"latestLedger":1002,"latestLedgerCloseTime":1700000010,"oldestLedger":900,""" +
            """"oldestLedgerCloseTime":1699990000,"ledger":1001,"createdAt":1700000000}}"""
    }

    // MARK: - Storage Fixtures

    private val failedDeploymentMessage =
        "Wallet not found: Smart account deployment previously failed for credential $credentialIdB64. " +
            "Call deployPendingCredential() to retry, or deleteCredential() to start over."

    private suspend fun seedFailedCredential(kit: OZSmartAccountKit, contractId: String? = otherContractAddress) {
        kit.getStorage().save(
            StoredCredential(
                credentialId = credentialIdB64,
                publicKey = registrationPublicKey(),
                contractId = contractId,
                deploymentStatus = CredentialDeploymentStatus.FAILED,
                deploymentError = PREVIOUS_DEPLOYMENT_ERROR
            )
        )
    }

    private suspend fun assertFailedCredentialUnchanged(
        kit: OZSmartAccountKit,
        connected: List<SmartAccountEvent.WalletConnected>
    ) {
        val stored = assertNotNull(kit.getStorage().get(credentialIdB64))
        assertEquals(CredentialDeploymentStatus.FAILED, stored.deploymentStatus)
        assertEquals(PREVIOUS_DEPLOYMENT_ERROR, stored.deploymentError)
        assertNoConnection(kit, connected)
    }

    /** Asserts that the credential's record approves [contractId] with the test build, after the confirmed creation [hash]. */
    private suspend fun assertApprovedRecord(kit: OZSmartAccountKit, contractId: String, hash: String? = null, case: String = "") {
        val stored = assertNotNull(kit.getStorage().get(credentialIdB64), case)
        assertEquals(CredentialDeploymentStatus.DEPLOYED, stored.deploymentStatus, case)
        assertEquals(TEST_ACCOUNT_WASM, stored.birthWasmHash, case)
        assertEquals(contractId, stored.contractId, case)
        assertNull(stored.deploymentError, case)
        hash?.let { assertEquals(it, stored.deploymentTransactionHash, case) }
    }

    /** Storage adapter whose credential reads fail, modelling a broken persistence backend. */
    private class FailingReadStorage : StorageAdapter by InMemoryStorageAdapter() {
        override suspend fun get(credentialId: String): StoredCredential? =
            throw IllegalStateException("storage backend unavailable")
    }

    /** Storage adapter whose session reads fail, modelling a corrupted session record. */
    private class FailingSessionReadStorage : StorageAdapter by InMemoryStorageAdapter() {
        override suspend fun getSession(): StoredSession? =
            throw IllegalStateException("session record unreadable")
    }

    // MARK: - Kit Builders

    private fun mockConfig(
        provider: WebAuthnProvider? = null,
        deployer: KeyPair? = null,
        storage: StorageAdapter = InMemoryStorageAdapter(),
        deployerSigner: OZDeployerSigner? = null
    ) = OZSmartAccountConfig(
        rpcUrl = rpcUrl,
        networkPassphrase = Network.TESTNET.networkPassphrase,
        accountWasmHash = "1b5f4534a76322da2ad7c745f6900857a6802b0ca79850c35a03561df997785a",
        webauthnVerifierAddress = validContractAddress,
        deployerKeypair = deployer,
        webauthnProvider = provider,
        storage = storage,
        deployerSigner = deployerSigner
    )

    private fun mockKit(
        server: SorobanServer,
        provider: WebAuthnProvider? = null,
        deployer: KeyPair? = null,
        storage: StorageAdapter = InMemoryStorageAdapter(),
        relayerClient: OZRelayerClient? = null,
        indexerClient: OZIndexerClient? = null,
        deployerSigner: OZDeployerSigner? = null
    ): OZSmartAccountKit = OZSmartAccountKit.createWithServer(
        config = mockConfig(provider, deployer, storage, deployerSigner),
        sorobanServer = server,
        relayerClient = relayerClient,
        indexerClient = indexerClient
    )

    private suspend fun derivedContractId(
        deployer: KeyPair,
        credentialId: ByteArray = credentialIdBytes,
        network: Network = Network.TESTNET
    ): String = SmartAccountUtils.deriveContractAddress(
        credentialId = credentialId,
        deployerPublicKey = deployer.getAccountId(),
        networkPassphrase = network.networkPassphrase
    )

    // ========================================================================
    // createWallet() Pre-Network Validation
    // ========================================================================

    @Test
    fun testCreateWallet_sharedDeployerRefusal_precedesCeremonyAndNetwork() = runTest {
        val signer = KeyPairDeployerSigner(KeyPair.random())
        for (configured in listOf(null, OZSmartAccountConfig.createDefaultDeployer(), signer)) {
            for (method in listOf(null, SubmissionMethod.RPC, SubmissionMethod.RELAYER)) {
                val provider = registeringProvider()
                val rpc = MockRpc { index, _ -> unexpected(index, "shared deployment must refuse before network") }
                val relayer = if (method == SubmissionMethod.RPC) MockRelayer(relayerSuccessJson()) else null
                val kit = mockKit(rpc.server, provider, configured as? KeyPair, relayerClient = relayer?.client,
                    deployerSigner = configured as? OZDeployerSigner)
                val deployer = if (configured == signer) "the `deployerSigner` deployer ${signer.address}"
                else "the shared default deployer GAAH4OT36RRCCAGKARGPN2HLHT2NOBVFHO4GUHA6CF7UKQ4MMV24WQ4N"
                try {
                    val error = assertFailsWith<TransactionException.SubmissionFailed> {
                        kit.walletOperations.createWallet(autoSubmit = true, forceMethod = method)
                    }
                    assertSubmissionFailed(error,
                        "Refusing to source a smart-account deployment from $deployer. " +
                            "It is sign-only: it may sign the deploy authorization entry, " +
                            "but must never provide the transaction sequence or fees. Configure a `relayerUrl` " +
                            "and submit through the relayer.")
                    assertEquals(0, provider.registerCallCount)
                    assertTrue(rpc.calls.isEmpty())
                    assertTrue(kit.getStorage().getAll().isEmpty())
                    assertTrue(signer.calls.isEmpty())
                } finally {
                    kit.close()
                }
            }
        }
    }

    @Test
    fun testCreateWallet_noWebAuthnProvider_throwsNotSupported() = runTest {
        val kit = createKit()
        val exception = assertFailsWith<WebAuthnException.NotSupported> {
            kit.walletOperations.createWallet()
        }
        assertTrue(
            exception.message!!.contains("No WebAuthnProvider configured"),
            "Exception message should mention missing provider"
        )
    }

    @Test
    fun testCreateWallet_noWebAuthnProvider_withCustomUserName() = runTest {
        val kit = createKit()
        val exception = assertFailsWith<WebAuthnException.NotSupported> {
            kit.walletOperations.createWallet(userName = "Alice")
        }
        assertNotNull(exception.message)
    }

    @Test
    fun testCreateWallet_noWebAuthnProvider_withAutoSubmit() = runTest {
        // WebAuthn check happens before autoSubmit logic
        val kit = createKit()
        assertFailsWith<WebAuthnException.NotSupported> {
            kit.walletOperations.createWallet(autoSubmit = true)
        }
    }

    @Test
    fun testCreateWallet_noWebAuthnProvider_withAutoFundAndToken() = runTest {
        // WebAuthn check happens before autoFund validation
        val kit = createKit()
        assertFailsWith<WebAuthnException.NotSupported> {
            kit.walletOperations.createWallet(
                autoFund = true,
                nativeTokenContract = validContractAddress
            )
        }
    }

    @Test
    fun testCreateWallet_autoFundWithoutToken_throwsBeforeCeremony() = runTest {
        // autoFund without a native token contract is rejected before the passkey ceremony, so a
        // misconfigured call never leaves an orphaned credential behind.
        val provider = registeringProvider()
        val kit = mockKit(buildNoRpcMockServer(), provider)

        assertFailsWith<ValidationException.InvalidInput> {
            kit.walletOperations.createWallet(autoFund = true, nativeTokenContract = null)
        }
        assertEquals(0, provider.registerCallCount, "autoFund validation must precede the passkey ceremony")
        assertFalse(kit.isConnected)
    }

    // ========================================================================
    // createWallet() Deploy Flow
    // ========================================================================

    private fun simulatedDeployment(request: String): TransactionEnvelopeXdr.V1 =
        TransactionEnvelopeXdr.fromXdrBase64(Json.parseToJsonElement(request).jsonObject
            .getValue("params").jsonObject.getValue("transaction").jsonPrimitive.content) as TransactionEnvelopeXdr.V1

    private fun sharedSimulation(request: String, defect: String = ""): String {
        val operation = simulatedDeployment(request).value.tx.operations.single()
        val host = (operation.body as OperationBodyXdr.InvokeHostFunctionOp).value.hostFunction as HostFunctionXdr.CreateContractV2
        val from = (host.value.contractIdPreimage as ContractIDPreimageXdr.FromAddress).value
        val creation = when (defect) {
            "wasm" -> host.value.copy(executable = ContractExecutableXdr.WasmHash(HashXdr(ByteArray(32) { 42 })))
            "salt" -> host.value.copy(contractIdPreimage = ContractIDPreimageXdr.FromAddress(
                from.copy(salt = Uint256Xdr(ByteArray(32) { 42 }))))
            "deployer" -> host.value.copy(contractIdPreimage = ContractIDPreimageXdr.FromAddress(
                from.copy(address = com.soneso.stellar.sdk.Address("GAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAWHF").toSCAddress())))
            else -> host.value
        }
        val function = if (defect == "function") SorobanAuthorizedFunctionXdr.CreateContractHostFn(
            CreateContractArgsXdr(creation.contractIdPreimage, creation.executable))
        else SorobanAuthorizedFunctionXdr.CreateContractV2HostFn(creation)
        val invocation = SorobanAuthorizedInvocationXdr(function, emptyList())
        val entry = SorobanAuthorizationEntryXdr(SorobanCredentialsXdr.Void,
            if (defect == "child") invocation.copy(subInvocations = listOf(invocation)) else invocation)
        val entries = when (defect) { "zero" -> emptyList(); "two" -> listOf(entry, entry); else -> listOf(entry) }
        val auth = entries.joinToString(",") { "\"${it.toXdrBase64()}\"" }
        val ledger = if (defect == "ledger") "" else ",\"latestLedger\":100"
        // No resource fee or transaction data: the shared route needs neither.
        return """{"jsonrpc":"2.0","id":"test","result":{"results":[{"auth":[$auth]}]$ledger}}"""
    }

    @Test
    fun testSharedDeployment_buildOnly_signsCheckedAddressEntryWithoutAccountFetch() = runTest {
        val nonces = mutableSetOf<Long>()
        val shared = OZSmartAccountConfig.createDefaultDeployer()
        // The shared keypair, a deployerSigner of an own account, and a deployerSigner at the shared address.
        for ((deployer, signer) in listOf(shared to null, KeyPair.random().let { it to KeyPairDeployerSigner(it) },
            shared to KeyPairDeployerSigner(shared))) for (retry in listOf(false, true)) {
            for (upgraded in listOf(false, true)) {
                signer?.calls?.clear()
                val rpc = MockRpc { index, method ->
                    if (method == "simulateTransaction") RpcReply(sharedSimulation(requestBodies.last()))
                    else unexpected(index, "shared build needs only simulation")
                }
                val kit = OZSmartAccountKit.createWithServer(mockConfig(registeringProvider(), deployer.takeIf { signer == null },
                    deployerSigner = signer).copy(useUpgradedAuth = upgraded), rpc.server)
                if (retry) seedPendingCredential(kit, deployer)
                val payload = if (retry) {
                    val result = kit.walletOperations.deployPendingCredential(credentialIdB64, autoSubmit = false)
                    assertNull(result.signedTransactionXdr)
                    assertNull(result.fundResult)
                    assertNotNull(result.relayerPayload)
                } else {
                    val result = kit.walletOperations.createWallet()
                    assertNull(result.signedTransactionXdr)
                    assertNull(result.fundResult)
                    assertNotNull(result.relayerPayload)
                }
                assertEquals(listOf("simulateTransaction"), rpc.calls)
                val simulated = simulatedDeployment(rpc.requestBodies.single()).value.tx
                assertEquals(1L, simulated.seqNum.value.value)
                assertEquals("GAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAWHF",
                    (simulated.sourceAccount as MuxedAccountXdr.Ed25519).value.let { StrKey.encodeEd25519PublicKey(it.value) })
                assertNull(simulated.operations.single().sourceAccount)
                val entry = SorobanAuthorizationEntryXdr.fromXdrBase64(payload.auth.single())
                val credentials = assertIs<SorobanCredentialsXdr.Address>(entry.credentials).value
                assertEquals(820u, credentials.signatureExpirationLedger.value)
                assertTrue(nonces.add(credentials.nonce.value), "Each build must use a fresh nonce")
                assertEquals(deployer.getAccountId(), com.soneso.stellar.sdk.Address.fromSCAddress(credentials.address).toString())
                val create = assertIs<HostFunctionXdr.CreateContractV2>(HostFunctionXdr.fromXdrBase64(payload.func))
                assertContentEquals(
                    XdrWriter().also { create.value.encode(it) }.toByteArray(),
                    XdrWriter().also { assertIs<SorobanAuthorizedFunctionXdr.CreateContractV2HostFn>(entry.rootInvocation.function).value.encode(it) }.toByteArray()
                )
                assertTrue(entry.rootInvocation.subInvocations.isEmpty())
                val preimage = HashIDPreimageXdr.SorobanAuthorization(HashIDPreimageSorobanAuthorizationXdr(
                    HashXdr(Util.hash(Network.TESTNET.networkPassphrase.encodeToByteArray())), credentials.nonce,
                    credentials.signatureExpirationLedger, entry.rootInvocation))
                val fields = Scv.fromMap(Scv.fromVec(credentials.signature).single()).entries
                    .associate { Scv.fromSymbol(it.key) to Scv.fromBytes(it.value) }
                assertContentEquals(deployer.getPublicKey(), fields.getValue("public_key"))
                assertTrue(deployer.verify(Util.hash(XdrWriter().also { preimage.encode(it) }.toByteArray()), fields.getValue("signature")))
                if (signer != null) {
                    // The signer received this entry with its nonce and expiration, without a signature.
                    val unsigned = entry.copy(credentials = SorobanCredentialsXdr.Address(credentials.copy(signature = Scv.toVoid())))
                    assertEquals(unsigned.toXdrBase64(), signer.calls.single())
                }
                assertEquals(CredentialDeploymentStatus.PENDING, kit.getStorage().get(credentialIdB64)?.deploymentStatus)
                assertFalse(kit.isConnected)
                rpc.assertNoUnexpectedRequests()
                kit.close()
            }
        }
    }

    @Test
    fun testSharedDeployment_invalidSimulation_refusesSigning() = runTest {
        val signer = KeyPairDeployerSigner(KeyPair.random())
        for (defect in listOf("zero", "two", "ledger", "function", "deployer", "salt", "wasm", "child")) for (withSigner in listOf(false, true)) {
            val rpc = MockRpc { index, method ->
                when (method) {
                    "simulateTransaction" -> RpcReply(sharedSimulation(requestBodies.last(), defect))
                    "getLedgerEntries" -> RpcReply(emptyLedgerEntriesResponseJson())
                    else -> unexpected(index, "shared build must not fetch an account")
                }
            }
            val kit = mockKit(rpc.server, registeringProvider(), deployerSigner = signer.takeIf { withSigner })
            val exception = assertFailsWith<TransactionException.SubmissionFailed>(defect) {
                kit.walletOperations.createWallet()
            }
            val reason = if (defect in listOf("zero", "two", "ledger"))
                "Shared deploy simulation did not return one create-contract authorization entry"
            else "Shared deploy simulation returned authorization for the wrong deployer"
            assertSubmissionFailed(exception, reason)
            assertEquals(CredentialDeploymentStatus.FAILED, kit.getStorage().get(credentialIdB64)?.deploymentStatus)
            // The address read before the marking finds no contract.
            assertEquals(listOf("simulateTransaction", "getLedgerEntries"), rpc.calls)
            assertTrue(signer.calls.isEmpty(), "$defect: no signer call")
            kit.close()
        }
    }

    @Test
    fun testSharedDeployment_undecodableAuthorization_isSubmissionFailedAndMarksFailed() = runTest {
        val rpc = MockRpc { index, method ->
            when (method) {
                "simulateTransaction" -> RpcReply(deploySimulationJson().replace("\"auth\": []", "\"auth\": [\"AAAA\"]"))
                "getLedgerEntries" -> RpcReply(emptyLedgerEntriesResponseJson())
                else -> unexpected(index, "an undecodable authorization must end the build")
            }
        }
        val kit = mockKit(rpc.server, registeringProvider())

        val error = assertFailsWith<TransactionException.SubmissionFailed> { kit.walletOperations.createWallet() }

        assertTrue(error.message.startsWith("Transaction submission failed: Failed to build deploy transaction: "), error.message)
        assertEquals(CredentialDeploymentStatus.FAILED, kit.getStorage().get(credentialIdB64)?.deploymentStatus)
        rpc.assertNoUnexpectedRequests()
        kit.close()
    }

    /**
     * A relayer that wraps the sent creation in its own envelope, and an RPC that simulates and
     * confirms it. While [refusal] is set, the relayer refuses the submission with that error.
     */
    private inner class RelayedSharedDeployment {
        var envelope = ""
        var refusal: String? = null
        val relayer = MockRelayer { body ->
            refusal?.let { return@MockRelayer relayerErrorJson(it, "FORBIDDEN") }
            val request = Json.parseToJsonElement(body).jsonObject
            val func = HostFunctionXdr.fromXdrBase64(request.getValue("func").jsonPrimitive.content)
            val relayerSource = KeyPair.random()
            val tx = com.soneso.stellar.sdk.TransactionBuilder(
                com.soneso.stellar.sdk.Account(relayerSource.getAccountId(), 42), Network.TESTNET)
                .setBaseFee(100).addOperation(InvokeHostFunctionOperation(func, emptyList())).setTimeout(30).build()
            tx.sign(relayerSource)
            envelope = tx.toEnvelopeXdrBase64()
            relayerSuccessJson(envelopeHash(envelope))
        }
        val rpc = MockRpc { index, method -> when (method) {
            "simulateTransaction" -> RpcReply(sharedSimulation(requestBodies.last()))
            "getTransaction" -> RpcReply(transactionSuccessJson(envelope))
            "getLedgerEntries" -> RpcReply(emptyLedgerEntriesResponseJson())
            else -> unexpected(index, "the relayer must submit the deployment")
        } }
    }

    @Test
    fun testSharedDeployment_submit_usesFuncAuthAndConfirmsRelayerEnvelope() = runTest {
        for (retry in listOf(false, true)) for (signer in listOf(null, KeyPairDeployerSigner(KeyPair.random()))) {
            val deployment = RelayedSharedDeployment()
            val (relayer, rpc) = deployment.relayer to deployment.rpc
            val kit = mockKit(rpc.server, registeringProvider(), relayerClient = relayer.client, deployerSigner = signer)
            if (retry) seedPendingCredential(kit, kit.getDeployer())
            val payload = if (retry) {
                val result = kit.walletOperations.deployPendingCredential(credentialIdB64)
                assertNull(result.signedTransactionXdr)
                assertEquals(envelopeHash(deployment.envelope), result.transactionHash)
                assertNotNull(result.relayerPayload)
            } else {
                val result = kit.walletOperations.createWallet(autoSubmit = true)
                assertNull(result.signedTransactionXdr)
                assertEquals(envelopeHash(deployment.envelope), result.transactionHash)
                assertNotNull(result.relayerPayload)
            }
            assertEquals(signer?.let { 1 }, signer?.calls?.size)
            val request = relayer.singleRequestJson()
            assertEquals(setOf("func", "auth"), request.keys)
            assertEquals(payload.func, request.getValue("func").jsonPrimitive.content)
            assertEquals(payload.auth.single(), request.getValue("auth").jsonArray.single().jsonPrimitive.content)
            assertEquals(0, rpc.callCount("sendTransaction"))
            assertApprovedRecord(kit, derivedContractId(kit.getDeployer()), envelopeHash(deployment.envelope))
            assertTrue(kit.isConnected)
            assertEquals(derivedContractId(kit.getDeployer()), kit.contractId)
            kit.close()
        }
    }

    private fun notAnEntry(deployer: String) =
        "deployerSigner returned a value that is not a base64 SorobanAuthorizationEntry XDR for the deployer $deployer"

    /** Runs a deployment of the seeded or a new credential through deployPendingCredential or createWallet. */
    private suspend fun deploy(kit: OZSmartAccountKit, retry: Boolean, autoSubmit: Boolean) {
        if (retry) kit.walletOperations.deployPendingCredential(credentialIdB64, autoSubmit)
        else kit.walletOperations.createWallet(autoSubmit = autoSubmit)
    }

    @Test
    fun testDeployerSigner_returnedEntry_reachesRelayerAndPayloadByteForByte() = runTest {
        val first = KeyPair.random()
        val second = KeyPair.random()
        // Keys other than the deployer's master key, and an expiration of the signer's own: the
        // network, not the SDK, judges the returned entry.
        val answers = listOf<Pair<String, suspend KeyPairDeployerSigner.(String) -> String>>(
            "one signature" to { sign(it, listOf(first)) },
            "two signatures, own expiration" to { sign(it, listOf(first, second), expiration = 900) }
        )
        for ((name, answer) in answers) for (retry in listOf(false, true)) for (autoSubmit in listOf(false, true)) {
            val case = "$name, retry=$retry, autoSubmit=$autoSubmit"
            val signer = KeyPairDeployerSigner(KeyPair.random())
            var returned = ""
            signer.respond = { signer.answer(it).also { signed -> returned = signed } }
            val deployment = RelayedSharedDeployment()
            val kit = mockKit(deployment.rpc.server, registeringProvider(), relayerClient = deployment.relayer.client, deployerSigner = signer)
            if (retry) seedPendingCredential(kit, kit.getDeployer())

            val payload = if (retry) kit.walletOperations.deployPendingCredential(credentialIdB64, autoSubmit).relayerPayload
            else kit.walletOperations.createWallet(autoSubmit = autoSubmit).relayerPayload
            assertEquals(listOf(returned), assertNotNull(payload, case).auth, case)
            if (autoSubmit) {
                assertEquals(returned, deployment.relayer.singleRequestJson().getValue("auth").jsonArray.single().jsonPrimitive.content, case)
                assertApprovedRecord(kit, derivedContractId(kit.getDeployer()), envelopeHash(deployment.envelope), case)
            } else {
                assertTrue(deployment.relayer.requestBodies.isEmpty(), case)
            }
            kit.close()
        }
    }

    @Test
    fun testDeployerSigner_failedAnswer_failsSigningMarksFailedAndRetrySucceeds() = runTest {
        val cases = listOf<Triple<String, suspend KeyPairDeployerSigner.(String) -> String, (String) -> String>>(
            Triple("signer error", { throw IllegalStateException("backend down") }) {
                "deployerSigner failed to sign the deployment authorization entry of $it: backend down"
            },
            Triple("no base64", { "not base64!" }, ::notAnEntry),
            Triple("no entry", { "AAAA" }, ::notAnEntry)
        )
        for ((name, answer, reason) in cases) for (retry in listOf(false, true)) for (autoSubmit in listOf(false, true)) {
            val case = "$name, retry=$retry, autoSubmit=$autoSubmit"
            val signer = KeyPairDeployerSigner(KeyPair.random())
            signer.respond = { signer.answer(it) }
            val deployment = RelayedSharedDeployment()
            val provider = registeringProvider()
            val kit = mockKit(deployment.rpc.server, provider, relayerClient = deployment.relayer.client, deployerSigner = signer)
            if (retry) seedPendingCredential(kit, kit.getDeployer())

            val ex = assertFailsWith<TransactionException.SigningFailed>(case) { deploy(kit, retry, autoSubmit) }
            assertEquals("Transaction signing failed: ${reason(signer.address)}", ex.message, case)
            assertNotNull(ex.cause, case)
            assertEquals(CredentialDeploymentStatus.FAILED, kit.getStorage().get(credentialIdB64)?.deploymentStatus, case)
            assertEquals(1, signer.calls.size, case)
            assertTrue(deployment.relayer.requestBodies.isEmpty(), case)
            assertFalse(kit.isConnected, case)

            // The same failed credential deploys once the signer answers with the signed entry.
            signer.respond = null
            kit.walletOperations.deployPendingCredential(credentialIdB64)
            assertEquals(if (retry) 0 else 1, provider.registerCallCount, case)
            assertEquals(derivedContractId(kit.getDeployer()), kit.contractId, case)
            assertApprovedRecord(kit, derivedContractId(kit.getDeployer()), case = case)
            assertEquals(setOf("func", "auth"), deployment.relayer.singleRequestJson().keys, case)
            kit.close()
        }
    }

    @Test
    fun testDeployerSigner_callerCancelledDuringSigner_recordsNoOutcomeAndSendsNothing() = runTest {
        val answers = listOf<suspend KeyPairDeployerSigner.(String) -> String>(
            { sign(it) }, { throw IllegalStateException("backend down") })
        for ((index, answer) in answers.withIndex()) for (retry in listOf(false, true)) for (autoSubmit in listOf(false, true)) {
            val case = "answer=$index, retry=$retry, autoSubmit=$autoSubmit"
            val signer = KeyPairDeployerSigner(KeyPair.random())
            val deployment = RelayedSharedDeployment()
            val kit = mockKit(deployment.rpc.server, registeringProvider(), relayerClient = deployment.relayer.client, deployerSigner = signer)
            if (retry) seedPendingCredential(kit, kit.getDeployer())
            val connected = recordConnections(kit)
            assertCallerCancellation { cancel ->
                signer.respond = { cancel(); signer.answer(it) }
                deploy(kit, retry, autoSubmit)
            }
            val stored = assertNotNull(kit.getStorage().get(credentialIdB64), case)
            assertEquals(CredentialDeploymentStatus.PENDING, stored.deploymentStatus, case)
            assertNull(stored.deploymentError, case)
            assertTrue(deployment.relayer.requestBodies.isEmpty(), case)
            assertNoConnection(kit, connected)
            kit.close()
        }
    }

    @Test
    fun testDeployerSigner_ownCancellation_passesUnchangedWithoutOutcome() = runTest {
        for (retry in listOf(false, true)) for (autoSubmit in listOf(false, true)) {
            val case = "retry=$retry, autoSubmit=$autoSubmit"
            val stopped = CancellationException("signer stopped")
            val signer = KeyPairDeployerSigner(KeyPair.random()) { throw stopped }
            val deployment = RelayedSharedDeployment()
            val kit = mockKit(deployment.rpc.server, registeringProvider(), relayerClient = deployment.relayer.client, deployerSigner = signer)
            if (retry) seedPendingCredential(kit, kit.getDeployer())

            assertSame(stopped, assertFailsWith<CancellationException>(case) { deploy(kit, retry, autoSubmit) }, case)
            val stored = assertNotNull(kit.getStorage().get(credentialIdB64), case)
            assertEquals(CredentialDeploymentStatus.PENDING, stored.deploymentStatus, case)
            assertNull(stored.deploymentError, case)
            assertTrue(deployment.relayer.requestBodies.isEmpty(), case)
            kit.close()
        }
    }

    @Test
    fun testDeployerSigner_refusedSubmission_marksFailedWithoutRpcFallbackAndRetryDeploys() = runTest {
        for (retry in listOf(false, true)) {
            val case = "retry=$retry"
            val signer = KeyPairDeployerSigner(KeyPair.random())
            // The deployment RPC answers no sendTransaction, so a fallback to it fails the test.
            val deployment = RelayedSharedDeployment().apply { refusal = "Deploy preimage address is not allowlisted" }
            val kit = mockKit(deployment.rpc.server, registeringProvider(), relayerClient = deployment.relayer.client, deployerSigner = signer)
            if (retry) seedPendingCredential(kit, kit.getDeployer())

            val ex = assertFailsWith<TransactionException.SubmissionFailed>(case) { deploy(kit, retry, autoSubmit = true) }
            assertSubmissionFailed(ex, "Deployment relayer error: Deploy preimage address is not allowlisted")
            assertEquals(listOf("simulateTransaction", "getLedgerEntries"), deployment.rpc.calls, case)
            assertEquals(setOf("func", "auth"), deployment.relayer.singleRequestJson().keys, case)
            assertEquals(CredentialDeploymentStatus.FAILED, kit.getStorage().get(credentialIdB64)?.deploymentStatus, case)
            assertFalse(kit.isConnected, case)

            // The same credential deploys once the relayer accepts the submission.
            deployment.refusal = null
            kit.walletOperations.deployPendingCredential(credentialIdB64)
            assertEquals(2, deployment.relayer.requestBodies.size, case)
            assertApprovedRecord(kit, derivedContractId(kit.getDeployer()), envelopeHash(deployment.envelope), case)
            assertTrue(kit.isConnected, case)
            kit.close()
        }
    }

    @Test
    fun testDeployment_publicOnlyDeployerWithoutSigner_refusedBeforeCeremonyAndBuild() = runTest {
        val addresses = listOf(KeyPair.random().getAccountId(), OZSmartAccountConfig.createDefaultDeployer().getAccountId())
        for (address in addresses) for (retry in listOf(false, true)) for (autoSubmit in listOf(false, true)) {
            val case = "$address, retry=$retry, autoSubmit=$autoSubmit"
            val deployer = KeyPair.fromAccountId(address)
            val provider = registeringProvider()
            val rpc = MockRpc { index, _ -> unexpected(index, "the refusal precedes every request") }
            val relayer = MockRelayer(relayerSuccessJson())
            val kit = mockKit(rpc.server, provider, deployer, relayerClient = relayer.client)
            if (retry) seedPendingCredential(kit, deployer)
            val before = kit.getStorage().getAll()

            val ex = assertFailsWith<TransactionException.SubmissionFailed>(case) { deploy(kit, retry, autoSubmit) }
            assertSubmissionFailed(ex, "The deployer $address holds no secret key, so it cannot sign its deployment " +
                "authorization entry. Set a `deployerSigner` for this account instead of the `deployerKeypair`.")
            assertEquals(0, provider.registerCallCount, case)
            assertTrue(rpc.calls.isEmpty(), case)
            assertTrue(relayer.requestBodies.isEmpty(), case)
            assertEquals(before, kit.getStorage().getAll(), case)
            kit.close()
        }
    }

    @Test
    fun testCreateWallet_autoSubmitFalse_signsDeployAndKeepsCredentialPendingWithoutConnecting() = runTest {
        val deployer = KeyPair.random()
        val provider = registeringProvider()
        val rpc = MockRpc { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                else -> unexpected(index, "the flow must stop after its scripted round-trips")
            }
        }
        val kit = mockKit(rpc.server, provider, deployer)

        val credentialCreated = mutableListOf<SmartAccountEvent.CredentialCreated>()
        val walletConnected = mutableListOf<SmartAccountEvent.WalletConnected>()
        kit.events.on<SmartAccountEvent.CredentialCreated> { credentialCreated.add(it) }
        kit.events.on<SmartAccountEvent.WalletConnected> { walletConnected.add(it) }

        val result = kit.walletOperations.createWallet(userName = "Alice", autoSubmit = false)

        val expectedContractId = derivedContractId(deployer)
        assertEquals(credentialIdB64, result.credentialId)
        assertEquals(expectedContractId, result.contractId)
        assertContentEquals(registrationPublicKey(), result.publicKey)
        assertEquals("Alice", result.nickname)
        assertNull(result.transactionHash, "autoSubmit = false must not submit the deploy transaction")

        // The deploy envelope is always produced, assembled from the simulation and deployer-signed.
        assertNull(result.relayerPayload)
        assertNull(result.fundResult)
        val signed = Transaction.fromEnvelopeXdr(assertNotNull(result.signedTransactionXdr), Network.TESTNET)
        assertEquals(deployer.getAccountId(), signed.sourceAccount)
        assertEquals(
            AbstractTransaction.MIN_BASE_FEE + simulatedMinResourceFee,
            signed.fee,
            "without a relayer the fee is the classic fee plus the simulated resource fee"
        )
        assertEquals(1, signed.signatures.size, "the deploy transaction must carry the deployer signature")

        assertNoConnection(kit, walletConnected)

        // The credential remains available for a later deployPendingCredential retry.
        val stored = assertNotNull(kit.credentialManager.getCredential(credentialIdB64))
        assertEquals(CredentialDeploymentStatus.PENDING, stored.deploymentStatus)
        assertEquals(expectedContractId, stored.contractId)
        assertEquals(listOf("internal"), stored.transports, "registration transports must be persisted")
        assertEquals("multiDevice", stored.deviceType)
        assertEquals(true, stored.backedUp)
        assertTrue(stored.isPrimary, "the wallet-creation passkey is the primary credential")
        assertEquals("Alice", stored.nickname)

        assertEquals(1, credentialCreated.size)
        assertEquals(credentialIdB64, credentialCreated.single().credential.credentialId)
    }

    @Test
    fun testCreateWallet_autoSubmitTrue_submitsConfirmsAndApprovesCredential() = runTest {
        val deployer = KeyPair.random()
        val provider = registeringProvider()
        val expectedContractId = derivedContractId(deployer)
        val rpc = MockRpc { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                2 -> RpcReply(sendPendingJson(envelopeHash(submittedEnvelope())))
                3 -> RpcReply(transactionSuccessJson(submittedEnvelope()))
                // The post-deploy credential cleanup re-checks the contract on-chain.
                else -> RpcReply(contractInstanceEntriesResponseJson(expectedContractId))
            }
        }
        val kit = mockKit(rpc.server, provider, deployer)

        val result = kit.walletOperations.createWallet(userName = "Bob", autoSubmit = true)

        assertEquals(envelopeHash(assertNotNull(result.signedTransactionXdr)), result.transactionHash)
        assertEquals(expectedContractId, result.contractId)
        assertTrue(assertNotNull(result.signedTransactionXdr).isNotEmpty())
        assertEquals(1, rpc.callCount("sendTransaction"))
        assertEquals(1, rpc.callCount("getTransaction"), "a SUCCESS on the first poll ends the loop")

        assertApprovedRecord(kit, expectedContractId, result.transactionHash)
        assertTrue(kit.isConnected)
        assertEquals(expectedContractId, kit.contractId)
    }

    @Test
    fun testCreateWallet_rpcSubmission_storesTheHashBeforeSending() = runTest {
        val deployer = KeyPair.random()
        val storage = InMemoryStorageAdapter()
        val hashAtSend = mutableListOf<String?>()
        val rpc = MockRpc { index, method ->
            when {
                index == 0 -> RpcReply(deployerAccountJson(deployer))
                method == "simulateTransaction" -> RpcReply(deploySimulationJson())
                method == "sendTransaction" -> {
                    hashAtSend.add(storage.get(credentialIdB64)?.deploymentTransactionHash)
                    RpcReply(sendPendingJson(envelopeHash(submittedEnvelope())))
                }
                else -> RpcReply(transactionSuccessJson(submittedEnvelope()))
            }
        }
        val kit = mockKit(rpc.server, registeringProvider(), deployer, storage)

        val result = kit.walletOperations.createWallet(autoSubmit = true)

        assertEquals(listOf(result.transactionHash), hashAtSend)
        kit.close()
    }

    @Test
    fun testCreateWallet_buildOnly_storesTheHashOfTheReturnedTransaction() = runTest {
        val deployer = KeyPair.random()
        val rpc = MockRpc { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                else -> unexpected(index, "autoSubmit = false must stop after simulation")
            }
        }
        val kit = mockKit(rpc.server, registeringProvider(), deployer)

        val result = kit.walletOperations.createWallet(autoSubmit = false)

        val stored = assertNotNull(kit.getStorage().get(credentialIdB64))
        assertEquals(envelopeHash(assertNotNull(result.signedTransactionXdr)), stored.deploymentTransactionHash)
        assertEquals(CredentialDeploymentStatus.PENDING, stored.deploymentStatus)
        assertNull(result.sessionSaveError)
        rpc.assertNoUnexpectedRequests()
        kit.close()
    }

    @Test
    fun testCreateWallet_confirmationLedger_zeroStaysPendingAndOneApproves() = runTest {
        for (ledger in listOf(0, 1)) {
            val deployer = KeyPair.random()
            val rpc = MockRpc { index, method ->
                when {
                    index == 0 -> RpcReply(deployerAccountJson(deployer))
                    method == "simulateTransaction" -> RpcReply(deploySimulationJson())
                    method == "sendTransaction" -> RpcReply(sendPendingJson(envelopeHash(submittedEnvelope())))
                    else -> RpcReply(transactionSuccessJson(submittedEnvelope()).replace("\"ledger\":1001", "\"ledger\":$ledger"))
                }
            }
            val kit = mockKit(rpc.server, registeringProvider(), deployer)
            if (ledger == 0) {
                val error = assertFailsWith<TransactionException.SubmissionFailed> { kit.walletOperations.createWallet(autoSubmit = true) }
                assertTrue(error.message.contains("names no ledger"), error.message)
                assertEquals(CredentialDeploymentStatus.PENDING, kit.getStorage().get(credentialIdB64)?.deploymentStatus)
                assertNull(kit.getStorage().get(credentialIdB64)?.birthWasmHash)
                assertFalse(kit.isConnected)
            } else {
                kit.walletOperations.createWallet(autoSubmit = true)
                assertApprovedRecord(kit, derivedContractId(deployer))
            }
            kit.close()
        }
    }

    @Test
    fun testCreateWallet_failureAtAnOccupiedAddress_leavesTheRecordUnchanged() = runTest {
        for (stage in listOf("relayer refusal", "on-chain failure")) {
            val deployer = KeyPair.random()
            val contract = derivedContractId(deployer)
            val rpc = MockRpc { index, method ->
                when {
                    index == 0 -> RpcReply(deployerAccountJson(deployer))
                    method == "simulateTransaction" -> RpcReply(deploySimulationJson())
                    method == "getTransaction" -> RpcReply(transactionFailedJson("AAAAAAAAAGT////9AAAAAA=="))
                    method == "getLedgerEntries" -> RpcReply(contractInstanceEntriesResponseJson(contract))
                    else -> unexpected(index, "$stage must end the deployment")
                }
            }
            var relayed = ""
            val relayer = MockRelayer { body ->
                relayed = Json.parseToJsonElement(body).jsonObject.getValue("xdr").jsonPrimitive.content
                if (stage == "relayer refusal") relayerErrorJson("rejected", "SUBMISSION_FAILED") else relayerSuccessJson(envelopeHash(relayed))
            }
            val kit = mockKit(rpc.server, registeringProvider(), deployer, relayerClient = relayer.client)

            assertFailsWith<TransactionException.SubmissionFailed>(stage) { kit.walletOperations.createWallet(autoSubmit = true) }

            val stored = assertNotNull(kit.getStorage().get(credentialIdB64))
            assertEquals(CredentialDeploymentStatus.PENDING, stored.deploymentStatus, stage)
            assertNull(stored.deploymentError, stage)
            assertEquals("getLedgerEntries", rpc.calls.last(), "$stage: the address was read")
            rpc.assertNoUnexpectedRequests()
            kit.close()
        }
    }

    @Test
    fun testCreateWallet_relayerUnanswered_marksFailedAtAnEmptyAddress() = runTest {
        val deployer = KeyPair.random()
        val rpc = MockRpc { index, method ->
            when {
                index == 0 -> RpcReply(deployerAccountJson(deployer))
                method == "simulateTransaction" -> RpcReply(deploySimulationJson())
                method == "getLedgerEntries" -> RpcReply(emptyLedgerEntriesResponseJson())
                else -> unexpected(index, "an unanswered relayer request must end the deployment")
            }
        }
        val relayer = MockRelayer { throw IllegalStateException("connection reset") }
        val kit = mockKit(rpc.server, registeringProvider(), deployer, relayerClient = relayer.client)

        val error = assertFailsWith<TransactionException.SubmissionFailed> { kit.walletOperations.createWallet(autoSubmit = true) }

        val stored = assertNotNull(kit.getStorage().get(credentialIdB64))
        assertEquals(CredentialDeploymentStatus.FAILED, stored.deploymentStatus)
        assertEquals(error.message, stored.deploymentError)
        assertNull(stored.deploymentTransactionHash)
        rpc.assertNoUnexpectedRequests()
        kit.close()
    }

    @Test
    fun testCreateWallet_signerKeyData_256BytesPassAnd257AreRefusedBeforeStorage() = runTest {
        for (credentialSize in listOf(191, 192)) {
            val provider = registeringProvider(ByteArray(credentialSize) { 1 })
            val kit = mockKit(buildNoRpcMockServer(), provider, KeyPair.random())
            if (credentialSize == 192) {
                val error = assertFailsWith<ValidationException.InvalidInput> { kit.walletOperations.createWallet() }
                assertTrue(error.message!!.contains("257 bytes"), error.message)
                assertTrue(kit.getStorage().getAll().isEmpty())
            } else {
                assertFailsWith<TransactionException> { kit.walletOperations.createWallet() }
                assertEquals(1, kit.getStorage().getAll().size, "a 256-byte key data passes to the build")
            }
            assertEquals(1, provider.registerCallCount)
            kit.close()
        }
    }

    @Test
    fun testCreateWallet_confirmationPollRetriesUntilSuccess() = runTest {
        val deployer = KeyPair.random()
        val provider = registeringProvider()
        val expectedContractId = derivedContractId(deployer)
        var getTransactionCalls = 0
        val rpc = MockRpc { index, method ->
            when {
                index == 0 -> RpcReply(deployerAccountJson(deployer))
                index == 1 -> RpcReply(deploySimulationJson())
                index == 2 -> RpcReply(sendPendingJson(envelopeHash(submittedEnvelope())))
                method == "getTransaction" -> {
                    getTransactionCalls++
                    if (getTransactionCalls < 3) RpcReply(transactionNotFoundJson())
                    else RpcReply(transactionSuccessJson(submittedEnvelope()))
                }
                else -> RpcReply(contractInstanceEntriesResponseJson(expectedContractId))
            }
        }
        val kit = mockKit(rpc.server, provider, deployer)

        val result = kit.walletOperations.createWallet(autoSubmit = true)

        assertEquals(envelopeHash(assertNotNull(result.signedTransactionXdr)), result.transactionHash)
        assertEquals(
            3,
            getTransactionCalls,
            "NOT_FOUND keeps the confirmation loop polling until the transaction lands"
        )
    }

    @Test
    fun testCreateWallet_registrationCancelled_preservesProviderException() = runTest {
        val cancelled = WebAuthnException.cancelled()
        val provider = MockWebAuthnProvider().apply { registrationException = cancelled }
        val kit = mockKit(buildNoRpcMockServer(), provider)
        val connected = recordConnections(kit)

        val exception = assertFailsWith<WebAuthnException.Cancelled> {
            kit.walletOperations.createWallet()
        }
        assertSame(cancelled, exception)
        assertEquals(4004, exception.code.code)
        assertTrue(kit.getStorage().getAll().isEmpty())
        assertNoConnection(kit, connected)
    }

    @Test
    fun testCreateWallet_credentialStorageReadFailure_wrappedAsStorageException() = runTest {
        // A storage backend that fails to read cannot support the duplicate check inside
        // createPendingCredential; the failure is reported as StorageException.ReadFailed
        // naming the credential it could not read.
        val provider = registeringProvider()
        val kit = mockKit(buildNoRpcMockServer(), provider, storage = FailingReadStorage())

        val connected = recordConnections(kit)

        val exception = assertFailsWith<StorageException.ReadFailed> {
            kit.walletOperations.createWallet()
        }
        assertTrue(
            exception.message.contains(credentialIdB64),
            "the storage failure must name the credential key; got: ${exception.message}"
        )
        assertEquals(1, provider.registerCallCount)
        assertFalse(kit.isConnected, "storage failure must abort before the connected state is set")
        assertNoConnection(kit, connected)
    }

    @Test
    fun testCreateWallet_deployBuildFailure_marksCredentialFailed() = runTest {
        // A build first simulates with the shared deployer, and first reads the account of a
        // deployer set in the config. An RPC-less server fails either step, and the credential
        // is marked FAILED so deployPendingCredential can retry.
        val cases = listOf(
            Triple(null, TransactionException.SimulationFailed::class, "Failed to simulate deployment transaction"),
            Triple(KeyPair.random(), TransactionException.SubmissionFailed::class, "Failed to fetch deployer account")
        )
        for ((deployer, exceptionClass, failingStep) in cases) {
            val kit = mockKit(buildNoRpcMockServer(), registeringProvider(), deployer)

            val exception = assertFailsWith(exceptionClass) {
                kit.walletOperations.createWallet()
            }
            assertTrue(
                exception.message.contains(failingStep),
                "the build failure must name the failing step; got: ${exception.message}"
            )

            val stored = assertNotNull(kit.credentialManager.getCredential(credentialIdB64), failingStep)
            assertEquals(CredentialDeploymentStatus.FAILED, stored.deploymentStatus, failingStep)
            assertNotNull(stored.deploymentError, "the failure reason must be recorded on the credential")
            kit.close()
        }
    }

    @Test
    fun testCreateWallet_simulationTransportFailure_wrappedAsSimulationFailed() = runTest {
        val deployer = KeyPair.random()
        val provider = registeringProvider()
        val rpc = MockRpc { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                else -> transportFailure
            }
        }
        val kit = mockKit(rpc.server, provider, deployer)

        val exception = assertFailsWith<TransactionException.SimulationFailed> {
            kit.walletOperations.createWallet()
        }
        assertTrue(
            exception.message.contains("Failed to simulate deployment transaction"),
            "a transport failure during simulation must surface as a simulation failure; got: ${exception.message}"
        )
        assertEquals(
            CredentialDeploymentStatus.FAILED,
            assertNotNull(kit.credentialManager.getCredential(credentialIdB64)).deploymentStatus
        )
    }

    @Test
    fun testCreateWallet_simulationReturnsError_throwsSimulationFailed() = runTest {
        val deployer = KeyPair.random()
        val provider = registeringProvider()
        val rpc = MockRpc { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                else -> RpcReply(simulationErrorJson("HostError: contract wasm not found"))
            }
        }
        val kit = mockKit(rpc.server, provider, deployer)

        val exception = assertFailsWith<TransactionException.SimulationFailed> {
            kit.walletOperations.createWallet()
        }
        assertTrue(
            exception.message.contains("contract wasm not found"),
            "the simulation error text must reach the caller; got: ${exception.message}"
        )
    }

    // ========================================================================
    // createWallet() Submission Method Selection
    // ========================================================================

    @Test
    fun testCreateWallet_forceRelayer_feeIsResourceFeeOnly() = runTest {
        // The relayer wraps the deploy in a fee bump carrying the outer fee, so the inner
        // transaction fee must be exactly the simulated resource fee rather than the assembled
        // classic-plus-resource total.
        val deployer = KeyPair.random()
        val provider = registeringProvider()
        val rpc = MockRpc { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                else -> unexpected(index, "the flow must stop after its scripted round-trips")
            }
        }
        val kit = mockKit(rpc.server, provider, deployer)

        val result = kit.walletOperations.createWallet(
            autoSubmit = false,
            forceMethod = SubmissionMethod.RELAYER
        )

        val signed = Transaction.fromEnvelopeXdr(assertNotNull(result.signedTransactionXdr), Network.TESTNET)
        assertEquals(simulatedMinResourceFee, signed.fee)
        assertEquals(1, signed.signatures.size, "the rebuilt relayer transaction must still be signed")
    }

    @Test
    fun testCreateWallet_forceRelayer_simulationWithoutResourceFee_throwsSubmissionFailed() = runTest {
        val deployer = KeyPair.random()
        val provider = registeringProvider()
        val rpc = MockRpc { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                else -> RpcReply(deploySimulationJson(minResourceFee = null))
            }
        }
        val kit = mockKit(rpc.server, provider, deployer)

        val exception = assertFailsWith<TransactionException.SubmissionFailed> {
            kit.walletOperations.createWallet(
                autoSubmit = false,
                forceMethod = SubmissionMethod.RELAYER
            )
        }
        assertTrue(
            exception.message.contains("min resource fee"),
            "the relayer fee rebuild must report the missing resource fee; got: ${exception.message}"
        )
        assertEquals(
            CredentialDeploymentStatus.FAILED,
            assertNotNull(kit.credentialManager.getCredential(credentialIdB64)).deploymentStatus
        )
    }

    @Test
    fun testCreateWallet_forceRelayer_withoutRelayerClient_throwsSubmissionFailed() = runTest {
        val deployer = KeyPair.random()
        val provider = registeringProvider()
        val rpc = MockRpc { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                2 -> RpcReply(emptyLedgerEntriesResponseJson())
                else -> unexpected(index, "submission must not reach the RPC when the relayer is selected")
            }
        }
        val kit = mockKit(rpc.server, provider, deployer)

        val exception = assertFailsWith<TransactionException.SubmissionFailed> {
            kit.walletOperations.createWallet(
                autoSubmit = true,
                forceMethod = SubmissionMethod.RELAYER
            )
        }
        assertTrue(
            exception.message.contains("no relayer is configured"),
            "forcing the relayer without one configured must say so; got: ${exception.message}"
        )
        assertEquals(
            CredentialDeploymentStatus.FAILED,
            assertNotNull(kit.credentialManager.getCredential(credentialIdB64)).deploymentStatus,
            "a deployment that never left the device marks the credential FAILED"
        )
        assertEquals("getLedgerEntries", rpc.calls.last(), "the marking first reads the wallet address")
        rpc.assertNoUnexpectedRequests()
    }

    @Test
    fun testCreateWallet_forceRpc_submitsThroughRpc() = runTest {
        val deployer = KeyPair.random()
        val provider = registeringProvider()
        val expectedContractId = derivedContractId(deployer)
        val rpc = MockRpc { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                2 -> RpcReply(sendPendingJson(envelopeHash(submittedEnvelope())))
                3 -> RpcReply(transactionSuccessJson(submittedEnvelope()))
                else -> RpcReply(contractInstanceEntriesResponseJson(expectedContractId))
            }
        }
        val kit = mockKit(rpc.server, provider, deployer)

        val result = kit.walletOperations.createWallet(
            autoSubmit = true,
            forceMethod = SubmissionMethod.RPC
        )

        assertEquals(envelopeHash(assertNotNull(result.signedTransactionXdr)), result.transactionHash)
        val signed = Transaction.fromEnvelopeXdr(assertNotNull(result.signedTransactionXdr), Network.TESTNET)
        assertEquals(
            AbstractTransaction.MIN_BASE_FEE + simulatedMinResourceFee,
            signed.fee,
            "an explicitly forced RPC submission keeps the assembled classic-plus-resource fee"
        )
    }

    // ========================================================================
    // createWallet() Relayer Submission
    //
    // A configured relayer is selected without any forceMethod, and the deploy is handed over
    // as a signed envelope (relayer XDR mode) rather than sent to the RPC.
    // ========================================================================

    @Test
    fun testCreateWallet_relayerConfigured_submitsSignedEnvelopeAndConfirms() = runTest {
        val deployer = KeyPair.random()
        val provider = registeringProvider()
        val expectedContractId = derivedContractId(deployer)
        var relayerEnvelope = ""
        val rpc = MockRpc { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                2 -> RpcReply(transactionSuccessJson(relayerEnvelope))
                else -> RpcReply(contractInstanceEntriesResponseJson(expectedContractId))
            }
        }
        val relayer = MockRelayer { body ->
            relayerEnvelope = Json.parseToJsonElement(body).jsonObject.getValue("xdr").jsonPrimitive.content
            relayerSuccessJson(envelopeHash(relayerEnvelope))
        }
        val kit = mockKit(rpc.server, provider, deployer, relayerClient = relayer.client)

        val result = kit.walletOperations.createWallet(userName = "Rita", autoSubmit = true)

        assertEquals(envelopeHash(assertNotNull(result.signedTransactionXdr)), result.transactionHash, "the hash reported by the relayer is returned")
        assertEquals(expectedContractId, result.contractId)
        assertEquals(
            0,
            rpc.callCount("sendTransaction"),
            "a configured relayer is auto-detected, so the deploy never reaches the RPC submit endpoint"
        )
        assertEquals(1, rpc.callCount("getTransaction"), "confirmation still polls the RPC for the relayed hash")

        // The relayer receives the signed envelope under "xdr" — the fee-bump mode — not the
        // host function and auth entries.
        val payload = relayer.singleRequestJson()
        assertNull(payload["func"], "the deploy uses the signed-envelope relayer mode")
        val submittedXdr = assertNotNull(payload["xdr"]).jsonPrimitive.content
        assertEquals(
            assertNotNull(result.signedTransactionXdr),
            submittedXdr,
            "the relayer must receive exactly the envelope reported back to the caller"
        )
        val submitted = Transaction.fromEnvelopeXdr(submittedXdr, Network.TESTNET)
        assertEquals(
            simulatedMinResourceFee,
            submitted.fee,
            "the relayer wraps the inner transaction in a fee bump, so its fee is the resource fee alone"
        )
        assertEquals(1, submitted.signatures.size, "the relayer fee-bumps an already deployer-signed envelope")

        assertApprovedRecord(kit, expectedContractId, result.transactionHash)
        assertTrue(kit.isConnected)
    }

    @Test
    fun testCreateWallet_relayerRejectsSubmission_marksCredentialFailed() = runTest {
        val deployer = KeyPair.random()
        val provider = registeringProvider()
        val rpc = MockRpc { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                else -> unexpected(index, "a rejected relayer submission must not fall back to the RPC")
            }
        }
        val relayer = MockRelayer(
            relayerErrorJson("relayer channel pool exhausted", RelayerErrorCodes.POOL_CAPACITY)
        )
        val kit = mockKit(rpc.server, provider, deployer, relayerClient = relayer.client)

        val exception = assertFailsWith<TransactionException.SubmissionFailed> {
            kit.walletOperations.createWallet(autoSubmit = true)
        }
        assertTrue(
            exception.message.contains("relayer channel pool exhausted"),
            "the relayer's own error text must reach the caller; got: ${exception.message}"
        )

        val stored = assertNotNull(kit.credentialManager.getCredential(credentialIdB64))
        assertEquals(
            CredentialDeploymentStatus.FAILED,
            stored.deploymentStatus,
            "a rejected relayer submission is a failed deployment attempt"
        )
        assertTrue(
            assertNotNull(stored.deploymentError).contains("relayer channel pool exhausted"),
            "the recorded failure reason must carry the relayer error; got: ${stored.deploymentError}"
        )
    }

    @Test
    fun testCreateWallet_relayerAcceptsWithoutHash_throwsSubmissionFailed() = runTest {
        // Without a hash the deployment cannot be confirmed, so the credential is marked FAILED.
        val deployer = KeyPair.random()
        val provider = registeringProvider()
        val rpc = MockRpc { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                2 -> RpcReply(emptyLedgerEntriesResponseJson())
                else -> unexpected(index, "confirmation must not start without a transaction hash")
            }
        }
        val relayer = MockRelayer(relayerSuccessWithoutHashJson())
        val kit = mockKit(rpc.server, provider, deployer, relayerClient = relayer.client)
        val connected = recordConnections(kit)

        val exception = assertFailsWith<TransactionException.SubmissionFailed> {
            kit.walletOperations.createWallet(autoSubmit = true)
        }
        assertSubmissionFailed(exception, "No transaction hash returned from relayer")
        val stored = assertNotNull(kit.getStorage().get(credentialIdB64))
        assertEquals(
            CredentialDeploymentStatus.FAILED, stored.deploymentStatus,
            "a reply without a hash marks the credential FAILED"
        )
        assertEquals(exception.message, stored.deploymentError)
        assertEquals(0, rpc.callCount("getTransaction"))
        assertNoConnection(kit, connected)
        rpc.assertNoUnexpectedRequests()
    }

    @Test
    fun testCreateWallet_relayerConfiguredButForcedRpc_leavesRelayerUntouched() = runTest {
        val deployer = KeyPair.random()
        val provider = registeringProvider()
        val expectedContractId = derivedContractId(deployer)
        val rpc = MockRpc { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                2 -> RpcReply(sendPendingJson(envelopeHash(submittedEnvelope())))
                3 -> RpcReply(transactionSuccessJson(submittedEnvelope()))
                else -> RpcReply(contractInstanceEntriesResponseJson(expectedContractId))
            }
        }
        val relayer = MockRelayer(relayerSuccessJson())
        val kit = mockKit(rpc.server, provider, deployer, relayerClient = relayer.client)

        val result = kit.walletOperations.createWallet(
            autoSubmit = true,
            forceMethod = SubmissionMethod.RPC
        )

        assertEquals(envelopeHash(assertNotNull(result.signedTransactionXdr)), result.transactionHash)
        assertEquals(1, rpc.callCount("sendTransaction"))
        assertTrue(relayer.requestBodies.isEmpty(), "forceMethod must override the configured relayer")
        val signed = Transaction.fromEnvelopeXdr(assertNotNull(result.signedTransactionXdr), Network.TESTNET)
        assertEquals(
            AbstractTransaction.MIN_BASE_FEE + simulatedMinResourceFee,
            signed.fee,
            "forcing the RPC also selects the classic-plus-resource fee, not the relayer fee shape"
        )
    }

    // ========================================================================
    // createWallet() Submission Failures
    // ========================================================================

    @Test
    fun testCreateWallet_sendTransactionTransportFailure_keepsCredentialPendingWithHash() = runTest {
        val deployer = KeyPair.random()
        val provider = registeringProvider()
        val rpc = MockRpc { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                else -> transportFailure
            }
        }
        val kit = mockKit(rpc.server, provider, deployer)

        val exception = assertFailsWith<TransactionException.SubmissionFailed> {
            kit.walletOperations.createWallet(autoSubmit = true)
        }
        assertTrue(
            exception.message.contains("Failed to send deployment transaction"),
            "got: ${exception.message}"
        )
        // The network may have received the transaction, so its hash stays for a later check.
        val stored = assertNotNull(kit.credentialManager.getCredential(credentialIdB64))
        assertEquals(CredentialDeploymentStatus.PENDING, stored.deploymentStatus)
        assertEquals(envelopeHash(rpc.submittedEnvelope()), stored.deploymentTransactionHash)
        assertNull(stored.deploymentError)
    }

    @Test
    fun testCreateWallet_sendTransactionReturnsErrorResult_marksCredentialFailed() = runTest {
        val deployer = KeyPair.random()
        val provider = registeringProvider()
        val errorResultXdr = "AAAAAAAAAGT////7AAAAAA=="
        val rpc = MockRpc { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                else -> RpcReply(sendErrorResultJson(errorResultXdr))
            }
        }
        val kit = mockKit(rpc.server, provider, deployer)

        val exception = assertFailsWith<TransactionException.SubmissionFailed> {
            kit.walletOperations.createWallet(autoSubmit = true)
        }
        assertTrue(
            exception.message.contains(errorResultXdr),
            "the rejected submission must surface the error result XDR; got: ${exception.message}"
        )
        val stored = assertNotNull(kit.credentialManager.getCredential(credentialIdB64))
        assertEquals(CredentialDeploymentStatus.FAILED, stored.deploymentStatus)
        assertTrue(assertNotNull(stored.deploymentError).contains(errorResultXdr))
    }

    @Test
    fun testCreateWallet_confirmationReportsFailed_marksCredentialFailed() = runTest {
        val deployer = KeyPair.random()
        val provider = registeringProvider()
        val resultXdr = "AAAAAAAAAGT////9AAAAAA=="
        val rpc = MockRpc { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                2 -> RpcReply(sendPendingJson())
                else -> RpcReply(transactionFailedJson(resultXdr))
            }
        }
        val kit = mockKit(rpc.server, provider, deployer)

        val exception = assertFailsWith<TransactionException.SubmissionFailed> {
            kit.walletOperations.createWallet(autoSubmit = true)
        }
        assertTrue(
            exception.message.contains(resultXdr),
            "an on-chain failure must surface its result XDR; got: ${exception.message}"
        )
        assertEquals(1, rpc.callCount("getTransaction"), "FAILED ends the poll immediately")
        val hash = envelopeHash(rpc.submittedEnvelope())
        val stored = assertNotNull(kit.credentialManager.getCredential(credentialIdB64))
        assertEquals(CredentialDeploymentStatus.FAILED, stored.deploymentStatus)
        assertEquals("Deployment failed: $resultXdr (transaction $hash)", stored.deploymentError)
        assertEquals(hash, stored.deploymentTransactionHash)
    }

    @Test
    fun testCreateWallet_confirmationFailedWithoutResultXdr_marksCredentialFailed() = runTest {
        val deployer = KeyPair.random()
        val rpc = MockRpc { index, method ->
            when {
                index == 0 -> RpcReply(deployerAccountJson(deployer))
                method == "simulateTransaction" -> RpcReply(deploySimulationJson())
                method == "sendTransaction" -> RpcReply(sendPendingJson())
                method == "getTransaction" -> RpcReply(transactionFailedJson())
                method == "getLedgerEntries" -> RpcReply(emptyLedgerEntriesResponseJson())
                else -> unexpected(index, "a FAILED transaction must end the deployment")
            }
        }
        val kit = mockKit(rpc.server, registeringProvider(), deployer)
        val connected = recordConnections(kit)

        val exception = assertFailsWith<TransactionException.SubmissionFailed> {
            kit.walletOperations.createWallet(autoSubmit = true)
        }

        val hash = envelopeHash(rpc.submittedEnvelope())
        assertSubmissionFailed(exception, "Deployment failed: unknown (transaction $hash)")
        val stored = assertNotNull(kit.getStorage().get(credentialIdB64))
        assertEquals(CredentialDeploymentStatus.FAILED, stored.deploymentStatus)
        assertEquals("Deployment failed: unknown (transaction $hash)", stored.deploymentError)
        assertEquals(hash, stored.deploymentTransactionHash)
        assertEquals(1, rpc.callCount("getTransaction"), "FAILED ends the poll immediately")
        assertNoConnection(kit, connected)
        rpc.assertNoUnexpectedRequests()
    }

    @Test
    fun testCreateWallet_confirmationNeverLands_throwsTimeoutAndKeepsCredentialPending() = runTest {
        val deployer = KeyPair.random()
        val provider = registeringProvider()
        val rpc = MockRpc { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                2 -> RpcReply(sendPendingJson())
                else -> RpcReply(transactionNotFoundJson())
            }
        }
        val kit = mockKit(rpc.server, provider, deployer)
        val connected = recordConnections(kit)

        val exception = assertFailsWith<TransactionException.Timeout> {
            kit.walletOperations.createWallet(autoSubmit = true)
        }
        assertTrue(
            exception.message.contains("Deployment confirmation timed out"),
            "got: ${exception.message}"
        )
        assertEquals(10, rpc.callCount("getTransaction"), "the confirmation loop makes exactly 10 attempts")
        val hash = envelopeHash(rpc.submittedEnvelope())
        val stored = assertNotNull(kit.credentialManager.getCredential(credentialIdB64))
        assertEquals(CredentialDeploymentStatus.PENDING, stored.deploymentStatus)
        assertEquals(hash, stored.deploymentTransactionHash)
        assertEquals(5004, exception.code.code)
        assertEquals("Deployment confirmation timed out (transaction $hash)", exception.message)
        assertNull(stored.deploymentError)
        assertNoConnection(kit, connected)
    }

    @Test
    fun testCreateWallet_confirmationTransportFailures_retryThenTimeOut() = runTest {
        // A polling round-trip that fails at the transport level is retried rather than aborting
        // the deployment; only exhausting all attempts surfaces the timeout.
        val deployer = KeyPair.random()
        val provider = registeringProvider()
        val rpc = MockRpc { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                2 -> RpcReply(sendPendingJson())
                else -> transportFailure
            }
        }
        val kit = mockKit(rpc.server, provider, deployer)

        assertFailsWith<TransactionException.Timeout> {
            kit.walletOperations.createWallet(autoSubmit = true)
        }
        assertEquals(
            10,
            rpc.callCount("getTransaction"),
            "each transport failure is retried until the attempt budget is exhausted"
        )
        assertEquals(envelopeHash(rpc.submittedEnvelope()), kit.getStorage().get(credentialIdB64)?.deploymentTransactionHash)
        assertNull(kit.getStorage().get(credentialIdB64)?.deploymentError)
        assertEquals(
            CredentialDeploymentStatus.PENDING,
            assertNotNull(kit.credentialManager.getCredential(credentialIdB64)).deploymentStatus
        )
    }

    // ========================================================================
    // createWallet() Auto-Fund
    // ========================================================================

    @Test
    fun testAutoFund_visibilityErrors_returnFundingResultAndKeepSession() = runTest {
        for (retry in listOf(false, true)) {
            for (decodeFailure in listOf(false, true)) {
                val deployer = KeyPair.random()
                val rpc = MockRpc(unconfinedDispatch = true) { index, _ -> when (index) {
                    0 -> RpcReply(deployerAccountJson(deployer))
                    1 -> RpcReply(deploySimulationJson())
                    2 -> RpcReply(sendPendingJson(envelopeHash(submittedEnvelope())))
                    3 -> RpcReply(transactionSuccessJson(submittedEnvelope()))
                    else -> if (decodeFailure) RpcReply(ledgerEntriesResponseJson("AAAA")) else transportFailure
                } }
                val kit = mockKit(rpc.server, registeringProvider(), deployer)
                try {
                    if (retry) seedPendingCredential(kit, deployer)
                    val funding = if (retry) kit.walletOperations.deployPendingCredential(
                        credentialIdB64, autoFund = true, nativeTokenContract = validContractAddress).fundResult
                    else kit.walletOperations.createWallet(autoSubmit = true, autoFund = true,
                        nativeTokenContract = validContractAddress).fundResult
                    assertFalse(assertNotNull(funding).success)
                    assertNull(funding.amount)
                    assertNull(funding.transactionHash)
                    assertNotNull(funding.error)
                    assertEquals(1, rpc.callCount("sendTransaction"), "No funding transaction is submitted")
                    assertApprovedRecord(kit, derivedContractId(deployer))
                    assertTrue(kit.isConnected)
                    assertEquals(derivedContractId(deployer), kit.getStorage().getSession()?.contractId)
                } finally {
                    kit.close()
                }
            }
        }
    }

    @Test
    fun testAutoFund_outcomes_returnWalletAndFundingHashAndKeepApproval() = runTest {
        for (retry in listOf(false, true)) {
            for (outcome in listOf("success", "failed", "transport", "cancel")) {
                val deployer = KeyPair.random()
                val contract = derivedContractId(deployer)
                val fundingHash = "a".repeat(64)
                val cancellation = DependencyCancellation("funding cancelled")
                val fundingFailure = IllegalStateException("funding transport unavailable")
                var deploymentEnvelope = ""
                val rpc = MockRpc(unconfinedDispatch = true) { index, method -> when (index) {
                    0 -> RpcReply(deployerAccountJson(deployer))
                    1 -> RpcReply(deploySimulationJson())
                    2 -> {
                        deploymentEnvelope = submittedEnvelope()
                        RpcReply(sendPendingJson(envelopeHash(deploymentEnvelope)))
                    }
                    3 -> RpcReply(transactionSuccessJson(deploymentEnvelope))
                    4 -> RpcReply(contractInstanceEntriesResponseJson(contract))
                    5, 6, 10 -> RpcReply(deployerAccountJson(deployer))
                    7 -> RpcReply(fundingBalanceSimulationJson())
                    8, 11 -> RpcReply(deploySimulationJson())
                    9 -> RpcReply(latestLedgerResponseJson(100))
                    12 -> {
                        if (outcome == "transport") throw fundingFailure
                        RpcReply(sendPendingJson(fundingHash))
                    }
                    else -> when (method) {
                        "getTransaction" -> when (outcome) {
                            "cancel" -> throw cancellation
                            "failed" -> RpcReply(transactionFailedJson())
                            else -> RpcReply(transactionSuccessJson())
                        }
                        "getLedgerEntries" -> RpcReply(contractInstanceEntriesResponseJson(contract))
                        else -> unexpected(index, "unexpected funding call $method")
                    }
                } }
                val friendbot = HttpClient(MockEngine {
                    respond("""{"successful":true}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
                })
                com.soneso.stellar.sdk.FriendBot.httpClientOverride = friendbot
                val kit = mockKit(rpc.server, registeringProvider(), deployer)
                try {
                    if (retry) seedPendingCredential(kit, deployer)
                    suspend fun deploy(): FundWalletResult? = if (retry) {
                        kit.walletOperations.deployPendingCredential(credentialIdB64, autoFund = true,
                            nativeTokenContract = validContractAddress).fundResult
                    } else {
                        kit.walletOperations.createWallet(autoSubmit = true, autoFund = true,
                            nativeTokenContract = validContractAddress).fundResult
                    }
                    if (outcome == "cancel") {
                        assertSame(cancellation, assertFailsWith<CancellationException> { deploy() })
                        assertApprovedRecord(kit, contract)
                    } else {
                        val result = assertNotNull(deploy())
                        assertEquals(if (outcome == "transport") null else fundingHash, result.transactionHash)
                        assertEquals(outcome == "success", result.success)
                        if (result.success) {
                            // 1000 XLM less the inclusion fee of 100 and the resource fee of 12,345 stroops.
                            assertEquals("999.9987555", result.amount)
                            assertNull(result.error)
                        } else {
                            assertNull(result.amount)
                            val error = assertNotNull(result.error)
                            if (outcome == "transport") {
                                assertEquals("Transaction submission failed: Wallet funding failed: ${fundingFailure.message}", error.message)
                                assertEquals(fundingFailure.message, assertIs<IllegalStateException>(error.cause).message)
                            }
                        }
                        assertApprovedRecord(kit, contract)
                    }
                    assertTrue(kit.isConnected)
                    assertEquals(contract, kit.getStorage().getSession()?.contractId)
                    rpc.assertNoUnexpectedRequests()
                } finally {
                    com.soneso.stellar.sdk.FriendBot.httpClientOverride = null
                    friendbot.close()
                    kit.close()
                }
            }
        }
    }

    @Test
    fun testAutoFund_relayerConfigured_fundsThroughRpcUnlessRelayerForced() = runTest {
        // The configured relayer takes the deployment. It sponsors only calls of wallet contracts,
        // so the funding transfer goes to the RPC unless the caller's forceMethod, which both
        // methods pass on to the funding, forces the relayer.
        for (retry in listOf(false, true)) {
            for (forceMethod in listOf(null, SubmissionMethod.RELAYER)) {
                val deployer = KeyPair.random()
                val contract = derivedContractId(deployer)
                val fundingHash = "a".repeat(64)
                var deploymentEnvelope = ""
                val relayer = MockRelayer { body ->
                    val envelope = Json.parseToJsonElement(body).jsonObject["xdr"]?.jsonPrimitive?.content
                    if (envelope != null) deploymentEnvelope = envelope
                    relayerSuccessJson(if (envelope != null) envelopeHash(envelope) else fundingHash)
                }
                val rpc = MockRpc(unconfinedDispatch = true) { index, method -> when (index) {
                    0 -> RpcReply(deployerAccountJson(deployer))
                    1 -> RpcReply(deploySimulationJson())
                    2 -> RpcReply(transactionSuccessJson(deploymentEnvelope))
                    3 -> RpcReply(contractInstanceEntriesResponseJson(contract))
                    4, 5, 9 -> RpcReply(deployerAccountJson(deployer))
                    6 -> RpcReply(fundingBalanceSimulationJson())
                    7, 10 -> RpcReply(deploySimulationJson())
                    8 -> RpcReply(latestLedgerResponseJson(100))
                    else -> when (method) {
                        "sendTransaction" -> RpcReply(sendPendingJson(fundingHash))
                        "getTransaction" -> RpcReply(transactionSuccessJson())
                        "getLedgerEntries" -> RpcReply(contractInstanceEntriesResponseJson(contract))
                        else -> unexpected(index, "unexpected funding call $method")
                    }
                } }
                val friendbot = HttpClient(MockEngine {
                    respond("""{"successful":true}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
                })
                com.soneso.stellar.sdk.FriendBot.httpClientOverride = friendbot
                val kit = mockKit(rpc.server, registeringProvider(), deployer, relayerClient = relayer.client)
                try {
                    if (retry) seedPendingCredential(kit, deployer)
                    val funding = assertNotNull(
                        if (retry) {
                            kit.walletOperations.deployPendingCredential(credentialIdB64, autoFund = true,
                                nativeTokenContract = validContractAddress, forceMethod = forceMethod).fundResult
                        } else {
                            kit.walletOperations.createWallet(autoSubmit = true, autoFund = true,
                                nativeTokenContract = validContractAddress, forceMethod = forceMethod).fundResult
                        }
                    )
                    val case = "retry=$retry, forceMethod=$forceMethod"
                    assertTrue(funding.success, "$case: ${funding.error}")
                    assertEquals(fundingHash, funding.transactionHash, case)
                    val relayed = forceMethod == SubmissionMethod.RELAYER
                    assertEquals(if (relayed) 0 else 1, rpc.callCount("sendTransaction"), "$case: RPC funding sends")
                    assertEquals(
                        if (relayed) listOf(true, false) else listOf(true),
                        relayer.requestBodies.map { "xdr" in Json.parseToJsonElement(it).jsonObject },
                        "$case: the relayer gets the deployment envelope, and the funding only when forced"
                    )
                    rpc.assertNoUnexpectedRequests()
                } finally {
                    com.soneso.stellar.sdk.FriendBot.httpClientOverride = null
                    friendbot.close()
                    kit.close()
                }
            }
        }
    }

    @Test
    fun testAutoFund_mainnet_returnsWalletWithTestnetOnlyFundingError() = runTest {
        // The wallet is deployed and becomes visible on mainnet; the funding then refuses the
        // network before Friendbot or the RPC is asked.
        for (retry in listOf(false, true)) {
            val deployer = KeyPair.random()
            val contract = derivedContractId(deployer, network = Network.PUBLIC)
            val rpc = MockRpc(unconfinedDispatch = true) { index, _ -> when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                2 -> RpcReply(sendPendingJson(envelopeHash(submittedEnvelope(), Network.PUBLIC)))
                3 -> RpcReply(transactionSuccessJson(submittedEnvelope()))
                else -> RpcReply(contractInstanceEntriesResponseJson(contract))
            } }
            val friendbotRequests = mutableListOf<String>()
            val friendbot = HttpClient(MockEngine { request ->
                friendbotRequests.add(request.url.toString())
                respond("""{"successful":true}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
            })
            com.soneso.stellar.sdk.FriendBot.httpClientOverride = friendbot
            val kit = OZSmartAccountKit.createWithServer(
                config = mockConfig(registeringProvider(), deployer).copy(networkPassphrase = Network.PUBLIC.networkPassphrase),
                sorobanServer = rpc.server
            )
            try {
                if (retry) seedPendingCredential(kit, deployer, Network.PUBLIC)
                val (contractId, funding) = if (retry) {
                    kit.walletOperations.deployPendingCredential(credentialIdB64, autoFund = true,
                        nativeTokenContract = validContractAddress).let { it.contractId to it.fundResult }
                } else {
                    kit.walletOperations.createWallet(autoSubmit = true, autoFund = true,
                        nativeTokenContract = validContractAddress).let { it.contractId to it.fundResult }
                }
                assertEquals(contract, contractId, "retry=$retry")
                val error = assertIs<TransactionException.SubmissionFailed>(assertNotNull(funding).error)
                assertEquals("Transaction submission failed: fundWallet only works on testnet", error.message)
                assertFalse(funding.success)
                assertNull(funding.transactionHash)
                assertTrue(kit.isConnected)
                assertEquals(1, rpc.callCount("sendTransaction"), "retry=$retry: only the deployment is sent")
                assertTrue(friendbotRequests.isEmpty(), "retry=$retry: no Friendbot request")
            } finally {
                com.soneso.stellar.sdk.FriendBot.httpClientOverride = null
                friendbot.close()
                kit.close()
            }
        }
    }

    @Test
    fun testCreateWallet_autoFund_waitsForContractVisibilityBeforeFunding() = runTest {
        // Funding simulates against the freshly deployed contract, so the deployed instance must be
        // visible to the RPC before funding starts. The native token address here is deliberately
        // malformed: fundWallet rejects it on its own address check before any Friendbot call, so
        // the funding result identifies which step ran first. The RPC never reports the
        // instance, and the funding result reports the visibility timeout before token validation,
        // pinning that the wait precedes funding.
        val deployer = KeyPair.random()
        val provider = registeringProvider()
        val rpc = MockRpc { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                2 -> RpcReply(sendPendingJson(envelopeHash(submittedEnvelope())))
                3 -> RpcReply(transactionSuccessJson(submittedEnvelope()))
                else -> RpcReply(emptyLedgerEntriesResponseJson())
            }
        }
        val kit = mockKit(rpc.server, provider, deployer)

        val result = kit.walletOperations.createWallet(
                autoSubmit = true,
                autoFund = true,
                nativeTokenContract = "not-a-contract-address"
            )
        val funding = assertNotNull(result.fundResult)
        assertFalse(funding.success)
        val exception = assertIs<TransactionException.Timeout>(funding.error)
        assertEquals(
            deployedContractNotVisibleMessage(derivedContractId(deployer)),
            exception.message,
            "the timeout must name the contract the visibility wait was waiting on"
        )
        assertTrue(kit.isConnected)
        assertEquals(derivedContractId(deployer), kit.contractId)
        val session = assertNotNull(kit.getStorage().getSession())
        assertEquals(kit.contractId, session.contractId)
        assertEquals(credentialIdB64, session.credentialId)
        assertApprovedRecord(kit, derivedContractId(deployer))
    }

    @Test
    fun testCreateWallet_autoFund_contractVisibleToRpc_proceedsToFunding() = runTest {
        // The counterpart of the timeout case: once the RPC reports the deployed contract
        // instance, the wait ends and funding starts. The malformed native token address makes
        // funding fail on its own address check, so the surfacing failure identifies that the
        // flow moved past the visibility wait rather than timing out inside it.
        val deployer = KeyPair.random()
        val provider = registeringProvider()
        val expectedContractId = derivedContractId(deployer)
        val storage = InMemoryStorageAdapter()
        val statusAtFunding = mutableListOf<CredentialDeploymentStatus?>()
        val rpc = MockRpc(unconfinedDispatch = true) { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                2 -> RpcReply(sendPendingJson(envelopeHash(submittedEnvelope())))
                3 -> RpcReply(transactionSuccessJson(submittedEnvelope()))
                else -> {
                    statusAtFunding.add(storage.get(credentialIdB64)?.deploymentStatus)
                    RpcReply(contractInstanceEntriesResponseJson(expectedContractId))
                }
            }
        }
        val kit = mockKit(rpc.server, provider, deployer, storage)

        val result = kit.walletOperations.createWallet(
                autoSubmit = true,
                autoFund = true,
                nativeTokenContract = "not-a-contract-address"
            )
        assertEquals(listOf<CredentialDeploymentStatus?>(CredentialDeploymentStatus.DEPLOYED), statusAtFunding,
            "the approval is saved before the funding waits for the wallet")
        assertNull(result.sessionSaveError)
        val funding = assertNotNull(result.fundResult)
        assertFalse(funding.success)
        val exception = assertIs<ValidationException.InvalidAddress>(funding.error)
        assertTrue(
            exception.message.contains("nativeTokenContract"),
            "funding must have started and rejected its own argument; got: ${exception.message}"
        )
        assertEquals(
            1,
            rpc.callCount("getLedgerEntries") - 1,
            "the visibility wait reads the instance once"
        )
        assertTrue(kit.isConnected)
        assertEquals(derivedContractId(deployer), kit.contractId)
        val session = assertNotNull(kit.getStorage().getSession())
        assertEquals(kit.contractId, session.contractId)
        assertEquals(credentialIdB64, session.credentialId)
        assertApprovedRecord(kit, expectedContractId)
    }

    @Test
    fun testCreateWallet_autoFund_unacceptedCodeAtVisibilityWait_throwsCodeNotAcceptedAndCleansUp() = runTest {
        val deployer = KeyPair.random()
        val provider = registeringProvider()
        val expectedContractId = derivedContractId(deployer)
        val unacceptedHash = "f".repeat(64)
        val unacceptedExecutable = ContractExecutableXdr.WasmHash(HashXdr(Util.hexToBytes(unacceptedHash)))
        val rpc = MockRpc(unconfinedDispatch = true) { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                2 -> RpcReply(sendPendingJson(envelopeHash(submittedEnvelope())))
                3 -> RpcReply(transactionSuccessJson(submittedEnvelope()))
                else -> RpcReply(contractInstanceEntriesResponseJson(expectedContractId, unacceptedExecutable))
            }
        }
        val kit = mockKit(rpc.server, provider, deployer)

        val events = mutableListOf<String>()
        kit.events.on<SmartAccountEvent.WalletConnected> { events.add("connected") }
        kit.events.on<SmartAccountEvent.WalletDisconnected> { events.add("disconnected") }

        val ex = assertFailsWith<WalletException.CodeNotAccepted> {
            kit.walletOperations.createWallet(
                autoSubmit = true,
                autoFund = true,
                nativeTokenContract = validContractAddress
            )
        }
        assertEquals(SmartAccountErrorCode.WALLET_CODE_NOT_ACCEPTED, ex.code)
        assertEquals(expectedContractId, ex.contractId)
        assertEquals(unacceptedHash, ex.actualWasmHash)
        assertEquals(listOf(kit.config.accountWasmHash), ex.acceptedWasmHashes)
        assertFalse(kit.isConnected)
        assertNull(kit.getStorage().getSession())
        assertNotNull(kit.credentialManager.getCredential(credentialIdB64))
        assertEquals(listOf("connected", "disconnected"), events)
    }

    // ========================================================================
    // authenticatePasskey() Pre-Network Validation
    // ========================================================================

    @Test
    fun testAuthenticatePasskey_noWebAuthnProvider_throwsNotSupported() = runTest {
        val kit = createKit()
        val exception = assertFailsWith<WebAuthnException.NotSupported> {
            kit.walletOperations.authenticatePasskey()
        }
        assertTrue(
            exception.message!!.contains("No WebAuthnProvider configured"),
            "Exception message should mention missing provider"
        )
    }

    @Test
    fun testAuthenticatePasskey_noWebAuthnProvider_withChallenge() = runTest {
        val kit = createKit()
        assertFailsWith<WebAuthnException.NotSupported> {
            kit.walletOperations.authenticatePasskey(challenge = ByteArray(32))
        }
    }

    @Test
    fun testAuthenticatePasskey_noWebAuthnProvider_withCredentialIds() = runTest {
        val kit = createKit()
        assertFailsWith<WebAuthnException.NotSupported> {
            kit.walletOperations.authenticatePasskey(
                credentialIds = listOf("cred-1", "cred-2")
            )
        }
    }

    // ========================================================================
    // connectWallet() Default Options (No Session)
    // ========================================================================

    @Test
    fun testConnectWallet_defaultOptions_noSession_returnsNull() = runTest {
        val kit = createKit()
        val result = kit.walletOperations.connectWallet()
        assertNull(result, "connectWallet with default options and no session should return null")
    }

    @Test
    fun testConnectWallet_promptFalse_noSession_returnsNull() = runTest {
        val kit = createKit()
        val result = kit.walletOperations.connectWallet(
            OZWalletOperations.ConnectWalletOptions(prompt = false)
        )
        assertNull(result)
    }

    @Test
    fun testConnectWallet_freshTrue_noWebAuthnProvider_throwsNotSupported() = runTest {
        val kit = createKit()
        assertFailsWith<WebAuthnException.NotSupported> {
            kit.walletOperations.connectWallet(
                OZWalletOperations.ConnectWalletOptions(fresh = true)
            )
        }
    }

    @Test
    fun testConnectWallet_promptTrue_noSession_noWebAuthnProvider_throwsNotSupported() = runTest {
        val kit = createKit()
        assertFailsWith<WebAuthnException.NotSupported> {
            kit.walletOperations.connectWallet(
                OZWalletOperations.ConnectWalletOptions(prompt = true)
            )
        }
    }

    @Test
    fun testConnectWallet_contractIdWithoutCredentialId_throwsValidation() = runTest {
        val kit = createKit()
        assertFailsWith<ValidationException.InvalidInput> {
            kit.walletOperations.connectWallet(
                OZWalletOperations.ConnectWalletOptions(
                    contractId = validContractAddress
                )
            )
        }
    }

    // ========================================================================
    // connectWallet() Passkey Connect
    // ========================================================================

    private val connectDeployer = KeyPair.fromAccountId("GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7")

    private val passkeySigner get() = passkeySignerScVal(registrationPublicKey(), credentialIdBytes)

    /** A world in which the test passkey created a wallet with [connectDeployer], indexed and in the history. */
    private suspend fun connectWorld(deployer: KeyPair = connectDeployer): Pair<ConnectWorld, CreationTx> {
        val world = ConnectWorld()
        val creation = creationTx(deployer, credentialIdBytes, registrationPublicKey())
        world.land(creation, listOf(passkeySigner))
        world.indexerAnswer = world.indexerJson(credentialIdBytes, listOf(world.candidateJson(creation)))
        return world to creation
    }

    private fun connectKit(
        world: ConnectWorld,
        provider: WebAuthnProvider? = authenticatingProvider(),
        storage: StorageAdapter = InMemoryStorageAdapter(),
        acceptedDeployers: List<String> = emptyList()
    ): OZSmartAccountKit = world.kit(mockConfig(provider, connectDeployer, storage).copy(acceptedDeployers = acceptedDeployers))

    private fun approvedRecord(contractId: String, ruleId: UInt? = null, birthWasmHash: String = TEST_ACCOUNT_WASM) =
        StoredCredential(
            credentialId = credentialIdB64, publicKey = registrationPublicKey(), contractId = contractId,
            deploymentStatus = CredentialDeploymentStatus.DEPLOYED, contextRuleId = ruleId, birthWasmHash = birthWasmHash
        )

    private fun explicit(contractId: String? = null, fresh: Boolean = false) =
        OZWalletOperations.ConnectWalletOptions(credentialId = credentialIdB64, contractId = contractId, fresh = fresh)

    private suspend fun saveSessionFor(kit: OZSmartAccountKit, contractId: String, expired: Boolean = false): StoredSession {
        val now = currentTimeMillis()
        val expiresAt = if (expired) now - 1_000L else now + 3_600_000L
        return StoredSession(credentialIdB64, contractId, now, expiresAt).also { kit.getStorage().saveSession(it) }
    }

    @Test
    fun testConnectPasskey_promptWithoutRecord_verifiesBirthRuleAndAssertion_thenSavesApproval() = runTest {
        val (world, creation) = connectWorld()
        val provider = authenticatingProvider()
        val kit = connectKit(world, provider)

        val result = assertIs<ConnectWalletResult.Connected>(
            kit.walletOperations.connectWallet(OZWalletOperations.ConnectWalletOptions(prompt = true))
        )

        assertEquals(creation.contractId, result.contractId)
        // The discovery read of the derived address serves as the instance read of the target.
        assertEquals(
            listOf("rpc:getLedgerEntries", "indexer", "rpc:getTransaction", "rpc:simulate:get_context_rule", "rpc:simulate:verify"),
            world.calls
        )
        val challenge = assertNotNull(provider.lastAuthenticateChallenge)
        assertEquals(32, challenge.size)
        assertContentEquals(challenge, (world.verifyArguments.single()[0] as SCValXdr.Bytes).value.value)
        assertNull(provider.lastAuthenticateAllowCredentials)
        val stored = assertNotNull(kit.getStorage().get(credentialIdB64))
        assertEquals(CredentialDeploymentStatus.DEPLOYED, stored.deploymentStatus)
        assertEquals(TEST_ACCOUNT_WASM, stored.birthWasmHash)
        assertEquals(creation.contractId, stored.contractId)
        assertTrue(stored.isPrimary)
        assertContentEquals(registrationPublicKey(), stored.publicKey)
        assertEquals(creation.contractId, kit.getStorage().getSession()?.contractId)
        kit.close()
    }

    @Test
    fun testConnectPasskey_verifiedPrimary_replacesTheWholeRecordAndKeepsMetadata() = runTest {
        val (world, creation) = connectWorld()
        val kit = connectKit(world)
        kit.getStorage().save(StoredCredential(
            credentialId = credentialIdB64, publicKey = registrationPublicKey(), contractId = creation.contractId,
            deploymentStatus = CredentialDeploymentStatus.FAILED, deploymentError = "earlier failure",
            deploymentTransactionHash = "cd".repeat(32), nickname = "Kept", transports = listOf("usb")
        ))

        kit.walletOperations.connectWallet(explicit())

        val stored = assertNotNull(kit.getStorage().get(credentialIdB64))
        assertEquals(CredentialDeploymentStatus.DEPLOYED, stored.deploymentStatus)
        assertEquals(TEST_ACCOUNT_WASM, stored.birthWasmHash)
        assertNull(stored.deploymentError)
        assertNull(stored.deploymentTransactionHash)
        assertNull(stored.contextRuleId)
        assertTrue(stored.isPrimary)
        assertEquals("Kept", stored.nickname)
        assertEquals(listOf("usb"), stored.transports)
        kit.close()
    }

    @Test
    fun testConnectPasskey_namedContractOffTheDerivedAddresses_isProvenanceBeforeAnyRead() = runTest {
        val (world, _) = connectWorld()
        val kit = connectKit(world)
        kit.setConnectedState(credentialIdB64, otherContractAddress)

        val error = assertFailsWith<WalletException.ProvenanceUnverified> {
            kit.walletOperations.connectWallet(explicit(otherContractAddress))
        }

        assertEquals(WalletProvenanceReason.NOT_DERIVED_ADDRESS, error.reason)
        assertTrue(error.message.contains("confirmPasskeySigner") && error.message.contains("acceptedDeployers"), error.message)
        assertTrue(world.calls.isEmpty())
        assertFalse(kit.isConnected, "the refusal ends the connection to the named contract")
        kit.close()
    }

    @Test
    fun testConnectPasskey_recordOfNeitherKind_isOwnershipBeforeAnyRead_alsoWhenApproved() = runTest {
        for (approved in listOf(false, true)) {
            val (world, _) = connectWorld()
            val kit = connectKit(world)
            kit.getStorage().save(
                if (approved) approvedRecord(otherContractAddress)
                else StoredCredential(credentialIdB64, registrationPublicKey(), otherContractAddress)
            )

            val error = assertFailsWith<WalletException.OwnershipUnverified>("approved=$approved") {
                kit.walletOperations.connectWallet(explicit())
            }

            assertTrue(error.message.contains("confirmPasskeySigner") && error.message.contains("acceptedDeployers"), error.message)
            assertTrue(world.calls.isEmpty(), "approved=$approved: ${world.calls}")
            kit.close()
        }
    }

    @Test
    fun testConnectPasskey_approvedRecord_skipsHistoryAndAssertion() = runTest {
        val (world, creation) = connectWorld()
        val provider = authenticatingProvider()
        val kit = connectKit(world, provider)
        kit.getStorage().save(approvedRecord(creation.contractId))

        val result = assertIs<ConnectWalletResult.Connected>(kit.walletOperations.connectWallet(explicit()))

        assertEquals(creation.contractId, result.contractId)
        assertEquals(listOf("rpc:getLedgerEntries", "rpc:simulate:get_context_rule"), world.calls)
        assertEquals(0, provider.authenticateCallCount)
        kit.close()
    }

    @Test
    fun testConnectPasskey_approvedRecordOrMarkerOfAnUnlistedBirthBuild_isProvenanceWithoutHistory() = runTest {
        for (ruleId in listOf(null, 1u)) {
            val (world, creation) = connectWorld()
            val kit = connectKit(world)
            val record = approvedRecord(creation.contractId, ruleId, birthWasmHash = "ab".repeat(32))
            kit.getStorage().save(if (ruleId == null) record else record.copy(deploymentStatus = CredentialDeploymentStatus.PENDING))

            val error = assertFailsWith<WalletException.ProvenanceUnverified> { kit.walletOperations.connectWallet(explicit()) }

            assertEquals(WalletProvenanceReason.BIRTH_BUILD_NOT_ACCEPTED, error.reason)
            assertTrue(error.message.contains("acceptedBirthWasmHashes"), error.message)
            assertEquals(listOf("rpc:getLedgerEntries"), world.calls, "ruleId=$ruleId")
            kit.close()
        }
    }

    @Test
    fun testConnectPasskey_additionMarker_approvedWhenItsRuleHoldsTheSigner() = runTest {
        for (signerPresent in listOf(true, false)) {
            val (world, creation) = connectWorld()
            world.rules[creation.contractId to 1u] = contextRuleScVal(if (signerPresent) listOf(passkeySigner) else emptyList(), id = 1u)
            val provider = authenticatingProvider()
            val kit = connectKit(world, provider)
            val marker = approvedRecord(creation.contractId, ruleId = 1u).copy(deploymentStatus = CredentialDeploymentStatus.PENDING)
            kit.getStorage().save(marker)

            if (signerPresent) {
                kit.walletOperations.connectWallet(explicit())
                val stored = assertNotNull(kit.getStorage().get(credentialIdB64))
                assertEquals(CredentialDeploymentStatus.DEPLOYED, stored.deploymentStatus)
                assertEquals(1u, stored.contextRuleId)
                assertEquals(0, provider.authenticateCallCount)
            } else {
                assertFailsWith<WalletException.OwnershipUnverified> { kit.walletOperations.connectWallet(explicit()) }
                assertEquals(marker, kit.getStorage().get(credentialIdB64))
            }
            assertEquals(listOf("rpc:getLedgerEntries", "rpc:simulate:get_context_rule"), world.calls)
            kit.close()
        }
    }

    @Test
    fun testConnectPasskey_liveRule_existsUnexpiredAndHoldsTheSignerExactlyOnce() = runTest {
        val otherSigner = passkeySignerScVal(registrationPublicKey(), byteArrayOf(9, 9))
        val foreignVerifierSigner = passkeySignerScVal(registrationPublicKey(), credentialIdBytes, otherContractAddress)
        val cases = listOf<Triple<String, Any?, Boolean>>(
            Triple("rule missing", null, false),
            Triple("rule not decodable", Scv.toUint32(1u), false),
            Triple("valid until the latest ledger", contextRuleScVal(listOf(passkeySigner), validUntil = 1000u), true),
            Triple("expired one ledger before", contextRuleScVal(listOf(passkeySigner), validUntil = 999u), false),
            Triple("signer twice", contextRuleScVal(listOf(passkeySigner, passkeySigner)), false),
            Triple("signer of another verifier", contextRuleScVal(listOf(foreignVerifierSigner)), false),
            Triple("signer beside others", contextRuleScVal(listOf(otherSigner, passkeySigner)), true)
        )
        for ((case, rule, connects) in cases) {
            val (world, creation) = connectWorld()
            if (rule == null) world.rules.remove(creation.contractId to 0u) else world.rules[creation.contractId to 0u] = rule
            val kit = connectKit(world)
            kit.getStorage().save(approvedRecord(creation.contractId))

            if (connects) {
                assertIs<ConnectWalletResult.Connected>(kit.walletOperations.connectWallet(explicit()), case)
            } else {
                assertFailsWith<WalletException.OwnershipUnverified>(case) { kit.walletOperations.connectWallet(explicit()) }
                assertFalse(kit.isConnected, case)
            }
            kit.close()
        }
    }

    @Test
    fun testConnectPasskey_ruleAnswerWithoutLedgerFails_andWithoutValueIsOwnership() = runTest {
        val cases = listOf(
            """{"results":[{"auth":[],"xdr":"${contextRuleScVal(listOf(passkeySigner)).toXdrBase64()}"}]}""" to
                TransactionException.SimulationFailed::class,
            """{"results":[],"latestLedger":1000}""" to WalletException.OwnershipUnverified::class
        )
        for ((result, expected) in cases) {
            val (world, creation) = connectWorld()
            world.rules[creation.contractId to 0u] = """{"jsonrpc":"2.0","id":"t","result":$result}"""
            val kit = connectKit(world)
            kit.getStorage().save(approvedRecord(creation.contractId))
            val error = assertFailsWith<Exception>(result) { kit.walletOperations.connectWallet(explicit()) }
            assertEquals(expected, error::class, "$result: $error")
            kit.close()
        }
    }

    @Test
    fun testConnectPasskey_recordKeyOtherThanTheBirthSigner_isOwnership() = runTest {
        val (world, creation) = connectWorld()
        val kit = connectKit(world)
        kit.getStorage().save(StoredCredential(credentialIdB64, MockWebAuthnProvider.testPublicKey(7), creation.contractId))

        val error = assertFailsWith<WalletException.OwnershipUnverified> { kit.walletOperations.connectWallet(explicit()) }

        assertTrue(error.message.contains("not the wallet's creating passkey"), error.message)
        kit.close()
    }

    @Test
    fun testConnectPasskey_ruleReadFailingOtherwise_isThrownAndKeepsTheSession() = runTest {
        val (world, creation) = connectWorld()
        world.rules[creation.contractId to 0u] = "HostError: Error(Storage, MissingValue)"
        val kit = connectKit(world)
        kit.getStorage().save(approvedRecord(creation.contractId))
        val session = saveSessionFor(kit, creation.contractId)

        assertFailsWith<TransactionException.SimulationFailed> { kit.walletOperations.connectWallet() }

        assertEquals(session, kit.getStorage().getSession())
        kit.close()
    }

    @Test
    fun testConnectPasskey_promptWithAnApprovedRecord_stillVerifiesTheAssertion() = runTest {
        val (world, creation) = connectWorld()
        world.verifyAnswer = Scv.toBoolean(false)
        val kit = connectKit(world)
        val record = approvedRecord(creation.contractId)
        kit.getStorage().save(record)

        assertFailsWith<WalletException.OwnershipUnverified> {
            kit.walletOperations.connectWallet(OZWalletOperations.ConnectWalletOptions(prompt = true))
        }

        assertEquals(1, world.verifyArguments.size)
        assertEquals(record, kit.getStorage().get(credentialIdB64))
        assertFalse(kit.isConnected)
        kit.close()
    }

    /**
     * Connects with [options] beside an approved record and a stored session, and checks that one
     * passkey assertion opens the wallet of the record and that a session with a later expiry is stored.
     */
    private suspend fun assertPromptReplacesSession(options: OZWalletOperations.ConnectWalletOptions, expired: Boolean) {
        val (world, creation) = connectWorld()
        val provider = authenticatingProvider()
        val kit = connectKit(world, provider)
        kit.getStorage().save(approvedRecord(creation.contractId))
        val previous = saveSessionFor(kit, creation.contractId, expired)

        val result = assertIs<ConnectWalletResult.Connected>(kit.walletOperations.connectWallet(options))

        assertEquals(credentialIdB64, result.credentialId)
        assertEquals(creation.contractId, result.contractId)
        assertFalse(result.restoredFromSession)
        assertEquals(1, provider.authenticateCallCount)
        val session = assertNotNull(kit.getStorage().getSession())
        assertTrue(session.expiresAt > previous.expiresAt, "expiry ${session.expiresAt} after ${previous.expiresAt}")
        kit.close()
    }

    @Test
    fun testConnectPasskey_promptWithAnExpiredSession_asksForAnAssertion() = runTest {
        assertPromptReplacesSession(OZWalletOperations.ConnectWalletOptions(prompt = true), expired = true)
    }

    @Test
    fun testConnectPasskey_freshWithAValidSession_asksForAnAssertion_alsoWithPrompt() = runTest {
        for (prompt in listOf(false, true)) {
            assertPromptReplacesSession(OZWalletOperations.ConnectWalletOptions(prompt = prompt, fresh = true), expired = false)
        }
    }

    @Test
    fun testConnectPasskey_explicitIds_promptOnlyWithoutApprovalOrWithFresh() = runTest {
        for ((approved, fresh) in listOf(false to false, true to false, true to true)) {
            val (world, creation) = connectWorld()
            val provider = authenticatingProvider()
            val kit = connectKit(world, provider)
            if (approved) kit.getStorage().save(approvedRecord(creation.contractId))

            kit.walletOperations.connectWallet(explicit(creation.contractId, fresh))

            val prompts = if (approved && !fresh) 0 else 1
            assertEquals(prompts, provider.authenticateCallCount, "approved=$approved fresh=$fresh")
            assertEquals(prompts, world.verifyArguments.size)
            if (prompts == 1) {
                assertContentEquals(credentialIdBytes, provider.lastAuthenticateAllowCredentials!!.single().id)
            }
            kit.close()
        }
    }

    @Test
    fun testConnectPasskey_ceremonyReturningAnotherCredential_isInvalidInput() = runTest {
        val (world, _) = connectWorld()
        val kit = connectKit(world, authenticatingProvider(credentialId = ByteArray(16) { 7 }))

        val error = assertFailsWith<ValidationException.InvalidInput> { kit.walletOperations.connectWallet(explicit()) }

        assertTrue(error.message!!.contains(credentialIdB64), error.message)
        assertTrue(world.verifyArguments.isEmpty())
        assertNull(kit.getStorage().get(credentialIdB64))
        kit.close()
    }

    @Test
    fun testConnectPasskey_assertionNeededWithoutProvider_isNotSupported() = runTest {
        val (world, _) = connectWorld()
        val kit = connectKit(world, provider = null)
        assertFailsWith<WebAuthnException.NotSupported> { kit.walletOperations.connectWallet(explicit()) }
        kit.close()
    }

    @Test
    fun testConnectPasskey_verifierRefusal_isOwnership_savesNothingAndDropsTheConnection() = runTest {
        val (world, creation) = connectWorld()
        world.verifyAnswer = Scv.toBoolean(false)
        val kit = connectKit(world)
        kit.setConnectedState(credentialIdB64, creation.contractId)
        saveSessionFor(kit, creation.contractId)

        assertFailsWith<WalletException.OwnershipUnverified> {
            kit.walletOperations.connectWallet(OZWalletOperations.ConnectWalletOptions(fresh = true))
        }

        assertNull(kit.getStorage().get(credentialIdB64))
        assertFalse(kit.isConnected)
        assertNull(kit.getStorage().getSession())
        kit.close()
    }

    @Test
    fun testConnectPasskey_refusalOfAnotherContract_keepsTheCurrentConnection() = runTest {
        val (world, _) = connectWorld()
        world.verifyAnswer = Scv.toBoolean(false)
        val kit = connectKit(world)
        val previous = seedPreviousConnection(kit)
        val connected = recordConnections(kit)

        assertFailsWith<WalletException.OwnershipUnverified> { kit.walletOperations.connectWallet(explicit()) }

        assertPreviousConnection(kit, previous, connected)
        kit.close()
    }

    @Test
    fun testConnectPasskey_verifierSimulationFailure_isThrownAndKeepsTheSession() = runTest {
        val (world, creation) = connectWorld()
        world.verifyAnswer = "HostError: Error(WasmVm, InvalidAction)"
        val kit = connectKit(world)
        val session = saveSessionFor(kit, creation.contractId)

        assertFailsWith<TransactionException.SimulationFailed> {
            kit.walletOperations.connectWallet(OZWalletOperations.ConnectWalletOptions(fresh = true))
        }

        assertEquals(session, kit.getStorage().getSession())
        assertNull(kit.getStorage().get(credentialIdB64))
        kit.close()
    }

    @Test
    fun testConnectPasskey_approvedRecordOfAnotherWallet_staysAndNoSessionIsSaved() = runTest {
        val secondDeployer = KeyPair.random()
        val (world, first) = connectWorld()
        val second = creationTx(secondDeployer, credentialIdBytes, registrationPublicKey())
        world.land(second, listOf(passkeySigner))
        world.indexerAnswer = world.indexerJson(credentialIdBytes, listOf(world.candidateJson(first), world.candidateJson(second)))
        val kit = connectKit(world, acceptedDeployers = listOf(secondDeployer.getAccountId()))
        val record = approvedRecord(first.contractId)
        kit.getStorage().save(record)
        saveSessionFor(kit, first.contractId)

        val result = assertIs<ConnectWalletResult.Connected>(kit.walletOperations.connectWallet(explicit(second.contractId)))

        assertEquals(second.contractId, result.contractId)
        assertEquals(second.contractId, kit.contractId)
        assertEquals(record, kit.getStorage().get(credentialIdB64))
        assertNull(kit.getStorage().getSession())
        kit.close()
    }

    @Test
    fun testConnectPasskey_derivedAddresses_noneOneOrSeveral() = runTest {
        val secondDeployer = KeyPair.random()
        for (holding in 0..2) {
            val world = ConnectWorld()
            val first = creationTx(connectDeployer, credentialIdBytes, registrationPublicKey())
            val second = creationTx(secondDeployer, credentialIdBytes, registrationPublicKey())
            if (holding >= 1) world.land(first, listOf(passkeySigner))
            if (holding == 2) world.land(second, listOf(passkeySigner))
            world.indexerAnswer = world.indexerJson(credentialIdBytes, listOf(world.candidateJson(first)))
            val kit = connectKit(world, acceptedDeployers = listOf(secondDeployer.getAccountId()))

            when (holding) {
                0 -> {
                    val error = assertFailsWith<WalletException.NotFound> { kit.walletOperations.connectWallet(explicit()) }
                    assertTrue(error.message.contains("confirmPasskeySigner") && error.message.contains("connectToContract"), error.message)
                }
                1 -> assertEquals(first.contractId, assertIs<ConnectWalletResult.Connected>(kit.walletOperations.connectWallet(explicit())).contractId)
                else -> {
                    val ambiguous = assertIs<ConnectWalletResult.Ambiguous>(kit.walletOperations.connectWallet(explicit()))
                    assertEquals(listOf(first.contractId, second.contractId), ambiguous.candidates)
                    assertFalse(kit.isConnected)
                }
            }
            kit.close()
        }
    }

    @Test
    fun testConnectPasskey_failedRecordWithoutWallet_isNotFoundWithRecoveryHint() = runTest {
        val world = ConnectWorld()
        val kit = connectKit(world)
        val contract = creationTx(connectDeployer, credentialIdBytes).contractId
        seedFailedCredential(kit, contract)

        val error = assertFailsWith<WalletException.NotFound> { kit.walletOperations.connectWallet(explicit()) }

        assertEquals(failedDeploymentMessage, error.message)
        kit.close()
    }

    @Test
    fun testConnectPasskey_indexerBehindWithoutTheTarget_isIndexerBehind() = runTest {
        val (world, _) = connectWorld()
        world.indexerAnswer = world.indexerJson(credentialIdBytes, emptyList(), indexedThroughLedger = 990)
        val kit = connectKit(world)

        val error = assertFailsWith<WalletException.IndexerBehind> { kit.walletOperations.connectWallet(explicit()) }

        assertEquals(990L, error.indexedThroughLedger)
        assertEquals(1000L, error.latestLedger)
        kit.close()
    }

    @Test
    fun testConnectPasskey_unreadableStorage_isThrownBeforeAnyRead() = runTest {
        val world = ConnectWorld()
        for (storage in listOf<StorageAdapter>(FailingReadStorage(), FailingSessionReadStorage())) {
            val kit = connectKit(world, storage = storage)
            val sessionRead = storage is FailingSessionReadStorage
            val error = assertFailsWith<Exception> {
                kit.walletOperations.connectWallet(if (sessionRead) OZWalletOperations.ConnectWalletOptions() else explicit())
            }
            if (sessionRead) assertEquals("session record unreadable", error.message)
            else assertIs<StorageException.ReadFailed>(error)
            assertTrue(world.calls.isEmpty())
            kit.close()
        }
    }

    @Test
    fun testConnectPasskey_malformedIds_areValidationErrorsBeforeAnyRead() = runTest {
        val world = ConnectWorld()
        val kit = connectKit(world)
        assertFailsWith<ValidationException.InvalidAddress> {
            kit.walletOperations.connectWallet(explicit("C-not-an-address"))
        }
        assertFailsWith<ValidationException.InvalidInput> {
            kit.walletOperations.connectWallet(OZWalletOperations.ConnectWalletOptions(credentialId = "not base64!"))
        }
        assertTrue(world.calls.isEmpty())
        kit.close()
    }

    // ========================================================================
    // connectWallet() Session Restore
    // ========================================================================

    @Test
    fun testRestore_approvedRecord_reconnectsWithoutPromptOrHistory() = runTest {
        val (world, creation) = connectWorld()
        val provider = authenticatingProvider()
        val kit = connectKit(world, provider)
        kit.getStorage().save(approvedRecord(creation.contractId))
        val session = saveSessionFor(kit, creation.contractId)

        val result = assertIs<ConnectWalletResult.Connected>(kit.walletOperations.connectWallet())

        assertTrue(result.restoredFromSession)
        assertEquals(listOf("rpc:getLedgerEntries", "rpc:simulate:get_context_rule"), world.calls)
        assertEquals(0, provider.authenticateCallCount)
        assertTrue(assertNotNull(kit.getStorage().getSession()).expiresAt >= session.expiresAt, "the restore renews the session")
        kit.close()
    }

    @Test
    fun testRestore_withoutApproval_keepsTheSessionWithoutNetworkReads_orPrompts() = runTest {
        for (expired in listOf(false, true)) for (prompt in listOf(false, true)) {
            val case = "expired=$expired, prompt=$prompt"
            val (world, creation) = connectWorld()
            val provider = authenticatingProvider()
            val kit = connectKit(world, provider)
            kit.getStorage().save(StoredCredential(credentialIdB64, registrationPublicKey(), creation.contractId))
            kit.setConnectedState(credentialIdB64, creation.contractId)
            val session = saveSessionFor(kit, creation.contractId, expired)
            val endings = recordEndings(kit)

            val result = kit.walletOperations.connectWallet(OZWalletOperations.ConnectWalletOptions(prompt = prompt))

            if (prompt) {
                assertEquals(1, provider.authenticateCallCount, case)
                assertEquals(creation.contractId, assertIs<ConnectWalletResult.Connected>(result).contractId, case)
                val replaced = assertNotNull(kit.getStorage().getSession(), case)
                assertEquals(replaced.connectedAt + kit.config.sessionExpiryMs, replaced.expiresAt, case)
            } else {
                assertNull(result, case)
                assertNull(kit.walletOperations.connectWallet(), case)
                assertTrue(world.calls.isEmpty(), case)
                assertEquals(session, kit.getStorage().getSession(), case)
                assertFalse(kit.isConnected, case)
            }
            assertEquals(listOf("disconnected ${creation.contractId}"), endings, case)
            kit.close()
        }
    }

    @Test
    fun testRestore_keptSession_namesTheWalletAPromptCannotFind() = runTest {
        val (world, creation) = connectWorld(KeyPair.random())
        val kit = connectKit(world)
        saveSessionFor(kit, creation.contractId)

        assertFailsWith<WalletException.NotFound> {
            kit.walletOperations.connectWallet(OZWalletOperations.ConnectWalletOptions(prompt = true))
        }
        val contractId = assertNotNull(kit.getStorage().getSession()).contractId
        assertEquals(creation.contractId, kit.walletOperations.connectToContract(contractId))

        assertNull(kit.getStorage().getSession())
        assertEquals(creation.contractId to null, kit.contractId to kit.credentialId)
        kit.close()
    }

    @Test
    fun testRestore_refusedOrMissingWallet_clearsSessionAndConnection_thenNullOrPrompt() = runTest {
        val cases = listOf("rule without signer", "code not accepted", "wallet missing", "birth build not listed")
        for (case in cases) for (prompt in listOf(false, true)) {
            val (world, creation) = connectWorld()
            when (case) {
                "rule without signer" -> world.rules[creation.contractId to 0u] = contextRuleScVal(emptyList())
                "code not accepted" -> world.instances[creation.contractId] = "ab".repeat(32)
                "wallet missing" -> world.instances.remove(creation.contractId)
            }
            val provider = MockWebAuthnProvider().apply { authenticationException = WebAuthnException.cancelled() }
            val kit = connectKit(world, provider)
            val birthWasmHash = if (case == "birth build not listed") "ab".repeat(32) else TEST_ACCOUNT_WASM
            kit.getStorage().save(approvedRecord(creation.contractId, birthWasmHash = birthWasmHash))
            kit.setConnectedState(credentialIdB64, creation.contractId)
            saveSessionFor(kit, creation.contractId)

            if (prompt) {
                assertFailsWith<WebAuthnException.Cancelled>("$case, prompt") {
                    kit.walletOperations.connectWallet(OZWalletOperations.ConnectWalletOptions(prompt = true))
                }
                assertEquals(1, provider.authenticateCallCount, case)
            } else {
                assertNull(kit.walletOperations.connectWallet(), case)
            }
            assertNull(kit.getStorage().getSession(), case)
            assertFalse(kit.isConnected, case)
            kit.close()
        }
    }

    /** Records the session-expired and wallet-disconnected events in their order. */
    private fun recordEndings(kit: OZSmartAccountKit): List<String> {
        val events = mutableListOf<String>()
        kit.events.on<SmartAccountEvent.SessionExpired> { events.add("expired ${it.contractId}") }
        kit.events.on<SmartAccountEvent.WalletDisconnected> { events.add("disconnected ${it.contractId}") }
        return events
    }

    @Test
    fun testRestore_staleEnd_keepsANewerConnection() = runTest {
        val cases = listOf(
            "other credential", "same credential", "same credential at the reread", "replaced session", "connected before", "unapproved record"
        )
        for (case in cases) {
            val (world, creation) = connectWorld()
            val contract = creation.contractId
            world.rules[contract to 0u] = contextRuleScVal(emptyList())
            var reads = 0
            val hookedRead = if (case == "unapproved record") 1 else 2
            var sessionReads = 0
            var onHookedRecordRead: suspend () -> Unit = {}
            var onSessionReread: suspend () -> Unit = {}
            val backing = InMemoryStorageAdapter()
            val storage = object : StorageAdapter by backing {
                override suspend fun get(credentialId: String): StoredCredential? =
                    // Each record read also looks up the padded spelling of the ID; only the canonical one counts.
                    backing.get(credentialId).also { if (credentialId == credentialIdB64 && ++reads == hookedRead) onHookedRecordRead() }

                override suspend fun getSession(): StoredSession? =
                    backing.getSession().also { if (++sessionReads == 2) onSessionReread() }
            }
            val kit = connectKit(world, storage = storage)
            backing.save(if (case == "unapproved record") StoredCredential(credentialIdB64, registrationPublicKey(), contract) else approvedRecord(contract))
            val keptCredential = if (case == "other credential" || case == "connected before") "other-credential" else credentialIdB64
            kit.setConnectedState(if (case == "connected before") keptCredential else credentialIdB64, contract)
            val session = saveSessionFor(kit, contract)
            val newer = when (case) {
                "other credential" -> StoredSession(keptCredential, contract, session.connectedAt + 1, session.expiresAt)
                "replaced session" -> session.copy(connectedAt = session.connectedAt + 1)
                else -> session
            }
            // The newer state arrives while the restore verifies the wallet it will refuse, or reads a record without approval.
            onHookedRecordRead = {
                when (case) {
                    "other credential" -> { kit.setConnectedState(keptCredential, contract); backing.saveSession(newer) }
                    "same credential", "unapproved record" -> kit.setConnectedState(credentialIdB64, contract)
                    "replaced session" -> backing.saveSession(newer)
                }
            }
            // This one arrives while the restore reads the session again before clearing it.
            if (case == "same credential at the reread") onSessionReread = { kit.setConnectedState(credentialIdB64, contract) }
            val endings = recordEndings(kit)

            assertNull(kit.walletOperations.connectWallet(), case)

            assertEquals(hookedRead, reads, case)
            assertEquals(contract to keptCredential, kit.contractId to kit.credentialId, case)
            assertEquals(if (case == "connected before") null else newer, backing.getSession(), case)
            assertTrue(endings.isEmpty(), case)
            kit.close()
        }
    }

    @Test
    fun testRestore_refusedWithFailedSessionClear_throwsAndKeepsTheConnection() = runTest {
        val (world, creation) = connectWorld()
        world.rules[creation.contractId to 0u] = contextRuleScVal(emptyList())
        val failure = StorageException.writeFailed("session")
        val backing = InMemoryStorageAdapter()
        val storage = object : StorageAdapter by backing {
            override suspend fun clearSession(): Unit = throw failure
        }
        val kit = connectKit(world, storage = storage)
        backing.save(approvedRecord(creation.contractId))
        kit.setConnectedState(credentialIdB64, creation.contractId)
        val session = saveSessionFor(kit, creation.contractId)
        val endings = recordEndings(kit)

        assertSame(failure, assertFailsWith<StorageException.WriteFailed> { kit.walletOperations.connectWallet() })

        assertConnectionKept(kit, session)
        assertEquals(credentialIdB64, kit.credentialId)
        assertTrue(endings.isEmpty())
        kit.close()
    }

    @Test
    fun testRestore_connectionReplacedDuringTheClear_staysWithoutDisconnect() = runTest {
        var duringClear: suspend () -> Unit = {}
        val backing = InMemoryStorageAdapter()
        val storage = object : StorageAdapter by backing {
            override suspend fun clearSession() { backing.clearSession(); duringClear() }
        }
        val kit = mockKit(buildNoRpcMockServer(), storage = storage)
        backing.save(approvedRecord(validContractAddress))
        kit.setConnectedState(credentialIdB64, validContractAddress)
        saveSessionFor(kit, validContractAddress, expired = true)
        // Only the generation tells this newer connection from the restored one.
        duringClear = { kit.setConnectedState(credentialIdB64, validContractAddress) }
        val endings = recordEndings(kit)

        assertNull(kit.walletOperations.connectWallet())

        assertEquals(validContractAddress to credentialIdB64, kit.contractId to kit.credentialId)
        assertEquals(listOf("expired $validContractAddress"), endings)
        kit.close()
    }

    @Test
    fun testRestore_otherWalletError_isThrownAndKeepsSessionAndConnection() = runTest {
        val (world, creation) = connectWorld()
        world.indexerAnswer = world.indexerJson(credentialIdBytes, emptyList(), indexedThroughLedger = 990)
        var reads = 0
        val backing = InMemoryStorageAdapter()
        val storage = object : StorageAdapter by backing {
            // The connect reads the record again and finds its approval gone, so it asks the indexer.
            override suspend fun get(credentialId: String): StoredCredential? = backing.get(credentialId)?.let {
                if (credentialId == credentialIdB64 && ++reads >= 2) {
                    it.copy(birthWasmHash = null, contextRuleId = null, deploymentTransactionHash = null)
                } else it
            }
        }
        val kit = connectKit(world, storage = storage)
        backing.save(approvedRecord(creation.contractId))
        kit.setConnectedState(credentialIdB64, creation.contractId)
        val session = saveSessionFor(kit, creation.contractId)
        val endings = recordEndings(kit)

        assertFailsWith<WalletException.IndexerBehind> { kit.walletOperations.connectWallet() }

        assertEquals(2, reads)
        assertConnectionKept(kit, session)
        assertEquals(credentialIdB64, kit.credentialId)
        assertTrue(endings.isEmpty())
        kit.close()
    }

    @Test
    fun testRestore_transportParseOrDecodeFailure_isThrownAndKeepsTheSession() = runTest {
        for (case in listOf("parse", "decode")) {
            val reply = if (case == "parse") MALFORMED_LOOKUP_RESPONSE else ledgerEntriesResponseJson("AAAA")
            val (kit, session) = approvedConnection(buildConstantResponseMockServer(reply), InMemoryStorageAdapter())

            val error = assertFailsWith<Exception>(case) { kit.walletOperations.connectWallet() }

            if (case == "parse") assertIs<IllegalArgumentException>(error) else assertIs<TransactionException.SubmissionFailed>(error)
            assertEquals(session, kit.getStorage().getSession(), case)
            kit.close()
        }
    }

    @Test
    fun testConnectToContract_parseFailure_propagates() = runTest {
        val kit = mockKit(buildConstantResponseMockServer(MALFORMED_LOOKUP_RESPONSE))

        val exception = assertFailsWith<IllegalArgumentException> {
            kit.walletOperations.connectToContract(validContractAddress)
        }

        assertTrue(exception.message!!.startsWith("Failed to parse response for method getLedgerEntries:"))
        assertFalse(kit.isConnected)
    }

    @Test
    fun testConnectWallet_secretSeedContractId_invalidAddressDoesNotExposeSeed() = runTest {
        val kit = mockKit(buildNoRpcMockServer())
        val validSeed = KeyPair.random().getSecretSeed()!!.concatToString()
        val seed = validSeed.dropLast(1) + if (validSeed.last() == 'A') 'B' else 'A'
        assertFalse(StrKey.isValidEd25519SecretSeed(seed.toCharArray()))
        val cases: List<Triple<kotlin.reflect.KClass<out Throwable>, Boolean, suspend () -> Unit>> = listOf(
            Triple(ValidationException.InvalidAddress::class, true) {
                kit.walletOperations.connectWallet(OZWalletOperations.ConnectWalletOptions(credentialId = credentialIdB64, contractId = seed))
            },
            Triple(CredentialException.Invalid::class, false) {
                kit.getStorage().save(StoredCredential(credentialIdB64, registrationPublicKey(), contractId = seed))
                kit.walletOperations.deployPendingCredential(credentialIdB64)
            },
            Triple(ValidationException.InvalidAddress::class, true) { kit.walletOperations.connectToContract(seed) },
            Triple(ValidationException.InvalidAddress::class, true) { requireStellarAddress(seed, "recipient") }
        )
        for ((type, namesTheValue, action) in cases) {
            val error = runCatching { action() }.exceptionOrNull()
            assertTrue(error != null && error::class == type, "got $error")
            assertTrue(error.message?.contains(seed) == false)
            if (namesTheValue) {
                assertTrue(error.message?.contains("a value starting with S (not shown, it may be a secret seed)") == true, error.message)
            }
        }
    }

    @Test
    fun testConnectWallet_expiredSession_emitsSessionExpiredAndClearsIt() = runTest {
        // The RPC-less server proves the expired session short-circuits before any contract check.
        val storage = InMemoryStorageAdapter()
        val kit = mockKit(buildNoRpcMockServer(), storage = storage)
        storage.save(approvedRecord(validContractAddress))
        kit.setConnectedState(credentialIdB64, validContractAddress)
        val endings = recordEndings(kit)
        saveSessionFor(kit, validContractAddress, expired = true)
        val expiredEvents = mutableListOf<SmartAccountEvent.SessionExpired>()
        var connectedAtExpiry: Boolean? = null
        kit.events.on<SmartAccountEvent.SessionExpired> { expiredEvents.add(it); connectedAtExpiry = kit.isConnected }

        val result = kit.walletOperations.connectWallet()

        assertNull(result)
        assertEquals(false, connectedAtExpiry, "the connection ends before SessionExpired")
        assertEquals(1, expiredEvents.size, "an expired session must be reported to the application")
        assertEquals(credentialIdB64, expiredEvents.single().credentialId)
        assertEquals(validContractAddress, expiredEvents.single().contractId)
        assertNull(storage.getSession(), "the expired session must be removed")
        assertFalse(kit.isConnected)
        assertEquals(listOf("expired $validContractAddress", "disconnected $validContractAddress"), endings)
    }

    @Test
    fun testConnectWallet_expiredSession_unreadableRecordOrMalformedId_throwsAndKeepsSessionAndConnection() = runTest {
        for (malformed in listOf(false, true)) {
            val kit = mockKit(buildNoRpcMockServer(), storage = FailingReadStorage())
            val credentialId = if (malformed) "not base64!" else credentialIdB64
            kit.setConnectedState(credentialId, validContractAddress)
            val now = currentTimeMillis()
            val session = StoredSession(credentialId, validContractAddress, now, now - 1_000L).also { kit.getStorage().saveSession(it) }
            val endings = recordEndings(kit)

            val error = assertFailsWith<Exception> { kit.walletOperations.connectWallet() }

            if (malformed) assertIs<ValidationException.InvalidInput>(error) else assertIs<StorageException.ReadFailed>(error)
            assertConnectionKept(kit, session)
            assertTrue(endings.isEmpty(), "malformed=$malformed")
            kit.close()
        }
    }

    @Test
    fun testConnectWallet_promptTrue_providerCancellation_preservesInstance() = runTest {
        val cancelled = WebAuthnException.cancelled()
        val provider = MockWebAuthnProvider().apply {
            authenticationException = cancelled
        }
        val kit = mockKit(buildNoRpcMockServer(), provider)

        val exception = assertFailsWith<WebAuthnException.Cancelled> {
            kit.walletOperations.connectWallet(OZWalletOperations.ConnectWalletOptions(prompt = true))
        }
        assertSame(cancelled, exception)
        assertEquals(4004, exception.code.code)
        assertFalse(kit.isConnected)
    }


    // ========================================================================
    // authenticatePasskey() Ceremony
    // ========================================================================

    @Test
    fun testAuthenticatePasskey_defaultChallenge_normalizesSignatureAndLeavesKitUnconnected() = runTest {
        val provider = authenticatingProvider()
        val kit = mockKit(buildNoRpcMockServer(), provider)

        val result = kit.walletOperations.authenticatePasskey()

        assertEquals(32, assertNotNull(provider.lastAuthenticateChallenge).size, "a random 32-byte challenge is generated")
        assertNull(provider.lastAuthenticateAllowCredentials, "no credential filter without credentialIds")
        assertEquals(credentialIdB64, result.credentialId)
        assertContentEquals(
            hexBytes("0102030405060708091011121314151617181920212223242526272829303132") +
                hexBytes("0000000000000000000000000000000000000000000000000000000000000005"),
            result.signature.signature,
            "an already low-S DER signature is re-encoded into the 64-byte compact form"
        )
        assertContentEquals(ByteArray(37) { it.toByte() }, result.signature.authenticatorData)
        assertTrue(result.publicKey.isEmpty(), "an unknown credential yields the empty public-key fallback")
        assertFalse(kit.isConnected, "standalone authentication must not change the connection state")
    }

    @Test
    fun testAuthenticatePasskey_explicitChallenge_isForwardedToProvider() = runTest {
        val provider = authenticatingProvider()
        val kit = mockKit(buildNoRpcMockServer(), provider)
        val challenge = ByteArray(32) { 0x11 }

        kit.walletOperations.authenticatePasskey(challenge = challenge)

        assertContentEquals(challenge, provider.lastAuthenticateChallenge)
    }

    @Test
    fun testAuthenticatePasskey_highSSignature_isNormalizedToLowS() = runTest {
        val provider = authenticatingProvider(signature = highSDerSignature())
        val kit = mockKit(buildNoRpcMockServer(), provider)

        val result = kit.walletOperations.authenticatePasskey()

        assertContentEquals(
            ByteArray(31) + byteArrayOf(0x01) + ByteArray(31) + byteArrayOf(0x05),
            result.signature.signature,
            "s = n - 5 is above the curve half-order and must be normalized to 5"
        )
    }

    @Test
    fun testAuthenticatePasskey_credentialIds_carryStoredTransportHints() = runTest {
        val knownId = Util.base64urlEncode(ByteArray(8) { (it + 3).toByte() })
        val unknownId = Util.base64urlEncode(ByteArray(8) { (it + 9).toByte() })
        val provider = authenticatingProvider()
        val kit = mockKit(buildNoRpcMockServer(), provider)
        kit.getStorage().save(
            StoredCredential(
                credentialId = knownId,
                publicKey = testPublicKey(),
                contractId = validContractAddress,
                transports = listOf("usb", "nfc")
            )
        )

        kit.walletOperations.authenticatePasskey(credentialIds = listOf(knownId, unknownId))

        val allowCredentials = assertNotNull(provider.lastAuthenticateAllowCredentials)
        assertEquals(2, allowCredentials.size)
        assertContentEquals(Util.base64urlDecode(knownId), allowCredentials[0].id)
        assertEquals(
            listOf("usb", "nfc"),
            allowCredentials[0].transports,
            "stored transports let the platform route to the right authenticator"
        )
        assertContentEquals(Util.base64urlDecode(unknownId), allowCredentials[1].id)
        assertNull(
            allowCredentials[1].transports,
            "a credential absent from local storage falls back to the platform defaults"
        )

        // A standard-alphabet spelling names the same bytes and the same stored record
        val standardBytes = byteArrayOf(0xFB.toByte(), 0xFF.toByte(), 0xFF.toByte())
        kit.getStorage().save(
            StoredCredential(
                credentialId = Util.base64urlEncode(standardBytes),
                publicKey = testPublicKey(),
                contractId = validContractAddress,
                transports = listOf("internal")
            )
        )
        kit.walletOperations.authenticatePasskey(credentialIds = listOf("+///"))
        val standard = assertNotNull(provider.lastAuthenticateAllowCredentials).single()
        assertContentEquals(standardBytes, standard.id)
        assertEquals(listOf("internal"), standard.transports)

        // Padding that does not fill its group of four characters throws before the prompt
        val prompts = provider.authenticateCallCount
        assertFailsWith<ValidationException.InvalidInput> {
            kit.walletOperations.authenticatePasskey(credentialIds = listOf("AA="))
        }
        assertEquals(prompts, provider.authenticateCallCount)
    }

    @Test
    fun testAuthenticatePasskey_unreadableStorage_throwsForHintsAndPublicKey() = runTest {
        for (withIds in listOf(true, false)) {
            val provider = authenticatingProvider()
            val kit = mockKit(buildNoRpcMockServer(), provider, storage = FailingReadStorage())
            assertFailsWith<StorageException.ReadFailed> {
                kit.walletOperations.authenticatePasskey(credentialIds = if (withIds) listOf(credentialIdB64) else null)
            }
            assertEquals(if (withIds) 0 else 1, provider.authenticateCallCount, "withIds=$withIds")
            kit.close()
        }
    }

    @Test
    fun testAuthenticatePasskey_storedCredential_returnsItsPublicKey() = runTest {
        val provider = authenticatingProvider()
        val kit = mockKit(buildNoRpcMockServer(), provider)
        val storedKey = testPublicKey(fill = 0x5A)
        kit.getStorage().save(
            StoredCredential(
                credentialId = credentialIdB64,
                publicKey = storedKey,
                contractId = validContractAddress
            )
        )

        val result = kit.walletOperations.authenticatePasskey()

        assertContentEquals(storedKey, result.publicKey)
    }

    @Test
    fun testAuthenticatePasskey_providerCancellation_preservesInstance() = runTest {
        val cancelled = WebAuthnException.cancelled()
        val provider = MockWebAuthnProvider().apply {
            authenticationException = cancelled
        }
        val kit = mockKit(buildNoRpcMockServer(), provider)

        val exception = assertFailsWith<WebAuthnException.Cancelled> {
            kit.walletOperations.authenticatePasskey()
        }
        assertSame(cancelled, exception)
        assertEquals(4004, exception.code.code)
    }

    @Test
    fun testAuthenticatePasskey_nonDerSignature_throwsValidation() = runTest {
        // WebAuthn ES256 assertions are DER-encoded; anything else cannot be normalized.
        val provider = authenticatingProvider(signature = ByteArray(64) { it.toByte() })
        val kit = mockKit(buildNoRpcMockServer(), provider)

        val exception = assertFailsWith<ValidationException.InvalidInput> {
            kit.walletOperations.authenticatePasskey()
        }
        assertTrue(
            exception.message.contains("DER signature format"),
            "the failure must identify the malformed signature encoding; got: ${exception.message}"
        )
    }

    // ========================================================================
    // ConnectWalletOptions Data Class
    // ========================================================================

    @Test
    fun testConnectWalletOptions_defaultValues() {
        val options = OZWalletOperations.ConnectWalletOptions()
        assertNull(options.credentialId)
        assertNull(options.contractId)
        assertFalse(options.fresh)
        assertFalse(options.prompt)
    }

    @Test
    fun testConnectWalletOptions_withPrompt() {
        val options = OZWalletOperations.ConnectWalletOptions(prompt = true)
        assertNull(options.credentialId)
        assertNull(options.contractId)
        assertFalse(options.fresh)
        assertTrue(options.prompt)
    }

    @Test
    fun testConnectWalletOptions_withFresh() {
        val options = OZWalletOperations.ConnectWalletOptions(fresh = true)
        assertNull(options.credentialId)
        assertNull(options.contractId)
        assertTrue(options.fresh)
        assertFalse(options.prompt)
    }

    @Test
    fun testConnectWalletOptions_withCredentialIdOnly() {
        val options = OZWalletOperations.ConnectWalletOptions(credentialId = "test-credential")
        assertEquals("test-credential", options.credentialId)
        assertNull(options.contractId, "A credential id alone leaves the contract id unset")
        assertFalse(options.fresh)
        assertFalse(options.prompt)
    }

    @Test
    fun testConnectWalletOptions_withCredentialIdAndContractId() {
        val options = OZWalletOperations.ConnectWalletOptions(
            credentialId = "cred-abc",
            contractId = validContractAddress
        )
        assertEquals("cred-abc", options.credentialId)
        assertEquals(validContractAddress, options.contractId)
        assertFalse(options.fresh)
        assertFalse(options.prompt)
    }

    @Test
    fun testConnectWalletOptions_withAllFields() {
        val options = OZWalletOperations.ConnectWalletOptions(
            credentialId = "cred-abc",
            contractId = validContractAddress,
            fresh = true,
            prompt = true
        )
        assertEquals("cred-abc", options.credentialId)
        assertEquals(validContractAddress, options.contractId)
        assertTrue(options.fresh)
        assertTrue(options.prompt)
    }

    @Test
    fun testConnectWalletOptions_equality() {
        val a = OZWalletOperations.ConnectWalletOptions(credentialId = "x", prompt = true)
        val b = OZWalletOperations.ConnectWalletOptions(credentialId = "x", prompt = true)
        val c = OZWalletOperations.ConnectWalletOptions(credentialId = "y", prompt = true)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, c)
    }

    @Test
    fun testConnectWalletOptions_copy() {
        val original = OZWalletOperations.ConnectWalletOptions(fresh = true)
        val copied = original.copy(prompt = true)
        assertTrue(copied.fresh)
        assertTrue(copied.prompt)
        assertNull(copied.credentialId)
    }

    // ========================================================================
    // CreateWalletResult Data Class
    // ========================================================================

    @Test
    fun testCreateWalletResult_construction_defaultOptionalFields() {
        val pk = testPublicKey()
        val result = CreateWalletResult(
            credentialId = "cred-1",
            contractId = validContractAddress,
            publicKey = pk,
            signedTransactionXdr = "AAAA..."
        )
        assertEquals("cred-1", result.credentialId)
        assertEquals(validContractAddress, result.contractId)
        assertTrue(pk.contentEquals(result.publicKey))
        assertEquals("AAAA...", assertNotNull(result.signedTransactionXdr))
        assertNull(result.transactionHash)
        assertNull(result.nickname)
    }

    @Test
    fun testCreateWalletResult_constructionWithAllFields() {
        val pk = testPublicKey()
        val result = CreateWalletResult(
            credentialId = "cred-2",
            contractId = validContractAddress,
            publicKey = pk,
            signedTransactionXdr = "BBBB...",
            transactionHash = "hash-abc",
            nickname = "Alice"
        )
        assertEquals("cred-2", result.credentialId)
        assertEquals("hash-abc", result.transactionHash)
        assertEquals("Alice", result.nickname)
    }

    @Test
    fun testCreateWalletResult_equality_sameData() {
        val pk = testPublicKey()
        val a = CreateWalletResult(
            credentialId = "cred-1",
            contractId = validContractAddress,
            publicKey = pk.copyOf(),
            signedTransactionXdr = "XDR"
        )
        val b = CreateWalletResult(
            credentialId = "cred-1",
            contractId = validContractAddress,
            publicKey = pk.copyOf(),
            signedTransactionXdr = "XDR"
        )
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun testCreateWalletResult_equality_differentPublicKey() {
        val a = CreateWalletResult(
            credentialId = "cred-1",
            contractId = validContractAddress,
            publicKey = testPublicKey(fill = 0x01),
            signedTransactionXdr = "XDR"
        )
        val b = CreateWalletResult(
            credentialId = "cred-1",
            contractId = validContractAddress,
            publicKey = testPublicKey(fill = 0x02),
            signedTransactionXdr = "XDR"
        )
        assertNotEquals(a, b)
    }

    @Test
    fun testCreateWalletResult_equality_differentContractId() {
        val pk = testPublicKey()
        val a = CreateWalletResult("c", validContractAddress, pk.copyOf(), "XDR")
        val b = CreateWalletResult("c", otherContractAddress, pk.copyOf(), "XDR")
        assertNotEquals(a, b)
    }

    @Test
    fun testCreateWalletResult_equality_differentSignedTransactionXdr() {
        val pk = testPublicKey()
        val a = CreateWalletResult("c", validContractAddress, pk.copyOf(), "XDR-1")
        val b = CreateWalletResult("c", validContractAddress, pk.copyOf(), "XDR-2")
        assertNotEquals(a, b)
    }

    @Test
    fun testCreateWalletResult_hashCode_includesOptionalFields() {
        val pk = testPublicKey()
        val withoutOptionals = CreateWalletResult("c", validContractAddress, pk.copyOf(), "XDR")
        val withHash = withoutOptionals.copy(transactionHash = "hash-1")
        val withHashAndNickname = withoutOptionals.copy(transactionHash = "hash-1", nickname = "Alice")

        assertEquals(
            withHashAndNickname.hashCode(),
            CreateWalletResult(
                credentialId = "c",
                contractId = validContractAddress,
                publicKey = pk.copyOf(),
                signedTransactionXdr = "XDR",
                transactionHash = "hash-1",
                nickname = "Alice"
            ).hashCode(),
            "equal results must hash equally with the optional fields populated"
        )
        assertNotEquals(
            withoutOptionals.hashCode(),
            withHash.hashCode(),
            "transactionHash must contribute to the hash"
        )
        assertNotEquals(
            withHash.hashCode(),
            withHashAndNickname.hashCode(),
            "nickname must contribute to the hash"
        )
    }

    @Test
    fun testCreateWalletResult_equality_differentCredentialId() {
        val pk = testPublicKey()
        val a = CreateWalletResult("a", validContractAddress, pk.copyOf(), "XDR")
        val b = CreateWalletResult("b", validContractAddress, pk.copyOf(), "XDR")
        assertNotEquals(a, b)
    }

    @Test
    fun testCreateWalletResult_equality_differentTransactionHash() {
        val pk = testPublicKey()
        val a = CreateWalletResult("c", validContractAddress, pk.copyOf(), "XDR", transactionHash = "h1")
        val b = CreateWalletResult("c", validContractAddress, pk.copyOf(), "XDR", transactionHash = "h2")
        assertNotEquals(a, b)
    }

    @Test
    fun testCreateWalletResult_equality_differentNickname() {
        val pk = testPublicKey()
        val a = CreateWalletResult("c", validContractAddress, pk.copyOf(), "XDR", nickname = "Alice")
        val b = CreateWalletResult("c", validContractAddress, pk.copyOf(), "XDR", nickname = "Bob")
        assertNotEquals(a, b)
    }

    @Test
    fun testCreateWalletResult_copy() {
        val pk = testPublicKey()
        val original = CreateWalletResult(
            credentialId = "cred-1",
            contractId = validContractAddress,
            publicKey = pk,
            signedTransactionXdr = "XDR"
        )
        val copied = original.copy(transactionHash = "new-hash", nickname = "Bob")
        assertEquals("new-hash", copied.transactionHash)
        assertEquals("Bob", copied.nickname)
        assertEquals("cred-1", copied.credentialId)
    }

    @Test
    fun testCreateWalletResult_equality_comparesSessionSaveErrorByCodeAndMessage() {
        val pk = testPublicKey()
        val base = CreateWalletResult("c", validContractAddress, pk.copyOf(), "XDR")
        val error = StorageException.WriteFailed("same")
        val a = base.copy(sessionSaveError = error)
        val b = base.copy(publicKey = pk.copyOf(), sessionSaveError = StorageException.WriteFailed("same"))
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertSame(error, a.copy(transactionHash = "h").sessionSaveError)
        for (other in listOf(
            base,
            base.copy(sessionSaveError = StorageException.WriteFailed("other")),
            base.copy(sessionSaveError = StorageException.ReadFailed("same"))
        )) assertNotEquals(a, other)
    }

    @Test
    fun testCreateWalletResult_equality_notEqualToNull() {
        val result = CreateWalletResult("c", validContractAddress, testPublicKey(), "XDR")
        assertFalse(result.equals(null))
    }

    @Test
    fun testCreateWalletResult_equality_notEqualToOtherType() {
        val result = CreateWalletResult("c", validContractAddress, testPublicKey(), "XDR")
        assertFalse(result.equals("not a result"))
    }

    @Test
    fun testCreateWalletResult_equality_sameInstance() {
        val result = CreateWalletResult("c", validContractAddress, testPublicKey(), "XDR")
        assertTrue(result.equals(result))
    }

    // ========================================================================
    // ConnectWalletResult Sealed Type
    // ========================================================================

    @Test
    fun testConnectWalletResult_connected_construction() {
        val result = ConnectWalletResult.Connected(
            credentialId = "cred-abc",
            contractId = validContractAddress,
            restoredFromSession = false
        )
        assertEquals("cred-abc", result.credentialId)
        assertEquals(validContractAddress, result.contractId)
        assertFalse(result.restoredFromSession)
    }

    @Test
    fun testConnectWalletResult_connected_restoredFromSession() {
        val result = ConnectWalletResult.Connected(
            credentialId = "cred-abc",
            contractId = validContractAddress,
            restoredFromSession = true
        )
        assertTrue(result.restoredFromSession)
    }

    @Test
    fun testConnectWalletResult_connected_equality() {
        val a = ConnectWalletResult.Connected("c", validContractAddress, false)
        val b = ConnectWalletResult.Connected("c", validContractAddress, false)
        val c = ConnectWalletResult.Connected("c", validContractAddress, true)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, c)
    }

    @Test
    fun testConnectWalletResult_connected_copy() {
        val original = ConnectWalletResult.Connected("c", validContractAddress, false)
        val copied = original.copy(restoredFromSession = true)
        assertTrue(copied.restoredFromSession)
        assertEquals("c", copied.credentialId)
    }

    @Test
    fun testConnectWalletResult_ambiguous_construction() {
        val candidates = listOf(otherContractAddress, validContractAddress)
        val result = ConnectWalletResult.Ambiguous(
            credentialId = "cred-abc",
            candidates = candidates
        )
        assertEquals("cred-abc", result.credentialId)
        assertEquals(candidates, result.candidates)
        assertEquals(2, result.candidates.size)
    }

    @Test
    fun testConnectWalletResult_sealed_when_exhaustive() {
        // Compile-time exhaustiveness check: when on the sealed type must
        // cover both arms. If a future change adds a new arm, this test
        // fails to compile until the arm is handled here, surfacing the
        // need to update every consumer.
        val results: List<ConnectWalletResult> = listOf(
            ConnectWalletResult.Connected("c", validContractAddress, false),
            ConnectWalletResult.Ambiguous("c", listOf(validContractAddress))
        )
        for (r in results) {
            val handled: String = when (r) {
                is ConnectWalletResult.Connected -> "connected:${r.contractId}"
                is ConnectWalletResult.Ambiguous -> "ambiguous:${r.candidates.size}"
            }
            assertTrue(handled.isNotEmpty())
        }
    }

    // ========================================================================
    // DeployPendingResult Data Class
    // ========================================================================

    @Test
    fun testDeployPendingResult_construction_defaultOptionalFields() {
        val result = DeployPendingResult(
            contractId = validContractAddress,
            signedTransactionXdr = "signed-xdr"
        )
        assertEquals(validContractAddress, result.contractId)
        assertEquals("signed-xdr", assertNotNull(result.signedTransactionXdr))
        assertNull(result.transactionHash)
    }

    @Test
    fun testDeployPendingResult_withTransactionHash() {
        val result = DeployPendingResult(
            contractId = validContractAddress,
            signedTransactionXdr = "signed-xdr",
            transactionHash = "hash-123"
        )
        assertEquals("hash-123", result.transactionHash)
    }

    @Test
    fun testDeployPendingResult_equality() {
        val a = DeployPendingResult(validContractAddress, "xdr-1")
        val b = DeployPendingResult(validContractAddress, "xdr-1")
        val c = DeployPendingResult(validContractAddress, "xdr-2")
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, c)
    }

    @Test
    fun testDeployPendingResult_equality_comparesSessionSaveErrorByCodeAndMessage() {
        val base = DeployPendingResult(validContractAddress, "xdr")
        val a = base.copy(sessionSaveError = StorageException.WriteFailed("same"))
        val b = base.copy(sessionSaveError = StorageException.WriteFailed("same"))
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        for (other in listOf(
            base,
            base.copy(sessionSaveError = StorageException.WriteFailed("other")),
            base.copy(sessionSaveError = StorageException.ReadFailed("same"))
        )) assertNotEquals(a, other)
        for (other in listOf(
            a.copy(contractId = otherContractAddress),
            a.copy(transactionHash = "h"),
            a.copy(relayerPayload = RelayerDeploymentPayload("func", emptyList())),
            a.copy(fundResult = FundWalletResult(true))
        )) assertNotEquals(a, other)
    }

    @Test
    fun testDeployPendingResult_copy() {
        val original = DeployPendingResult(validContractAddress, "xdr")
        val copied = original.copy(transactionHash = "h")
        assertEquals("h", copied.transactionHash)
        assertEquals("xdr", copied.signedTransactionXdr)
    }

    // ========================================================================
    // AuthenticatePasskeyResult Data Class
    // ========================================================================

    @Test
    fun testAuthenticatePasskeyResult_equality_sameData() {
        val sig = WebAuthnSignature(
            authenticatorData = ByteArray(37) { 0x01 },
            clientData = ByteArray(10) { 0x02 },
            signature = ByteArray(64) { 0x03 }
        )
        val pk = testPublicKey()
        val a = AuthenticatePasskeyResult("cred", sig, pk.copyOf())
        val b = AuthenticatePasskeyResult("cred", sig, pk.copyOf())
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun testAuthenticatePasskeyResult_equality_differentPublicKey() {
        val sig = WebAuthnSignature(
            authenticatorData = ByteArray(37) { 0x01 },
            clientData = ByteArray(10) { 0x02 },
            signature = ByteArray(64) { 0x03 }
        )
        val a = AuthenticatePasskeyResult("cred", sig, testPublicKey(fill = 0x01))
        val b = AuthenticatePasskeyResult("cred", sig, testPublicKey(fill = 0x02))
        assertNotEquals(a, b)
    }

    @Test
    fun testAuthenticatePasskeyResult_equality_differentSignature() {
        val pk = testPublicKey()
        val a = AuthenticatePasskeyResult(
            "cred",
            WebAuthnSignature(
                authenticatorData = ByteArray(37) { 0x01 },
                clientData = ByteArray(10) { 0x02 },
                signature = ByteArray(64) { 0x03 }
            ),
            pk.copyOf()
        )
        val b = AuthenticatePasskeyResult(
            "cred",
            WebAuthnSignature(
                authenticatorData = ByteArray(37) { 0x01 },
                clientData = ByteArray(10) { 0x02 },
                signature = ByteArray(64) { 0x04 }
            ),
            pk.copyOf()
        )
        assertNotEquals(a, b, "results differing only in the signature bytes must not compare equal")
    }

    @Test
    fun testAuthenticatePasskeyResult_equality_differentCredentialId() {
        val sig = WebAuthnSignature(
            authenticatorData = ByteArray(37) { 0x01 },
            clientData = ByteArray(10) { 0x02 },
            signature = ByteArray(64) { 0x03 }
        )
        val pk = testPublicKey()
        val a = AuthenticatePasskeyResult("cred-1", sig, pk.copyOf())
        val b = AuthenticatePasskeyResult("cred-2", sig, pk.copyOf())
        assertNotEquals(a, b)
    }

    @Test
    fun testAuthenticatePasskeyResult_equality_notEqualToOtherType() {
        val sig = WebAuthnSignature(
            authenticatorData = ByteArray(37),
            clientData = ByteArray(10),
            signature = ByteArray(64)
        )
        val result = AuthenticatePasskeyResult("cred", sig, testPublicKey())
        assertFalse(result.equals("not a result"))
    }

    @Test
    fun testAuthenticatePasskeyResult_equality_notEqualToNull() {
        val sig = WebAuthnSignature(
            authenticatorData = ByteArray(37),
            clientData = ByteArray(10),
            signature = ByteArray(64)
        )
        val result = AuthenticatePasskeyResult("cred", sig, testPublicKey())
        assertFalse(result.equals(null))
    }

    @Test
    fun testAuthenticatePasskeyResult_fieldAccess() {
        val authData = ByteArray(37) { 0x0A }
        val clientData = ByteArray(10) { 0x0B }
        val sigBytes = ByteArray(64) { 0x0C }
        val sig = WebAuthnSignature(
            authenticatorData = authData,
            clientData = clientData,
            signature = sigBytes
        )
        val pk = testPublicKey(fill = 0x77)
        val result = AuthenticatePasskeyResult("my-cred", sig, pk)
        assertEquals("my-cred", result.credentialId)
        assertEquals(sig, result.signature)
        assertTrue(pk.contentEquals(result.publicKey))
    }

    // ========================================================================
    // Kit Connection State: isConnected / credentialId / contractId
    // ========================================================================

    @Test
    fun testKit_initialState_notConnected() {
        val kit = createKit()
        assertFalse(kit.isConnected)
        assertNull(kit.credentialId)
        assertNull(kit.contractId)
    }

    @Test
    fun testKit_afterSetConnectedState() = runTest {
        val kit = createKit()
        kit.setConnectedState("my-credential", validContractAddress)
        assertTrue(kit.isConnected)
        assertEquals("my-credential", kit.credentialId)
        assertEquals(validContractAddress, kit.contractId)
    }

    @Test
    fun testKit_setConnectedState_overwritesPrevious() = runTest {
        val kit = createKit()
        kit.setConnectedState("cred-1", validContractAddress)
        assertTrue(kit.isConnected)
        assertEquals("cred-1", kit.credentialId)

        val otherContract = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC"
        kit.setConnectedState("cred-2", otherContract)
        assertTrue(kit.isConnected)
        assertEquals("cred-2", kit.credentialId)
        assertEquals(otherContract, kit.contractId)
    }

    // ========================================================================
    // disconnect()
    // ========================================================================

    @Test
    fun testDisconnect_afterConnectedState_clearsState() = runTest {
        val kit = createKit()
        kit.setConnectedState("cred-x", validContractAddress)
        assertTrue(kit.isConnected)

        kit.disconnect()
        assertFalse(kit.isConnected)
        assertNull(kit.credentialId)
        assertNull(kit.contractId)
    }

    @Test
    fun testDisconnect_whenNotConnected_doesNotThrow() = runTest {
        val kit = createKit()
        assertFalse(kit.isConnected)
        kit.disconnect()
        assertFalse(kit.isConnected)
    }

    @Test
    fun testDisconnect_doubleDisconnect_doesNotThrow() = runTest {
        val kit = createKit()
        kit.setConnectedState("cred-x", validContractAddress)
        kit.disconnect()
        kit.disconnect()
        assertFalse(kit.isConnected)
    }

    @Test
    fun testDisconnect_emitsEvent_whenConnected() = runTest {
        val kit = createKit()
        kit.setConnectedState("cred-x", validContractAddress)

        var emittedEvent: SmartAccountEvent.WalletDisconnected? = null
        kit.events.on<SmartAccountEvent.WalletDisconnected> { event ->
            emittedEvent = event
        }

        kit.disconnect()
        assertNotNull(emittedEvent)
        assertEquals(validContractAddress, emittedEvent!!.contractId)
    }

    @Test
    fun testDisconnect_doesNotEmitEvent_whenNotConnected() = runTest {
        val kit = createKit()
        var emittedEvent: SmartAccountEvent.WalletDisconnected? = null
        kit.events.on<SmartAccountEvent.WalletDisconnected> { event ->
            emittedEvent = event
        }

        kit.disconnect()
        assertNull(emittedEvent, "Should not emit WalletDisconnected when not connected")
    }

    @Test
    fun testDisconnect_clearsSession() = runTest {
        val kit = createKit()
        // setConnectedState only mutates in-memory state, so the session has to be written
        // explicitly — otherwise there is nothing for disconnect() to clear and the test
        // would pass even if it never touched storage.
        val now = currentTimeMillis()
        kit.getStorage().saveSession(
            StoredSession(
                credentialId = "cred-x",
                contractId = validContractAddress,
                connectedAt = now,
                expiresAt = now + 3_600_000L
            )
        )
        kit.setConnectedState("cred-x", validContractAddress)

        kit.disconnect()

        assertNull(kit.getStorage().getSession(), "disconnect must remove the stored session")
        // With the session gone, a silent reconnect has nothing to restore.
        assertNull(kit.walletOperations.connectWallet())
    }

    // ========================================================================
    // requireConnected()
    // ========================================================================

    @Test
    fun testRequireConnected_whenNotConnected_throwsNotConnected() = runTest {
        val kit = createKit()
        val exception = assertFailsWith<WalletException.NotConnected> {
            kit.requireConnected()
        }
        assertEquals("No wallet connected. Call connectWallet() first.", exception.message)
    }

    @Test
    fun testRequireConnected_whenConnected_returnsPair() = runTest {
        val kit = createKit()
        kit.setConnectedState("cred-abc", validContractAddress)
        val (credId, ctId) = kit.requireConnected()
        assertEquals("cred-abc", credId)
        assertEquals(validContractAddress, ctId)
    }

    @Test
    fun testRequireConnected_afterDisconnect_throwsNotConnected() = runTest {
        val kit = createKit()
        kit.setConnectedState("cred-abc", validContractAddress)
        kit.disconnect()
        assertFailsWith<WalletException.NotConnected> {
            kit.requireConnected()
        }
    }

    // ========================================================================
    // deployPendingCredential() Validation
    // ========================================================================

    @Test
    fun testDeployPendingCredential_sharedRefusal_keepsStoredOutcomeWithoutRebuild() = runTest {
        val signer = KeyPairDeployerSigner(KeyPair.random())
        for (status in CredentialDeploymentStatus.entries) for (deployerSigner in listOf(null, signer)) {
            for (method in listOf(null, SubmissionMethod.RPC, SubmissionMethod.RELAYER)) {
                val rpc = MockRpc { index, _ -> unexpected(index, "refusal must precede rebuild") }
                val kit = mockKit(rpc.server, deployerSigner = deployerSigner)
                seedPendingCredential(kit, kit.getDeployer())
                kit.getStorage().update(credentialIdB64, StoredCredentialUpdate(
                    deploymentStatus = status, deploymentError = "earlier outcome", deploymentTransactionHash = deployTxHash))
                val before = kit.getStorage().get(credentialIdB64)
                val exception = assertFailsWith<TransactionException.SubmissionFailed> {
                    kit.walletOperations.deployPendingCredential(credentialIdB64, forceMethod = method)
                }
                assertTrue(exception.message.contains("It is sign-only"))
                assertEquals(deployerSigner != null, exception.message.contains("from the `deployerSigner` deployer"))
                assertEquals(before, kit.getStorage().get(credentialIdB64))
                assertTrue(rpc.calls.isEmpty())
                assertTrue(signer.calls.isEmpty())
                kit.close()
            }
        }
    }

    @Test
    fun testDeployPendingCredential_autoFundWithoutToken_throwsValidation() = runTest {
        val kit = createKit()
        assertFailsWith<ValidationException.InvalidInput> {
            kit.walletOperations.deployPendingCredential(
                credentialId = "cred-abc",
                autoFund = true,
                nativeTokenContract = null
            )
        }
    }

    @Test
    fun testDeployPendingCredential_credentialNotFound_throwsCredentialException() = runTest {
        val kit = createKit()
        assertFailsWith<CredentialException.NotFound> {
            kit.walletOperations.deployPendingCredential(
                credentialId = "nonexistent-cred",
                autoSubmit = false
            )
        }
    }

    @Test
    fun testDeployPendingCredential_credentialMissingPublicKey_throwsInvalid() = runTest {
        val kit = createKit()
        // Bypass createPendingCredential validation by saving directly to storage
        kit.getStorage().save(
            StoredCredential(
                credentialId = "cred-empty-pkAAA",
                publicKey = ByteArray(0),
                contractId = validContractAddress
            )
        )
        assertFailsWith<CredentialException.Invalid> {
            kit.walletOperations.deployPendingCredential(
                credentialId = "cred-empty-pkAAA",
                autoSubmit = false
            )
        }
    }

    @Test
    fun testDeployPendingCredential_credentialMissingContractId_throwsInvalid() = runTest {
        val kit = createKit()
        // Bypass createPendingCredential validation by saving directly to storage
        kit.getStorage().save(
            StoredCredential(
                credentialId = "cred-no-contract",
                publicKey = testPublicKey(),
                contractId = null
            )
        )
        assertFailsWith<CredentialException.Invalid> {
            kit.walletOperations.deployPendingCredential(
                credentialId = "cred-no-contract",
                autoSubmit = false
            )
        }
    }

    @Test
    fun testDeployPendingCredential_credentialEmptyContractId_throwsInvalid() = runTest {
        val kit = createKit()
        // Bypass createPendingCredential validation by saving directly to storage
        kit.getStorage().save(
            StoredCredential(
                credentialId = "cred-empty-contractA",
                publicKey = testPublicKey(),
                contractId = ""
            )
        )
        assertFailsWith<CredentialException.Invalid> {
            kit.walletOperations.deployPendingCredential(
                credentialId = "cred-empty-contractA",
                autoSubmit = false
            )
        }
    }

    @Test
    fun testDeployPendingCredential_autoFundValidation_beforeCredentialLookup() = runTest {
        // autoFund validation happens before credential lookup
        val kit = createKit()
        assertFailsWith<ValidationException.InvalidInput> {
            kit.walletOperations.deployPendingCredential(
                credentialId = "any-cred",
                autoFund = true,
                nativeTokenContract = null
            )
        }
    }

    @Test
    fun testDeployPendingCredential_malformedBase64UrlCredentialId_throwsInvalidInput() = runTest {
        // The deploy salt is derived from the raw credential bytes, so a credential ID that is not
        // decodable Base64URL is refused at the credential lookup.
        val kit = mockKit(buildNoRpcMockServer())
        kit.getStorage().save(
            StoredCredential(
                credentialId = "not base64url!!",
                publicKey = testPublicKey(),
                contractId = validContractAddress
            )
        )

        val exception = assertFailsWith<ValidationException.InvalidInput> {
            kit.walletOperations.deployPendingCredential(credentialId = "not base64url!!")
        }
        assertTrue(
            exception.message.contains("not base64url"),
            "the failure must name the malformed encoding; got: ${exception.message}"
        )
    }

    // ========================================================================
    // deployPendingCredential() Deploy Flow
    // ========================================================================

    /** Seeds storage with a deployable pending credential and returns the derived contract address. */
    private suspend fun seedPendingCredential(
        kit: OZSmartAccountKit,
        deployer: KeyPair,
        network: Network = Network.TESTNET
    ): String {
        val contractId = derivedContractId(deployer, network = network)
        kit.getStorage().save(
            StoredCredential(
                credentialId = credentialIdB64,
                publicKey = registrationPublicKey(),
                contractId = contractId,
                deploymentStatus = CredentialDeploymentStatus.PENDING
            )
        )
        return contractId
    }

    @Test
    fun testDeployPendingCredential_autoSubmitFalse_returnsSignedXdrWithoutSubmittingOrConnecting() = runTest {
        val deployer = KeyPair.random()
        val rpc = MockRpc { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                else -> unexpected(index, "autoSubmit = false must stop after simulation")
            }
        }
        val kit = mockKit(rpc.server, deployer = deployer)
        val contractId = seedPendingCredential(kit, deployer)
        val connected = recordConnections(kit)

        val result = kit.walletOperations.deployPendingCredential(
            credentialId = credentialIdB64,
            autoSubmit = false
        )

        assertEquals(contractId, result.contractId)
        assertNull(result.transactionHash)
        assertNull(result.relayerPayload)
        assertNull(result.fundResult)
        val signed = Transaction.fromEnvelopeXdr(assertNotNull(result.signedTransactionXdr), Network.TESTNET)
        assertEquals(AbstractTransaction.MIN_BASE_FEE + simulatedMinResourceFee, signed.fee)
        assertEquals(deployer.getAccountId(), signed.sourceAccount)
        assertEquals(0, rpc.callCount("sendTransaction"))

        assertNoConnection(kit, connected)
        val stored = assertNotNull(kit.credentialManager.getCredential(credentialIdB64))
        assertEquals(CredentialDeploymentStatus.PENDING, stored.deploymentStatus)
        assertEquals(envelopeHash(assertNotNull(result.signedTransactionXdr)), stored.deploymentTransactionHash,
            "the record holds the hash of the returned transaction")
    }

    @Test
    fun testDeployPendingCredential_autoSubmitTrue_submitsAndApprovesCredential() = runTest {
        val deployer = KeyPair.random()
        val contractInstance = contractInstanceEntriesResponseJson(derivedContractId(deployer))
        val rpc = MockRpc { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                2 -> RpcReply(sendPendingJson(envelopeHash(submittedEnvelope())))
                3 -> RpcReply(transactionSuccessJson(submittedEnvelope()))
                else -> RpcReply(contractInstance)
            }
        }
        val kit = mockKit(rpc.server, deployer = deployer)
        val contractId = seedPendingCredential(kit, deployer)

        val result = kit.walletOperations.deployPendingCredential(credentialId = credentialIdB64)

        assertEquals(contractId, result.contractId)
        assertEquals(envelopeHash(assertNotNull(result.signedTransactionXdr)), result.transactionHash)
        assertTrue(assertNotNull(result.signedTransactionXdr).isNotEmpty())
        assertTrue(kit.isConnected)
        assertEquals(contractId, kit.contractId)
        assertEquals(credentialIdB64, kit.credentialId)
        val session = assertNotNull(kit.getStorage().getSession())
        assertEquals(contractId, session.contractId)
        assertEquals(credentialIdB64, session.credentialId)
        assertApprovedRecord(kit, contractId, result.transactionHash)
    }

    @Test
    fun testDeployPendingCredential_buildFailure_marksCredentialFailed() = runTest {
        val deployer = KeyPair.random()
        val kit = mockKit(buildNoRpcMockServer(), deployer = deployer)
        seedPendingCredential(kit, deployer)
        kit.getStorage().update(credentialIdB64, StoredCredentialUpdate(deploymentTransactionHash = deployTxHash))

        val exception = assertFailsWith<TransactionException.SubmissionFailed> {
            kit.walletOperations.deployPendingCredential(credentialId = credentialIdB64)
        }
        assertTrue(
            exception.message.contains("Failed to fetch deployer account"),
            "got: ${exception.message}"
        )
        val stored = assertNotNull(kit.credentialManager.getCredential(credentialIdB64))
        assertEquals(CredentialDeploymentStatus.FAILED, stored.deploymentStatus)
        assertNotNull(stored.deploymentError)
        assertEquals(deployTxHash, stored.deploymentTransactionHash)
    }

    @Test
    fun testDeployPendingCredential_autoFund_waitsForContractVisibilityBeforeFunding() = runTest {
        // As in createWallet, funding waits for the deployed instance to reach the RPC. The token
        // address is deliberately malformed so funding can never start; the visibility timeout is
        // what surfaces, pinning the ordering of the two steps.
        val deployer = KeyPair.random()
        val rpc = MockRpc { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                2 -> RpcReply(sendPendingJson(envelopeHash(submittedEnvelope())))
                3 -> RpcReply(transactionSuccessJson(submittedEnvelope()))
                else -> RpcReply(emptyLedgerEntriesResponseJson())
            }
        }
        val kit = mockKit(rpc.server, deployer = deployer)
        val contractId = seedPendingCredential(kit, deployer)

        val result = kit.walletOperations.deployPendingCredential(
                credentialId = credentialIdB64,
                autoFund = true,
                nativeTokenContract = "not-a-contract-address"
            )
        val funding = assertNotNull(result.fundResult)
        assertFalse(funding.success)
        val exception = assertIs<TransactionException.Timeout>(funding.error)
        assertEquals(deployedContractNotVisibleMessage(contractId), exception.message)
        assertTrue(kit.isConnected)
        assertEquals(derivedContractId(deployer), kit.contractId)
        val session = assertNotNull(kit.getStorage().getSession())
        assertEquals(kit.contractId, session.contractId)
        assertEquals(credentialIdB64, session.credentialId)
        assertApprovedRecord(kit, contractId)
    }

    @Test
    fun testDeployPendingCredential_autoFund_contractVisibleToRpc_proceedsToFunding() = runTest {
        // Once the RPC reports the instance the wait ends and funding starts; the malformed token
        // address makes funding reject its own argument, which is what surfaces.
        val deployer = KeyPair.random()
        val expectedContractId = derivedContractId(deployer)
        val rpc = MockRpc(unconfinedDispatch = true) { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                2 -> RpcReply(sendPendingJson(envelopeHash(submittedEnvelope())))
                3 -> RpcReply(transactionSuccessJson(submittedEnvelope()))
                else -> RpcReply(contractInstanceEntriesResponseJson(expectedContractId))
            }
        }
        val kit = mockKit(rpc.server, deployer = deployer)
        seedPendingCredential(kit, deployer)

        val result = kit.walletOperations.deployPendingCredential(
                credentialId = credentialIdB64,
                autoFund = true,
                nativeTokenContract = "not-a-contract-address"
            )
        assertNull(result.sessionSaveError)
        val funding = assertNotNull(result.fundResult)
        assertFalse(funding.success)
        val exception = assertIs<ValidationException.InvalidAddress>(funding.error)
        assertTrue(
            exception.message.contains("nativeTokenContract"),
            "funding must have started and rejected its own argument; got: ${exception.message}"
        )
        assertApprovedRecord(kit, derivedContractId(deployer))
        assertTrue(kit.isConnected)
        assertEquals(derivedContractId(deployer), kit.contractId)
        val session = assertNotNull(kit.getStorage().getSession())
        assertEquals(kit.contractId, session.contractId)
        assertEquals(credentialIdB64, session.credentialId)
    }

    @Test
    fun testDeployPendingCredential_autoFund_unacceptedCodeAtVisibilityWait_throwsCodeNotAcceptedAndCleansUp() = runTest {
        val deployer = KeyPair.random()
        val expectedContractId = derivedContractId(deployer)
        val unacceptedHash = "f".repeat(64)
        val unacceptedExecutable = ContractExecutableXdr.WasmHash(HashXdr(Util.hexToBytes(unacceptedHash)))
        val rpc = MockRpc(unconfinedDispatch = true) { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                2 -> RpcReply(sendPendingJson(envelopeHash(submittedEnvelope())))
                3 -> RpcReply(transactionSuccessJson(submittedEnvelope()))
                else -> RpcReply(contractInstanceEntriesResponseJson(expectedContractId, unacceptedExecutable))
            }
        }
        val kit = mockKit(rpc.server, deployer = deployer)
        seedPendingCredential(kit, deployer)

        val events = mutableListOf<String>()
        kit.events.on<SmartAccountEvent.WalletConnected> { events.add("connected") }
        kit.events.on<SmartAccountEvent.WalletDisconnected> { events.add("disconnected") }

        val ex = assertFailsWith<WalletException.CodeNotAccepted> {
            kit.walletOperations.deployPendingCredential(
                credentialId = credentialIdB64,
                autoFund = true,
                nativeTokenContract = validContractAddress
            )
        }
        assertEquals(SmartAccountErrorCode.WALLET_CODE_NOT_ACCEPTED, ex.code)
        assertEquals(expectedContractId, ex.contractId)
        assertEquals(unacceptedHash, ex.actualWasmHash)
        assertEquals(listOf(kit.config.accountWasmHash), ex.acceptedWasmHashes)
        assertFalse(kit.isConnected)
        assertNull(kit.getStorage().getSession())
        assertNotNull(kit.credentialManager.getCredential(credentialIdB64))
        assertEquals(listOf("connected", "disconnected"), events)
    }

    @Test
    fun testDeployPendingCredential_relayerConfigured_submitsSignedEnvelopeAndApprovesCredential() = runTest {
        val deployer = KeyPair.random()
        var relayerEnvelope = ""
        val rpc = MockRpc { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                2 -> RpcReply(transactionSuccessJson(relayerEnvelope))
                else -> unexpected(index, "a relayed deploy must not reach the RPC submit endpoint")
            }
        }
        val relayer = MockRelayer { body ->
            relayerEnvelope = Json.parseToJsonElement(body).jsonObject.getValue("xdr").jsonPrimitive.content
            relayerSuccessJson(envelopeHash(relayerEnvelope))
        }
        val kit = mockKit(rpc.server, deployer = deployer, relayerClient = relayer.client)
        val contractId = seedPendingCredential(kit, deployer)

        val result = kit.walletOperations.deployPendingCredential(credentialId = credentialIdB64)

        rpc.assertNoUnexpectedRequests()
        assertEquals(
            listOf("getLedgerEntries", "simulateTransaction", "getTransaction"),
            rpc.calls,
            "a relayed deploy is submitted to the relayer and confirmed via getTransaction"
        )
        assertEquals(contractId, result.contractId)
        assertEquals(envelopeHash(assertNotNull(result.signedTransactionXdr)), result.transactionHash)
        assertEquals(0, rpc.callCount("sendTransaction"))

        val submittedXdr = assertNotNull(relayer.singleRequestJson()["xdr"]).jsonPrimitive.content
        assertEquals(assertNotNull(result.signedTransactionXdr), submittedXdr)
        assertEquals(
            simulatedMinResourceFee,
            Transaction.fromEnvelopeXdr(submittedXdr, Network.TESTNET).fee,
            "a retried deploy also carries the resource-fee-only shape the relayer fee bump expects"
        )
        assertApprovedRecord(kit, contractId, result.transactionHash)
    }

    private fun recordConnections(kit: OZSmartAccountKit): List<SmartAccountEvent.WalletConnected> {
        val events = mutableListOf<SmartAccountEvent.WalletConnected>()
        kit.events.on<SmartAccountEvent.WalletConnected> { events.add(it) }
        return events
    }

    private suspend fun assertNoConnection(
        kit: OZSmartAccountKit,
        connected: List<SmartAccountEvent.WalletConnected>
    ) {
        assertFalse(kit.isConnected, "an unconfirmed deployment must not connect")
        assertNull(kit.credentialId)
        assertNull(kit.contractId)
        assertNull(kit.getStorage().getSession())
        assertTrue(connected.isEmpty(), "an unconfirmed deployment must not emit WalletConnected")
    }

    private fun assertSubmissionFailed(exception: TransactionException.SubmissionFailed, reason: String) {
        assertEquals(5003, exception.code.code)
        assertEquals("Transaction submission failed: $reason", exception.message)
    }

    private suspend fun envelopeHash(envelope: String, network: Network = Network.TESTNET): String =
        AbstractTransaction.fromEnvelopeXdr(envelope, network).hashHex()

    private fun creationArguments(envelope: String): CreateContractArgsV2Xdr {
        val transaction = TransactionEnvelopeXdr.fromXdrBase64(envelope) as TransactionEnvelopeXdr.V1
        val operation = transaction.value.tx.operations.single().body as OperationBodyXdr.InvokeHostFunctionOp
        return (operation.value.hostFunction as HostFunctionXdr.CreateContractV2).value
    }

    private fun anotherCreation(
        submittedEnvelope: String,
        preimage: ContractIDPreimageXdr,
        wasm: ContractExecutableXdr,
        constructorArgs: List<SCValXdr>
    ): String {
        val submitted = Transaction.fromEnvelopeXdr(submittedEnvelope, Network.TESTNET)
        val operation = InvokeHostFunctionOperation(
            hostFunction = HostFunctionXdr.CreateContractV2(
                CreateContractArgsV2Xdr(preimage, wasm, constructorArgs)
            ),
            auth = emptyList()
        )
        operation.sourceAccount = submitted.sourceAccount
        return Transaction(
            sourceAccount = submitted.sourceAccount,
            fee = submitted.fee,
            sequenceNumber = submitted.sequenceNumber,
            operations = listOf(operation),
            memo = submitted.memo,
            preconditions = submitted.preconditions,
            sorobanData = submitted.sorobanData,
            network = Network.TESTNET
        ).toEnvelopeXdrBase64()
    }

    private fun anotherSaltCreation(envelope: String): String {
        val args = creationArguments(envelope)
        val preimage = args.contractIdPreimage as ContractIDPreimageXdr.FromAddress
        return anotherCreation(
            envelope,
            ContractIDPreimageXdr.FromAddress(preimage.value.copy(salt = Uint256Xdr(ByteArray(32) { 0x7f }))),
            args.executable,
            args.constructorArgs
        )
    }

    private fun feeBumpEnvelope(envelope: String): String {
        val submitted = Transaction.fromEnvelopeXdr(envelope, Network.TESTNET)
        return FeeBumpTransactionBuilder(submitted)
            .setFeeSource(submitted.sourceAccount)
            .setFee(1_000_000L)
            .build()
            .toEnvelopeXdrBase64()
    }

    private suspend fun seedPreviousConnection(kit: OZSmartAccountKit): StoredSession {
        val now = currentTimeMillis()
        val session = StoredSession("previous-credential", otherContractAddress, now, now + 60_000)
        kit.setConnectedState(session.credentialId, session.contractId)
        kit.getStorage().saveSession(session)
        return session
    }

    private suspend fun assertPreviousConnection(
        kit: OZSmartAccountKit,
        session: StoredSession,
        connected: List<SmartAccountEvent.WalletConnected>
    ) {
        assertTrue(kit.isConnected)
        assertEquals(session.contractId, kit.contractId)
        assertEquals(session.credentialId, kit.credentialId)
        assertEquals(session, kit.getStorage().getSession())
        assertTrue(connected.isEmpty())
    }

    /**
     * Runs a deployment whose confirmation returns [confirmedEnvelope] and asserts the refusal: the
     * record stays PENDING with the hash the SDK polled, the relayer's [reportedHash] when [relayed],
     * otherwise the submitted transaction's hash.
     */
    private suspend fun assertRejectedConfirmation(
        reasonText: String,
        retry: Boolean = false,
        relayed: Boolean = false,
        previousConnection: Boolean = false,
        reportedHash: (suspend (submitted: String, confirmed: String?) -> String)? = null,
        confirmedEnvelope: (String) -> String?
    ) {
        val deployer = KeyPair.random()
        var envelope: String? = null
        var polledHash = ""
        val relayer = if (relayed) MockRelayer { body ->
            val submitted = Json.parseToJsonElement(body).jsonObject.getValue("xdr").jsonPrimitive.content
            envelope = confirmedEnvelope(submitted)
            polledHash = reportedHash?.invoke(submitted, envelope) ?: envelopeHash(envelope ?: submitted)
            relayerSuccessJson(polledHash)
        } else null
        val rpc = MockRpc { index, method ->
            when {
                index == 0 -> RpcReply(deployerAccountJson(deployer))
                method == "simulateTransaction" -> RpcReply(deploySimulationJson())
                method == "sendTransaction" -> {
                    envelope = confirmedEnvelope(submittedEnvelope())
                    polledHash = envelopeHash(submittedEnvelope())
                    RpcReply(sendPendingJson(polledHash))
                }
                method == "getTransaction" -> RpcReply(transactionSuccessJson(envelope))
                else -> unexpected(index, "a refused confirmation must end the deployment")
            }
        }
        val kit = mockKit(rpc.server, registeringProvider(), deployer, relayerClient = relayer?.client)
        if (retry) seedPendingCredential(kit, deployer)
        val previous = if (previousConnection) seedPreviousConnection(kit) else null
        val connected = recordConnections(kit)

        val exception = assertFailsWith<TransactionException.SubmissionFailed> {
            if (retry) kit.walletOperations.deployPendingCredential(credentialIdB64)
            else kit.walletOperations.createWallet(autoSubmit = true)
        }

        assertSubmissionFailed(exception, "$reasonText (transaction $polledHash)")
        val stored = assertNotNull(kit.getStorage().get(credentialIdB64))
        assertEquals(CredentialDeploymentStatus.PENDING, stored.deploymentStatus)
        assertEquals(polledHash, stored.deploymentTransactionHash)
        assertNull(stored.deploymentError)
        assertEquals(1, rpc.callCount("getTransaction"))
        rpc.assertNoUnexpectedRequests()
        if (previous == null) assertNoConnection(kit, connected)
        else assertPreviousConnection(kit, previous, connected)
    }

    @Test
    fun testCreateWallet_confirmedOtherSalt_refusesCreation() = runTest {
        assertRejectedConfirmation(
            "The confirmed transaction does not contain the expected wallet deployment",
            relayed = true,
            confirmedEnvelope = ::anotherSaltCreation
        )
    }

    @Test
    fun testCreateWallet_confirmedOtherWasm_refusesCreation() = runTest {
        assertRejectedConfirmation("The confirmed transaction does not contain the expected wallet deployment", relayed = true) { envelope ->
            val args = creationArguments(envelope)
            anotherCreation(envelope, args.contractIdPreimage,
                ContractExecutableXdr.WasmHash(HashXdr(ByteArray(32) { 0x7f })), args.constructorArgs)
        }
    }

    @Test
    fun testCreateWallet_confirmedOtherConstructor_refusesCreation() = runTest {
        assertRejectedConfirmation("The confirmed transaction does not contain the expected wallet deployment", relayed = true) { envelope ->
            val args = creationArguments(envelope)
            anotherCreation(envelope, args.contractIdPreimage, args.executable, emptyList())
        }
    }

    @Test
    fun testDeployPendingCredential_relayerConfirmationWithoutEnvelope_refusesCreation() = runTest {
        assertRejectedConfirmation(
            "The confirmed deployment transaction is unavailable",
            retry = true,
            relayed = true
        ) { null }
    }

    @Test
    fun testCreateWallet_confirmationInvalidXdr_refusesCreation() = runTest {
        assertRejectedConfirmation("The confirmed deployment transaction is unavailable") { "not-valid-xdr" }
    }

    @Test
    fun testCreateWallet_confirmationWrongHash_refusesCreation() = runTest {
        assertRejectedConfirmation(
            "The confirmed deployment envelope has the wrong transaction hash",
            relayed = true,
            reportedHash = { _, _ -> deployTxHash.uppercase() }
        ) { it }
    }

    @Test
    fun testCreateWallet_twoMatchingCreations_refusesCreation() = runTest {
        assertRejectedConfirmation("The confirmed transaction does not contain the expected wallet deployment", relayed = true) { envelope ->
            val submitted = TransactionEnvelopeXdr.fromXdrBase64(envelope) as TransactionEnvelopeXdr.V1
            TransactionEnvelopeXdr.V1(submitted.value.copy(
                tx = submitted.value.tx.copy(operations = submitted.value.tx.operations + submitted.value.tx.operations)
            )).toXdrBase64()
        }
    }

    @Test
    fun testCreateWallet_v0Confirmation_refusesCreationBeforeHashCheck() = runTest {
        assertRejectedConfirmation("The confirmed transaction does not contain the expected wallet deployment") { envelope ->
            val submitted = AbstractTransaction.fromEnvelopeXdr(
                TransactionEnvelopeXdr.fromXdrBase64(envelope), Network.TESTNET
            ) as Transaction
            TransactionEnvelopeXdr.V0(
                TransactionV0EnvelopeXdr(tx = submitted.toV0Xdr(), signatures = emptyList())
            ).toXdrBase64()
        }
    }

    @Test
    fun testDeployPendingCredential_divergentAddress_refusesBeforeRpc() = runTest {
        val deployer = KeyPair.random()
        val rpc = MockRpc { index, _ -> unexpected(index, "a divergent address must not reach RPC") }
        val kit = mockKit(rpc.server, deployer = deployer)
        val derived = derivedContractId(deployer)
        val stored = StoredCredential(credentialIdB64, registrationPublicKey(), contractId = otherContractAddress)
        kit.getStorage().save(stored)
        val connected = recordConnections(kit)

        val exception = assertFailsWith<CredentialException.Invalid> {
            kit.walletOperations.deployPendingCredential(credentialIdB64)
        }

        assertEquals(3003, exception.code.code)
        assertEquals(
            "Invalid credential: Credential '$credentialIdB64' is not deployable: deployPendingCredential deploys only " +
                "an unapproved record without context rule ID whose contractId is empty or the derived address $derived",
            exception.message
        )
        assertEquals(stored, kit.getStorage().get(credentialIdB64))
        assertTrue(rpc.calls.isEmpty())
        assertNoConnection(kit, connected)
    }

    @Test
    fun testDeployPendingCredential_approvedOrAddedPasskeyRecord_isRefusedBeforeRpc() = runTest {
        val deployer = KeyPair.random()
        val derived = derivedContractId(deployer)
        val records = mapOf(
            "approved" to approvedRecord(derived),
            "added passkey" to StoredCredential(credentialIdB64, registrationPublicKey(), derived, contextRuleId = 1u),
            "invalid key" to StoredCredential(credentialIdB64, byteArrayOf(4) + ByteArray(64) { 1 }, derived)
        )
        for ((case, record) in records) {
            val rpc = MockRpc { index, _ -> unexpected(index, "$case must not reach RPC") }
            val kit = mockKit(rpc.server, deployer = deployer)
            kit.getStorage().save(record)

            val exception = assertFailsWith<CredentialException.Invalid>(case) { kit.walletOperations.deployPendingCredential(credentialIdB64) }

            assertTrue(exception.message.contains(if (case == "invalid key") "invalid publicKey" else "not deployable"), exception.message)
            assertEquals(record, kit.getStorage().get(credentialIdB64), case)
            assertTrue(rpc.calls.isEmpty(), case)
            kit.close()
        }
    }

    @Test
    fun testDeployPendingCredential_recordWithoutContract_deploysAtTheDerivedAddress() = runTest {
        val deployer = KeyPair.random()
        val rpc = MockRpc { index, _ ->
            when (index) {
                0 -> RpcReply(deployerAccountJson(deployer))
                1 -> RpcReply(deploySimulationJson())
                else -> unexpected(index, "autoSubmit = false must stop after simulation")
            }
        }
        val kit = mockKit(rpc.server, deployer = deployer)
        kit.getStorage().save(StoredCredential(credentialIdB64, registrationPublicKey(), contractId = ""))

        val result = kit.walletOperations.deployPendingCredential(credentialIdB64, autoSubmit = false)

        assertEquals(derivedContractId(deployer), result.contractId)
        assertEquals(derivedContractId(deployer), kit.getStorage().get(credentialIdB64)?.contractId)
        assertNull(result.sessionSaveError)
        rpc.assertNoUnexpectedRequests()
        kit.close()
    }

    @Test
    fun testCreateWallet_pollFailed_preservesPreviousConnection() = runTest {
        val deployer = KeyPair.random()
        val resultXdr = "AAAAAAAAAGT////9AAAAAA=="
        val rpc = MockRpc { index, method ->
            when {
                index == 0 -> RpcReply(deployerAccountJson(deployer))
                method == "simulateTransaction" -> RpcReply(deploySimulationJson())
                method == "sendTransaction" -> RpcReply(sendPendingJson())
                else -> RpcReply(transactionFailedJson(resultXdr))
            }
        }
        val kit = mockKit(rpc.server, registeringProvider(), deployer)
        val previous = seedPreviousConnection(kit)
        val connected = recordConnections(kit)

        val exception = assertFailsWith<TransactionException.SubmissionFailed> {
            kit.walletOperations.createWallet(autoSubmit = true)
        }

        val hash = envelopeHash(rpc.submittedEnvelope())
        assertSubmissionFailed(exception, "Deployment failed: $resultXdr (transaction $hash)")
        val stored = assertNotNull(kit.getStorage().get(credentialIdB64))
        assertEquals(CredentialDeploymentStatus.FAILED, stored.deploymentStatus)
        assertEquals("Deployment failed: $resultXdr (transaction $hash)", stored.deploymentError)
        assertEquals(hash, stored.deploymentTransactionHash)
        assertPreviousConnection(kit, previous, connected)
    }

    @Test
    fun testDeployPendingCredential_wrongCreation_preservesPreviousConnection() = runTest {
        assertRejectedConfirmation(
            "The confirmed transaction does not contain the expected wallet deployment",
            retry = true,
            relayed = true,
            previousConnection = true,
            confirmedEnvelope = ::anotherSaltCreation
        )
    }

    /**
     * A failed session write after the confirmed creation is returned in the result: the kit
     * stays connected, the record approved, and the funding runs.
     */
    private suspend fun assertSessionWriteFailureReturned(retry: Boolean) {
        val deployer = KeyPair.random()
        val contractId = derivedContractId(deployer)
        val failure = StorageException.WriteFailed("session write unavailable")
        val order = mutableListOf<String>()
        val backing = InMemoryStorageAdapter()
        val storage = object : StorageAdapter by backing {
            override suspend fun save(credential: StoredCredential) {
                if (credential.deploymentStatus == CredentialDeploymentStatus.DEPLOYED) order.add("approval")
                backing.save(credential)
            }
            override suspend fun saveSession(session: StoredSession) {
                order.add("session")
                throw failure
            }
        }
        val rpc = MockRpc(unconfinedDispatch = true) { index, method ->
            when {
                index == 0 -> RpcReply(deployerAccountJson(deployer))
                method == "simulateTransaction" -> RpcReply(deploySimulationJson())
                method == "sendTransaction" -> RpcReply(sendPendingJson(envelopeHash(submittedEnvelope())))
                method == "getTransaction" -> {
                    order.add("confirmation")
                    RpcReply(transactionSuccessJson(submittedEnvelope()))
                }
                method == "getLedgerEntries" -> {
                    order.add("funding")
                    RpcReply(contractInstanceEntriesResponseJson(contractId))
                }
                else -> unexpected(index, "the funding refuses its token before any other request")
            }
        }
        val kit = mockKit(rpc.server, registeringProvider(), deployer, storage)
        if (retry) seedPendingCredential(kit, deployer)
        kit.events.on<SmartAccountEvent.WalletConnected> { order.add("connected") }
        val connected = recordConnections(kit)

        // The malformed token makes the funding fail its own check after the visibility wait.
        val (sessionSaveError, funding) = if (retry) {
            kit.walletOperations.deployPendingCredential(
                credentialIdB64, autoFund = true, nativeTokenContract = "not-a-contract-address"
            ).let { it.sessionSaveError to it.fundResult }
        } else {
            kit.walletOperations.createWallet(
                autoSubmit = true, autoFund = true, nativeTokenContract = "not-a-contract-address"
            ).let { it.sessionSaveError to it.fundResult }
        }

        assertSame(failure, sessionSaveError)
        assertEquals(listOf("confirmation", "approval", "connected", "session", "funding"), order)
        assertFalse(assertNotNull(funding).success)
        assertTrue(assertIs<ValidationException.InvalidAddress>(funding.error).message.contains("nativeTokenContract"))
        assertTrue(kit.isConnected)
        assertEquals(contractId, kit.contractId)
        assertEquals(credentialIdB64, kit.credentialId)
        assertEquals(contractId, connected.single().contractId)
        assertApprovedRecord(kit, contractId)
        assertNull(storage.getSession())
        assertEquals(1, rpc.callCount("sendTransaction"))
        rpc.assertNoUnexpectedRequests()
        kit.close()
    }

    @Test
    fun testCreateWallet_confirmedSessionWriteFails_returnsErrorConnectedAndFunds() = runTest {
        assertSessionWriteFailureReturned(retry = false)
    }

    @Test
    fun testDeployPendingCredential_confirmedSessionWriteFails_returnsErrorConnectedAndFunds() = runTest {
        assertSessionWriteFailureReturned(retry = true)
    }

    @Test
    fun testDeployment_sessionSaveOtherFailures_areThrownWithoutFunding() = runTest {
        // Only a write failure that does not carry a cancellation is returned in the result.
        val failures = listOf<Throwable>(
            StorageException.writeFailed("session", DependencyCancellation("session save")),
            StorageException.readFailed("session"),
            IllegalStateException("session backend unavailable"),
            Error("session backend crashed")
        )
        for (retry in listOf(false, true)) for (failure in failures) {
            val case = "retry=$retry, ${failure::class.simpleName}"
            val deployer = KeyPair.random()
            val contractId = derivedContractId(deployer)
            val storage = object : StorageAdapter by InMemoryStorageAdapter() {
                override suspend fun saveSession(session: StoredSession) {
                    throw failure
                }
            }
            val rpc = MockRpc { index, method ->
                when {
                    index == 0 -> RpcReply(deployerAccountJson(deployer))
                    method == "simulateTransaction" -> RpcReply(deploySimulationJson())
                    method == "sendTransaction" -> RpcReply(sendPendingJson(envelopeHash(submittedEnvelope())))
                    method == "getTransaction" -> RpcReply(transactionSuccessJson(submittedEnvelope()))
                    else -> unexpected(index, "a thrown session failure must precede funding")
                }
            }
            val kit = mockKit(rpc.server, registeringProvider(), deployer, storage)
            if (retry) seedPendingCredential(kit, deployer)
            val connected = recordConnections(kit)

            assertSame(failure, assertFailsWith<Throwable>(case) { callDeployment(kit, retry, autoFund = true) }, case)
            assertEquals(contractId, kit.contractId, case)
            assertEquals(contractId, connected.single().contractId, case)
            assertApprovedRecord(kit, contractId, case = case)
            assertNull(storage.getSession(), case)
            rpc.assertNoUnexpectedRequests()
            kit.close()
        }
    }

    @Test
    fun testDeployment_confirmedApprovalWriteFails_throwsWithoutConnecting() = runTest {
        for (retry in listOf(false, true)) {
            val deployer = KeyPair.random()
            val failure = StorageException.writeFailed("approval")
            val backing = InMemoryStorageAdapter()
            val storage = object : StorageAdapter by backing {
                override suspend fun save(credential: StoredCredential) =
                    if (credential.deploymentStatus == CredentialDeploymentStatus.DEPLOYED) throw failure
                    else backing.save(credential)
            }
            val rpc = MockRpc { index, method ->
                when {
                    index == 0 -> RpcReply(deployerAccountJson(deployer))
                    method == "simulateTransaction" -> RpcReply(deploySimulationJson())
                    method == "sendTransaction" -> RpcReply(sendPendingJson(envelopeHash(submittedEnvelope())))
                    method == "getTransaction" -> RpcReply(transactionSuccessJson(submittedEnvelope()))
                    else -> unexpected(index, "a failed approval must end the call")
                }
            }
            val kit = mockKit(rpc.server, registeringProvider(), deployer, storage)
            if (retry) seedPendingCredential(kit, deployer)
            val connected = recordConnections(kit)

            assertSame(failure, assertFailsWith<StorageException.WriteFailed>("retry=$retry") {
                callDeployment(kit, retry, autoFund = true)
            })
            assertNoConnection(kit, connected)
            rpc.assertNoUnexpectedRequests()
            kit.close()
        }
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun testCreateWallet_cancelledDuringPollWait_keepsPendingWithoutConnection() = runTest {
        val deployer = KeyPair.random()
        val rpc = MockRpc(unconfinedDispatch = true) { index, method ->
            when {
                index == 0 -> RpcReply(deployerAccountJson(deployer))
                method == "simulateTransaction" -> RpcReply(deploySimulationJson())
                method == "sendTransaction" -> RpcReply(sendPendingJson(envelopeHash(submittedEnvelope())))
                else -> unexpected(index, "cancellation during the wait must precede polling")
            }
        }
        val kit = mockKit(rpc.server, registeringProvider(), deployer)
        val connected = recordConnections(kit)
        val creation = async { kit.walletOperations.createWallet(autoSubmit = true) }
        runCurrent()
        assertEquals(1, rpc.callCount("sendTransaction"))
        creation.cancel()
        assertFailsWith<CancellationException> { creation.await() }
        assertEquals(0, rpc.callCount("getTransaction"))
        assertEquals(CredentialDeploymentStatus.PENDING,
            assertNotNull(kit.getStorage().get(credentialIdB64)).deploymentStatus)
        assertNoConnection(kit, connected)
    }

    private suspend fun callDeployment(
        kit: OZSmartAccountKit,
        retry: Boolean,
        autoSubmit: Boolean = true,
        autoFund: Boolean = false,
        policies: Map<String, SCValXdr>? = null
    ) {
        if (retry) kit.walletOperations.deployPendingCredential(
            credentialIdB64, autoSubmit = autoSubmit, autoFund = autoFund,
            nativeTokenContract = if (autoFund) validContractAddress else null, policies = policies
        ) else kit.walletOperations.createWallet(
            autoSubmit = autoSubmit, autoFund = autoFund,
            nativeTokenContract = if (autoFund) validContractAddress else null, policies = policies
        )
    }

    /**
     * Asserts the record a cancelled deployment leaves: status and error as seeded or created,
     * with [attemptHash] once the call stored the hash of the transaction it sent.
     */
    private suspend fun assertCredentialBeforeCancellation(kit: OZSmartAccountKit, retry: Boolean, attemptHash: String? = null) {
        val stored = assertNotNull(kit.getStorage().get(credentialIdB64))
        attemptHash?.let { assertEquals(it, stored.deploymentTransactionHash) }
        assertEquals(if (retry) CredentialDeploymentStatus.FAILED else CredentialDeploymentStatus.PENDING,
            stored.deploymentStatus)
        assertEquals(if (retry) PREVIOUS_DEPLOYMENT_ERROR else null, stored.deploymentError)
    }

    @Test
    fun testCreateWallet_registrationCancellationWithActiveCaller_wrapsCause() = runTest {
        val cancelled = CancellationException("registration cancelled")
        val provider = object : WebAuthnProvider by registeringProvider() {
            override suspend fun register(
                challenge: ByteArray, userId: ByteArray, userName: String
            ): WebAuthnRegistrationResult = throw cancelled
        }
        val kit = mockKit(buildNoRpcMockServer(), provider)
        val connected = recordConnections(kit)
        assertSame(cancelled, assertFailsWith<WebAuthnException.RegistrationFailed> { kit.walletOperations.createWallet() }.cause)
        assertTrue(kit.getStorage().getAll().isEmpty())
        assertNoConnection(kit, connected)
    }

    @Test
    fun testCreateWallet_registrationCancellationWithCancelledCaller_endsAsCancellation() = runTest {
        var cancel: () -> Unit = {}
        val provider = object : WebAuthnProvider by registeringProvider() {
            override suspend fun register(challenge: ByteArray, userId: ByteArray, userName: String): WebAuthnRegistrationResult {
                cancel()
                throw CancellationException("registration cancelled")
            }
        }
        val kit = mockKit(buildNoRpcMockServer(), provider)
        // Guard: cancellation of the caller still wins over a provider failure.
        assertCallerCancellation { cancelCall -> cancel = cancelCall; kit.walletOperations.createWallet() }
        assertTrue(kit.getStorage().getAll().isEmpty())
        assertFalse(kit.isConnected)
        kit.close()
    }

    @Test
    fun testCreateWallet_cancelledOnEntry_skipsRegistration() = runTest {
        val provider = registeringProvider()
        val kit = mockKit(buildNoRpcMockServer(), provider)
        val connected = recordConnections(kit)
        assertCallerCancellation { cancel ->
            cancel()
            kit.walletOperations.createWallet()
        }
        assertEquals(0, provider.registerCallCount)
        assertTrue(kit.getStorage().getAll().isEmpty())
        assertNoConnection(kit, connected)
    }

    @Test
    fun testDeployPendingCredential_cancelledOnEntry_skipsStorageRead() = runTest {
        var reads = 0
        val backing = InMemoryStorageAdapter()
        val storage = object : StorageAdapter by backing {
            override suspend fun get(credentialId: String): StoredCredential? {
                reads++
                return backing.get(credentialId)
            }
        }
        val deployer = KeyPair.random()
        val kit = mockKit(buildNoRpcMockServer(), deployer = deployer, storage = storage)
        seedFailedCredential(kit, derivedContractId(deployer))
        val connected = recordConnections(kit)
        assertCallerCancellation { cancel ->
            cancel()
            kit.walletOperations.deployPendingCredential(credentialIdB64)
        }
        assertEquals(0, reads)
        assertFailedCredentialUnchanged(kit, connected)
    }

    // Coroutine stack-trace recovery must not copy the exception before the wallet receives it.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private class DependencyCancellation(stage: String) :
        CancellationException("cancelled at $stage"), CopyableThrowable<DependencyCancellation> {
        override fun createCopy(): DependencyCancellation? = null
    }

    private suspend fun assertDependencyCancellation(retry: Boolean, stage: String) {
        val cancelled = DependencyCancellation(stage)
        val deployer = KeyPair.random()
        val relayer = if (stage == "sendXdr") MockRelayer { throw cancelled } else null
        val rpc = MockRpc { index, method ->
            if ((stage == "getAccount" && index == 0) || method == stage) throw cancelled
            when {
                index == 0 -> RpcReply(deployerAccountJson(deployer))
                method == "simulateTransaction" -> RpcReply(deploySimulationJson())
                method == "sendTransaction" -> RpcReply(sendPendingJson())
                else -> unexpected(index, "cancellation must end the deployment")
            }
        }
        val kit = mockKit(rpc.server, registeringProvider(), deployer, relayerClient = relayer?.client)
        if (retry) seedFailedCredential(kit, derivedContractId(deployer))
        val connected = recordConnections(kit)
        assertSame(cancelled, assertFailsWith<CancellationException> { callDeployment(kit, retry) })
        val sent = stage == "sendTransaction" || stage == "getTransaction"
        assertCredentialBeforeCancellation(kit, retry, if (sent) envelopeHash(rpc.submittedEnvelope()) else null)
        assertNoConnection(kit, connected)
        if (stage == "getTransaction") assertEquals(1, rpc.callCount(stage), "cancellation must not retry")
        if (stage == "sendXdr") assertEquals(1, relayer!!.requestBodies.size)
        rpc.assertNoUnexpectedRequests()
    }

    @Test
    fun testCreateWallet_getAccountCancellation_preservesInstance() = runTest {
        assertDependencyCancellation(false, "getAccount")
    }

    @Test
    fun testCreateWallet_simulateTransactionCancellation_preservesInstance() = runTest {
        assertDependencyCancellation(false, "simulateTransaction")
    }

    @Test
    fun testCreateWallet_sendTransactionCancellation_preservesInstance() = runTest {
        assertDependencyCancellation(false, "sendTransaction")
    }

    @Test
    fun testCreateWallet_sendXdrCancellation_preservesInstance() = runTest {
        assertDependencyCancellation(false, "sendXdr")
    }

    @Test
    fun testCreateWallet_getTransactionCancellation_preservesInstance() = runTest {
        assertDependencyCancellation(false, "getTransaction")
    }

    @Test
    fun testDeployPendingCredential_getAccountCancellation_preservesInstance() = runTest {
        assertDependencyCancellation(true, "getAccount")
    }

    @Test
    fun testDeployPendingCredential_simulateTransactionCancellation_preservesInstance() = runTest {
        assertDependencyCancellation(true, "simulateTransaction")
    }

    @Test
    fun testDeployPendingCredential_sendTransactionCancellation_preservesInstance() = runTest {
        assertDependencyCancellation(true, "sendTransaction")
    }

    @Test
    fun testDeployPendingCredential_sendXdrCancellation_preservesInstance() = runTest {
        assertDependencyCancellation(true, "sendXdr")
    }

    @Test
    fun testDeployPendingCredential_getTransactionCancellation_preservesInstance() = runTest {
        assertDependencyCancellation(true, "getTransaction")
    }

    @Test
    fun testCreateWallet_duplicateReadCancellation_preservesInstance() = runTest {
        val cancelled = DependencyCancellation("duplicate read")
        val backing = InMemoryStorageAdapter()
        val storage = object : StorageAdapter by backing {
            override suspend fun get(credentialId: String): StoredCredential? = throw cancelled
        }
        val kit = mockKit(buildNoRpcMockServer(), registeringProvider(), KeyPair.random(), storage)
        val connected = recordConnections(kit)
        assertSame(cancelled, assertFailsWith<CancellationException> { kit.walletOperations.createWallet() })
        assertTrue(backing.getAll().isEmpty())
        assertNoConnection(kit, connected)
    }

    private enum class MarkingStage {
        BUILD_FAILURE,
        RELAYER_FAILURE,
        SEND_ERROR,
        TRANSACTION_FAILED
    }

    /** Cancels the storage read of the failure marking at [stage] and asserts the record as it was before the failure. */
    private suspend fun assertMarkingCancellation(retry: Boolean, stage: MarkingStage) {
        val cancelled = CancellationException("marking read cancelled")
        val backing = InMemoryStorageAdapter()
        var marking = false
        var credentialBeforeFailure: StoredCredential? = null
        val storage = object : StorageAdapter by backing {
            override suspend fun get(credentialId: String): StoredCredential? {
                if (marking) {
                    marking = false
                    throw cancelled
                }
                return backing.get(credentialId)
            }
        }
        suspend fun failNext() {
            credentialBeforeFailure = backing.get(credentialIdB64)
            marking = true
        }
        val deployer = KeyPair.random()
        val relayer = if (stage == MarkingStage.RELAYER_FAILURE) MockRelayer {
            failNext()
            relayerErrorJson("submission rejected", "SUBMISSION_FAILED")
        } else null
        val rpc = MockRpc { index, method ->
            when {
                index == 0 -> RpcReply(deployerAccountJson(deployer))
                method == "simulateTransaction" -> {
                    if (stage == MarkingStage.BUILD_FAILURE) {
                        failNext()
                        RpcReply(simulationErrorJson("HostError: contract wasm not found"))
                    } else RpcReply(deploySimulationJson())
                }
                method == "sendTransaction" -> when (stage) {
                    MarkingStage.SEND_ERROR -> {
                        failNext()
                        RpcReply(sendErrorResultJson("AAAAAAAAAGT////9AAAAAA=="))
                    }
                    MarkingStage.TRANSACTION_FAILED -> RpcReply(sendPendingJson())
                    else -> unexpected(index, "failure must precede RPC submission")
                }
                method == "getTransaction" && stage == MarkingStage.TRANSACTION_FAILED -> {
                    failNext()
                    RpcReply(transactionFailedJson("AAAAAAAAAGT////9AAAAAA=="))
                }
                // The marking reads the wallet address first.
                method == "getLedgerEntries" -> RpcReply(emptyLedgerEntriesResponseJson())
                else -> unexpected(index, "marking cancellation must end the deployment")
            }
        }
        val kit = mockKit(rpc.server, registeringProvider(), deployer, storage, relayer?.client)
        if (retry) seedFailedCredential(kit, derivedContractId(deployer))
        val connected = recordConnections(kit)
        assertSame(cancelled, assertFailsWith<CancellationException> { callDeployment(kit, retry) })
        assertEquals(assertNotNull(credentialBeforeFailure), backing.get(credentialIdB64))
        val sent = stage == MarkingStage.SEND_ERROR || stage == MarkingStage.TRANSACTION_FAILED
        assertCredentialBeforeCancellation(kit, retry, if (sent) envelopeHash(rpc.submittedEnvelope()) else null)
        assertNoConnection(kit, connected)
        assertEquals(if (stage == MarkingStage.TRANSACTION_FAILED) 1 else 0, rpc.callCount("getTransaction"))
        if (relayer != null) assertEquals(1, relayer.requestBodies.size)
        rpc.assertNoUnexpectedRequests()
    }

    @Test
    fun testCreateWallet_markingReadCancellation_preservesInstance() = runTest {
        assertMarkingCancellation(false, MarkingStage.SEND_ERROR)
    }

    @Test
    fun testDeployPendingCredential_markingReadCancellation_preservesInstance() = runTest {
        assertMarkingCancellation(true, MarkingStage.SEND_ERROR)
    }

    @Test
    fun testDeployPendingCredential_buildFailureMarkingCancellation_preservesInstance() = runTest {
        assertMarkingCancellation(true, MarkingStage.BUILD_FAILURE)
    }

    @Test
    fun testCreateWallet_relayerFailureMarkingCancellation_preservesInstance() = runTest {
        assertMarkingCancellation(false, MarkingStage.RELAYER_FAILURE)
    }

    @Test
    fun testCreateWallet_transactionFailedMarkingCancellation_preservesInstance() = runTest {
        assertMarkingCancellation(false, MarkingStage.TRANSACTION_FAILED)
    }

    private suspend fun assertStorageCancelsAndThrows(retry: Boolean) {
        val backing = InMemoryStorageAdapter()
        var cancel: (() -> Unit)? = null
        val storage = object : StorageAdapter by backing {
            override suspend fun save(credential: StoredCredential) {
                cancel?.let {
                    it()
                    throw IllegalStateException("save failed after cancellation")
                }
                backing.save(credential)
            }
            override suspend fun get(credentialId: String): StoredCredential? {
                if (retry) cancel?.let {
                    it()
                    throw IllegalStateException("get failed after cancellation")
                }
                return backing.get(credentialId)
            }
        }
        val deployer = KeyPair.random()
        val kit = mockKit(buildNoRpcMockServer(), registeringProvider(), deployer, storage)
        if (retry) seedFailedCredential(kit, derivedContractId(deployer))
        val connected = recordConnections(kit)
        assertCallerCancellation { cancelCall ->
            cancel = cancelCall
            callDeployment(kit, retry)
        }
        cancel = null
        if (retry) assertFailedCredentialUnchanged(kit, connected)
        else {
            assertTrue(backing.getAll().isEmpty())
            assertNoConnection(kit, connected)
        }
    }

    @Test
    fun testCreateWallet_saveCancelsAndThrows_throwsCancellation() = runTest {
        assertStorageCancelsAndThrows(false)
    }

    @Test
    fun testDeployPendingCredential_getCancelsAndThrows_throwsCancellation() = runTest {
        assertStorageCancelsAndThrows(true)
    }

    // Encoding traverses this list, allowing cancellation after a chosen RPC reply without suspending.
    private class PolicyTraversal(policyAddress: String) {
        var nextTraversal: (() -> Unit)? = null
        val policies = mapOf(policyAddress to SCValXdr.Vec(SCVecXdr(object : AbstractList<SCValXdr>() {
            override val size: Int = 1
            override fun get(index: Int): SCValXdr {
                val action = nextTraversal
                nextTraversal = null
                action?.invoke()
                return Scv.toVoid()
            }
        })))
    }

    private enum class PolicyCancellationScenario {
        SIGNING_THROWS,
        DEFERRED_BUILD_CANCELS,
        CONFIRMATION_CANCELS
    }

    private suspend fun assertPolicyCancellation(
        retry: Boolean,
        scenario: PolicyCancellationScenario
    ) {
        val throws = scenario == PolicyCancellationScenario.SIGNING_THROWS
        val confirming = scenario == PolicyCancellationScenario.CONFIRMATION_CANCELS
        val deployer = KeyPair.random()
        val traversal = PolicyTraversal(validContractAddress)
        val cancelled = CancellationException("policy encoding cancelled")
        var cancel: () -> Unit = {}
        var traversed = false
        val rpc = MockRpc { index, method ->
            when {
                index == 0 -> RpcReply(deployerAccountJson(deployer))
                method == "simulateTransaction" -> {
                    if (!confirming) traversal.nextTraversal = {
                        traversed = true
                        if (throws) throw cancelled else cancel()
                    }
                    RpcReply(deploySimulationJson())
                }
                method == "sendTransaction" -> RpcReply(sendPendingJson(envelopeHash(submittedEnvelope())))
                method == "getTransaction" -> {
                    traversal.nextTraversal = { traversed = true; cancel() }
                    RpcReply(transactionSuccessJson(submittedEnvelope()))
                }
                else -> unexpected(index, "policy cancellation must end the deployment")
            }
        }
        val kit = OZSmartAccountKit.createWithServer(
            mockConfig(registeringProvider(), deployer).copy(acceptedPolicySets = listOf(traversal.policies)), rpc.server
        )
        if (retry) seedFailedCredential(kit, derivedContractId(deployer))
        val previous = if (confirming) seedPreviousConnection(kit) else null
        val connected = recordConnections(kit)
        if (throws) {
            assertSame(cancelled, assertFailsWith<CancellationException> {
                callDeployment(kit, retry, autoSubmit = false, policies = traversal.policies)
            })
        } else {
            assertCallerCancellation { cancelCall ->
                cancel = cancelCall
                callDeployment(kit, retry, autoSubmit = confirming, policies = traversal.policies)
            }
        }
        assertTrue(traversed, "the policy encoding hook must run")
        assertCredentialBeforeCancellation(kit, retry, if (confirming) envelopeHash(rpc.submittedEnvelope()) else null)
        if (previous != null) assertPreviousConnection(kit, previous, connected)
        else assertNoConnection(kit, connected)
        rpc.assertNoUnexpectedRequests()
    }

    @Test
    fun testCreateWallet_signingCancellation_preservesInstance() = runTest {
        assertPolicyCancellation(false, PolicyCancellationScenario.SIGNING_THROWS)
    }

    @Test
    fun testCreateWallet_cancelledDeferredBuild_throwsCancellation() = runTest {
        assertPolicyCancellation(false, PolicyCancellationScenario.DEFERRED_BUILD_CANCELS)
    }

    @Test
    fun testCreateWallet_cancelledConfirmation_preservesPreviousConnection() = runTest {
        assertPolicyCancellation(false, PolicyCancellationScenario.CONFIRMATION_CANCELS)
    }

    @Test
    fun testDeployPendingCredential_signingCancellation_preservesInstance() = runTest {
        assertPolicyCancellation(true, PolicyCancellationScenario.SIGNING_THROWS)
    }

    @Test
    fun testDeployPendingCredential_cancelledDeferredBuild_throwsCancellation() = runTest {
        assertPolicyCancellation(true, PolicyCancellationScenario.DEFERRED_BUILD_CANCELS)
    }

    @Test
    fun testDeployPendingCredential_cancelledConfirmation_preservesPreviousConnection() = runTest {
        assertPolicyCancellation(true, PolicyCancellationScenario.CONFIRMATION_CANCELS)
    }

    @Test
    fun testCreateWallet_cancelledBeforeBuildFailure_doesNotMarkFailed() = runTest {
        val policies = mutableMapOf<String, SCValXdr>()
        val rpc = MockRpc { index, _ -> unexpected(index, "invalid policies must fail before RPC") }
        val kit = mockKit(rpc.server, registeringProvider(), KeyPair.random())
        val connected = recordConnections(kit)
        assertCallerCancellation { cancel ->
            kit.events.on<SmartAccountEvent.CredentialCreated> {
                cancel()
                policies["invalid address"] = Scv.toVoid()
            }
            kit.walletOperations.createWallet(policies = policies)
        }
        assertCredentialBeforeCancellation(kit, false)
        assertNoConnection(kit, connected)
        assertTrue(rpc.calls.isEmpty())
        rpc.assertNoUnexpectedRequests()
    }

    /** Where the caller is cancelled after the kit connected: in the funding's visibility wait or in the session save. */
    private enum class LateCancellation {
        VISIBILITY,
        /** The save completes after the caller was cancelled. */
        SAVE_RETURNS,
        /** The save throws a cancellation. */
        SAVE_THROWS,
        /** The save wraps the cancellation into a write failure. */
        SAVE_WRAPS
    }

    private suspend fun assertCancellationAfterConnection(retry: Boolean, stage: LateCancellation) {
        val deployer = KeyPair.random()
        val contractId = derivedContractId(deployer)
        val backing = InMemoryStorageAdapter()
        var cancel: () -> Unit = {}
        val storage = object : StorageAdapter by backing {
            override suspend fun saveSession(session: StoredSession) {
                if (stage != LateCancellation.VISIBILITY) cancel()
                val cancelled = CancellationException("session save cancelled")
                when (stage) {
                    LateCancellation.SAVE_THROWS -> throw cancelled
                    LateCancellation.SAVE_WRAPS -> throw StorageException.writeFailed("session", cancelled)
                    else -> backing.saveSession(session)
                }
            }
        }
        val rpc = MockRpc(unconfinedDispatch = true) { index, method ->
            when {
                index == 0 -> RpcReply(deployerAccountJson(deployer))
                method == "simulateTransaction" -> RpcReply(deploySimulationJson())
                method == "sendTransaction" -> RpcReply(sendPendingJson(envelopeHash(submittedEnvelope())))
                method == "getTransaction" -> RpcReply(transactionSuccessJson(submittedEnvelope()))
                method == "getLedgerEntries" && stage == LateCancellation.VISIBILITY -> {
                    cancel()
                    RpcReply(contractInstanceEntriesResponseJson(contractId,
                        ContractExecutableXdr.WasmHash(HashXdr(ByteArray(32) { 0x7f }))))
                }
                else -> unexpected(index, "cancellation must precede funding and deletion")
            }
        }
        val kit = mockKit(rpc.server, registeringProvider(), deployer, storage)
        if (retry) seedFailedCredential(kit, contractId)
        val connected = recordConnections(kit)
        assertCallerCancellation { cancelCall ->
            cancel = cancelCall
            callDeployment(kit, retry, autoFund = true)
        }
        assertApprovedRecord(kit, contractId)
        assertTrue(kit.isConnected)
        assertEquals(contractId, kit.contractId)
        assertEquals(credentialIdB64, kit.credentialId)
        assertEquals(contractId, connected.single().contractId)
        assertEquals(credentialIdB64, connected.single().credentialId)
        if (stage == LateCancellation.VISIBILITY || stage == LateCancellation.SAVE_RETURNS) {
            val session = assertNotNull(storage.getSession())
            assertEquals(contractId, session.contractId)
            assertEquals(credentialIdB64, session.credentialId)
        } else {
            assertNull(storage.getSession())
        }
        rpc.assertNoUnexpectedRequests()
    }

    @Test
    fun testCreateWallet_cancelledVisibility_keepsNewConnection() = runTest {
        assertCancellationAfterConnection(false, LateCancellation.VISIBILITY)
    }

    @Test
    fun testCreateWallet_cancelledSessionSave_keepsCredentialAndConnection() = runTest {
        assertCancellationAfterConnection(false, LateCancellation.SAVE_RETURNS)
    }

    @Test
    fun testCreateWallet_sessionSaveThrowsCancellation_throwsWithoutFunding() = runTest {
        assertCancellationAfterConnection(false, LateCancellation.SAVE_THROWS)
    }

    @Test
    fun testCreateWallet_sessionSaveWrapsCancellation_throwsWithoutFunding() = runTest {
        assertCancellationAfterConnection(false, LateCancellation.SAVE_WRAPS)
    }

    @Test
    fun testDeployPendingCredential_cancelledVisibility_keepsNewConnection() = runTest {
        assertCancellationAfterConnection(true, LateCancellation.VISIBILITY)
    }

    @Test
    fun testDeployPendingCredential_cancelledSessionSave_keepsCredentialAndConnection() = runTest {
        assertCancellationAfterConnection(true, LateCancellation.SAVE_RETURNS)
    }

    @Test
    fun testDeployPendingCredential_sessionSaveThrowsCancellation_throwsWithoutFunding() = runTest {
        assertCancellationAfterConnection(true, LateCancellation.SAVE_THROWS)
    }

    @Test
    fun testDeployPendingCredential_sessionSaveWrapsCancellation_throwsWithoutFunding() = runTest {
        assertCancellationAfterConnection(true, LateCancellation.SAVE_WRAPS)
    }

    private suspend fun assertRejectedSend(
        reason: String,
        relayerBody: String? = null,
        rpcBody: String = sendPendingJson()
    ) {
        val deployer = KeyPair.random()
        val rpc = MockRpc { index, method ->
            when {
                index == 0 -> RpcReply(deployerAccountJson(deployer))
                method == "simulateTransaction" -> RpcReply(deploySimulationJson())
                method == "sendTransaction" -> RpcReply(rpcBody)
                else -> RpcReply(transactionNotFoundJson())
            }
        }
        val relayer = relayerBody?.let { MockRelayer(it) }
        val kit = mockKit(rpc.server, registeringProvider(), deployer, relayerClient = relayer?.client)
        val connected = recordConnections(kit)

        val exception = assertFailsWith<TransactionException.SubmissionFailed> {
            kit.walletOperations.createWallet(autoSubmit = true)
        }

        assertSubmissionFailed(exception, reason)
        val stored = assertNotNull(kit.getStorage().get(credentialIdB64))
        assertEquals(CredentialDeploymentStatus.FAILED, stored.deploymentStatus)
        assertEquals(exception.message, stored.deploymentError)
        assertEquals(0, rpc.callCount("getTransaction"))
        assertNoConnection(kit, connected)
    }

    @Test
    fun testCreateWallet_tryAgainLater_marksFailedWithoutPolling() = runTest {
        assertRejectedSend(
            "Deployment transaction failed with status: TRY_AGAIN_LATER",
            rpcBody = sendPendingJson().replace("PENDING", "TRY_AGAIN_LATER")
        )
    }

    @Test
    fun testCreateWallet_sendErrorWithResultXdr_marksFailedWithoutPolling() = runTest {
        val xdr = "AAAAAAAAAGT////7AAAAAA=="
        assertRejectedSend(
            "Deployment transaction failed with status: ERROR, error transaction result xdr: $xdr",
            rpcBody = sendErrorResultJson(xdr)
        )
    }

    @Test
    fun testCreateWallet_relayerEmptyHash_marksFailedWithoutPolling() = runTest {
        assertRejectedSend("No transaction hash returned from relayer", relayerBody = relayerSuccessJson(""))
    }

    private suspend fun assertConfirmedCreation(
        relayedFeeBump: Boolean = false,
        reportInnerHash: Boolean = false,
        rpcFeeBump: Boolean = false,
        uppercaseHash: Boolean = false,
        sendStatus: String = "PENDING",
        notFoundFirst: Boolean = false
    ) {
        val storage = InMemoryStorageAdapter()
        val deployer = KeyPair.random()
        val relayed = relayedFeeBump || uppercaseHash
        var relayerEnvelope = ""
        val relayer = if (relayed) MockRelayer { body ->
            val submitted = Json.parseToJsonElement(body).jsonObject.getValue("xdr").jsonPrimitive.content
            relayerEnvelope = if (relayedFeeBump) feeBumpEnvelope(submitted) else submitted
            val reported = envelopeHash(if (reportInnerHash) submitted else relayerEnvelope)
            relayerSuccessJson(if (uppercaseHash) reported.uppercase() else reported)
        } else null
        val contractId = derivedContractId(deployer)
        val rpc = MockRpc { index, method ->
            when {
                index == 0 -> RpcReply(deployerAccountJson(deployer))
                method == "simulateTransaction" -> RpcReply(deploySimulationJson())
                method == "sendTransaction" ->
                    RpcReply(sendPendingJson(envelopeHash(submittedEnvelope())).replace("PENDING", sendStatus))
                method == "getTransaction" -> {
                    if (notFoundFirst && callCount("getTransaction") == 1) RpcReply(transactionNotFoundJson())
                    else RpcReply(transactionSuccessJson(when {
                        relayed -> relayerEnvelope
                        rpcFeeBump -> feeBumpEnvelope(submittedEnvelope())
                        else -> submittedEnvelope()
                    }))
                }
                else -> RpcReply(contractInstanceEntriesResponseJson(contractId))
            }
        }
        val kit = mockKit(rpc.server, registeringProvider(), deployer, storage, relayer?.client)
        val connectedAtPoll = mutableListOf<Int>()
        val connectedAtEmission = mutableListOf<Boolean>()
        kit.events.on<SmartAccountEvent.WalletConnected> {
            connectedAtPoll.add(rpc.callCount("getTransaction"))
            connectedAtEmission.add(kit.isConnected)
        }

        val result = kit.walletOperations.createWallet(autoSubmit = true)

        val expectedHash = envelopeHash(
            if (relayed && !reportInnerHash) relayerEnvelope else assertNotNull(result.signedTransactionXdr)
        )
        assertEquals(if (uppercaseHash) expectedHash.uppercase() else expectedHash, result.transactionHash)
        assertEquals(listOf(if (notFoundFirst) 2 else 1), connectedAtPoll)
        assertEquals(listOf(true), connectedAtEmission)
        assertTrue(kit.isConnected)
        assertEquals(contractId, kit.contractId)
        assertEquals(credentialIdB64, kit.credentialId)
        val session = assertNotNull(storage.getSession())
        assertEquals(contractId, session.contractId)
        assertEquals(credentialIdB64, session.credentialId)
        assertEquals(if (relayed) 0 else 1, rpc.callCount("sendTransaction"))
        assertApprovedRecord(kit, contractId, result.transactionHash)
    }

    @Test
    fun testCreateWallet_notFoundThenConfirmed_connectsAfterSecondPoll() = runTest {
        assertConfirmedCreation(notFoundFirst = true)
    }

    @Test
    fun testCreateWallet_relayerFeeBumpWithOuterHash_connects() = runTest {
        assertConfirmedCreation(relayedFeeBump = true)
    }

    @Test
    fun testCreateWallet_relayerFeeBumpWithInnerHash_connects() = runTest {
        assertConfirmedCreation(relayedFeeBump = true, reportInnerHash = true)
    }

    @Test
    fun testCreateWallet_rpcConfirmationAsFeeBumpOfTheSentHash_connects() = runTest {
        assertConfirmedCreation(rpcFeeBump = true)
    }

    @Test
    fun testCreateWallet_uppercaseReportedHash_connects() = runTest {
        assertConfirmedCreation(uppercaseHash = true)
    }

    @Test
    fun testCreateWallet_duplicateSend_confirmsAndConnects() = runTest {
        assertConfirmedCreation(sendStatus = "DUPLICATE")
    }

    @Test
    fun testDeployPendingCredential_storageReadFails_doesNotConnect() = runTest {
        val rpc = MockRpc { index, _ -> unexpected(index, "a storage read failure must precede RPC") }
        val kit = mockKit(rpc.server, storage = FailingReadStorage())
        val connected = recordConnections(kit)

        val exception = assertFailsWith<StorageException.ReadFailed> {
            kit.walletOperations.deployPendingCredential(credentialIdB64)
        }

        assertEquals(8001, exception.code.code)
        assertEquals("Storage read failed for key: $credentialIdB64", exception.message)
        assertEquals("storage backend unavailable", exception.cause?.message)
        assertTrue(rpc.calls.isEmpty())
        assertNoConnection(kit, connected)
    }

    @Test
    fun testDeployPendingCredential_failedCredentialWithoutSubmission_thenConnectByCredentialId_verifiesAndConnects() = runTest {
        val deployer = KeyPair.random()
        val contractId = derivedContractId(deployer)
        val rpc = MockRpc { index, method ->
            when {
                index == 0 -> RpcReply(deployerAccountJson(deployer))
                method == "simulateTransaction" -> RpcReply(deploySimulationJson())
                else -> unexpected(index, "a build-only retry must not submit")
            }
        }
        val storage = InMemoryStorageAdapter()
        val kit = mockKit(rpc.server, deployer = deployer, storage = storage)
        assertEquals(contractId, seedPendingCredential(kit, deployer))
        kit.getStorage().update(credentialIdB64, StoredCredentialUpdate(
            deploymentStatus = CredentialDeploymentStatus.FAILED,
            deploymentError = PREVIOUS_DEPLOYMENT_ERROR
        ))
        val connectedEvents = recordConnections(kit)

        val deployment = kit.walletOperations.deployPendingCredential(credentialIdB64, autoSubmit = false)

        val envelope = assertNotNull(deployment.signedTransactionXdr)
        assertEquals(contractId, deployment.contractId)
        assertNull(deployment.transactionHash)
        assertFailedCredentialUnchanged(kit, connectedEvents)
        assertEquals(envelopeHash(envelope), storage.get(credentialIdB64)?.deploymentTransactionHash)
        assertEquals(0, rpc.callCount("sendTransaction"))
        rpc.assertNoUnexpectedRequests()

        // The app submits the envelope itself; after its confirmation a connect verifies the creation by the stored hash.
        val world = ConnectWorld()
        world.land(CreationTx(envelope, envelopeHash(envelope), contractId), listOf(passkeySigner))
        val connectKit = world.kit(mockConfig(authenticatingProvider(), deployer, storage))
        val result = connectKit.walletOperations.connectWallet(OZWalletOperations.ConnectWalletOptions(credentialId = credentialIdB64))

        assertEquals(contractId, assertIs<ConnectWalletResult.Connected>(result).contractId)
        assertEquals(
            listOf("rpc:getLedgerEntries", "rpc:getTransaction", "rpc:simulate:get_context_rule", "rpc:simulate:verify"),
            world.calls
        )
        assertApprovedRecord(connectKit, contractId)
        assertEquals(contractId, storage.getSession()?.contractId)
    }

    @Test
    fun testDeployPendingCredential_failedCredentialWithoutSubmission_keepsFailedWithoutConnection() = runTest {
        val deployer = KeyPair.random()
        val rpc = MockRpc { index, method ->
            when {
                index == 0 -> RpcReply(deployerAccountJson(deployer))
                method == "simulateTransaction" -> RpcReply(deploySimulationJson())
                else -> unexpected(index, "autoSubmit = false must stop after simulation")
            }
        }
        val kit = mockKit(rpc.server, deployer = deployer)
        val contractId = seedPendingCredential(kit, deployer)
        kit.getStorage().update(credentialIdB64, StoredCredentialUpdate(
            deploymentStatus = CredentialDeploymentStatus.FAILED,
            deploymentError = PREVIOUS_DEPLOYMENT_ERROR
        ))
        val connected = recordConnections(kit)

        val result = kit.walletOperations.deployPendingCredential(credentialIdB64, autoSubmit = false)

        assertEquals(contractId, result.contractId)
        assertNull(result.transactionHash)
        assertTrue(assertNotNull(result.signedTransactionXdr).isNotEmpty())
        val stored = assertNotNull(kit.getStorage().get(credentialIdB64))
        assertEquals(CredentialDeploymentStatus.FAILED, stored.deploymentStatus)
        assertEquals(PREVIOUS_DEPLOYMENT_ERROR, stored.deploymentError)
        assertNoConnection(kit, connected)
        rpc.assertNoUnexpectedRequests()
    }
}
