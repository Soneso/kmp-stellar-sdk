//
//  OZSignerManagerTest.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.unitTests.smartaccount.oz

import com.soneso.stellar.sdk.unitTests.smartaccount.approvedCancellationRecord
import com.soneso.stellar.sdk.unitTests.smartaccount.cancellationCredentialId
import com.soneso.stellar.sdk.unitTests.smartaccount.TEST_ACCOUNT_WASM
import com.soneso.stellar.sdk.unitTests.smartaccount.contextRuleScVal
import com.soneso.stellar.sdk.unitTests.smartaccount.createThrowingMockClient
import com.soneso.stellar.sdk.unitTests.smartaccount.passkeySignerScVal
import com.soneso.stellar.sdk.unitTests.smartaccount.rpcRequestMethod
import com.soneso.stellar.sdk.unitTests.smartaccount.yieldingStorage
import com.soneso.stellar.sdk.unitTests.smartaccount.assertCallerCancellation
import kotlin.test.assertSame
import com.soneso.stellar.sdk.unitTests.smartaccount.cancellationSigningKit
import com.soneso.stellar.sdk.unitTests.smartaccount.assertCancellationBoundaries
import com.soneso.stellar.sdk.unitTests.smartaccount.MockWebAuthnProvider
import com.soneso.stellar.sdk.unitTests.smartaccount.buildAccountEntryXdr
import com.soneso.stellar.sdk.unitTests.smartaccount.buildMinimalSorobanData
import com.soneso.stellar.sdk.unitTests.smartaccount.getTransactionSuccessResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.latestLedgerResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.ledgerEntriesResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.sendTransactionPendingResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.simulateCountResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.simulateWithAuthResponseJson
import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.InvokeHostFunctionOperation
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.StrKey
import com.soneso.stellar.sdk.Transaction
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.smartaccount.core.DelegatedSigner
import com.soneso.stellar.sdk.smartaccount.core.CredentialException
import com.soneso.stellar.sdk.smartaccount.core.SignerException
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountUtils
import com.soneso.stellar.sdk.smartaccount.core.TransactionException
import com.soneso.stellar.sdk.smartaccount.core.WalletException
import com.soneso.stellar.sdk.smartaccount.core.ExternalSigner
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountConstants
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountSigner
import com.soneso.stellar.sdk.smartaccount.core.ValidationException
import com.soneso.stellar.sdk.smartaccount.core.WebAuthnException
import com.soneso.stellar.sdk.smartaccount.oz.AllowCredential
import com.soneso.stellar.sdk.smartaccount.oz.CredentialDeploymentStatus
import com.soneso.stellar.sdk.smartaccount.oz.InMemoryStorageAdapter
import com.soneso.stellar.sdk.smartaccount.oz.OZRelayerClient
import com.soneso.stellar.sdk.smartaccount.oz.StoredCredential
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountConfig
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountKit
import com.soneso.stellar.sdk.smartaccount.oz.SelectedSigner
import com.soneso.stellar.sdk.smartaccount.oz.SmartAccountEvent
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnAuthenticationResult
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnProvider
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnRegistrationResult
import com.soneso.stellar.sdk.xdr.HostFunctionXdr
import com.soneso.stellar.sdk.xdr.Int64Xdr
import com.soneso.stellar.sdk.xdr.InvokeContractArgsXdr
import com.soneso.stellar.sdk.xdr.SCMapEntryXdr
import com.soneso.stellar.sdk.xdr.SCMapXdr
import com.soneso.stellar.sdk.xdr.SCSymbolXdr
import com.soneso.stellar.sdk.xdr.SCValTypeXdr
import com.soneso.stellar.sdk.xdr.SCValXdr
import com.soneso.stellar.sdk.xdr.SorobanAddressCredentialsXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizationEntryXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizedFunctionXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizedInvocationXdr
import com.soneso.stellar.sdk.xdr.SorobanCredentialsXdr
import com.soneso.stellar.sdk.xdr.Uint32Xdr
import com.soneso.stellar.sdk.xdr.toXdrBase64
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// ---------------------------------------------------------------------------
// Scripted RPC mock server
// ---------------------------------------------------------------------------

/**
 * Creates a [SorobanServer] that answers requests strictly in the order of [responses] and
 * fails once the script is exhausted, so a flow that issues more RPC calls than the test
 * expects fails loudly. Every request body is handed to [onRequest] with its zero-based index.
 */
private fun signerMockServer(
    responses: List<String>,
    onRequest: ((index: Int, body: String) -> Unit)? = null
): SorobanServer {
    var requestIndex = 0
    val mockEngine = MockEngine { request ->
        val index = requestIndex++
        if (onRequest != null) {
            onRequest(index, request.body.toByteArray().decodeToString())
        }
        val body = responses.getOrNull(index)
            ?: error("Unexpected RPC request at index $index; script holds ${responses.size} responses")
        respond(
            content = ByteReadChannel(body),
            status = HttpStatusCode.OK,
            headers = headersOf(HttpHeaders.ContentType, "application/json")
        )
    }
    val httpClient = HttpClient(mockEngine) {
        install(ContentNegotiation) {
            json(Json {
                ignoreUnknownKeys = true
                isLenient = true
                encodeDefaults = false
            })
        }
    }
    return SorobanServer("https://soroban-testnet.stellar.org", httpClient)
}

/**
 * Extracts the contract invocation carried by a `simulateTransaction` or `sendTransaction`
 * JSON-RPC request body.
 */
private fun signerInvocation(requestBody: String): InvokeContractArgsXdr {
    val root = Json.parseToJsonElement(requestBody).jsonObject
    val envelopeBase64 = root["params"]!!.jsonObject["transaction"]!!.jsonPrimitive.content
    val transaction = Transaction.fromEnvelopeXdr(envelopeBase64, Network.TESTNET)
    val operation = transaction.operations
        .first { it is InvokeHostFunctionOperation } as InvokeHostFunctionOperation
    return (operation.hostFunction as HostFunctionXdr.InvokeContract).value
}

/** Extracts the authorization entries carried by a `sendTransaction` request body. */
private fun signerSubmittedAuth(requestBody: String): List<SorobanAuthorizationEntryXdr> {
    val root = Json.parseToJsonElement(requestBody).jsonObject
    val envelopeBase64 = root["params"]!!.jsonObject["transaction"]!!.jsonPrimitive.content
    val transaction = Transaction.fromEnvelopeXdr(envelopeBase64, Network.TESTNET)
    val operation = transaction.operations
        .first { it is InvokeHostFunctionOperation } as InvokeHostFunctionOperation
    return operation.auth
}

/**
 * WebAuthn provider whose registration ceremony fails with an exception that carries no
 * message, mirroring a platform authenticator error surfaced without a description.
 */
private class MessagelessFailureWebAuthnProvider : WebAuthnProvider {
    override suspend fun register(
        challenge: ByteArray,
        userId: ByteArray,
        userName: String
    ): WebAuthnRegistrationResult = throw IllegalStateException()

    override suspend fun authenticate(
        challenge: ByteArray,
        allowCredentials: List<AllowCredential>?
    ): WebAuthnAuthenticationResult = throw IllegalStateException()
}

/**
 * Unit tests for the [com.soneso.stellar.sdk.smartaccount.oz.OZSignerManager] flows: adding
 * passkey, delegated and Ed25519 signers to a context rule, removing a signer by ID or by
 * value, and the end-to-end passkey registration performed by `addNewPasskeySigner`.
 *
 * The signer value objects themselves are pinned by the core signer tests; these tests pin
 * the contract invocation the manager builds and sends, the input validation that runs before
 * any network round-trip, and the routing between the single-signer and the multi-signer
 * submission pipelines.
 */
class OZSignerManagerTest {
    @Test
    fun testAddNewPasskeySigner_completedCancelledRegistration_savesPendingBeforeStopping() = runTest {
        var cancel: () -> Unit = {}
        val backing = InMemoryStorageAdapter()
        // The connected passkey's ID is the provider's default, so the registration returns another one.
        val delegate = registeringProvider()
        val provider = object : WebAuthnProvider by delegate {
            override suspend fun register(challenge: ByteArray, userId: ByteArray, userName: String): WebAuthnRegistrationResult {
                val result = delegate.register(challenge, userId, userName)
                cancel()
                return result
            }
        }
        backing.save(approvedCancellationRecord)
        var requests = 0
        val kit = cancellationSigningKit(yieldingStorage(backing), provider) { requests++ }
        assertCallerCancellation { cancelCall -> cancel = cancelCall; kit.signerManager.addNewPasskeySigner(0u, "new passkey") }
        assertEquals(CredentialDeploymentStatus.PENDING, assertNotNull(backing.get(newCredential)).deploymentStatus)
        assertEquals(1, requests, "Only the rule read before the prompt")
        kit.close()
    }


