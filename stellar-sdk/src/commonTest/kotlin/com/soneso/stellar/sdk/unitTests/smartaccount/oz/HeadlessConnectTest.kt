//
//  HeadlessConnectTest.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.unitTests.smartaccount.oz

import com.soneso.stellar.sdk.unitTests.smartaccount.assertCallerCancellation
import com.soneso.stellar.sdk.unitTests.smartaccount.buildAccountEntryXdr
import com.soneso.stellar.sdk.unitTests.smartaccount.buildAuthEntry
import com.soneso.stellar.sdk.unitTests.smartaccount.buildConstantResponseMockServer
import com.soneso.stellar.sdk.unitTests.smartaccount.buildContractInstanceThenNoRpcMockServer
import com.soneso.stellar.sdk.unitTests.smartaccount.buildHeadlessConnectThenSubmissionMockServer
import com.soneso.stellar.sdk.unitTests.smartaccount.buildMinimalSorobanData
import com.soneso.stellar.sdk.unitTests.smartaccount.buildNoRpcMockServer
import com.soneso.stellar.sdk.unitTests.smartaccount.contractInstanceEntriesResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.emptyLedgerEntriesResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.invalidUtf8AccountEntryXdrBase64
import com.soneso.stellar.sdk.unitTests.smartaccount.ledgerEntriesResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.stubHostFunction
import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountErrorCode
import com.soneso.stellar.sdk.smartaccount.core.TransactionException
import com.soneso.stellar.sdk.smartaccount.core.ValidationException
import com.soneso.stellar.sdk.smartaccount.core.WalletException
import com.soneso.stellar.sdk.smartaccount.oz.InMemoryStorageAdapter
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountConfig
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountKit
import com.soneso.stellar.sdk.smartaccount.oz.SelectedSigner
import com.soneso.stellar.sdk.smartaccount.oz.SmartAccountEvent
import com.soneso.stellar.sdk.smartaccount.oz.StorageAdapter
import com.soneso.stellar.sdk.smartaccount.oz.StoredSession
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.xdr.ContractExecutableExternalRefXdr
import com.soneso.stellar.sdk.xdr.ContractExecutableXdr
import com.soneso.stellar.sdk.xdr.HashXdr
import com.soneso.stellar.sdk.xdr.SCValXdr
import com.soneso.stellar.sdk.xdr.Uint32Xdr
import com.soneso.stellar.sdk.xdr.toXdrBase64
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Unit tests for the headless connect path [OZWalletOperations.connectToContract].
 *
 * Headless connect attaches the kit to a deployed smart account by contract address alone —
 * no passkey credential, no WebAuthn ceremony, no session. It is usable only by the
 * multi-signer / external-signer pipeline (non-empty selectedSigners). The single-passkey
 * submit path is guarded and throws [WalletException.HeadlessConnection].
 *
 * All tests are hermetic: a Ktor [io.ktor.client.engine.mock.MockEngine] backs the
 * [SorobanServer], and tests that must prove a short-circuit before the network use a server
 * that fails on the unexpected request.
 */
class HeadlessConnectTest {
    @Test
    fun testConnectToContract_cancelledVerify_keepsSession() = runTest {
        assertCancelledHeadlessConnect(duringClear = false)
    }

    @Test
    fun testConnectToContract_cancelledClear_doesNotConnect() = runTest {
        assertCancelledHeadlessConnect(duringClear = true)
    }

    private suspend fun assertCancelledHeadlessConnect(duringClear: Boolean) {
        var cancel: () -> Unit = {}
        val backing = InMemoryStorageAdapter()
        val session = StoredSession("credential", contractId, 0, Long.MAX_VALUE)
        backing.saveSession(session)
        var clears = 0
        val storage = object : StorageAdapter by backing {
            override suspend fun clearSession() {
                clears++
                backing.clearSession()
                if (duringClear) cancel()
            }
        }
        val kit = buildKit(buildConstantResponseMockServer(contractInstanceEntriesResponseJson(contractId)) {
            if (!duringClear) cancel()
        }, storage = storage)
        assertCallerCancellation { cancelCall -> cancel = cancelCall; kit.walletOperations.connectToContract(contractId) }
        assertFalse(kit.isConnected)
        assertEquals(if (duringClear) 1 else 0, clears)
        assertEquals(if (duringClear) null else session, backing.getSession())
        kit.close()
    }


