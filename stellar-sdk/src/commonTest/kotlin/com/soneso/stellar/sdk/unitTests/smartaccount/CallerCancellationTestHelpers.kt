//
//  CallerCancellationTestHelpers.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.unitTests.smartaccount

import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.smartaccount.oz.*
import com.soneso.stellar.sdk.xdr.toXdrBase64
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.statement.HttpResponsePipeline
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.job
import kotlinx.coroutines.supervisorScope
import kotlinx.serialization.json.Json

// A Deferred is cancelled even if its body returns: inspect the method outcome inside it too.
internal suspend fun assertCallerCancellation(block: suspend (cancel: () -> Unit) -> Unit) {
    var returned = false
    var thrown: Exception? = null
    supervisorScope {
        val call = async {
            val callerJob = coroutineContext.job
            try {
                block { callerJob.cancel() }
                returned = true
            } catch (e: Exception) {
                thrown = e
                throw e
            }
        }
        assertFailsWith<CancellationException> { call.await() }
    }
    assertFalse(returned, "the method must not return normally from a cancelled Job")
    assertIs<CancellationException>(thrown, "the method must throw the Job's cancellation")
}

/**
 * Dependencies stop at a recorded call, so no later prompt, write or RPC can go unnoticed.
 * [deployer] holds a secret key: the RPC route refuses the shared default and keyless deployers before any call.
 */
internal class CancellationBoundaryFixture(deployer: KeyPair) {
    val contract = "CAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD2KM"
    val account = "GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ"
    val otherContract = cancellationWallet
    val publicKey = MockWebAuthnProvider.testPublicKey()
    val credentialId = MockWebAuthnProvider.testCredentialId()
    var cancel: () -> Unit = {}
    val calls = mutableListOf<String>()