    @Test
    fun testPasskeyProviderException_preservesWebAuthnException() = runTest {
        for (typed in listOf(false, true)) {
            val failure = if (typed) WebAuthnException.cancelled() else IllegalStateException("provider failed")
            val provider = object : WebAuthnProvider by MockWebAuthnProvider() {
                override suspend fun register(challenge: ByteArray, userId: ByteArray, userName: String): WebAuthnRegistrationResult = throw failure
            }
            val kit = cancellationSigningKit(InMemoryStorageAdapter().also { it.save(approvedCancellationRecord) }, provider) {}
            if (typed) {
                val caught = assertFailsWith<WebAuthnException.Cancelled> { kit.signerManager.addNewPasskeySigner(0u, "new passkey") }
                assertSame(failure, caught)
                assertEquals(4004, caught.code.code)
            } else {
                // Guard: an ordinary provider exception keeps its wrapper and cause.
                assertSame(failure, assertFailsWith<WebAuthnException.RegistrationFailed> { kit.signerManager.addNewPasskeySigner(0u, "new passkey") }.cause)
            }
            kit.close()
        }
    }


    @Test
    fun testCallerCancellationOnEntry_precedesValidation() = runTest {
        // Disconnected fixture or invalid input: only the entry check can win.
        assertCancellationBoundaries(
            "addPasskey entry" to { f -> f.kit.signerManager.addPasskey(0u, f.publicKey, f.credentialId) },
            "addDelegated entry" to { f -> f.kit.signerManager.addDelegated(0u, f.account) },
            "addEd25519 entry" to { f -> f.kit.signerManager.addEd25519(0u, f.contract, ByteArray(32)) },
            "removeSignerById entry" to { f -> f.kit.signerManager.removeSigner(0u, 1u) },
            onEntryOnly = true
        )
    }

    @Test
    fun testCallerCancellationBoundaries() = runTest {
        // Guards: valid connected calls also encounter inner cancellation boundaries.
        assertCancellationBoundaries(
            "addNewPasskeySigner" to { f -> f.kit.signerManager.addNewPasskeySigner(0u, "user") },
            "addPasskey" to { f -> f.kit.signerManager.addPasskey(0u, f.publicKey, f.credentialId) },
            "addDelegated" to { f -> f.kit.signerManager.addDelegated(0u, f.account) },
            "addEd25519" to { f -> f.kit.signerManager.addEd25519(0u, f.contract, ByteArray(32)) },
            "removeSignerById" to { f -> f.kit.signerManager.removeSigner(0u, 1u) },
            // Delegating guard: cancellation is also enforced by the called operation.
            "removeSigner" to { f -> f.kit.signerManager.removeSigner(0u, DelegatedSigner(f.account)) }
        )
    }

    // ========================================================================
    // Fixtures
    // ========================================================================

    /** The connected smart account contract. */
    private val smartAccount = StrKey.encodeContract(ByteArray(32) { (it + 61).toByte() })

    /** A verifier distinct from the configured WebAuthn verifier ([VERIFIER_A]). */
    private val ed25519Verifier = VERIFIER_B

    private val delegatedAddress = "GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ"

    private val signerOnRule = DelegatedSigner(StrKey.encodeContract(ByteArray(32) { (it + 71).toByte() }))
    private val otherSigner = DelegatedSigner(StrKey.encodeContract(ByteArray(32) { (it + 72).toByte() }))

    private val txHash = "c3942a4c83fbc8d5e8e4a7e2f6e2c715a4f3e2d1c0b9a8f7e6d5c4b3a2f1e0d9"

    private fun buildConfig(
        deployer: KeyPair,
        webauthnProvider: WebAuthnProvider? = null,
        storage: InMemoryStorageAdapter? = null
    ): OZSmartAccountConfig = OZSmartAccountConfig(
        rpcUrl = "https://soroban-testnet.stellar.org",
        networkPassphrase = Network.TESTNET.networkPassphrase,
        accountWasmHash = "1b5f4534a76322da2ad7c745f6900857a6802b0ca79850c35a03561df997785a",
        webauthnVerifierAddress = VERIFIER_A,
        deployerKeypair = deployer,
        webauthnProvider = webauthnProvider,
        storage = storage ?: InMemoryStorageAdapter()
    )

    /**
     * Builds an auth entry whose credentials name [address] and whose root invocation targets
     * [targetContract].
     */
    private fun authEntryFor(
        address: String,
        targetContract: String = VERIFIER_A
    ): SorobanAuthorizationEntryXdr = SorobanAuthorizationEntryXdr(
        credentials = SorobanCredentialsXdr.Address(
            SorobanAddressCredentialsXdr(
                address = Address(address).toSCAddress(),
                nonce = Int64Xdr(9911L),
                signatureExpirationLedger = Uint32Xdr(0u),
                signature = SCValXdr.Void(SCValTypeXdr.SCV_VOID)
            )
        ),
        rootInvocation = SorobanAuthorizedInvocationXdr(
            function = SorobanAuthorizedFunctionXdr.ContractFn(
                InvokeContractArgsXdr(
                    contractAddress = Address(targetContract).toSCAddress(),
                    functionName = SCSymbolXdr("noop"),
                    args = emptyList()
                )
            ),
            subInvocations = emptyList()
        )
    )

    /** A source-account (Void) entry: it allows a round trip without authorization signing. */
    private fun sourceAccountEntry(): SorobanAuthorizationEntryXdr =
        authEntryFor(VERIFIER_A).copy(credentials = SorobanCredentialsXdr.Void)

    /**
     * The seven scripted responses of a single-signer RPC submit round-trip: simulation, latest
     * ledger, the `get_context_rules_count` query (zero rules), deployer lookup, re-simulation,
     * submission, and one confirmation poll.
     */
    private fun submitResponses(
        accountXdr: String,
        authEntryXdr: String,
        sorobanDataXdr: String
    ): List<String> = listOf(
        simulateWithAuthResponseJson(authEntryXdr, sorobanDataXdr),
        latestLedgerResponseJson(),
        simulateCountResponseJson(SCValXdr.U32(Uint32Xdr(0u)).toXdrBase64(), sorobanDataXdr),
        ledgerEntriesResponseJson(accountXdr),
        simulateWithAuthResponseJson(authEntryXdr, sorobanDataXdr),
        sendTransactionPendingResponseJson(txHash),
        getTransactionSuccessResponseJson(txHash)
    )

    /** Builds a context rule Map ScVal in the on-chain field layout. */
    private fun contextRuleScVal(
        id: UInt,
        name: String,
        signers: List<SmartAccountSigner>,
        signerIds: List<UInt>
    ): SCValXdr {
        val entries = listOf(
            "context_type" to Scv.toVec(listOf(Scv.toSymbol("Default"))),
            "id" to Scv.toUint32(id),
            "name" to Scv.toString(name),
            "policies" to Scv.toVec(emptyList()),
            "policy_ids" to Scv.toVec(emptyList()),
            "signer_ids" to Scv.toVec(signerIds.map { Scv.toUint32(it) }),
            "signers" to Scv.toVec(signers.map { it.toScVal() }),
            "valid_until" to Scv.toVoid()
        ).map { (key, value) -> SCMapEntryXdr(key = Scv.toSymbol(key), `val` = value) }
        return SCValXdr.Map(SCMapXdr(entries))
    }

    /** Decodes an on-chain signer Vec into its discriminant, address and key data. */
    private fun decodeSigner(scVal: SCValXdr): Triple<String, String, ByteArray?> {
        val vec = Scv.fromVec(scVal)
        val discriminant = Scv.fromSymbol(vec[0])
        val address = Address.fromSCVal(vec[1]).toString()
        val keyData = if (vec.size > 2) Scv.fromBytes(vec[2]) else null
        return Triple(discriminant, address, keyData)
    }

    private suspend fun connectedKit(
        deployer: KeyPair,
        server: SorobanServer,
        webauthnProvider: WebAuthnProvider? = null,
        storage: InMemoryStorageAdapter? = null
    ): OZSmartAccountKit {
        val kit = OZSmartAccountKit.createWithServer(
            buildConfig(deployer, webauthnProvider, storage),
            server
        )
        kit.setConnectedState("test-credential-id", smartAccount)
        return kit
    }