    // The connected smart account contract address.
    private val contractId = VERIFIER_B

    // A valid recipient G-address for the transfer() guard sub-case. Distinct from the connected
    // contract so the self-transfer check does not fire before the guard.
    private val transferRecipient = "GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ"

    private val defaultWasmHash = "1b5f4534a76322da2ad7c745f6900857a6802b0ca79850c35a03561df997785a"

    private fun buildConfig(
        deployer: KeyPair? = null,
        acceptedWasmHashes: List<String>? = null,
        storage: StorageAdapter = InMemoryStorageAdapter()
    ): OZSmartAccountConfig = OZSmartAccountConfig(
        rpcUrl = "https://soroban-testnet.stellar.org",
        networkPassphrase = Network.TESTNET.networkPassphrase,
        accountWasmHash = defaultWasmHash,
        webauthnVerifierAddress = VERIFIER_A,
        deployerKeypair = deployer,
        storage = storage,
        acceptedWasmHashes = acceptedWasmHashes
    )

    private fun buildKit(
        server: SorobanServer,
        deployer: KeyPair? = null,
        acceptedWasmHashes: List<String>? = null,
        storage: StorageAdapter = InMemoryStorageAdapter()
    ): OZSmartAccountKit =
        OZSmartAccountKit.createWithServer(
            config = buildConfig(deployer, acceptedWasmHashes, storage),
            sorobanServer = server
        )

    private class ScriptedRpc(private val responses: List<String>) {
        var requestCount: Int = 0
            private set

        val server: SorobanServer = SorobanServer(
            "https://soroban-testnet.stellar.org",
            HttpClient(MockEngine { _ ->
                val index = requestCount++
                val body = responses.getOrNull(index) ?: error("Unexpected RPC request at index $index")
                respond(
                    content = ByteReadChannel(body),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
            }) {
                install(ContentNegotiation) {
                    json(Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = false })
                }
            }
        )
    }

    private class FailingSessionClearStorage : StorageAdapter by InMemoryStorageAdapter() {
        override suspend fun clearSession() {
            throw IllegalStateException("storage clear failed")
        }
    }

    // ========================================================================
    // Test 1 — invalid address rejected before any network call
    // ========================================================================

    @Test
    fun test_connectToContract_invalidAddress_throwsValidationException() = runTest {
        // A MockEngine that fails on any request proves validation short-circuits before RPC.
        val kit = buildKit(buildNoRpcMockServer())

        assertFailsWith<ValidationException.InvalidAddress> {
            kit.walletOperations.connectToContract("G" + "A".repeat(55)) // G-address, not a contract
        }
        assertFalse(kit.isConnected, "Kit must not be connected after a rejected G-address")

        assertFailsWith<ValidationException.InvalidAddress> {
            kit.walletOperations.connectToContract("not-an-address")
        }
        assertFalse(kit.isConnected, "Kit must not be connected after a rejected malformed address")
    }

    // ========================================================================
    // Test 2 — non-existent contract fails with a clear, address-naming NotFound
    // ========================================================================

    @Test
    fun test_connectToContract_nonExistentContract_throwsWalletNotFound() = runTest {
        // Empty entries -> getContractData returns null -> WalletException.NotFound.
        val kit = buildKit(buildConstantResponseMockServer(emptyLedgerEntriesResponseJson()))

        val ex = assertFailsWith<WalletException.NotFound> {
            kit.walletOperations.connectToContract(contractId)
        }
        assertTrue(
            ex.message.contains(contractId),
            "NotFound message must name the contract address; got: ${ex.message}"
        )
        assertFalse(kit.isConnected, "Kit must not be connected when the contract does not exist")
    }

    // ========================================================================
    // Test 3 — existing contract sets a headless connected state (null credential)
    // ========================================================================