    private fun stop(name: String): Nothing {
        calls.add(name)
        cancel()
        throw IllegalStateException("dependency failed at $name")
    }
    private val storage = object : StorageAdapter by InMemoryStorageAdapter() {
        override suspend fun get(credentialId: String): StoredCredential? = stop("get")
        override suspend fun getAll(): List<StoredCredential> = stop("getAll")
        override suspend fun getByContract(contractId: String): List<StoredCredential> = stop("getByContract")
        override suspend fun getSession(): StoredSession? = stop("getSession")
        override suspend fun save(credential: StoredCredential): Unit = stop("save")
        override suspend fun clear(): Unit = stop("clear")
    }
    private val provider = object : WebAuthnProvider by MockWebAuthnProvider() {
        override suspend fun register(challenge: ByteArray, userId: ByteArray, userName: String): WebAuthnRegistrationResult = stop("register")
        override suspend fun authenticate(challenge: ByteArray, allowCredentials: List<AllowCredential>?): WebAuthnAuthenticationResult = stop("authenticate")
    }
    private val http = HttpClient(MockEngine(MockEngineConfig().apply {
        dispatcher = Dispatchers.Unconfined
        addHandler {
            calls.add("rpc")
            respond(
                """{"jsonrpc":"2.0","id":"test-id","error":{"code":-32603,"message":"offline"}}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
    })) {
        install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
    }.also { client ->
        // Deliver the reply before cancelling, so Ktor does not discard it at request completion.
        client.responsePipeline.intercept(HttpResponsePipeline.Receive) { proceed(); cancel() }
    }
    val kit = OZSmartAccountKit.createWithServer(
        OZSmartAccountConfig(
            rpcUrl = "https://rpc.example.com", networkPassphrase = Network.TESTNET.networkPassphrase,
            accountWasmHash = "1b5f4534a76322da2ad7c745f6900857a6802b0ca79850c35a03561df997785a",
            webauthnVerifierAddress = contract, storage = storage, webauthnProvider = provider,
            deployerKeypair = deployer
        ),
        SorobanServer("https://rpc.example.com", http)
    )

    fun close() {
        kit.close()
        http.close()
    }
}

internal suspend fun assertCancellationBoundaries(
    vararg rows: Pair<String, suspend (CancellationBoundaryFixture) -> Unit>,
    onEntryOnly: Boolean = false
) {
    val failures = mutableListOf<String>()
    for ((name, call) in rows) {
        // Guard: Ktor also stops the on-entry RPC cases before a request is sent.
        for (onEntry in if (onEntryOnly) listOf(true) else listOf(true, false)) {
            val fixture = CancellationBoundaryFixture(KeyPair.random())
            if (!onEntryOnly) fixture.kit.setConnectedState("credential", fixture.otherContract)
            try {
                assertCallerCancellation { cancel ->
                    fixture.cancel = cancel
                    if (onEntry) cancel()
                    call(fixture)
                }
                assertEquals(if (onEntry) 0 else 1, fixture.calls.size, "$name, cancelled on entry=$onEntry")
            } catch (e: AssertionError) {
                failures.add("$name, cancelled on entry=$onEntry: ${e.message}")
            } finally {
                fixture.close()
            }
        }
    }
    assertTrue(failures.isEmpty(), failures.joinToString("\n"))
}

internal val cancellationCredentialId = Util.base64urlEncode(MockWebAuthnProvider.testCredentialId())
private const val cancellationWallet = "CA2LVQXQLGPWHV2QO5ENVAGWM2TYICRMWXW4UXBPVKV26WLKU2V3UTH5"

/** Three requests prepare signing; four more submit the transaction and poll its result. */
internal suspend fun cancellationSigningKit(
    storage: StorageAdapter,
    provider: WebAuthnProvider,
    onRequest: () -> Unit
): OZSmartAccountKit {
    val deployer = KeyPair.random()
    val server = buildSequentialMockServerWithSubmission(
        buildAccountEntryXdr(deployer).toXdrBase64(), buildAuthEntry(cancellationWallet).toXdrBase64(),
        buildMinimalSorobanData().toXdrBase64(), Scv.toUint32(0u).toXdrBase64(),
        "81b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0", onRequest
    )
    return OZSmartAccountKit.createWithServer(
        buildConfig().copy(deployerKeypair = deployer, storage = storage, webauthnProvider = provider), server
    ).also { it.setConnectedState(cancellationCredentialId, cancellationWallet) }
}

internal suspend fun submitCancellationSigning(
    kit: OZSmartAccountKit, multiple: Boolean, beforePrompt: () -> Unit = {}
): TransactionResult {
    val host = stubHostFunction(cancellationWallet)
    return if (multiple) kit.multiSignerManager.submitWithMultipleSigners(
        host, listOf(SelectedSigner.Passkey(
            credentialId = cancellationCredentialId,
            credentialIdBytes = MockWebAuthnProvider.testCredentialId(),
            keyData = MockWebAuthnProvider.testPublicKey() + MockWebAuthnProvider.testCredentialId()
        )), resolveContextRuleIds = { _, _ -> beforePrompt(); listOf(0u) }
    ) else kit.transactionOperations.submit(host, emptyList(), resolveContextRuleIds = { _, _ -> listOf(0u) })
}

internal suspend fun assertNoSigningPromptAfterCancellation(multiple: Boolean) {
    var cancel: () -> Unit = {}
    val storage = object : StorageAdapter by InMemoryStorageAdapter() {
        override suspend fun get(credentialId: String): StoredCredential {
            cancel()
            return StoredCredential(credentialId, MockWebAuthnProvider.testPublicKey(), cancellationWallet)
        }
    }
    val provider = MockWebAuthnProvider()
    var requests = 0
    val kit = cancellationSigningKit(storage, provider) { requests++ }
    assertCallerCancellation { cancelCall -> cancel = cancelCall; submitCancellationSigning(kit, multiple) { if (multiple) cancel() } }
    assertEquals(0, provider.authenticateCallCount)
    assertEquals(3, requests)
    kit.close()
}

/**
 * Storage adapter that returns the saved session verbatim, including once it has expired.
 *
 * The adapters bundled with the SDK drop expired sessions inside `getSession()`. This one
 * models a third-party adapter that leaves the expiry decision to the caller, which is what
 * drives [OZWalletOperations.connectWallet]'s own expired-session handling.
 */
internal class RawSessionStorage : StorageAdapter by InMemoryStorageAdapter() {
    private var stored: StoredSession? = null

    override suspend fun saveSession(session: StoredSession) {
        stored = session
    }

    override suspend fun getSession(): StoredSession? = stored

    override suspend fun clearSession() {
        stored = null
    }
}

internal suspend fun assertLastUsedCancellation(multiple: Boolean) {
    val failures = mutableListOf<String>()
    for (answer in listOf("credential", "null", "error", "signing", "dependency")) {
        var cancel: () -> Unit = {}
        var signed = false
        var reads = 0
        var writes = 0
        var requests = 0
        val backing = InMemoryStorageAdapter()
        backing.save(StoredCredential(cancellationCredentialId, MockWebAuthnProvider.testPublicKey(), cancellationWallet))
        val storage = object : StorageAdapter by backing {
            override suspend fun get(credentialId: String): StoredCredential? {
                if (!signed) return backing.get(credentialId)
                reads++
                if (answer == "dependency") throw CancellationException("storage cancelled")
                cancel()
                return when (answer) {
                    "null", "signing" -> null
                    "error" -> throw IllegalStateException("read failed")
                    else -> backing.get(credentialId)
                }
            }
            override suspend fun update(credentialId: String, updates: StoredCredentialUpdate) { writes++ }
        }
        val provider = object : WebAuthnProvider by MockWebAuthnProvider() {
            override suspend fun authenticate(challenge: ByteArray, allowCredentials: List<AllowCredential>?): WebAuthnAuthenticationResult {
                signed = true
                if (answer == "signing") { backing.delete(cancellationCredentialId); cancel() }
                return WebAuthnAuthenticationResult(
                    MockWebAuthnProvider.testCredentialId(), ByteArray(37), byteArrayOf(),
                    // Minimal valid DER signature with r = s = 1.
                    Util.hexToBytes("3006020101020101")
                )
            }
        }
        val kit = cancellationSigningKit(storage, provider) { requests++ }
        val events = mutableListOf<SmartAccountEvent.TransactionSigned>()
        kit.events.on<SmartAccountEvent.TransactionSigned> { events.add(it) }
        try {
            if (answer == "dependency") {
                // Guard: storage's own cancellation stays best-effort while the caller is active.
                submitCancellationSigning(kit, multiple)
                assertEquals(7, requests)
            } else {
                assertCallerCancellation { cancelCall -> cancel = cancelCall; submitCancellationSigning(kit, multiple) }
                assertEquals(3, requests, answer)
                if (!multiple) assertTrue(events.isEmpty(), answer)
            }
            assertEquals(if (answer == "signing") 0 else 1, reads, answer)
            assertEquals(0, writes, answer)
        } catch (e: AssertionError) {
            failures.add("$answer: ${e.message}")
        } finally {
            kit.close()
        }
    }
    assertTrue(failures.isEmpty(), failures.joinToString("\n"))
}

/** Models adapters whose writes suspend before committing the new state. */
internal fun yieldingStorage(backing: InMemoryStorageAdapter): StorageAdapter = object : StorageAdapter by backing {
    override suspend fun save(credential: StoredCredential) { kotlinx.coroutines.yield(); backing.save(credential) }
    override suspend fun update(credentialId: String, updates: StoredCredentialUpdate) { kotlinx.coroutines.yield(); backing.update(credentialId, updates) }
    override suspend fun delete(credentialId: String) { kotlinx.coroutines.yield(); backing.delete(credentialId) }
    override suspend fun clear() { kotlinx.coroutines.yield(); backing.clear() }
    override suspend fun saveSession(session: StoredSession) { kotlinx.coroutines.yield(); backing.saveSession(session) }
    override suspend fun clearSession() { kotlinx.coroutines.yield(); backing.clearSession() }
}