    // ========================================================================
    // addPasskey
    // ========================================================================

    @Test
    fun testAddPasskey_submitsAddSignerWithWebAuthnSigner() = runTest {
        val deployer = KeyPair.random()
        val accountXdr = buildAccountEntryXdr(deployer).toXdrBase64()
        val sorobanDataXdr = buildMinimalSorobanData().toXdrBase64()
        val authEntryXdr = sourceAccountEntry().toXdrBase64()

        var simulateBody: String? = null
        var requestCount = 0
        val server = signerMockServer(
            submitResponses(accountXdr, authEntryXdr, sorobanDataXdr)
        ) { index, body ->
            requestCount = index + 1
            if (index == 0) simulateBody = body
        }

        val kit = connectedKit(deployer, server)

        val publicKey = MockWebAuthnProvider.testPublicKey(seed = 3)
        val credentialId = MockWebAuthnProvider.testCredentialId(seed = 3)

        val result = kit.signerManager.addPasskey(
            contextRuleId = 2u,
            publicKey = publicKey,
            credentialId = credentialId
        )

        assertTrue(result.success, "Round-trip must succeed; error=${result.error}")
        assertEquals(txHash, result.hash)
        assertEquals(1001u, result.ledger, "Ledger must come from the confirmation poll")
        assertEquals(7, requestCount, "The round-trip must issue exactly seven RPC calls")

        val invocation = signerInvocation(assertNotNull(simulateBody))
        assertEquals("add_signer", invocation.functionName.value)
        assertEquals(
            smartAccount,
            Address.fromSCAddress(invocation.contractAddress).toString(),
            "The invocation must target the connected smart account"
        )
        assertEquals(2, invocation.args.size, "add_signer takes two arguments")
        assertEquals(2u, Scv.fromUint32(invocation.args[0]))

        val (discriminant, verifier, keyData) = decodeSigner(invocation.args[1])
        assertEquals("External", discriminant, "A passkey is added as an external signer")
        assertEquals(VERIFIER_A, verifier, "The configured WebAuthn verifier must be used")
        assertTrue(
            publicKey.plus(credentialId).contentEquals(keyData),
            "The key data must be the public key followed by the credential ID"
        )
    }

    @Test
    fun testAddPasskey_publicKeyWithoutUncompressedPrefix_throwsBeforeAnyRpcCall() = runTest {
        val kit = connectedKit(KeyPair.random(), signerMockServer(emptyList()))

        // Correct length, but a compressed-point prefix the WebAuthn verifier cannot consume.
        val publicKey = ByteArray(SmartAccountConstants.SECP256R1_PUBLIC_KEY_SIZE) { 0x11 }
        publicKey[0] = 0x03

        val exception = assertFailsWith<ValidationException.InvalidInput> {
            kit.signerManager.addPasskey(
                contextRuleId = 0u,
                publicKey = publicKey,
                credentialId = ByteArray(16) { 0x01 }
            )
        }
        assertTrue(
            exception.message.contains("0x03"),
            "The exception must report the rejected prefix; got: ${exception.message}"
        )
    }

    @Test
    fun testAddPasskey_emptyCredentialId_throwsBeforeAnyRpcCall() = runTest {
        val kit = connectedKit(KeyPair.random(), signerMockServer(emptyList()))

        val exception = assertFailsWith<ValidationException.InvalidInput> {
            kit.signerManager.addPasskey(
                contextRuleId = 0u,
                publicKey = MockWebAuthnProvider.testPublicKey(),
                credentialId = ByteArray(0)
            )
        }
        assertTrue(
            exception.message.contains("Credential ID cannot be empty"),
            "The exception must name the empty credential ID; got: ${exception.message}"
        )
    }

    // ========================================================================
    // addDelegated
    // ========================================================================

    @Test
    fun testAddDelegated_submitsAddSignerWithDelegatedSigner() = runTest {
        val deployer = KeyPair.random()
        val accountXdr = buildAccountEntryXdr(deployer).toXdrBase64()
        val sorobanDataXdr = buildMinimalSorobanData().toXdrBase64()
        val authEntryXdr = sourceAccountEntry().toXdrBase64()

        var simulateBody: String? = null
        val server = signerMockServer(
            submitResponses(accountXdr, authEntryXdr, sorobanDataXdr)
        ) { index, body -> if (index == 0) simulateBody = body }

        val kit = connectedKit(deployer, server)

        val result = kit.signerManager.addDelegated(contextRuleId = 1u, address = delegatedAddress)

        assertTrue(result.success, "Round-trip must succeed; error=${result.error}")
        assertEquals(txHash, result.hash)

        val invocation = signerInvocation(assertNotNull(simulateBody))
        assertEquals("add_signer", invocation.functionName.value)
        // ABI: add_signer(context_rule_id: u32, signer: Signer)
        assertEquals(2, invocation.args.size, "add_signer takes two arguments")
        assertEquals(SCValTypeXdr.SCV_U32, invocation.args[0].discriminant, "arg 0 is the context rule id")
        assertEquals(1u, Scv.fromUint32(invocation.args[0]))
        assertEquals(SCValTypeXdr.SCV_VEC, invocation.args[1].discriminant, "arg 1 is the encoded signer")

        val (discriminant, address, keyData) = decodeSigner(invocation.args[1])
        assertEquals("Delegated", discriminant)
        assertEquals(delegatedAddress, address)
        assertEquals(null, keyData, "A delegated signer carries no key data")
    }

    @Test
    fun testAddDelegated_selectedSigners_routesToMultiSignerSubmission() = runTest {
        val deployer = KeyPair.random()
        val walletKeypair = KeyPair.random()
        val accountXdr = buildAccountEntryXdr(deployer).toXdrBase64()
        val sorobanDataXdr = buildMinimalSorobanData().toXdrBase64()

        val walletAddress = walletKeypair.getAccountId()
        val authEntryXdr = authEntryFor(walletAddress, targetContract = smartAccount).toXdrBase64()

        var simulateBody: String? = null
        var sendBody: String? = null
        val server = signerMockServer(
            submitResponses(accountXdr, authEntryXdr, sorobanDataXdr)
        ) { index, body ->
            if (index == 0) simulateBody = body
            if (index == 5) sendBody = body
        }

        val kit = OZSmartAccountKit.createWithServer(buildConfig(deployer), server)
        kit.externalSigners.addFromSecret(walletKeypair.getSecretSeed()!!.concatToString())
        kit.setConnectedState("test-credential-id", smartAccount)

        val result = kit.signerManager.addDelegated(
            contextRuleId = 0u,
            address = delegatedAddress,
            selectedSigners = listOf(SelectedSigner.Wallet(walletAddress))
        )

        assertTrue(result.success, "Multi-signer round-trip must succeed; error=${result.error}")
        assertEquals("add_signer", signerInvocation(assertNotNull(simulateBody)).functionName.value)

        // The multi-signer pipeline stamps an expiration and writes the wallet signature onto
        // the entry; the single-signer pipeline refuses this entry for another address.
        val submitted = signerSubmittedAuth(assertNotNull(sendBody))
        assertEquals(1, submitted.size)
        val credentials = (submitted[0].credentials as SorobanCredentialsXdr.Address).value
        assertTrue(
            credentials.signatureExpirationLedger.value > 0u,
            "The submitted entry must carry a stamped expiration"
        )
        assertTrue(
            credentials.signature !is SCValXdr.Void,
            "The submitted entry must carry the wallet signature"
        )
    }

    // ========================================================================
    // addEd25519
    // ========================================================================

    @Test
    fun testAddEd25519_submitsAddSignerWithSuppliedVerifier() = runTest {
        val deployer = KeyPair.random()
        val accountXdr = buildAccountEntryXdr(deployer).toXdrBase64()
        val sorobanDataXdr = buildMinimalSorobanData().toXdrBase64()
        val authEntryXdr = sourceAccountEntry().toXdrBase64()

        var simulateBody: String? = null
        val server = signerMockServer(
            submitResponses(accountXdr, authEntryXdr, sorobanDataXdr)
        ) { index, body -> if (index == 0) simulateBody = body }

        val kit = connectedKit(deployer, server)

        val publicKey = KeyPair.random().getPublicKey()

        val result = kit.signerManager.addEd25519(
            contextRuleId = 5u,
            verifierAddress = ed25519Verifier,
            publicKey = publicKey
        )

        assertTrue(result.success, "Round-trip must succeed; error=${result.error}")

        val invocation = signerInvocation(assertNotNull(simulateBody))
        assertEquals("add_signer", invocation.functionName.value)
        assertEquals(5u, Scv.fromUint32(invocation.args[0]))

        val (discriminant, verifier, keyData) = decodeSigner(invocation.args[1])
        assertEquals("External", discriminant)
        assertEquals(
            ed25519Verifier,
            verifier,
            "The Ed25519 verifier must come from the argument, not from the WebAuthn config"
        )
        assertTrue(
            publicKey.contentEquals(keyData),
            "The key data must be the bare 32-byte Ed25519 public key"
        )
    }