    @Test
    fun test_connectToContract_existingContract_setsConnectedState() = runTest {
        val kit = buildKit(buildConstantResponseMockServer(contractInstanceEntriesResponseJson(contractId)))

        val returned = kit.walletOperations.connectToContract(contractId)

        assertEquals(contractId, returned, "Return value must equal the connected contract address")
        assertTrue(kit.isConnected, "Kit must be connected after a successful headless connect")
        assertTrue(kit.isHeadless, "A contract-only connect must be marked headless")
        assertEquals(contractId, kit.contractId, "kit.contractId must equal the connected address")
        assertNull(kit.credentialId, "A headless connection must expose a null credentialId")
    }

    // ========================================================================
    // Test 4 — emits the dedicated HeadlessConnected event, never WalletConnected
    // ========================================================================

    @Test
    fun test_connectToContract_emitsHeadlessConnectedEvent() = runTest {
        val kit = buildKit(buildConstantResponseMockServer(contractInstanceEntriesResponseJson(contractId)))

        val headless = mutableListOf<SmartAccountEvent.HeadlessConnected>()
        var walletConnectedCount = 0
        kit.events.on<SmartAccountEvent.HeadlessConnected> { headless.add(it) }
        kit.events.on<SmartAccountEvent.WalletConnected> { walletConnectedCount++ }

        kit.walletOperations.connectToContract(contractId)

        assertEquals(1, headless.size, "Exactly one HeadlessConnected event must be emitted")
        assertEquals(contractId, headless.single().contractId, "Event must carry the contract address")
        assertEquals(
            0,
            walletConnectedCount,
            "WalletConnected must not fire: a headless connection has no credential to carry on the event"
        )
    }

    // ========================================================================
    // Test 5 — clears any previously saved session
    // ========================================================================

    @Test
    fun test_connectToContract_clearsExistingSession() = runTest {
        val kit = buildKit(buildConstantResponseMockServer(contractInstanceEntriesResponseJson(contractId)))

        // Pre-seed a stale passkey session.
        kit.getStorage().saveSession(
            StoredSession(
                credentialId = "stale-passkey-credential",
                contractId = contractId,
                connectedAt = 0L,
                expiresAt = Long.MAX_VALUE
            )
        )
        assertNotNull(kit.getStorage().getSession(), "Pre-seeded session must be present before connect")

        kit.walletOperations.connectToContract(contractId)

        assertNull(
            kit.getStorage().getSession(),
            "Headless connect must clear the saved session so a later silent restore cannot resurrect it"
        )
    }

    // ========================================================================
    // Test 6 — writes no session of its own
    // ========================================================================

    @Test
    fun test_connectToContract_doesNotSaveSession() = runTest {
        val kit = buildKit(buildConstantResponseMockServer(contractInstanceEntriesResponseJson(contractId)))

        kit.walletOperations.connectToContract(contractId)

        assertNull(
            kit.getStorage().getSession(),
            "Headless connect must not persist a session (it writes no credential and no session to storage)"
        )
    }

    // ========================================================================
    // Test 7 — does not touch the credential manager
    // ========================================================================

    @Test
    fun test_connectToContract_doesNotTouchCredentialManager() = runTest {
        val kit = buildKit(buildConstantResponseMockServer(contractInstanceEntriesResponseJson(contractId)))

        kit.walletOperations.connectToContract(contractId)

        assertNull(
            kit.credentialManager.getCredential(""),
            "Headless connect must not write a credential under any id"
        )
        assertTrue(
            kit.credentialManager.getAllCredentials().isEmpty(),
            "Headless connect must not create, read for deletion, or delete any credential"
        )
    }

    // ========================================================================
    // Test 8 — the guard: single-passkey paths fail loudly after a headless connect
    // ========================================================================

    @Test
    fun test_submitAfterHeadlessConnect_throwsHeadlessConnection() = runTest {
        // The server answers the connect existence check (index 0) and fails on any later
        // request, proving the guard fires before STEP 2 (any decode / simulation / WebAuthn).
        val kit = buildKit(buildContractInstanceThenNoRpcMockServer(contractInstanceEntriesResponseJson(contractId)))
        kit.walletOperations.connectToContract(contractId)

        // Direct submit() — the single-passkey path.
        val submitEx = assertFailsWith<WalletException.HeadlessConnection> {
            kit.transactionOperations.submit(stubHostFunction(contractId), emptyList())
        }
        assertTrue(
            submitEx.message.contains("multi-signer pipeline with explicit selectedSigners"),
            "Guard message must direct the caller to the multi-signer pipeline; got: ${submitEx.message}"
        )

        // executeAndSubmit() delegates to submit() — same guard fires.
        assertFailsWith<WalletException.HeadlessConnection> {
            kit.transactionOperations.executeAndSubmit(VERIFIER_A, "noop")
        }

        // contractCall() delegates to submit() — same guard fires.
        val contractCallEx = assertFailsWith<WalletException.HeadlessConnection> {
            kit.transactionOperations.contractCall(target = VERIFIER_A, targetFn = "noop")
        }
        assertTrue(
            contractCallEx.message.contains("multi-signer pipeline with explicit selectedSigners"),
            "Guard message must direct the caller to the multi-signer pipeline; got: ${contractCallEx.message}"
        )

        // transfer() with EXPLICIT decimals (so no on-chain decimals lookup runs) and a valid
        // recipient distinct from the connected contract reaches submit() via contractCall — the
        // same guard fires with no network round-trip before it.
        val transferEx = assertFailsWith<WalletException.HeadlessConnection> {
            kit.transactionOperations.transfer(
                tokenContract = VERIFIER_A,
                recipient = transferRecipient,
                amount = "1",
                decimals = 7
            )
        }
        assertTrue(
            transferEx.message.contains("multi-signer pipeline with explicit selectedSigners"),
            "Guard message must direct the caller to the multi-signer pipeline; got: ${transferEx.message}"
        )

        // A manager operation left at the default empty selectedSigners routes through submit().
        // removeSigner runs requireConnected, builds the host function, then dispatches into
        // submit() with no network round-trip before the guard.
        assertFailsWith<WalletException.HeadlessConnection> {
            kit.signerManager.removeSigner(contextRuleId = 0u, signerId = 0u)
        }
    }

    // ========================================================================
    // Test 9 — headline acceptance: multi-signer pipeline succeeds after headless connect
    // ========================================================================

    @Test
    fun test_connectToContract_thenMultiSignerSucceeds() = runTest {
        val deployer = KeyPair.random()

        val accountXdr = buildAccountEntryXdr(deployer).toXdrBase64()
        val authEntryXdr = buildAuthEntry(contractId).toXdrBase64()
        val sorobanDataXdr = buildMinimalSorobanData().toXdrBase64()
        val countZeroXdr = SCValXdr.U32(Uint32Xdr(0u)).toXdrBase64()
        val txHash = "a4721e2a61e9a6b3c6c2e5c0d4c0a5f3e2d1c0b9a8f7e6d5c4b3a2f1e0d9c8b7"

        val server = buildHeadlessConnectThenSubmissionMockServer(
            contractInstanceJson = contractInstanceEntriesResponseJson(contractId),
            accountXdrBase64 = accountXdr,
            authEntryBase64 = authEntryXdr,
            sorobanDataBase64 = sorobanDataXdr,
            countXdrBase64 = countZeroXdr,
            txHash = txHash
        )

        val kit = buildKit(server, deployer = deployer)

        // Register an in-process Ed25519 signer, then attach headlessly by contract address.
        val rawSeed = ByteArray(32) { (it + 77).toByte() }
        val publicKey = kit.externalSigners.addEd25519FromRawKey(rawSeed, VERIFIER_A)
        kit.walletOperations.connectToContract(contractId)

        // Operate via the multi-signer pipeline with explicit non-empty selectedSigners.
        val result = kit.multiSignerManager.multiSignerExecuteAndSubmit(
            target = VERIFIER_A,
            targetFn = "noop",
            targetArgs = emptyList(),
            selectedSigners = listOf(
                SelectedSigner.Ed25519(verifierAddress = VERIFIER_A, publicKey = publicKey)
            ),
            resolveContextRuleIds = { _, _ -> emptyList() }
        )

        assertTrue(result.success, "Multi-signer submit must succeed after a headless connect; error=${result.error}")
        assertNotNull(result.hash, "Result must carry the transaction hash")
        assertEquals(txHash, result.hash, "Transaction hash must match the mock response")
    }

    // ========================================================================
    // Test 10 — returns the connected address
    // ========================================================================