    // ========================================================================
    // removeSigner by ID
    // ========================================================================

    @Test
    fun testRemoveSignerById_submitsRemoveSignerInvocation() = runTest {
        val deployer = KeyPair.random()
        val accountXdr = buildAccountEntryXdr(deployer).toXdrBase64()
        val sorobanDataXdr = buildMinimalSorobanData().toXdrBase64()
        val authEntryXdr = sourceAccountEntry().toXdrBase64()

        var simulateBody: String? = null
        var requestCount = 0
        val server = signerMockServer(
            submitResponses(accountXdr, authEntryXdr, sorobanDataXdr)
        ) { index, body ->
            requestCount = index + 1
            if (index == 0) simulateBody = body
        }

        val kit = connectedKit(deployer, server)

        val result = kit.signerManager.removeSigner(contextRuleId = 3u, signerId = 8u)

        assertTrue(result.success, "Round-trip must succeed; error=${result.error}")
        assertEquals(txHash, result.hash)
        assertEquals(7, requestCount, "The round-trip must issue exactly seven RPC calls")

        val invocation = signerInvocation(assertNotNull(simulateBody))
        assertEquals("remove_signer", invocation.functionName.value)
        assertEquals(
            smartAccount,
            Address.fromSCAddress(invocation.contractAddress).toString(),
            "The invocation must target the connected smart account"
        )
        // ABI: remove_signer(context_rule_id: u32, signer_id: u32) - the signer is named by
        // its id, not by an encoded Signer value
        assertEquals(2, invocation.args.size, "remove_signer takes two arguments")
        assertEquals(SCValTypeXdr.SCV_U32, invocation.args[0].discriminant, "arg 0 is the context rule id")
        assertEquals(3u, Scv.fromUint32(invocation.args[0]))
        assertEquals(SCValTypeXdr.SCV_U32, invocation.args[1].discriminant, "arg 1 is the signer id")
        assertEquals(8u, Scv.fromUint32(invocation.args[1]))
    }

    @Test
    fun testRemoveSignerById_selectedSigners_routesToMultiSignerSubmission() = runTest {
        val deployer = KeyPair.random()
        val walletKeypair = KeyPair.random()
        val accountXdr = buildAccountEntryXdr(deployer).toXdrBase64()
        val sorobanDataXdr = buildMinimalSorobanData().toXdrBase64()

        val walletAddress = walletKeypair.getAccountId()
        val authEntryXdr = authEntryFor(walletAddress, targetContract = smartAccount).toXdrBase64()

        var simulateBody: String? = null
        var sendBody: String? = null
        val server = signerMockServer(
            submitResponses(accountXdr, authEntryXdr, sorobanDataXdr)
        ) { index, body ->
            if (index == 0) simulateBody = body
            if (index == 5) sendBody = body
        }

        val kit = OZSmartAccountKit.createWithServer(buildConfig(deployer), server)
        kit.externalSigners.addFromSecret(walletKeypair.getSecretSeed()!!.concatToString())
        kit.setConnectedState("test-credential-id", smartAccount)

        val result = kit.signerManager.removeSigner(
            contextRuleId = 0u,
            signerId = 2u,
            selectedSigners = listOf(SelectedSigner.Wallet(walletAddress))
        )

        assertTrue(result.success, "Multi-signer round-trip must succeed; error=${result.error}")
        assertEquals("remove_signer", signerInvocation(assertNotNull(simulateBody)).functionName.value)

        val submitted = signerSubmittedAuth(assertNotNull(sendBody))
        assertEquals(1, submitted.size)
        val credentials = (submitted[0].credentials as SorobanCredentialsXdr.Address).value
        assertTrue(
            credentials.signatureExpirationLedger.value > 0u,
            "The submitted entry must carry a stamped expiration"
        )
        assertTrue(
            credentials.signature !is SCValXdr.Void,
            "The submitted entry must carry the wallet signature"
        )
    }

    // ========================================================================
    // removeSigner by signer value
    // ========================================================================

    @Test
    fun testRemoveSignerBySigner_resolvesSignerIdFromContextRule() = runTest {
        val deployer = KeyPair.random()
        val accountXdr = buildAccountEntryXdr(deployer).toXdrBase64()
        val sorobanDataXdr = buildMinimalSorobanData().toXdrBase64()
        val authEntryXdr = sourceAccountEntry().toXdrBase64()
        val rule = contextRuleScVal(
            id = 4u,
            name = "Recovery",
            signers = listOf(otherSigner, signerOnRule),
            signerIds = listOf(1u, 12u)
        )

        var ruleQueryBody: String? = null
        var simulateBody: String? = null
        val server = signerMockServer(
            listOf(
                simulateCountResponseJson(rule.toXdrBase64(), sorobanDataXdr)
            ) + submitResponses(accountXdr, authEntryXdr, sorobanDataXdr)
        ) { index, body ->
            if (index == 0) ruleQueryBody = body
            if (index == 1) simulateBody = body
        }

        val kit = connectedKit(deployer, server)

        val result = kit.signerManager.removeSigner(contextRuleId = 4u, signer = signerOnRule)

        assertTrue(result.success, "Round-trip must succeed; error=${result.error}")

        val ruleQuery = signerInvocation(assertNotNull(ruleQueryBody))
        assertEquals("get_context_rule", ruleQuery.functionName.value)
        assertEquals(4u, Scv.fromUint32(ruleQuery.args[0]), "The rule holding the signer must be fetched")

        val invocation = signerInvocation(assertNotNull(simulateBody))
        assertEquals("remove_signer", invocation.functionName.value)
        assertEquals(4u, Scv.fromUint32(invocation.args[0]))
        assertEquals(
            12u,
            Scv.fromUint32(invocation.args[1]),
            "The signer ID must be the one aligned with the matched signer"
        )
    }

    @Test
    fun testRemoveSignerBySigner_matchesExternalSignerByVerifierAndKeyData() = runTest {
        val deployer = KeyPair.random()
        val accountXdr = buildAccountEntryXdr(deployer).toXdrBase64()
        val sorobanDataXdr = buildMinimalSorobanData().toXdrBase64()
        val authEntryXdr = sourceAccountEntry().toXdrBase64()

        val passkeySigner = ExternalSigner.webAuthn(
            verifierAddress = VERIFIER_A,
            publicKey = MockWebAuthnProvider.testPublicKey(seed = 5),
            credentialId = MockWebAuthnProvider.testCredentialId(seed = 5)
        )
        val rule = contextRuleScVal(
            id = 0u,
            name = "Default",
            signers = listOf(signerOnRule, passkeySigner),
            signerIds = listOf(0u, 7u)
        )

        var simulateBody: String? = null
        val server = signerMockServer(
            listOf(
                simulateCountResponseJson(rule.toXdrBase64(), sorobanDataXdr)
            ) + submitResponses(accountXdr, authEntryXdr, sorobanDataXdr)
        ) { index, body -> if (index == 1) simulateBody = body }

        val kit = connectedKit(deployer, server)

        // A structurally identical signer instance must resolve to the on-chain entry.
        val equivalent = ExternalSigner(
            verifierAddress = VERIFIER_A,
            keyData = passkeySigner.keyData.copyOf()
        )
        val result = kit.signerManager.removeSigner(contextRuleId = 0u, signer = equivalent)

        assertTrue(result.success, "Round-trip must succeed; error=${result.error}")

        val invocation = signerInvocation(assertNotNull(simulateBody))
        assertEquals("remove_signer", invocation.functionName.value)
        assertEquals(7u, Scv.fromUint32(invocation.args[1]))
    }