    @Test
    fun test_connectToContract_returnsConnectedAddress() = runTest {
        val kit = buildKit(buildConstantResponseMockServer(contractInstanceEntriesResponseJson(contractId)))

        val returned = kit.walletOperations.connectToContract(contractId)

        assertEquals(contractId, returned, "Returned address must equal the input contractId")
        assertEquals(kit.contractId, returned, "Returned address must equal kit.contractId")
    }

    @Test
    fun test_connectToContract_listedV073Build_connectsWithOneRequest() = runTest {
        val v073Hash = "203e2970d9fed24fb5fca2e0aeebb3c1e4648b76dd6601567178e6474c9fec6f"
        val executable = ContractExecutableXdr.WasmHash(HashXdr(Util.hexToBytes(v073Hash)))
        val rpc = ScriptedRpc(listOf(contractInstanceEntriesResponseJson(contractId, executable)))
        val kit = buildKit(rpc.server, acceptedWasmHashes = listOf(defaultWasmHash, v073Hash))

        val returned = kit.walletOperations.connectToContract(contractId)

        assertEquals(contractId, returned)
        assertTrue(kit.isConnected)
        assertEquals(contractId, kit.contractId)
        assertEquals(1, rpc.requestCount)
    }

    @Test
    fun test_connectToContract_unacceptedCode_throwsCodeNotAccepted() = runTest {
        val unacceptedHash = "f".repeat(64)
        val executable = ContractExecutableXdr.WasmHash(HashXdr(Util.hexToBytes(unacceptedHash)))
        val rpc = ScriptedRpc(listOf(contractInstanceEntriesResponseJson(contractId, executable)))
        val kit = buildKit(rpc.server)

        val ex = assertFailsWith<WalletException.CodeNotAccepted> {
            kit.walletOperations.connectToContract(contractId)
        }
        assertEquals(SmartAccountErrorCode.WALLET_CODE_NOT_ACCEPTED, ex.code)
        assertEquals(contractId, ex.contractId)
        assertEquals(unacceptedHash, ex.actualWasmHash)
        assertEquals(listOf(defaultWasmHash), ex.acceptedWasmHashes)
        assertFalse(kit.isConnected)
        assertEquals(1, rpc.requestCount)
    }

    @Test
    fun test_connectToContract_nonWasmExecutables_throwCodeNotAcceptedWithNullHash() = runTest {
        val externalRef = ContractExecutableXdr.ExternalRef(
            ContractExecutableExternalRefXdr(Address(VERIFIER_A).toSCAddress(), "account-v1".encodeToByteArray())
        )
        for (executable in listOf(ContractExecutableXdr.Void, externalRef)) {
            val rpc = ScriptedRpc(listOf(contractInstanceEntriesResponseJson(contractId, executable)))
            val kit = buildKit(rpc.server)

            val ex = assertFailsWith<WalletException.CodeNotAccepted> {
                kit.walletOperations.connectToContract(contractId)
            }
            assertEquals(SmartAccountErrorCode.WALLET_CODE_NOT_ACCEPTED, ex.code)
            assertEquals(contractId, ex.contractId)
            assertNull(ex.actualWasmHash)
            assertEquals(listOf(defaultWasmHash), ex.acceptedWasmHashes)
            assertFalse(kit.isConnected)
            assertEquals(1, rpc.requestCount)
        }
    }

    @Test
    fun test_connectToContract_unacceptedCodeOnOtherWallet_keepsCurrentConnectionAndSession() = runTest {
        val walletA = contractId
        val walletB = VERIFIER_A
        val unaccepted = ContractExecutableXdr.WasmHash(HashXdr(Util.hexToBytes("f".repeat(64))))
        val storage = InMemoryStorageAdapter()
        storage.saveSession(
            StoredSession(
                credentialId = "cred-a",
                contractId = walletA,
                connectedAt = 0L,
                expiresAt = Long.MAX_VALUE
            )
        )
        val rpc = ScriptedRpc(listOf(contractInstanceEntriesResponseJson(walletB, unaccepted)))
        val kit = buildKit(rpc.server, storage = storage)
        kit.setConnectedState("cred-a", walletA)

        val disconnected = mutableListOf<SmartAccountEvent.WalletDisconnected>()
        kit.events.on<SmartAccountEvent.WalletDisconnected> { disconnected.add(it) }

        assertFailsWith<WalletException.CodeNotAccepted> {
            kit.walletOperations.connectToContract(walletB)
        }
        assertTrue(kit.isConnected)
        assertEquals(walletA, kit.contractId)
        assertEquals("cred-a", kit.credentialId)
        assertEquals(walletA, storage.getSession()?.contractId)
        assertEquals(0, disconnected.size)
    }