    @Test
    fun testRemoveSignerBySigner_signerNotOnContextRule_throwsValidationException() = runTest {
        val deployer = KeyPair.random()
        val sorobanDataXdr = buildMinimalSorobanData().toXdrBase64()
        val rule = contextRuleScVal(
            id = 6u,
            name = "Default",
            signers = listOf(otherSigner),
            signerIds = listOf(0u)
        )

        val server = signerMockServer(
            listOf(
                simulateCountResponseJson(rule.toXdrBase64(), sorobanDataXdr)
            )
        )

        val kit = connectedKit(deployer, server)

        val exception = assertFailsWith<ValidationException.InvalidInput> {
            kit.signerManager.removeSigner(contextRuleId = 6u, signer = signerOnRule)
        }
        assertTrue(
            exception.message.contains("Signer not found on context rule 6"),
            "The exception must name the context rule that was searched; got: ${exception.message}"
        )
    }

    @Test
    fun testRemoveSignerBySigner_signerIdsShorterThanSigners_throwsValidationException() = runTest {
        val deployer = KeyPair.random()
        val sorobanDataXdr = buildMinimalSorobanData().toXdrBase64()
        // A rule whose signer_ids vector does not cover every signer: the match resolves to
        // index 1, for which no ID exists.
        val rule = contextRuleScVal(
            id = 2u,
            name = "Default",
            signers = listOf(otherSigner, signerOnRule),
            signerIds = listOf(0u)
        )

        val server = signerMockServer(
            listOf(
                simulateCountResponseJson(rule.toXdrBase64(), sorobanDataXdr)
            )
        )

        val kit = connectedKit(deployer, server)

        val exception = assertFailsWith<ValidationException.InvalidInput> {
            kit.signerManager.removeSigner(contextRuleId = 2u, signer = signerOnRule)
        }
        assertTrue(
            exception.message.contains("index 1") && exception.message.contains("only 1 entries"),
            "The exception must report the misaligned index and ID count; got: ${exception.message}"
        )
    }

    // ========================================================================
    // addNewPasskeySigner
    // ========================================================================

    private val connectedCredentialBytes = ByteArray(16) { (it + 40).toByte() }
    private val connectedCredential = Util.base64urlEncode(connectedCredentialBytes)
    private val connectedKey = MockWebAuthnProvider.testPublicKey(seed = 2)
    private val newCredentialBytes = MockWebAuthnProvider.testCredentialId(seed = 9)
    private val newCredential = Util.base64urlEncode(newCredentialBytes)
    private val newKey = MockWebAuthnProvider.testPublicKey(seed = 9)
    private val newSigner get() = passkeySignerScVal(newKey, newCredentialBytes, VERIFIER_A)

    private fun approvedConnectedRecord(contractId: String = smartAccount) = StoredCredential(
        credentialId = connectedCredential, publicKey = connectedKey, contractId = contractId,
        deploymentStatus = CredentialDeploymentStatus.DEPLOYED, birthWasmHash = TEST_ACCOUNT_WASM, nickname = "phone"
    )

    private fun registeringProvider(publicKey: ByteArray = newKey): MockWebAuthnProvider = MockWebAuthnProvider().apply {
        registrationResult = WebAuthnRegistrationResult(
            credentialId = newCredentialBytes,
            publicKey = publicKey,
            attestationObject = ByteArray(0),
            transports = listOf("internal"),
            deviceType = "multiDevice",
            backedUp = true
        )
    }

    /**
     * The RPC of [smartAccount] for adding and confirming passkeys, answering by request:
     * `get_context_rule` from [rules] (from [rulesAfterSend] once a transaction was sent),
     * `get_context_rules_count` with [ruleCount], `add_signer` with a source-account entry, the
     * deployer account, `sendTransaction` with [sendStatus] (`FAIL` answers HTTP 500), and
     * `getTransaction` with [transactionStatus] (`NOT_FOUND`, or `FAIL` for HTTP 500). Every request
     * is recorded in [calls].
     */
    private inner class PasskeyChain(deployer: KeyPair) {
        val rules = mutableMapOf<UInt, Any>()
        val rulesAfterSend = mutableMapOf<UInt, Any>()
        var ruleCount: UInt? = null
        var addSignerAnswer: Any? = null
        var sendStatus = "PENDING"
        var transactionStatus = "SUCCESS"
        var verifyAnswer: Any = Scv.toBoolean(true)
        var sent = false
        val calls = mutableListOf<String>()
        val verifyKeyData = mutableListOf<ByteArray>()
        var onSend: suspend () -> Unit = {}
        var onPoll: suspend () -> Unit = {}

        private val sorobanData = buildMinimalSorobanData().toXdrBase64()
        private val accountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())