    @Test
    fun test_connectToContract_unacceptedCodeOnConnectedWallet_disconnectsAndEmitsOnce() = runTest {
        val unaccepted = ContractExecutableXdr.WasmHash(HashXdr(Util.hexToBytes("f".repeat(64))))
        val rpc = ScriptedRpc(
            listOf(
                contractInstanceEntriesResponseJson(contractId),
                contractInstanceEntriesResponseJson(contractId, unaccepted)
            )
        )
        val kit = buildKit(rpc.server)
        kit.walletOperations.connectToContract(contractId)

        val disconnected = mutableListOf<SmartAccountEvent.WalletDisconnected>()
        kit.events.on<SmartAccountEvent.WalletDisconnected> { disconnected.add(it) }

        assertFailsWith<WalletException.CodeNotAccepted> {
            kit.walletOperations.connectToContract(contractId)
        }
        assertFalse(kit.isConnected)
        assertNull(kit.contractId)
        assertEquals(1, disconnected.size)
        assertEquals(contractId, disconnected.single().contractId)
    }

    @Test
    fun test_connectToContract_sessionClearFailsDuringRefusal_stillThrowsCodeNotAccepted() = runTest {
        val unacceptedHash = "f".repeat(64)
        val unaccepted = ContractExecutableXdr.WasmHash(HashXdr(Util.hexToBytes(unacceptedHash)))
        val storage = FailingSessionClearStorage()
        storage.saveSession(
            StoredSession(
                credentialId = "cred-a",
                contractId = contractId,
                connectedAt = 0L,
                expiresAt = Long.MAX_VALUE
            )
        )
        val rpc = ScriptedRpc(listOf(contractInstanceEntriesResponseJson(contractId, unaccepted)))
        val kit = buildKit(rpc.server, storage = storage)

        val ex = assertFailsWith<WalletException.CodeNotAccepted> {
            kit.walletOperations.connectToContract(contractId)
        }
        assertEquals(contractId, ex.contractId)
        assertEquals(unacceptedHash, ex.actualWasmHash)
    }

    @Test
    fun test_connectToContract_refusedOnA_keepsStoredSessionOfB() = runTest {
        val walletA = contractId
        val walletB = VERIFIER_A
        val unaccepted = ContractExecutableXdr.WasmHash(HashXdr(Util.hexToBytes("f".repeat(64))))
        val storage = InMemoryStorageAdapter()
        storage.saveSession(
            StoredSession(
                credentialId = "cred-b",
                contractId = walletB,
                connectedAt = 0L,
                expiresAt = Long.MAX_VALUE
            )
        )
        val rpc = ScriptedRpc(listOf(contractInstanceEntriesResponseJson(walletA, unaccepted)))
        val kit = buildKit(rpc.server, storage = storage)
        kit.setConnectedState(null, walletA)

        assertFailsWith<WalletException.CodeNotAccepted> {
            kit.walletOperations.connectToContract(walletA)
        }
        assertFalse(kit.isConnected)
        assertEquals(walletB, storage.getSession()?.contractId)
    }

    @Test
    fun test_connectToContract_freshKitRefusedOnA_removesStoredSessionOfA() = runTest {
        val unaccepted = ContractExecutableXdr.WasmHash(HashXdr(Util.hexToBytes("f".repeat(64))))
        val storage = InMemoryStorageAdapter()
        storage.saveSession(
            StoredSession(
                credentialId = "cred-a",
                contractId = contractId,
                connectedAt = 0L,
                expiresAt = Long.MAX_VALUE
            )
        )
        val rpc = ScriptedRpc(listOf(contractInstanceEntriesResponseJson(contractId, unaccepted)))
        val kit = buildKit(rpc.server, storage = storage)

        assertFailsWith<WalletException.CodeNotAccepted> {
            kit.walletOperations.connectToContract(contractId)
        }
        assertFalse(kit.isConnected)
        assertNull(storage.getSession())
    }