        val server = SorobanServer("https://soroban-testnet.stellar.org", HttpClient(MockEngine { request ->
            val body = request.body.toByteArray().decodeToString()
            val method = rpcRequestMethod(body)
            val answer: String = when (method) {
                "simulateTransaction" -> simulate(body)
                "getLatestLedger" -> { calls.add(method); latestLedgerResponseJson() }
                "getLedgerEntries" -> { calls.add(method); accountJson }
                "sendTransaction" -> {
                    calls.add(method)
                    onSend()
                    sent = true
                    if (sendStatus == "FAIL") {
                        return@MockEngine respond(ByteReadChannel("unavailable"), HttpStatusCode.InternalServerError)
                    }
                    """{"jsonrpc":"2.0","id":"t","result":{"status":"$sendStatus","hash":"$txHash","latestLedger":1001,""" +
                        """"latestLedgerCloseTime":1700000000${if (sendStatus == "ERROR") ""","errorResultXdr":"AAAA"""" else ""}}}"""
                }
                "getTransaction" -> {
                    calls.add(method)
                    onPoll()
                    when (transactionStatus) {
                        "SUCCESS" -> getTransactionSuccessResponseJson(txHash)
                        "FAIL" -> return@MockEngine respond(ByteReadChannel("unavailable"), HttpStatusCode.InternalServerError)
                        "NOT_FOUND" -> """{"jsonrpc":"2.0","id":"t","result":{"status":"NOT_FOUND","latestLedger":1002,""" +
                            """"latestLedgerCloseTime":1700000010,"oldestLedger":900,"oldestLedgerCloseTime":1699990000}}"""
                        else -> """{"jsonrpc":"2.0","id":"t","result":{"status":"FAILED","latestLedger":1002,"latestLedgerCloseTime":1700000010,""" +
                            """"oldestLedger":900,"oldestLedgerCloseTime":1699990000,"ledger":1001,"createdAt":1700000000,"resultXdr":"AAAB"}}"""
                    }
                }
                else -> error("unexpected RPC method $method")
            }
            respond(ByteReadChannel(answer), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true; isLenient = true }) }
        })

        private fun simulate(body: String): String {
            val operation = Transaction.fromEnvelopeXdr(
                Json.parseToJsonElement(body).jsonObject["params"]!!.jsonObject["transaction"]!!.jsonPrimitive.content, Network.TESTNET
            ).operations.single() as InvokeHostFunctionOperation
            val invoke = (operation.hostFunction as HostFunctionXdr.InvokeContract).value
            val function = invoke.functionName.value
            calls.add("simulate:$function")
            val answer = when (function) {
                "get_context_rule" -> (if (sent) rulesAfterSend else rules)[Scv.fromUint32(invoke.args.single())]
                    ?: "HostError: Error(Contract, #3000)"
                "get_context_rules_count" -> Scv.toUint32(checkNotNull(ruleCount) { "no rule count scripted" })
                "verify" -> { verifyKeyData.add(Scv.fromBytes(invoke.args[1])); verifyAnswer }
                else -> return addSignerAnswer as? String ?: simulateWithAuthResponseJson(sourceAccountEntry().toXdrBase64(), sorobanData)
            }
            return when (answer) {
                is SCValXdr -> """{"jsonrpc":"2.0","id":"t","result":{"transactionData":"$sorobanData","minResourceFee":"100",""" +
                    """"results":[{"auth":[],"xdr":"${answer.toXdrBase64()}"}],"latestLedger":1000}}"""
                else -> """{"jsonrpc":"2.0","id":"t","result":{"error":"$answer","latestLedger":1000}}"""
            }
        }
    }

    /** A kit over [chain] connected to [smartAccount] with [connectedCredential] and [storage]. */
    private suspend fun passkeyKit(
        chain: PasskeyChain,
        deployer: KeyPair,
        provider: WebAuthnProvider,
        storage: InMemoryStorageAdapter,
        relayer: OZRelayerClient? = null,
        connectedCredentialId: String? = connectedCredential
    ): OZSmartAccountKit {
        val kit = OZSmartAccountKit.createWithServer(buildConfig(deployer, provider, storage), chain.server, relayerClient = relayer)
        kit.setConnectedState(connectedCredentialId, smartAccount)
        return kit
    }

    /** A chain, storage with the approved connected record and a kit, with rule 1 holding the connected passkey. */
    private suspend fun additionFixture(
        provider: WebAuthnProvider = registeringProvider(),
        relayer: OZRelayerClient? = null
    ): Triple<PasskeyChain, InMemoryStorageAdapter, OZSmartAccountKit> {
        val deployer = KeyPair.random()
        val chain = PasskeyChain(deployer)
        chain.ruleCount = 0u
        chain.rules[1u] = contextRuleScVal(listOf(passkeySignerScVal(connectedKey, connectedCredentialBytes, VERIFIER_A)), id = 1u)
        val storage = InMemoryStorageAdapter()
        storage.save(approvedConnectedRecord())
        return Triple(chain, storage, passkeyKit(chain, deployer, provider, storage, relayer))
    }

    private fun ruleWithNewSigner() =
        contextRuleScVal(listOf(passkeySignerScVal(connectedKey, connectedCredentialBytes, VERIFIER_A), newSigner), id = 1u)

    @Test
    fun testAddNewPasskeySigner_signerFoundAfterTheTransaction_approvesTheRecord() = runTest {
        val provider = registeringProvider()
        val (chain, storage, kit) = additionFixture(provider)
        chain.rulesAfterSend[1u] = ruleWithNewSigner()
        // The record is the addition marker before the transaction leaves the device.
        chain.onSend = {
            val marker = assertNotNull(storage.get(newCredential))
            assertEquals(CredentialDeploymentStatus.PENDING, marker.deploymentStatus)
            assertEquals(1u, marker.contextRuleId)
            assertEquals(TEST_ACCOUNT_WASM, marker.birthWasmHash)
            // The hash of the envelope the device built is stored before the envelope leaves.
            assertNotNull(marker.deploymentTransactionHash)
        }
        // The hash is stored before the poll.
        chain.onPoll = { assertEquals(txHash, storage.get(newCredential)?.deploymentTransactionHash) }
        val createdEvents = mutableListOf<SmartAccountEvent.CredentialCreated>()
        kit.events.on<SmartAccountEvent.CredentialCreated> { createdEvents.add(it) }

        val result = kit.signerManager.addNewPasskeySigner(contextRuleId = 1u, userName = "Recovery Passkey")

        assertEquals("Recovery Passkey", provider.lastRegisterUserName)
        assertEquals(32, assertNotNull(provider.lastRegisterChallenge).size)
        assertEquals(newCredential, result.credentialId)
        assertTrue(newKey.contentEquals(result.publicKey))
        assertTrue(result.transactionResult.success, "${result.transactionResult.error}")
        assertEquals(txHash, result.transactionResult.hash)
        assertEquals(listOf(newCredential), createdEvents.map { it.credential.credentialId })
        val stored = assertNotNull(storage.get(newCredential))
        assertEquals(smartAccount, stored.contractId)
        assertEquals(CredentialDeploymentStatus.DEPLOYED, stored.deploymentStatus)
        assertEquals(1u, stored.contextRuleId)
        assertEquals(TEST_ACCOUNT_WASM, stored.birthWasmHash)
        assertEquals(txHash, stored.deploymentTransactionHash)
        assertFalse(stored.isPrimary)
        // The rule is read before the prompt and after the transaction.
        assertEquals("simulate:get_context_rule", chain.calls.first())
        assertEquals("simulate:get_context_rule", chain.calls.last())
        kit.close()
    }

    @Test
    fun testAddNewPasskeySigner_knownOutcomes_decideTheRecordByTheRule() = runTest {
        // Transaction status, rule after the transaction, expected status.
        val cases = listOf(
            Triple("SUCCESS", false, CredentialDeploymentStatus.PENDING),
            Triple("FAILED", true, CredentialDeploymentStatus.DEPLOYED),
            Triple("FAILED", false, CredentialDeploymentStatus.FAILED)
        )
        for ((status, holds, expected) in cases) {
            val (chain, storage, kit) = additionFixture()
            chain.transactionStatus = status
            chain.rulesAfterSend[1u] = if (holds) ruleWithNewSigner() else chain.rules.getValue(1u)

            val result = kit.signerManager.addNewPasskeySigner(contextRuleId = 1u, userName = "user")

            val stored = assertNotNull(storage.get(newCredential))
            assertEquals(expected, stored.deploymentStatus, "$status, holds=$holds")
            assertEquals(status == "SUCCESS", result.transactionResult.success)
            if (expected == CredentialDeploymentStatus.FAILED) {
                assertTrue(stored.deploymentError?.contains(txHash) == true, "${stored.deploymentError}")
            }
            kit.close()
        }
    }

    @Test
    fun testAddNewPasskeySigner_ruleReadFailsAfterTheOutcome_keepsPendingAndThrows() = runTest {
        val (chain, storage, kit) = additionFixture()
        chain.rulesAfterSend[1u] = "HostError: Error(WasmVm, InvalidAction)"

        assertFailsWith<TransactionException.SimulationFailed> { kit.signerManager.addNewPasskeySigner(1u, "user") }

        val stored = assertNotNull(storage.get(newCredential))
        assertEquals(CredentialDeploymentStatus.PENDING, stored.deploymentStatus)
        assertEquals(txHash, stored.deploymentTransactionHash)
        kit.close()
    }

    @Test
    fun testAddNewPasskeySigner_refusedOrNotSentTransaction_marksTheRecordFailed() = runTest {
        val (chain, storage, kit) = additionFixture()
        chain.sendStatus = "ERROR"
        val refused = kit.signerManager.addNewPasskeySigner(1u, "user")
        assertFalse(refused.transactionResult.success)
        assertEquals(CredentialDeploymentStatus.FAILED, storage.get(newCredential)?.deploymentStatus)
        kit.close()

        // A simulation failure stops the addition before the transaction leaves the device.
        val (failing, failingStorage, failingKit) = additionFixture()
        failing.addSignerAnswer = """{"jsonrpc":"2.0","id":"t","result":{"error":"HostError: Error(Contract, #3010)","latestLedger":1000}}"""
        assertFailsWith<TransactionException.SimulationFailed> { failingKit.signerManager.addNewPasskeySigner(1u, "user") }
        val failed = assertNotNull(failingStorage.get(newCredential))
        assertEquals(CredentialDeploymentStatus.FAILED, failed.deploymentStatus)
        assertTrue(failed.deploymentError?.contains("#3010") == true, "${failed.deploymentError}")
        assertFalse(failing.sent)
        failingKit.close()
    }

    @Test
    fun testAddNewPasskeySigner_unknownOutcome_keepsPendingAndReturnsAFailedResult_aFailedRequestIsThrown() = runTest {
        // The network does not report the transaction within the polls: an unknown outcome.
        val (polled, polledStorage, polledKit) = additionFixture()
        polled.transactionStatus = "NOT_FOUND"
        val result = polledKit.signerManager.addNewPasskeySigner(1u, "user").transactionResult
        assertFalse(result.success)
        assertEquals(txHash, result.hash)
        assertEquals("Transaction not confirmed after 30 polling attempts", result.error)
        assertEquals(30, polled.calls.count { it == "getTransaction" })
        val pendingAfterPolls = assertNotNull(polledStorage.get(newCredential))
        assertEquals(CredentialDeploymentStatus.PENDING, pendingAfterPolls.deploymentStatus)
        assertEquals(txHash, pendingAfterPolls.deploymentTransactionHash)
        polledKit.close()

        // Every poll request fails: the last failure is thrown after the retries.
        val (failing, failingStorage, failingKit) = additionFixture()
        failing.transactionStatus = "FAIL"
        assertFails { failingKit.signerManager.addNewPasskeySigner(1u, "user") }
        assertEquals(30, failing.calls.count { it == "getTransaction" })
        val pendingAfterFailures = assertNotNull(failingStorage.get(newCredential))
        assertEquals(CredentialDeploymentStatus.PENDING, pendingAfterFailures.deploymentStatus)
        assertEquals(txHash, pendingAfterFailures.deploymentTransactionHash)
        failingKit.close()

        // A send request that fails after the transaction left the device is thrown; the record
        // keeps the hash of the envelope the device built.
        val (chain, storage, kit) = additionFixture()
        chain.sendStatus = "FAIL"
        assertFails { kit.signerManager.addNewPasskeySigner(1u, "user") }
        val sendFailed = assertNotNull(storage.get(newCredential))
        assertEquals(CredentialDeploymentStatus.PENDING, sendFailed.deploymentStatus)
        assertNotNull(sendFailed.deploymentTransactionHash)
        kit.close()

        // A relayer request without an answer may have been relayed.
        val relayer = OZRelayerClient("https://relayer.example.com", injectedClient = createThrowingMockClient(IllegalStateException("offline")))
        val (_, relayedStorage, relayedKit) = additionFixture(relayer = relayer)
        val relayed = relayedKit.signerManager.addNewPasskeySigner(1u, "user").transactionResult
        assertFalse(relayed.success)
        assertTrue(relayed.error?.contains("offline") == true, "${relayed.error}")
        val pending = assertNotNull(relayedStorage.get(newCredential))
        assertEquals(CredentialDeploymentStatus.PENDING, pending.deploymentStatus)
        // The signed envelope the device sent names the transaction.
        assertEquals(assertNotNull(pending.deploymentTransactionHash), relayed.hash)
        relayedKit.close()
    }

    @Test
    fun testAddNewPasskeySigner_relayerRefusal_marksTheRecordFailed() = runTest {
        val client = HttpClient(MockEngine {
            respond(ByteReadChannel("""{"success":false,"error":"not allowlisted"}"""), HttpStatusCode.BadRequest,
                headersOf(HttpHeaders.ContentType, "application/json"))
        }) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        }
        val (_, storage, kit) = additionFixture(relayer = OZRelayerClient("https://relayer.example.com", injectedClient = client))

        val result = kit.signerManager.addNewPasskeySigner(1u, "user")

        assertFalse(result.transactionResult.success)
        assertEquals(CredentialDeploymentStatus.FAILED, storage.get(newCredential)?.deploymentStatus)
        kit.close()
    }

    @Test
    fun testAddNewPasskeySigner_headlessConnection_isRefusedBeforeTheCeremonyNamingAddPasskey() = runTest {
        for (selectedSigners in listOf(emptyList(), listOf(SelectedSigner.Wallet(delegatedAddress)))) {
            val chain = PasskeyChain(KeyPair.random())
            val provider = registeringProvider()
            val kit = passkeyKit(chain, KeyPair.random(), provider, InMemoryStorageAdapter(), connectedCredentialId = null)

            val error = assertFailsWith<WalletException.HeadlessConnection> {
                kit.signerManager.addNewPasskeySigner(1u, "user", selectedSigners)
            }

            assertTrue(error.message.contains("addPasskey()"), error.message)
            assertEquals(0, provider.registerCallCount)
            assertTrue(chain.calls.isEmpty())
            kit.close()
        }
    }

    @Test
    fun testAddNewPasskeySigner_withoutApprovedRecordOfTheConnectedPasskey_isRefusedBeforeTheCeremony() = runTest {
        val records = listOf(
            null,
            approvedConnectedRecord().copy(deploymentStatus = CredentialDeploymentStatus.PENDING),
            approvedConnectedRecord().copy(birthWasmHash = null),
            approvedConnectedRecord(contractId = VERIFIER_B)
        )
        for (record in records) {
            val chain = PasskeyChain(KeyPair.random())
            val provider = registeringProvider()
            val storage = InMemoryStorageAdapter()
            record?.let { storage.save(it) }
            val kit = passkeyKit(chain, KeyPair.random(), provider, storage)

            val error = assertFailsWith<WalletException.OwnershipUnverified>("$record") { kit.signerManager.addNewPasskeySigner(1u, "user") }

            assertTrue(error.message.contains("confirmPasskeySigner()"), error.message)
            assertEquals(0, provider.registerCallCount)
            assertTrue(chain.calls.isEmpty())
            kit.close()
        }
    }

    @Test
    fun testAddNewPasskeySigner_missingRule_isRefusedBeforeTheCeremony() = runTest {
        val provider = registeringProvider()
        val (chain, _, kit) = additionFixture(provider)

        val error = assertFailsWith<ValidationException.InvalidInput> { kit.signerManager.addNewPasskeySigner(2u, "user") }

        assertTrue(error.message.contains("context rule 2"), error.message)
        assertEquals(0, provider.registerCallCount)
        assertEquals(listOf("simulate:get_context_rule"), chain.calls)
        kit.close()
    }

    @Test
    fun testAddNewPasskeySigner_invalidRegisteredKey_isRefusedBeforeTheRecord() = runTest {
        val offCurve = newKey.copyOf().also { it[64] = (it[64] + 1).toByte() }
        val (chain, storage, kit) = additionFixture(registeringProvider(publicKey = offCurve))

        assertFailsWith<ValidationException.InvalidInput> { kit.signerManager.addNewPasskeySigner(1u, "user") }

        assertNull(storage.get(newCredential))
        assertEquals(listOf("simulate:get_context_rule"), chain.calls)
        kit.close()
    }

    @Test
    fun testAddNewPasskeySigner_spkiRegisteredKey_isStoredAsThePoint() = runTest {
        val spkiHeader = Util.hexToBytes("3059301306072a8648ce3d020106082a8648ce3d030107034200")
        val (chain, storage, kit) = additionFixture(registeringProvider(publicKey = spkiHeader + newKey))
        chain.rulesAfterSend[1u] = ruleWithNewSigner()

        val result = kit.signerManager.addNewPasskeySigner(1u, "user")

        assertTrue(newKey.contentEquals(result.publicKey))
        assertTrue(newKey.contentEquals(assertNotNull(storage.get(newCredential)).publicKey))
        assertEquals(CredentialDeploymentStatus.DEPLOYED, storage.get(newCredential)?.deploymentStatus)
        kit.close()
    }

    @Test
    fun testAddNewPasskeySigner_registeredCredentialWithARecord_isRefused() = runTest {
        val (chain, storage, kit) = additionFixture()
        val existing = StoredCredential(
            credentialId = newCredential, publicKey = newKey, contractId = smartAccount,
            deploymentStatus = CredentialDeploymentStatus.DEPLOYED, birthWasmHash = TEST_ACCOUNT_WASM, contextRuleId = 1u
        )
        storage.save(existing)

        assertFailsWith<CredentialException.AlreadyExists> { kit.signerManager.addNewPasskeySigner(1u, "user") }

        assertEquals(existing, storage.get(newCredential))
        assertFalse(chain.sent)
        kit.close()
    }

    @Test
    fun testAddNewPasskeySigner_registrationFailsWithoutMessage_reportsUnknownError() = runTest {
        val (_, _, kit) = additionFixture(MessagelessFailureWebAuthnProvider())

        val exception = assertFailsWith<WebAuthnException.RegistrationFailed> {
            kit.signerManager.addNewPasskeySigner(contextRuleId = 1u, userName = "Recovery Passkey")
        }
        assertTrue(
            exception.message.contains("Unknown error"),
            "A message-less authenticator failure must still produce a described error; " +
                "got: ${exception.message}"
        )
        kit.close()
    }

    // ========================================================================
    // confirmPasskeySigner
    // ========================================================================

    private val confirmedBytes = ByteArray(16) { (it + 90).toByte() }
    private val confirmed = Util.base64urlEncode(confirmedBytes)
    private val confirmedKey = MockWebAuthnProvider.testPublicKey(seed = 7)
    private val confirmedSigner get() = passkeySignerScVal(confirmedKey, confirmedBytes, VERIFIER_A)
    private val connectedSigner get() = passkeySignerScVal(connectedKey, connectedCredentialBytes, VERIFIER_A)

    private fun assertingProvider(): MockWebAuthnProvider = MockWebAuthnProvider().apply {
        authenticationResult = WebAuthnAuthenticationResult(
            credentialId = confirmedBytes,
            authenticatorData = ByteArray(37) { it.toByte() },
            clientDataJSON = """{"type":"webauthn.get","challenge":"test"}""".encodeToByteArray(),
            signature = Util.hexToBytes("3026020101022100ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc63254c")
        )
    }

    /** A chain with rules 0 (the connected passkey) and those of [extra], the approved connected record, and a kit. */
    private suspend fun confirmationFixture(
        vararg extra: Pair<UInt, Any>,
        provider: MockWebAuthnProvider = assertingProvider()
    ): Triple<PasskeyChain, InMemoryStorageAdapter, OZSmartAccountKit> {
        val deployer = KeyPair.random()
        val chain = PasskeyChain(deployer)
        chain.rules[0u] = contextRuleScVal(listOf(connectedSigner))
        extra.forEach { (id, rule) -> chain.rules[id] = rule }
        chain.ruleCount = (1 + extra.size).toUInt()
        val storage = InMemoryStorageAdapter()
        storage.save(approvedConnectedRecord())
        return Triple(chain, storage, passkeyKit(chain, deployer, provider, storage))
    }

    @Test
    fun testConfirmPasskeySigner_scan_savesTheLowestUnexpiredRuleThatHoldsTheSignerOnce() = runTest {
        val (chain, storage, kit) = confirmationFixture(
            1u to contextRuleScVal(listOf(confirmedSigner), validUntil = 999u, id = 1u),
            2u to contextRuleScVal(listOf(confirmedSigner, confirmedSigner), id = 2u),
            3u to contextRuleScVal(listOf(confirmedSigner), validUntil = 1000u, id = 3u),
            4u to contextRuleScVal(listOf(confirmedSigner), id = 4u)
        )
        // An earlier record of the passkey for another wallet is replaced, keeping its metadata.
        storage.save(StoredCredential(credentialId = confirmed, publicKey = newKey, contractId = VERIFIER_B, nickname = "laptop",
            deploymentStatus = CredentialDeploymentStatus.DEPLOYED, birthWasmHash = TEST_ACCOUNT_WASM, isPrimary = true))

        val record = kit.signerManager.confirmPasskeySigner(confirmed)

        assertEquals(storage.get(confirmed), record)
        assertEquals(smartAccount, record.contractId)
        assertEquals(CredentialDeploymentStatus.DEPLOYED, record.deploymentStatus)
        assertEquals(3u, record.contextRuleId)
        assertEquals(TEST_ACCOUNT_WASM, record.birthWasmHash)
        assertTrue(confirmedKey.contentEquals(record.publicKey))
        assertFalse(record.isPrimary)
        assertEquals("laptop", record.nickname)
        // The assertion is checked against the signer's key.
        assertTrue((confirmedKey + confirmedBytes).contentEquals(chain.verifyKeyData.single()))
        assertFalse(chain.sent)
        kit.close()
    }

    @Test
    fun testConfirmPasskeySigner_withRuleId_readsOnlyThatRule() = runTest {
        val (chain, _, kit) = confirmationFixture(5u to contextRuleScVal(listOf(confirmedSigner), id = 5u))

        assertEquals(5u, kit.signerManager.confirmPasskeySigner(confirmed, contextRuleId = 5u).contextRuleId)
        assertEquals(listOf("simulate:get_context_rule", "simulate:verify"), chain.calls)
        kit.close()
    }

    @Test
    fun testConfirmPasskeySigner_scanSkipsMissingRulesAndThrowsOtherFailures() = runTest {
        val (_, _, kit) = confirmationFixture(3u to contextRuleScVal(listOf(confirmedSigner), id = 3u))
        assertEquals(3u, kit.signerManager.confirmPasskeySigner(confirmed).contextRuleId)
        kit.close()

        val (_, _, failing) = confirmationFixture(
            1u to "HostError: Error(WasmVm, InvalidAction)",
            2u to contextRuleScVal(listOf(confirmedSigner), id = 2u)
        )
        assertFailsWith<TransactionException.SimulationFailed> { failing.signerManager.confirmPasskeySigner(confirmed) }
        failing.close()
    }

    @Test
    fun testConfirmPasskeySigner_refusals_writeNoRecord() = runTest {
        val otherVerifierSigner = passkeySignerScVal(confirmedKey, confirmedBytes, VERIFIER_B)
        val offCurveSigner = passkeySignerScVal(confirmedKey.copyOf().also { it[64] = (it[64] + 1).toByte() }, confirmedBytes, VERIFIER_A)
        val secondSigner = passkeySignerScVal(newKey, confirmedBytes, VERIFIER_A)
        val cases = listOf<Triple<String, List<Pair<UInt, Any>>, (Throwable) -> Boolean>>(
            Triple("two distinct signers", listOf(1u to contextRuleScVal(listOf(confirmedSigner), id = 1u), 2u to contextRuleScVal(listOf(secondSigner), id = 2u))) {
                it is ValidationException.InvalidInput
            },
            Triple("other verifier", listOf(1u to contextRuleScVal(listOf(otherVerifierSigner), id = 1u))) { it is ValidationException.InvalidInput },
            Triple("invalid key", listOf(1u to contextRuleScVal(listOf(offCurveSigner), id = 1u))) { it is ValidationException.InvalidInput },
            Triple("not found", listOf(1u to contextRuleScVal(listOf(newSigner), id = 1u))) {
                it is SignerException.NotFound && !it.message!!.contains("maxContextRuleScanId")
            },
            Triple("only expired", listOf(1u to contextRuleScVal(listOf(confirmedSigner), validUntil = 999u, id = 1u))) { it is SignerException.NotFound }
        )
        for ((case, rules, matches) in cases) {
            val (chain, storage, kit) = confirmationFixture(*rules.toTypedArray())
            val error = runCatching { kit.signerManager.confirmPasskeySigner(confirmed) }.exceptionOrNull()
            assertTrue(error != null && matches(error), "$case: $error")
            assertNull(storage.get(confirmed), case)
            assertTrue("simulate:verify" !in chain.calls, case)
            kit.close()
        }
    }

    @Test
    fun testConfirmPasskeySigner_rulesBeyondTheScanBound_areNamedInTheError() = runTest {
        val (chain, _, kit) = confirmationFixture(1u to contextRuleScVal(listOf(newSigner), id = 1u))
        // The wallet reports more rules than the scan finds below its bound.
        chain.ruleCount = 40u

        val error = assertFailsWith<SignerException.NotFound> { kit.signerManager.confirmPasskeySigner(confirmed) }

        assertTrue(error.message.contains("maxContextRuleScanId"), error.message)
        kit.close()
    }

    @Test
    fun testConfirmPasskeySigner_missingExplicitRule_isNotFoundWithoutTheScanBound() = runTest {
        val (_, storage, kit) = confirmationFixture()

        val error = assertFailsWith<SignerException.NotFound> { kit.signerManager.confirmPasskeySigner(confirmed, contextRuleId = 7u) }

        assertFalse(error.message.contains("maxContextRuleScanId"), error.message)
        assertNull(storage.get(confirmed))
        kit.close()
    }

    @Test
    fun testConfirmPasskeySigner_birthSignerOfTheWallet_isRefused() = runTest {
        val deployer = KeyPair.random()
        val wallet = SmartAccountUtils.deriveContractAddress(confirmedBytes, deployer.getAccountId(), Network.TESTNET.networkPassphrase)
        val chain = PasskeyChain(deployer)
        val storage = InMemoryStorageAdapter()
        storage.save(approvedConnectedRecord(contractId = wallet))
        val kit = OZSmartAccountKit.createWithServer(buildConfig(deployer, assertingProvider(), storage), chain.server)
        kit.setConnectedState(connectedCredential, wallet)

        val error = assertFailsWith<ValidationException.InvalidInput> { kit.signerManager.confirmPasskeySigner(confirmed) }

        assertTrue(error.message.contains("created wallet"), error.message)
        assertTrue(chain.calls.isEmpty())
        kit.close()
    }

    @Test
    fun testConfirmPasskeySigner_connectionRequirements_areCheckedBeforeAnyRead() = runTest {
        val chain = PasskeyChain(KeyPair.random())
        val headless = passkeyKit(chain, KeyPair.random(), assertingProvider(), InMemoryStorageAdapter(), connectedCredentialId = null)
        assertFailsWith<WalletException.HeadlessConnection> { headless.signerManager.confirmPasskeySigner(confirmed) }
        headless.close()

        val unapproved = passkeyKit(chain, KeyPair.random(), assertingProvider(), InMemoryStorageAdapter())
        val error = assertFailsWith<WalletException.OwnershipUnverified> { unapproved.signerManager.confirmPasskeySigner(confirmed) }
        assertFalse(error.message.contains("confirmPasskeySigner"), error.message)
        unapproved.close()
        assertTrue(chain.calls.isEmpty())
    }

    @Test
    fun testConfirmPasskeySigner_refusedAssertion_writesNoRecord() = runTest {
        val (chain, storage, kit) = confirmationFixture(1u to contextRuleScVal(listOf(confirmedSigner), id = 1u))
        chain.verifyAnswer = Scv.toBoolean(false)

        assertFailsWith<WalletException.OwnershipUnverified> { kit.signerManager.confirmPasskeySigner(confirmed) }

        assertNull(storage.get(confirmed))
        kit.close()
    }
}