    @Test
    fun test_connectToContract_undecodableInstanceEntry_throwsSubmissionFailedAndKeepsConnectionAndSession() = runTest {
        val storage = InMemoryStorageAdapter()
        storage.saveSession(
            StoredSession(
                credentialId = "cred-a",
                contractId = contractId,
                connectedAt = 0L,
                expiresAt = Long.MAX_VALUE
            )
        )
        val rpc = ScriptedRpc(listOf(ledgerEntriesResponseJson("AAAAYw==")))
        val kit = buildKit(rpc.server, storage = storage)
        kit.setConnectedState("cred-a", contractId)

        val disconnected = mutableListOf<SmartAccountEvent.WalletDisconnected>()
        val headlessConnected = mutableListOf<SmartAccountEvent.HeadlessConnected>()
        kit.events.on<SmartAccountEvent.WalletDisconnected> { disconnected.add(it) }
        kit.events.on<SmartAccountEvent.HeadlessConnected> { headlessConnected.add(it) }

        val ex = assertFailsWith<TransactionException.SubmissionFailed> {
            kit.walletOperations.connectToContract(contractId)
        }
        assertEquals(SmartAccountErrorCode.TRANSACTION_SUBMISSION_FAILED, ex.code)
        assertEquals(
            "Transaction submission failed: Contract lookup failed for $contractId: failed to decode the instance entry",
            ex.message
        )
        assertIs<IllegalArgumentException>(ex.cause)
        assertTrue(kit.isConnected)
        assertEquals(contractId, kit.contractId)
        assertEquals("cred-a", kit.credentialId)
        assertEquals(contractId, storage.getSession()?.contractId)
        assertEquals("cred-a", storage.getSession()?.credentialId)
        assertEquals(0, disconnected.size)
        assertEquals(0, headlessConnected.size)
    }

    @Test
    fun test_connectToContract_freshKit_undecodableInstanceEntry_throwsSubmissionFailedAndStaysDisconnected() = runTest {
        // An entry type the SDK does not know and an account entry with invalid UTF-8 fail with
        // different decoder exceptions; both reach the caller as the same typed error.
        val cases = listOf(
            "AAAAYw==" to IllegalArgumentException::class,
            invalidUtf8AccountEntryXdrBase64() to CharacterCodingException::class
        )
        for ((entryXdr, causeType) in cases) {
            val storage = InMemoryStorageAdapter()
            storage.saveSession(
                StoredSession(
                    credentialId = "cred-a",
                    contractId = contractId,
                    connectedAt = 0L,
                    expiresAt = Long.MAX_VALUE
                )
            )
            val rpc = ScriptedRpc(listOf(ledgerEntriesResponseJson(entryXdr)))
            val kit = buildKit(rpc.server, storage = storage)

            val disconnected = mutableListOf<SmartAccountEvent.WalletDisconnected>()
            val headlessConnected = mutableListOf<SmartAccountEvent.HeadlessConnected>()
            kit.events.on<SmartAccountEvent.WalletDisconnected> { disconnected.add(it) }
            kit.events.on<SmartAccountEvent.HeadlessConnected> { headlessConnected.add(it) }

            val ex = assertFailsWith<TransactionException.SubmissionFailed> {
                kit.walletOperations.connectToContract(contractId)
            }
            assertEquals(SmartAccountErrorCode.TRANSACTION_SUBMISSION_FAILED, ex.code)
            assertEquals(
                "Transaction submission failed: Contract lookup failed for $contractId: failed to decode the instance entry",
                ex.message
            )
            assertTrue(causeType.isInstance(ex.cause), "Expected a $causeType cause, got ${ex.cause}")
            assertFalse(kit.isConnected)
            assertNull(kit.contractId)
            assertNull(kit.credentialId)
            assertEquals(contractId, storage.getSession()?.contractId)
            assertEquals("cred-a", storage.getSession()?.credentialId)
            assertEquals(0, disconnected.size)
            assertEquals(0, headlessConnected.size)
        }
    }
}
