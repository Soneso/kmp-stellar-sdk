//
//  CredentialManagerTest.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.unitTests.smartaccount.oz

import com.soneso.stellar.sdk.KeyPair
import kotlin.coroutines.cancellation.CancellationException
import com.soneso.stellar.sdk.unitTests.smartaccount.assertCallerCancellation
import com.soneso.stellar.sdk.unitTests.smartaccount.assertCancellationBoundaries
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.currentTimeMillis
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.smartaccount.core.*
import com.soneso.stellar.sdk.smartaccount.oz.*
import com.soneso.stellar.sdk.unitTests.smartaccount.ConnectWorld
import com.soneso.stellar.sdk.unitTests.smartaccount.MockWebAuthnProvider
import com.soneso.stellar.sdk.unitTests.smartaccount.CreationTx
import com.soneso.stellar.sdk.unitTests.smartaccount.TEST_ACCOUNT_WASM
import com.soneso.stellar.sdk.unitTests.smartaccount.TEST_PASSKEY_PUBLIC_KEY
import com.soneso.stellar.sdk.unitTests.smartaccount.TEST_VERIFIER
import com.soneso.stellar.sdk.unitTests.smartaccount.buildConstantResponseMockServer
import com.soneso.stellar.sdk.unitTests.smartaccount.buildNoRpcMockServer
import com.soneso.stellar.sdk.unitTests.smartaccount.contextRuleScVal
import com.soneso.stellar.sdk.unitTests.smartaccount.contractInstanceEntriesResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.creationTx
import com.soneso.stellar.sdk.unitTests.smartaccount.emptyLedgerEntriesResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.passkeySignerScVal
import com.soneso.stellar.sdk.rpc.exception.SorobanRpcException
import com.soneso.stellar.sdk.scval.Scv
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Unit tests for [OZCredentialManager].
 *
 * The credential lifecycle operations under test:
 * - getAllCredentials / getPendingCredentials
 * - saveCredential (direct save without duplicate check)
 * - updateNickname / updateCredential
 * - deleteCredential
 * - createPendingCredential with duplicate ID
 * - clearAll
 * - getCredentialsByContract
 * - getForConnectedWallet
 * - sync / syncAll against on-chain state, and the sync gate of deleteCredential
 * - the storage failure translation every public method performs
 *
 * Tests are hermetic: storage is either an [InMemoryStorageAdapter] or a
 * [FaultyStorageAdapter] that injects failures, and the RPC, Horizon and indexer calls made by
 * [OZCredentialManager.sync] are served by Ktor MockEngines ([ConnectWorld]).
 */
class CredentialManagerTest {
    @Test
    fun testCredentialWrites_cancelledOnEntry_keepStoredData() = runTest {
        // Guards: the entry boundary protects writes without an earlier suspension.
        for (clear in listOf(false, true)) {
            val storage = InMemoryStorageAdapter()
            val previous = storedCredential("previous")
            storage.save(previous)
            val kit = createKitWith(storage)
            assertCallerCancellation { cancel ->
                cancel()
                if (clear) kit.credentialManager.clearAll()
                else kit.credentialManager.saveCredential("new", testPublicKey())
            }
            assertEquals(listOf(previous), storage.getAll())
            kit.close()
        }
    }


    @Test
    fun testSync_cancelledReply_keepsCredential() = runTest {
        assertCancelledCredentialLookup(deployed = true)
    }

    @Test
    fun testDeleteCredential_cancelledEmptyReply_keepsCredential() = runTest {
        // Guard: the public sync boundary already stops the delete after an empty reply.
        assertCancelledCredentialLookup(deployed = false)
    }

    private suspend fun assertCancelledCredentialLookup(deployed: Boolean) {
        var cancel: () -> Unit = {}
        val storage = InMemoryStorageAdapter()
        // Without a contract the record is synced at the configured deployer's derived address.
        val credential = storedCredential("credentialAA", contractId = null)
        storage.save(credential)
        val reply = if (deployed) contractInstanceEntriesResponseJson(deployedContractId) else emptyLedgerEntriesResponseJson()
        val kit = createKitWith(storage, buildConstantResponseMockServer(reply) { cancel() })
        assertCallerCancellation { cancelCall ->
            cancel = cancelCall
            if (deployed) kit.credentialManager.sync(credential.credentialId)
            else kit.credentialManager.deleteCredential(credential.credentialId)
        }
        assertEquals(credential, storage.get(credential.credentialId))
        kit.close()
    }

    @Test
    fun testSync_dependencyCancellationWithActiveCaller_isThrownAndKeepsCredential() = runTest {
        val storage = InMemoryStorageAdapter()
        val credential = storedCredential("credentialAA", contractId = null)
        storage.save(credential)
        val kit = createKitWith(storage, buildConstantResponseMockServer(
            contractInstanceEntriesResponseJson(deployedContractId)
        ) { throw CancellationException("RPC cancelled") })
        assertFailsWith<CancellationException> { kit.credentialManager.sync("credentialAA") }
        assertEquals(credential, storage.get("credentialAA"))
        kit.close()
    }

    @Test
    fun testCreatePendingCredential_cancelledDuplicateRead_doesNotSave() = runTest {
        var cancel: () -> Unit = {}
        var saves = 0
        val storage = object : StorageAdapter by InMemoryStorageAdapter() {
            override suspend fun get(credentialId: String): StoredCredential? { cancel(); return null }
            override suspend fun save(credential: StoredCredential) { saves++ }
        }
        val kit = createKitWith(storage)
        assertCallerCancellation { cancelCall ->
            cancel = cancelCall
            kit.credentialManager.createPendingCredential("credentialAA", testPublicKey(), deployedContractId)
        }
        assertEquals(0, saves)
        kit.close()
    }

    @Test
    fun testUpdateNickname_cancelledRead_doesNotWrite() = runTest {
        for (answer in listOf("credentialAA", "null", "error")) {
            var cancel: () -> Unit = {}
            var writes = 0
            val storage = object : StorageAdapter by InMemoryStorageAdapter() {
                override suspend fun get(credentialId: String): StoredCredential? {
                    cancel()
                    // Null and error are guards for the public boundary.
                    return when (answer) {
                        "null" -> null
                        "error" -> throw IllegalStateException("read failed")
                        else -> storedCredential(credentialId)
                    }
                }
                override suspend fun update(credentialId: String, updates: StoredCredentialUpdate) { writes++ }
            }
            val kit = createKitWith(storage)
            assertCallerCancellation { cancelCall -> cancel = cancelCall; kit.credentialManager.updateNickname("credentialAA", "new") }
            assertEquals(0, writes, answer)
            kit.close()
        }
    }


    @Test
    fun testCallerCancellationBoundaries() = runTest {
        val disconnected = createKit()
        try {
            assertCallerCancellation { cancel -> cancel(); disconnected.credentialManager.getForConnectedWallet() }
        } finally {
            disconnected.close()
        }
        // Connected lookup is a delegating guard; the disconnected fast path above pins entry cancellation.
        assertCancellationBoundaries(
            "createPendingCredential" to { f -> f.kit.credentialManager.createPendingCredential("credentialAA", f.publicKey, f.contract) },
            "saveCredential" to { f -> f.kit.credentialManager.saveCredential("credentialAA", f.publicKey) },
            "sync" to { f -> f.kit.credentialManager.sync("credentialAA") },
            "syncAll" to { f -> f.kit.credentialManager.syncAll() },
            "deleteCredential" to { f -> f.kit.credentialManager.deleteCredential("credentialAA") },
            "getCredential" to { f -> f.kit.credentialManager.getCredential("credentialAA") },
            "getCredentialsByContract" to { f -> f.kit.credentialManager.getCredentialsByContract(f.contract) },
            "getAllCredentials" to { f -> f.kit.credentialManager.getAllCredentials() },
            "getForConnectedWallet" to { f -> f.kit.credentialManager.getForConnectedWallet() },
            "getPendingCredentials" to { f -> f.kit.credentialManager.getPendingCredentials() },
            "updateNickname" to { f -> f.kit.credentialManager.updateNickname("credentialAA", "new") },
            "clearAll" to { f -> f.kit.credentialManager.clearAll() }
        )
    }

    // MARK: - Test Fixtures

    private suspend fun createKit(): OZSmartAccountKit {
        val config = OZSmartAccountConfig(
            rpcUrl = "https://soroban-testnet.stellar.org",
            networkPassphrase = Network.TESTNET.networkPassphrase,
            accountWasmHash = "1b5f4534a76322da2ad7c745f6900857a6802b0ca79850c35a03561df997785a",
            webauthnVerifierAddress = "CAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD2KM"
        )
        return OZSmartAccountKit.create(config)
    }

    /**
     * Builds a kit over [storage] whose Soroban RPC traffic is served by [server].
     * The default server fails on any request, which proves a path never reaches the network.
     */
    private fun createKitWith(
        storage: StorageAdapter,
        server: SorobanServer = buildNoRpcMockServer()
    ): OZSmartAccountKit {
        val config = OZSmartAccountConfig(
            rpcUrl = "https://soroban-testnet.stellar.org",
            networkPassphrase = Network.TESTNET.networkPassphrase,
            accountWasmHash = "1b5f4534a76322da2ad7c745f6900857a6802b0ca79850c35a03561df997785a",
            webauthnVerifierAddress = "CAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD2KM",
            storage = storage
        )
        return OZSmartAccountKit.createWithServer(config, server)
    }

    /**
     * A [SorobanServer] whose every call answers with a JSON-RPC error, standing in for an
     * RPC endpoint that is reachable but unable to serve the contract-instance lookup.
     */
    private fun rpcErrorMockServer(): SorobanServer {
        val mockEngine = MockEngine { _ ->
            respond(
                content = ByteReadChannel(
                    """{"jsonrpc":"2.0","id":"test-id","error":{"code":-32603,"message":"internal error"}}"""
                ),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val client = HttpClient(mockEngine) {
            install(ContentNegotiation) {
                json(Json {
                    ignoreUnknownKeys = true
                    isLenient = true
                    encodeDefaults = false
                })
            }
        }
        return SorobanServer("https://soroban-testnet.stellar.org", client)
    }

    /** The P-256 generator point in uncompressed form, a key on the curve. */
    private fun testPublicKey(): ByteArray = Util.hexToBytes(
        "04" + "6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296" +
            "4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5"
    )

    private fun storedCredential(
        id: String,
        contractId: String? = deployedContractId,
        isPrimary: Boolean = false,
        deploymentStatus: CredentialDeploymentStatus = CredentialDeploymentStatus.PENDING
    ): StoredCredential = StoredCredential(
        credentialId = id,
        publicKey = testPublicKey(),
        contractId = contractId,
        deploymentStatus = deploymentStatus,
        createdAt = 1700000000000L,
        isPrimary = isPrimary
    )

    private val testContractId = "CBCD1234" + "A".repeat(48)

    private val testBirthWasmHash = "1b5f4534a76322da2ad7c745f6900857a6802b0ca79850c35a03561df997785a"

    /** A well-formed contract address, required wherever an address is parsed for RPC. */
    private val deployedContractId = VERIFIER_B

    // MARK: - getAllCredentials Tests

    @Test
    fun testGetAllCredentials_emptyStorage() = runTest {
        val kit = createKit()
        val all = kit.credentialManager.getAllCredentials()
        assertTrue(all.isEmpty())
    }

    @Test
    fun testGetAllCredentials_multipleCredentials() = runTest {
        val kit = createKit()

        kit.credentialManager.createPendingCredential(
            credentialId = "cred-1AA",
            publicKey = testPublicKey(),
            contractId = testContractId
        )
        kit.credentialManager.createPendingCredential(
            credentialId = "cred-2AA",
            publicKey = testPublicKey(),
            contractId = testContractId
        )

        val all = kit.credentialManager.getAllCredentials()
        assertEquals(2, all.size)

        val ids = all.map { it.credentialId }.toSet()
        assertTrue(ids.contains("cred-1AA"))
        assertTrue(ids.contains("cred-2AA"))
    }

    // MARK: - getPendingCredentials Tests

    @Test
    fun testGetPendingCredentials_returnsOccupiedButNotDeployed() = runTest {
        val kit = createKit()
        kit.getStorage().save(storedCredential("cred-occupied", deploymentStatus = CredentialDeploymentStatus.OCCUPIED))
        kit.getStorage().save(
            storedCredential("cred-deployedAAA", deploymentStatus = CredentialDeploymentStatus.DEPLOYED)
                .copy(birthWasmHash = testBirthWasmHash)
        )

        assertEquals(listOf("cred-occupied"), kit.credentialManager.getPendingCredentials().map { it.credentialId })
    }

    @Test
    fun testGetPendingCredentials_returnsPendingAndFailed() = runTest {
        val kit = createKit()

        kit.credentialManager.createPendingCredential(
            credentialId = "cred-pending",
            publicKey = testPublicKey(),
            contractId = testContractId
        )
        kit.credentialManager.createPendingCredential(
            credentialId = "cred-failedA",
            publicKey = testPublicKey(),
            contractId = "CXYZ5678" + "B".repeat(48)
        )
        kit.getStorage().update(
            "cred-failedA",
            StoredCredentialUpdate(
                deploymentStatus = CredentialDeploymentStatus.FAILED,
                deploymentError = "Insufficient balance"
            )
        )

        val pending = kit.credentialManager.getPendingCredentials()
        assertEquals(2, pending.size)

        val pendingIds = pending.map { it.credentialId }.toSet()
        assertTrue(pendingIds.contains("cred-pending"))
        assertTrue(pendingIds.contains("cred-failedA"))

        val failedCred = pending.first { it.credentialId == "cred-failedA" }
        assertEquals(CredentialDeploymentStatus.FAILED, failedCred.deploymentStatus)
    }

    @Test
    fun testGetPendingCredentials_emptyWhenNoPending() = runTest {
        val kit = createKit()
        val pending = kit.credentialManager.getPendingCredentials()
        assertTrue(pending.isEmpty())
    }

    // MARK: - saveCredential Tests

    @Test
    fun testSaveCredential_persistsInStorage() = runTest {
        val kit = createKit()

        val saved = kit.credentialManager.saveCredential(
            credentialId = "saved-credAA",
            publicKey = testPublicKey(),
            nickname = "My MacBook",
            contractId = testContractId
        )

        assertEquals("saved-credAA", saved.credentialId)
        assertEquals("My MacBook", saved.nickname)
        assertEquals(CredentialDeploymentStatus.PENDING, saved.deploymentStatus)

        val retrieved = kit.credentialManager.getCredential("saved-credAA")
        assertNotNull(retrieved)
        assertEquals("My MacBook", retrieved.nickname)
    }

    @Test
    fun testSaveCredential_emptyCredentialIdThrows() = runTest {
        val kit = createKit()

        assertFailsWith<ValidationException.InvalidInput> {
            kit.credentialManager.saveCredential(
                credentialId = "",
                publicKey = testPublicKey()
            )
        }
    }

    @Test
    fun testSaveCredential_invalidPublicKeySizeThrows() = runTest {
        val kit = createKit()

        assertFailsWith<ValidationException.InvalidInput> {
            kit.credentialManager.saveCredential(
                credentialId = "invalid-key-cred",
                publicKey = ByteArray(32) // Wrong size
            )
        }
    }

    @Test
    fun testCredentialWriters_refuseKeysOffTheUncompressedForm() = runTest {
        val kit = createKit()
        val key = testPublicKey()
        val invalidKeys = mapOf(
            "0x02 prefix" to byteArrayOf(0x02) + key.copyOfRange(1, 65),
            "off the curve" to key.copyOf().also { it[64] = (it[64] + 1).toByte() },
            "66 bytes" to key + byteArrayOf(0x00),
            "64 bytes" to key.copyOf(64)
        )
        for ((name, invalid) in invalidKeys) {
            val saveError = assertFailsWith<ValidationException.InvalidInput>(name) {
                kit.credentialManager.saveCredential(credentialId = "cred-pending", publicKey = invalid)
            }
            assertTrue(saveError.message.contains("publicKey"), name)
            assertFailsWith<ValidationException.InvalidInput>(name) {
                kit.credentialManager.createPendingCredential("cred-pending", invalid, testContractId)
            }
        }
        assertTrue(kit.credentialManager.getAllCredentials().isEmpty())
    }

    @Test
    fun testSaveCredential_doesNotOverwriteAnApprovedRecord() = runTest {
        val kit = createKit()
        val approved = storedCredential("cred-pending", deploymentStatus = CredentialDeploymentStatus.DEPLOYED)
            .copy(birthWasmHash = testBirthWasmHash, isPrimary = true)
        kit.getStorage().save(approved)

        val ex = assertFailsWith<CredentialException.AlreadyExists> {
            kit.credentialManager.saveCredential(credentialId = "cred-pending", publicKey = testPublicKey())
        }
        assertEquals(SmartAccountErrorCode.CREDENTIAL_ALREADY_EXISTS, ex.code)
        assertEquals(approved, kit.getStorage().get("cred-pending"))
    }

    @Test
    fun testSaveCredential_replacesAnUnapprovedRecord() = runTest {
        val kit = createKit()
        kit.getStorage().save(storedCredential("cred-pending", deploymentStatus = CredentialDeploymentStatus.FAILED))

        kit.credentialManager.saveCredential(credentialId = "cred-pending", publicKey = testPublicKey(), nickname = "new")

        val stored = kit.getStorage().get("cred-pending")
        assertEquals(CredentialDeploymentStatus.PENDING, stored?.deploymentStatus)
        assertEquals("new", stored?.nickname)
    }

    // MARK: - Credential ID Spelling

    @Test
    fun testCredentialIds_storedAndReadInTheirUnpaddedForm() = runTest {
        val kit = createKit()

        val saved = kit.credentialManager.saveCredential(credentialId = "AQI=", publicKey = testPublicKey())
        assertEquals("AQI", saved.credentialId)
        assertNotNull(kit.getStorage().get("AQI"))
        assertNull(kit.getStorage().get("AQI="))
        assertEquals("AQI", kit.credentialManager.getCredential("AQI=")?.credentialId)

        assertFailsWith<CredentialException.AlreadyExists> {
            kit.credentialManager.createPendingCredential("AQI", testPublicKey(), testContractId)
        }
    }

    @Test
    fun testCredentialIds_refuseIdsThatAreNotBase64url() = runTest {
        val kit = createKit()
        for (id in listOf("cred-1", "not base64url!!")) {
            assertFailsWith<ValidationException.InvalidInput>(id) { kit.credentialManager.getCredential(id) }
            assertFailsWith<ValidationException.InvalidInput>(id) {
                kit.credentialManager.saveCredential(credentialId = id, publicKey = testPublicKey())
            }
        }
    }

    @Test
    fun testCredentialIds_recordUnderPaddedSpellingMovesOnTheNextWrite() = runTest {
        val kit = createKit()
        // A record an app stored under the padded spelling before the IDs were canonical
        val legacy = storedCredential("AQI=").copy(nickname = "old", transports = listOf("internal"))
        kit.getStorage().save(legacy)

        assertEquals(legacy.copy(credentialId = "AQI"), kit.credentialManager.getCredential("AQI"))

        kit.credentialManager.updateNickname("AQI", "new")

        assertNull(kit.getStorage().get("AQI="))
        assertEquals(legacy.copy(credentialId = "AQI", nickname = "new"), kit.getStorage().get("AQI"))
    }

    @Test
    fun testCredentialIds_ofTwoSpellingsTheApprovedRecordWins() = runTest {
        val kit = createKit()
        val approvedLegacy = storedCredential("AQI=", deploymentStatus = CredentialDeploymentStatus.DEPLOYED)
            .copy(birthWasmHash = testBirthWasmHash)
        kit.getStorage().save(approvedLegacy)
        kit.getStorage().save(storedCredential("AQI", deploymentStatus = CredentialDeploymentStatus.FAILED))

        assertEquals(approvedLegacy.copy(credentialId = "AQI"), kit.credentialManager.getCredential("AQI"))

        kit.credentialManager.updateNickname("AQI", "kept")
        assertNull(kit.getStorage().get("AQI="))
        assertEquals(approvedLegacy.copy(credentialId = "AQI", nickname = "kept"), kit.getStorage().get("AQI"))
    }

    @Test
    fun testCredentialIds_ofTwoApprovedSpellingsTheCanonicalRecordWins() = runTest {
        val kit = createKit()
        kit.getStorage().save(
            storedCredential("AQI=", deploymentStatus = CredentialDeploymentStatus.DEPLOYED)
                .copy(birthWasmHash = testBirthWasmHash, nickname = "padded")
        )
        val canonical = storedCredential("AQI", deploymentStatus = CredentialDeploymentStatus.DEPLOYED)
            .copy(birthWasmHash = testBirthWasmHash, nickname = "canonical")
        kit.getStorage().save(canonical)

        assertEquals(canonical, kit.credentialManager.getCredential("AQI"))
    }

    @Test
    fun testSaveCredential_deployedRecordWithoutBirthHashIsNotApproved() = runTest {
        // A custom adapter that drops birthWasmHash returns such a record; it holds no approval
        val kit = createKit()
        kit.getStorage().save(storedCredential("cred-pending", deploymentStatus = CredentialDeploymentStatus.DEPLOYED))

        kit.credentialManager.saveCredential(credentialId = "cred-pending", publicKey = testPublicKey())

        assertEquals(CredentialDeploymentStatus.PENDING, kit.getStorage().get("cred-pending")?.deploymentStatus)
    }

    @Test
    fun testCredentialIds_ofTwoUnapprovedSpellingsTheCanonicalRecordWins() = runTest {
        val kit = createKitWith(InMemoryStorageAdapter(), buildConstantResponseMockServer(emptyLedgerEntriesResponseJson()))
        kit.getStorage().save(storedCredential("AQI=", contractId = null, deploymentStatus = CredentialDeploymentStatus.FAILED))
        val canonical = storedCredential("AQI", contractId = null).copy(nickname = "canonical")
        kit.getStorage().save(canonical)

        assertEquals(canonical, kit.credentialManager.getCredential("AQI="))

        kit.credentialManager.deleteCredential("AQI")
        assertNull(kit.getStorage().get("AQI"))
        assertNull(kit.getStorage().get("AQI="))
    }

    // MARK: - updateNickname Tests

    @Test
    fun testUpdateNickname_updatesSuccessfully() = runTest {
        val kit = createKit()

        kit.credentialManager.createPendingCredential(
            credentialId = "nick-credAAA",
            publicKey = testPublicKey(),
            contractId = testContractId
        )

        kit.credentialManager.updateNickname("nick-credAAA", "YubiKey 5")

        val updated = kit.credentialManager.getCredential("nick-credAAA")
        assertNotNull(updated)
        assertEquals("YubiKey 5", updated.nickname)
    }

    @Test
    fun testUpdateNickname_nonExistentThrows() = runTest {
        val kit = createKit()

        assertFailsWith<CredentialException.NotFound> {
            kit.credentialManager.updateNickname("nonexistentA", "Name")
        }
    }

    // MARK: - updateCredential Tests

    @Test
    fun testUpdateCredential_partialUpdate() = runTest {
        val kit = createKit()

        kit.credentialManager.createPendingCredential(
            credentialId = "update-credA",
            publicKey = testPublicKey(),
            contractId = testContractId
        )

        kit.credentialManager.updateCredential(
            "update-credA",
            StoredCredentialUpdate(
                nickname = "Updated Name",
                isPrimary = false
            )
        )

        val updated = kit.credentialManager.getCredential("update-credA")
        assertNotNull(updated)
        assertEquals("Updated Name", updated.nickname)
        assertEquals(false, updated.isPrimary)
        // deploymentStatus should be unchanged
        assertEquals(CredentialDeploymentStatus.PENDING, updated.deploymentStatus)
    }

    @Test
    fun testUpdateCredential_nonExistentThrows() = runTest {
        val kit = createKit()

        assertFailsWith<CredentialException.NotFound> {
            kit.credentialManager.updateCredential(
                "nonexistentA",
                StoredCredentialUpdate(nickname = "Fail")
            )
        }
    }

    // MARK: - createPendingCredential Duplicate ID Tests

    @Test
    fun testCreatePendingCredential_duplicateIdThrows() = runTest {
        val kit = createKit()

        kit.credentialManager.createPendingCredential(
            credentialId = "dup-cred",
            publicKey = testPublicKey(),
            contractId = testContractId
        )

        assertFailsWith<CredentialException.AlreadyExists> {
            kit.credentialManager.createPendingCredential(
                credentialId = "dup-cred",
                publicKey = testPublicKey(),
                contractId = "CXYZ5678" + "B".repeat(48)
            )
        }
    }

    @Test
    fun testCreatePendingCredential_setsIsPrimaryFalse() = runTest {
        val kit = createKit()

        val credential = kit.credentialManager.createPendingCredential(
            credentialId = "primary-cred",
            publicKey = testPublicKey(),
            contractId = testContractId
        )

        assertFalse(credential.isPrimary)
    }

    @Test
    fun testCreatePendingCredential_withTransportsAndDeviceType() = runTest {
        val kit = createKit()

        val credential = kit.credentialManager.createPendingCredential(
            credentialId = "full-credAAA",
            publicKey = testPublicKey(),
            contractId = testContractId,
            transports = listOf("internal", "usb"),
            deviceType = "multiDevice",
            backedUp = true
        )

        assertEquals(listOf("internal", "usb"), credential.transports)
        assertEquals("multiDevice", credential.deviceType)
        assertEquals(true, credential.backedUp)
    }

    // MARK: - clearAll Tests

    @Test
    fun testClearAll_removesAllCredentials() = runTest {
        val kit = createKit()

        kit.credentialManager.createPendingCredential(
            credentialId = "clear-1A",
            publicKey = testPublicKey(),
            contractId = testContractId
        )
        kit.credentialManager.createPendingCredential(
            credentialId = "clear-2A",
            publicKey = testPublicKey(),
            contractId = "CXYZ5678" + "B".repeat(48)
        )

        kit.credentialManager.clearAll()

        val all = kit.credentialManager.getAllCredentials()
        assertTrue(all.isEmpty())
    }

    @Test
    fun testClearAll_emptyStorageDoesNotThrow() = runTest {
        val kit = createKit()
        val result: Unit = kit.credentialManager.clearAll()
        assertEquals(Unit, result)
    }

    @Test
    fun testClearAll_clearsTheSessionOfAnAdapterWhoseClearKeepsIt_andEndsTheConnection() = runTest {
        // A custom adapter's clear() may leave the session.
        val backing = InMemoryStorageAdapter()
        val storage = object : StorageAdapter by backing {
            override suspend fun clear() {
                getAll().forEach { delete(it.credentialId) }
            }
        }
        val kit = createKitWith(storage)
        storage.save(storedCredential("clear-1A"))
        storage.saveSession(StoredSession("clear-1A", deployedContractId, currentTimeMillis(), currentTimeMillis() + 60_000L))
        kit.setConnectedState("clear-1A", deployedContractId)
        val disconnected = mutableListOf<String>()
        kit.events.on<SmartAccountEvent.WalletDisconnected> { disconnected.add(it.contractId) }

        kit.credentialManager.clearAll()

        assertTrue(storage.getAll().isEmpty())
        assertNull(backing.getSession())
        assertFalse(kit.isConnected)
        assertEquals(listOf(deployedContractId), disconnected)
        kit.close()
    }

    @Test
    fun testClearAll_withoutConnection_emitsNoEvent() = runTest {
        val kit = createKitWith(InMemoryStorageAdapter())
        val events = mutableListOf<SmartAccountEvent>()
        kit.events.addListener { events.add(it) }

        kit.credentialManager.clearAll()

        assertTrue(events.isEmpty(), "$events")
        kit.close()
    }

    @Test
    fun testClearAll_failingSessionClear_stillEndsTheConnectionAndThrows() = runTest {
        val storage = FaultyStorageAdapter()
        storage.putDirectly(storedCredential("clear-1A"))
        storage.clearSessionFailure = IllegalStateException("session locked")
        val kit = createKitWith(storage)
        kit.setConnectedState("clear-1A", deployedContractId)

        val error = assertFailsWith<StorageException.WriteFailed> { kit.credentialManager.clearAll() }

        assertEquals("session locked", error.cause?.message)
        assertTrue(storage.getAll().isEmpty(), "The credentials are cleared before the session")
        assertFalse(kit.isConnected)
        kit.close()
    }

    // MARK: - getCredentialsByContract Tests

    @Test
    fun testGetCredentialsByContract_filtersCorrectly() = runTest {
        val kit = createKit()
        val contractA = "CAAA1234" + "A".repeat(48)
        val contractB = "CBBB1234" + "B".repeat(48)

        kit.credentialManager.createPendingCredential(
            credentialId = "cred-a1A",
            publicKey = testPublicKey(),
            contractId = contractA
        )
        kit.credentialManager.createPendingCredential(
            credentialId = "cred-a2A",
            publicKey = testPublicKey(),
            contractId = contractA
        )
        kit.credentialManager.createPendingCredential(
            credentialId = "cred-b1A",
            publicKey = testPublicKey(),
            contractId = contractB
        )

        val contractACredentials = kit.credentialManager.getCredentialsByContract(contractA)
        assertEquals(2, contractACredentials.size)

        val contractBCredentials = kit.credentialManager.getCredentialsByContract(contractB)
        assertEquals(1, contractBCredentials.size)
        assertEquals("cred-b1A", contractBCredentials[0].credentialId)
    }

    @Test
    fun testGetCredentialsByContract_noMatchReturnsEmpty() = runTest {
        val kit = createKit()

        kit.credentialManager.createPendingCredential(
            credentialId = "cred-1AA",
            publicKey = testPublicKey(),
            contractId = testContractId
        )

        val result = kit.credentialManager.getCredentialsByContract("NONEXISTENT_CONTRACT")
        assertTrue(result.isEmpty())
    }

    // MARK: - getForConnectedWallet Tests

    @Test
    fun testGetForConnectedWallet_notConnectedReturnsEmpty() = runTest {
        val kit = createKit()

        kit.credentialManager.createPendingCredential(
            credentialId = "cred-1AA",
            publicKey = testPublicKey(),
            contractId = testContractId
        )

        // Kit is not connected, so getForConnectedWallet should return empty
        val result = kit.credentialManager.getForConnectedWallet()
        assertTrue(result.isEmpty())
    }

    @Test
    fun testGetForConnectedWallet_connectedReturnsMatchingCredentials() = runTest {
        val kit = createKit()

        kit.credentialManager.createPendingCredential(
            credentialId = "cred-1AA",
            publicKey = testPublicKey(),
            contractId = testContractId
        )
        kit.credentialManager.createPendingCredential(
            credentialId = "cred-otherAA",
            publicKey = testPublicKey(),
            contractId = "CXYZ5678" + "B".repeat(48)
        )

        kit.setConnectedState("cred-1AA", testContractId)

        val result = kit.credentialManager.getForConnectedWallet()
        assertEquals(1, result.size)
        assertEquals("cred-1AA", result[0].credentialId)
    }

    // MARK: - updateLastUsed Tests

    @Test
    fun testUpdateLastUsed_setsTimestamp() = runTest {
        val kit = createKit()

        kit.credentialManager.createPendingCredential(
            credentialId = "used-credAAA",
            publicKey = testPublicKey(),
            contractId = testContractId
        )

        kit.credentialManager.updateLastUsed("used-credAAA")

        val updated = kit.credentialManager.getCredential("used-credAAA")
        assertNotNull(updated)
        assertNotNull(updated.lastUsedAt)
        assertTrue(updated.lastUsedAt!! > 0)
    }

    // MARK: - saveCredential Contract ID Defaulting

    @Test
    fun testSaveCredential_nullContractId_storedAsEmptyString() = runTest {
        val kit = createKitWith(FaultyStorageAdapter())

        val saved = kit.credentialManager.saveCredential(
            credentialId = "cred-no-contract",
            publicKey = testPublicKey()
        )
        assertEquals("", saved.contractId, "A null contract ID is normalized to an empty string")

        val retrieved = kit.credentialManager.getCredential("cred-no-contract")
        assertNotNull(retrieved)
        assertEquals("", retrieved.contractId)
    }

    // MARK: - sync

    /** The configured deployer of the sync fixtures; its derived address of [syncPasskeyId] is the wallet. */
    private val syncDeployer = KeyPair.fromAccountId("GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7")

    private val syncPasskeyId = ByteArray(16) { (it + 1).toByte() }
    private val syncCredentialId = Util.base64urlEncode(syncPasskeyId)
    private val syncSigner get() = passkeySignerScVal(TEST_PASSKEY_PUBLIC_KEY, syncPasskeyId)

    /** Another valid key, for a record whose key is not the wallet's signer. */
    private val otherPublicKey = MockWebAuthnProvider.testPublicKey(seed = 4)

    /** A world in which the sync passkey created its wallet with [syncDeployer], indexed and in the history. */
    private suspend fun syncWorld(creation: CreationTx? = null): Pair<ConnectWorld, CreationTx> {
        val world = ConnectWorld()
        val created = creation ?: creationTx(syncDeployer, syncPasskeyId)
        world.land(created, listOf(syncSigner))
        world.indexerAnswer = world.indexerJson(syncPasskeyId, listOf(world.candidateJson(created)))
        return world to created
    }

    private fun syncKit(
        world: ConnectWorld,
        storage: StorageAdapter = InMemoryStorageAdapter(),
        indexer: Boolean = true,
        acceptedDeployers: List<String> = emptyList(),
        acceptedBirthWasmHashes: List<String>? = null
    ): OZSmartAccountKit = world.kit(
        OZSmartAccountConfig(
            rpcUrl = "https://soroban-testnet.stellar.org",
            networkPassphrase = Network.TESTNET.networkPassphrase,
            accountWasmHash = TEST_ACCOUNT_WASM,
            webauthnVerifierAddress = TEST_VERIFIER,
            deployerKeypair = syncDeployer,
            storage = storage,
            acceptedDeployers = acceptedDeployers,
            acceptedBirthWasmHashes = acceptedBirthWasmHashes
        ),
        indexer = indexer
    )

    private fun syncRecord(
        contractId: String?,
        status: CredentialDeploymentStatus = CredentialDeploymentStatus.PENDING,
        ruleId: UInt? = null,
        birthWasmHash: String? = null,
        hash: String? = null,
        publicKey: ByteArray = TEST_PASSKEY_PUBLIC_KEY,
        error: String? = null
    ) = StoredCredential(
        credentialId = syncCredentialId, publicKey = publicKey, contractId = contractId, deploymentStatus = status,
        deploymentError = error, createdAt = 1700000000000L, deploymentTransactionHash = hash, contextRuleId = ruleId,
        birthWasmHash = birthWasmHash
    )

    /**
     * Syncs [record] in [world] and returns the result and the record afterwards. The kit stays
     * open: closing it would close the world's shared clients.
     */
    private suspend fun syncOnce(
        world: ConnectWorld,
        record: StoredCredential,
        kit: OZSmartAccountKit = syncKit(world)
    ): Pair<Boolean, StoredCredential?> {
        kit.getStorage().save(record)
        return kit.credentialManager.sync(record.credentialId) to kit.getStorage().get(record.credentialId)
    }

    @Test
    fun testSync_unknownCredential_throwsCredentialNotFound() = runTest {
        val kit = createKitWith(FaultyStorageAdapter())

        val ex = assertFailsWith<CredentialException.NotFound> {
            kit.credentialManager.sync("cred-unknown")
        }
        assertTrue(ex.message.contains("cred-unknown"), "The error must name the credential; got: ${ex.message}")
    }

    @Test
    fun testSync_storageReadFails_throwsStorageReadFailed() = runTest {
        val storage = FaultyStorageAdapter()
        storage.putDirectly(storedCredential("cred-read-failAA"))
        storage.getFailure = IllegalStateException("keychain locked")
        val kit = createKitWith(storage)

        val ex = assertFailsWith<StorageException.ReadFailed> {
            kit.credentialManager.sync("cred-read-failAA")
        }
        assertTrue(ex.message.contains("cred-read-failAA"), "The error must name the key; got: ${ex.message}")
        assertEquals("keychain locked", ex.cause?.message)
    }

    @Test
    fun testSync_recordWithoutContract_isCheckedAtTheConfiguredDeployersAddress() = runTest {
        val (world, creation) = syncWorld()
        val kit = syncKit(world, acceptedDeployers = listOf(KeyPair.random().getAccountId()))

        for (contractId in listOf(null, "")) {
            val (synced, after) = syncOnce(world, syncRecord(contractId), kit)
            assertTrue(synced, "contract '$contractId'")
            assertEquals(contractId, after?.contractId)
        }
        assertEquals(creation.contractId, SmartAccountUtils.deriveContractAddress(syncPasskeyId, syncDeployer.getAccountId(), Network.TESTNET.networkPassphrase))
    }

    @Test
    fun testSync_birthSignerRecord_walletAbsent_isFalseAndKeepsTheRecord() = runTest {
        val world = ConnectWorld()
        val record = syncRecord(creationTx(syncDeployer, syncPasskeyId).contractId, CredentialDeploymentStatus.FAILED, error = "not sent")

        val (synced, after) = syncOnce(world, record)

        assertFalse(synced)
        assertEquals(record, after)
        assertEquals(listOf("rpc:getLedgerEntries"), world.calls)
    }

    @Test
    fun testSync_approvedBirthSignerRecord_readsRuleZeroWithoutHistory() = runTest {
        val (world, creation) = syncWorld()
        val approved = syncRecord(creation.contractId, CredentialDeploymentStatus.DEPLOYED, birthWasmHash = TEST_ACCOUNT_WASM)

        val (present, unchanged) = syncOnce(world, approved)
        assertTrue(present)
        assertEquals(approved, unchanged)
        assertEquals(listOf("rpc:getLedgerEntries", "rpc:simulate:get_context_rule"), world.calls)

        // #3000, an expired rule and a rule without the exact signer give false; the record stays.
        val otherSigner = passkeySignerScVal(otherPublicKey, syncPasskeyId)
        for (rule in listOf<Any>(
            "HostError: Error(Contract, #3000)",
            contextRuleScVal(listOf(syncSigner), validUntil = (world.latestLedger - 1).toUInt()),
            contextRuleScVal(listOf(otherSigner))
        )) {
            world.rules[creation.contractId to 0u] = rule
            val (absent, after) = syncOnce(world, approved)
            assertFalse(absent, "$rule")
            assertEquals(approved, after)
        }
        // valid_until equal to the latest ledger is live.
        world.rules[creation.contractId to 0u] = contextRuleScVal(listOf(syncSigner), validUntil = world.latestLedger.toUInt())
        assertTrue(syncOnce(world, approved).first)
    }

    @Test
    fun testSync_approvedBirthSignerRecord_failedRuleRead_isThrownAndKeepsTheRecord() = runTest {
        val (world, creation) = syncWorld()
        world.rules[creation.contractId to 0u] = "HostError: Error(WasmVm, InvalidAction)"
        val kit = syncKit(world)
        val approved = syncRecord(creation.contractId, CredentialDeploymentStatus.DEPLOYED, birthWasmHash = TEST_ACCOUNT_WASM)
        kit.getStorage().save(approved)

        assertFailsWith<TransactionException.SimulationFailed> { kit.credentialManager.sync(syncCredentialId) }
        assertEquals(approved, kit.getStorage().get(syncCredentialId))
        kit.close()
    }

    /**
     * The unapproved records of the sync passkey at [contractId]: pending, failed, occupied, and a
     * deployed record without `birthWasmHash`.
     */
    private fun unapprovedBirthRecords(contractId: String) = listOf(
        syncRecord(contractId),
        syncRecord(contractId, CredentialDeploymentStatus.FAILED, error = "not sent"),
        syncRecord(contractId, CredentialDeploymentStatus.OCCUPIED, error = "Address occupied"),
        syncRecord(contractId, CredentialDeploymentStatus.DEPLOYED)
    )

    /** This record once its birth verified and its rule read did not throw: failed and occupied return to pending. */
    private fun StoredCredential.afterVerifiedBirth() = when (deploymentStatus) {
        CredentialDeploymentStatus.FAILED, CredentialDeploymentStatus.OCCUPIED ->
            copy(deploymentStatus = CredentialDeploymentStatus.PENDING, deploymentError = null)
        else -> this
    }

    @Test
    fun testSync_unapprovedBirthSignerRecord_verifiedBirthAndLiveRuleZero_isTrueWithoutApproval() = runTest {
        val (world, creation) = syncWorld()
        val kit = syncKit(world)
        for (record in unapprovedBirthRecords(creation.contractId)) {
            val status = record.deploymentStatus
            world.calls.clear()

            val (synced, after) = syncOnce(world, record, kit)

            assertTrue(synced, "$status")
            // No approval is written.
            assertEquals(record.afterVerifiedBirth(), after, "$status")
            assertEquals("rpc:simulate:get_context_rule", world.calls.last(), "$status: ${world.calls}")
            assertTrue("rpc:simulate:verify" !in world.calls, "sync runs no assertion")

            kit.getStorage().save(record)
            val result = kit.credentialManager.syncAll()
            val outcomes = mapOf(syncCredentialId to CredentialSyncOutcome.DEPLOYED)
            assertEquals(SyncResult(deployed = 1, pending = 0, failed = 0, outcomes = outcomes), result, "$status")
            assertEquals(record.afterVerifiedBirth(), kit.getStorage().get(syncCredentialId), "$status")
        }
    }

    @Test
    fun testSync_unapprovedBirthSignerRecord_ruleZeroWithoutTheSigner_isFalseAndAllowsDelete() = runTest {
        val (world, creation) = syncWorld()
        val kit = syncKit(world)
        val cases = listOf<Pair<String, Any>>(
            "signer absent" to contextRuleScVal(listOf(passkeySignerScVal(otherPublicKey, syncPasskeyId))),
            "rule expired" to contextRuleScVal(listOf(syncSigner), validUntil = (world.latestLedger - 1).toUInt()),
            "rule missing" to "HostError: Error(Contract, #3000)",
            "rule undecodable" to Scv.toUint32(0u),
            "signer twice" to contextRuleScVal(listOf(syncSigner, syncSigner))
        )
        for ((case, rule) in cases) {
            world.rules[creation.contractId to 0u] = rule
            for (record in unapprovedBirthRecords(creation.contractId)) {
                val name = "$case, ${record.deploymentStatus}"

                val (synced, after) = syncOnce(world, record, kit)

                assertFalse(synced, name)
                // Failed and occupied records return to pending also when the result is false.
                assertEquals(record.afterVerifiedBirth(), after, name)

                kit.getStorage().save(record)
                val result = kit.credentialManager.syncAll()
                val deployed = record.deploymentStatus == CredentialDeploymentStatus.DEPLOYED
                val outcome = if (deployed) CredentialSyncOutcome.SIGNER_ABSENT else CredentialSyncOutcome.PENDING
                assertEquals(
                    SyncResult(
                        deployed = 0, pending = if (deployed) 0 else 1, failed = 0, signerAbsent = if (deployed) 1 else 0,
                        outcomes = mapOf(syncCredentialId to outcome)
                    ),
                    result, name
                )
                assertEquals(record.afterVerifiedBirth(), kit.getStorage().get(syncCredentialId), name)

                kit.getStorage().save(record)
                kit.credentialManager.deleteCredential(syncCredentialId)
                assertNull(kit.getStorage().get(syncCredentialId), name)
            }
        }
    }

    @Test
    fun testSync_unapprovedBirthSignerRecord_failedRuleRead_isThrownAndRefusesDelete() = runTest {
        val (world, creation) = syncWorld()
        world.rules[creation.contractId to 0u] = "HostError: Error(WasmVm, InvalidAction)"
        // A record of neither kind, stored after the sync passkey's record, shows that syncAll continues.
        val neitherId = Util.base64urlEncode(ByteArray(16) { 0x60 })
        val neither = syncRecord(VERIFIER_B).copy(credentialId = neitherId)
        for (record in unapprovedBirthRecords(creation.contractId)) {
            val status = record.deploymentStatus
            val storage = FaultyStorageAdapter()
            storage.putDirectly(record)
            storage.putDirectly(neither)
            val kit = syncKit(world, storage)

            assertFailsWith<TransactionException.SimulationFailed>("$status") { kit.credentialManager.sync(syncCredentialId) }
            assertEquals(record, storage.get(syncCredentialId), "$status")

            val result = kit.credentialManager.syncAll()
            val outcomes = mapOf(syncCredentialId to CredentialSyncOutcome.ERROR, neitherId to CredentialSyncOutcome.NOT_APPLICABLE)
            assertEquals(
                SyncResult(deployed = 0, pending = 0, failed = 0, notApplicable = 1, outcomes = outcomes, errors = result.errors),
                result, "$status"
            )
            assertEquals(setOf(syncCredentialId), result.errors.keys, "$status")
            assertIs<TransactionException.SimulationFailed>(result.errors.getValue(syncCredentialId), "$status")
            assertEquals(record, storage.get(syncCredentialId), "$status")

            val ex = assertFailsWith<CredentialException.Invalid>("$status") { kit.credentialManager.deleteCredential(syncCredentialId) }
            assertIs<TransactionException.SimulationFailed>(ex.cause, "$status")
            assertEquals(record, storage.get(syncCredentialId), "$status")
            assertEquals(0, storage.writes, "$status: nothing is written")
        }
    }

    @Test
    fun testSync_creationOutsideTheBirthProfile_marksTheRecordOccupied() = runTest {
        val otherPolicies = Scv.toMap(linkedMapOf(Scv.toAddress(com.soneso.stellar.sdk.Address(VERIFIER_B).toSCAddress()) to Scv.toVoid()))
        val cases = listOf(
            "policies" to creationTx(syncDeployer, syncPasskeyId, policies = otherPolicies),
            "build" to creationTx(syncDeployer, syncPasskeyId, wasm = "ab".repeat(32)),
            "signer" to creationTx(syncDeployer, syncPasskeyId, publicKey = otherPublicKey)
        )
        for ((case, creation) in cases) {
            val (world, _) = syncWorld(creation)
            val record = syncRecord(creation.contractId, hash = creation.hash)

            val (synced, after) = syncOnce(world, record)

            assertFalse(synced, case)
            assertEquals(CredentialDeploymentStatus.OCCUPIED, after?.deploymentStatus, case)
            assertTrue(after?.deploymentError?.contains(creation.contractId) == true, "$case: ${after?.deploymentError}")
            assertTrue("rpc:simulate:get_context_rule" !in world.calls, "$case: a contradiction skips the rule read")
        }
    }

    @Test
    fun testSync_occupiedRecord_recoversWhenTheConfigurationAcceptsTheBuild() = runTest {
        val wasm = "ab".repeat(32)
        val (world, creation) = syncWorld(creationTx(syncDeployer, syncPasskeyId, wasm = wasm))
        val occupied = syncRecord(creation.contractId, CredentialDeploymentStatus.OCCUPIED, hash = creation.hash, error = "Address occupied")

        val (synced, after) = syncOnce(world, occupied, syncKit(world, acceptedBirthWasmHashes = listOf(TEST_ACCOUNT_WASM, wasm)))

        assertTrue(synced)
        assertEquals(occupied.copy(deploymentStatus = CredentialDeploymentStatus.PENDING, deploymentError = null), after)
    }

    @Test
    fun testSync_birthNotCheckable_isThrownAndKeepsTheRecord() = runTest {
        val (world, creation) = syncWorld()
        val record = syncRecord(creation.contractId, CredentialDeploymentStatus.FAILED, error = "not sent")
        // A claim that names another ledger, no creation hash without an indexer, and an indexer behind.
        val claimMismatch = world.indexerJson(syncPasskeyId, listOf(world.candidateJson(creation, ledger = 901)))
        val behind = world.indexerJson(syncPasskeyId, emptyList(), indexedThroughLedger = world.latestLedger - 10)
        for ((case, setup) in listOf<Pair<String, (ConnectWorld) -> Boolean>>(
            "claim mismatch" to { w -> w.indexerAnswer = claimMismatch; true },
            "no hash, no indexer" to { _ -> false },
            "indexer behind" to { w -> w.indexerAnswer = behind; true }
        )) {
            val indexer = setup(world)
            val kit = syncKit(world, indexer = indexer)
            kit.getStorage().save(record)
            val error = assertFailsWith<WalletException>(case) { kit.credentialManager.sync(syncCredentialId) }
            when (case) {
                "claim mismatch" -> assertEquals(WalletProvenanceReason.CLAIM_MISMATCH, assertIs<WalletException.ProvenanceUnverified>(error).reason)
                "no hash, no indexer" -> assertEquals(WalletProvenanceReason.CREATION_HASH_UNKNOWN, assertIs<WalletException.ProvenanceUnverified>(error).reason)
                else -> assertIs<WalletException.IndexerBehind>(error)
            }
            assertEquals(record, kit.getStorage().get(syncCredentialId), case)
        }
    }

    @Test
    fun testSync_failedRequest_isThrownAndKeepsTheRecord() = runTest {
        val storage = FaultyStorageAdapter()
        val record = storedCredential("cred-rpc-errorAA", contractId = null)
        storage.putDirectly(record)
        val kit = createKitWith(storage, rpcErrorMockServer())

        assertFailsWith<SorobanRpcException> { kit.credentialManager.sync("cred-rpc-errorAA") }
        assertEquals(record, kit.credentialManager.getCredential("cred-rpc-errorAA"))
    }

    @Test
    fun testSync_secondaryRecord_walletAbsent_isFalse() = runTest {
        val world = ConnectWorld()
        val record = syncRecord(VERIFIER_B, ruleId = 1u, birthWasmHash = TEST_ACCOUNT_WASM)

        val (synced, after) = syncOnce(world, record)

        assertFalse(synced)
        assertEquals(record, after)
        assertEquals(listOf("rpc:getLedgerEntries"), world.calls)
    }

    @Test
    fun testSync_secondaryRecord_signerPresent_approvesAnAdditionMarker() = runTest {
        val (world, creation) = syncWorld(creationTx(syncDeployer, ByteArray(16) { 9 }))
        world.rules[creation.contractId to 2u] = contextRuleScVal(listOf(syncSigner), id = 2u)
        for (status in listOf(CredentialDeploymentStatus.PENDING, CredentialDeploymentStatus.FAILED, CredentialDeploymentStatus.DEPLOYED)) {
            val record = syncRecord(creation.contractId, status, ruleId = 2u, birthWasmHash = TEST_ACCOUNT_WASM, hash = "aa".repeat(32))

            val (synced, after) = syncOnce(world, record)

            assertTrue(synced, "$status")
            // A present signer wins over a failed addition.
            assertEquals(record.copy(deploymentStatus = CredentialDeploymentStatus.DEPLOYED, deploymentError = null), after, "$status")
        }
        assertTrue("rpc:getTransaction" !in world.calls, "A present signer needs no addition read")
    }

    @Test
    fun testSync_secondaryRecord_signerAbsent_marksAFailedAdditionFailed() = runTest {
        val (world, creation) = syncWorld(creationTx(syncDeployer, ByteArray(16) { 9 }))
        val additionHash = "ad".repeat(32)
        val marker = syncRecord(creation.contractId, ruleId = 2u, birthWasmHash = TEST_ACCOUNT_WASM, hash = additionHash)

        // No rule 2 (#3000): the addition's own outcome decides.
        world.rpcTransactions[additionHash] = world.rpcTransactionJson(creation.envelopeXdr, 950, status = "FAILED")
        val (failed, afterFailed) = syncOnce(world, marker)
        assertFalse(failed)
        assertEquals(CredentialDeploymentStatus.FAILED, afterFailed?.deploymentStatus)
        assertTrue(afterFailed?.deploymentError?.contains(additionHash) == true, "${afterFailed?.deploymentError}")

        world.rpcTransactions[additionHash] = world.rpcTransactionJson(creation.envelopeXdr, 950)
        assertEquals(marker, syncOnce(world, marker).second, "A successful addition leaves the record pending")
        val withoutHash = marker.copy(deploymentTransactionHash = null)
        assertEquals(withoutHash, syncOnce(world, withoutHash).second, "Without a stored addition the record stays")

        // Neither the RPC nor Horizon holds the addition: its outcome is unknown.
        world.rpcTransactions.remove(additionHash)
        assertEquals(marker, syncOnce(world, marker).second)
        assertTrue("horizon" in world.calls)

        // An approved record is not marked, whatever the addition did.
        val approved = marker.copy(deploymentStatus = CredentialDeploymentStatus.DEPLOYED)
        world.rpcTransactions[additionHash] = world.rpcTransactionJson(creation.envelopeXdr, 950, status = "FAILED")
        assertEquals(approved, syncOnce(world, approved).second)
    }

    @Test
    fun testSync_secondaryRecord_failedAdditionRead_isThrown() = runTest {
        val (world, creation) = syncWorld(creationTx(syncDeployer, ByteArray(16) { 9 }))
        val additionHash = "ad".repeat(32)
        world.horizonTransactions[additionHash] = 500 to """{"status":500,"title":"Internal Server Error"}"""
        val kit = syncKit(world)
        val marker = syncRecord(creation.contractId, ruleId = 2u, birthWasmHash = TEST_ACCOUNT_WASM, hash = additionHash)
        kit.getStorage().save(marker)

        assertFailsWith<Exception> { kit.credentialManager.sync(syncCredentialId) }
        assertEquals(marker, kit.getStorage().get(syncCredentialId))
        kit.close()
    }

    @Test
    fun testSync_recordOfNeitherKind_isFalseWithoutRequest() = runTest {
        val world = ConnectWorld()
        val record = syncRecord(VERIFIER_B, CredentialDeploymentStatus.DEPLOYED, birthWasmHash = TEST_ACCOUNT_WASM)

        val (synced, after) = syncOnce(world, record)

        assertFalse(synced)
        assertEquals(record, after)
        assertTrue(world.calls.isEmpty())
    }

    // MARK: - syncAll

    @Test
    fun testSyncAll_emptyStorage_returnsZeroCounts() = runTest {
        val kit = createKitWith(FaultyStorageAdapter())

        assertEquals(SyncResult(deployed = 0, pending = 0, failed = 0), kit.credentialManager.syncAll())
    }

    @Test
    fun testSyncAll_reportsEveryOutcomeAndContinuesAfterAnError() = runTest {
        val (world, creation) = syncWorld()
        val absent = creationTx(KeyPair.random(), syncPasskeyId).contractId
        val storage = InMemoryStorageAdapter()
        val id = { n: Int -> Util.base64urlEncode(ByteArray(16) { (n * 16 + it).toByte() }) }
        fun record(n: Int, contractId: String?, status: CredentialDeploymentStatus, ruleId: UInt? = null) =
            syncRecord(contractId, status, ruleId, birthWasmHash = TEST_ACCOUNT_WASM.takeIf { status == CredentialDeploymentStatus.DEPLOYED })
                .copy(credentialId = id(n))
        // The passkey of record 1 created the world's wallet; the other records name other wallets.
        storage.save(syncRecord(creation.contractId, CredentialDeploymentStatus.FAILED, error = "x"))
        storage.save(record(2, absent, CredentialDeploymentStatus.PENDING, ruleId = 1u))
        storage.save(record(3, absent, CredentialDeploymentStatus.FAILED, ruleId = 1u))
        storage.save(record(4, absent, CredentialDeploymentStatus.OCCUPIED, ruleId = 1u))
        storage.save(record(5, absent, CredentialDeploymentStatus.DEPLOYED, ruleId = 1u))
        storage.save(record(6, VERIFIER_B, CredentialDeploymentStatus.PENDING))
        world.rules[creation.contractId to 7u] = "HostError: Error(WasmVm, InvalidAction)"
        storage.save(record(7, creation.contractId, CredentialDeploymentStatus.DEPLOYED, ruleId = 7u))
        val kit = syncKit(world, storage)

        val result = kit.credentialManager.syncAll()

        assertEquals(
            mapOf(
                syncCredentialId to CredentialSyncOutcome.DEPLOYED,
                id(2) to CredentialSyncOutcome.PENDING,
                id(3) to CredentialSyncOutcome.FAILED,
                id(4) to CredentialSyncOutcome.OCCUPIED,
                id(5) to CredentialSyncOutcome.SIGNER_ABSENT,
                id(6) to CredentialSyncOutcome.NOT_APPLICABLE,
                id(7) to CredentialSyncOutcome.ERROR
            ),
            result.outcomes
        )
        assertEquals(
            SyncResult(1, 1, 1, occupied = 1, signerAbsent = 1, notApplicable = 1, outcomes = result.outcomes, errors = result.errors),
            result
        )
        assertEquals(setOf(id(7)), result.errors.keys)
        assertIs<TransactionException.SimulationFailed>(result.errors.getValue(id(7)))
        kit.close()
    }

    @Test
    fun testSyncAll_storageReadFails_throwsStorageReadFailed() = runTest {
        val storage = FaultyStorageAdapter()
        storage.getAllFailure = IllegalStateException("keychain locked")
        val kit = createKitWith(storage)

        val ex = assertFailsWith<StorageException.ReadFailed> { kit.credentialManager.syncAll() }
        assertTrue(ex.message.contains("all"), "The error must name the enumeration key; got: ${ex.message}")
        assertEquals("keychain locked", ex.cause?.message)
    }

    @Test
    fun testSyncAll_credentialRemovedMidRun_isReportedAsErrorWithoutAbortingTheRun() = runTest {
        val storage = FaultyStorageAdapter()
        storage.putDirectly(storedCredential("cred-vanishing", contractId = ""))
        storage.putDirectly(storedCredential("cred-survivorAAA", contractId = ""))
        val kit = createKitWith(storage, buildConstantResponseMockServer(emptyLedgerEntriesResponseJson()))

        // Simulate a concurrent deletion between the enumeration and the per-credential read.
        storage.onGet = { id -> if (id == "cred-vanishing") storage.removeDirectly(id) }

        val result = kit.credentialManager.syncAll()
        storage.onGet = null

        assertEquals(CredentialSyncOutcome.PENDING, result.outcomes["cred-survivorAAA"])
        assertEquals(CredentialSyncOutcome.ERROR, result.outcomes["cred-vanishing"])
        assertIs<CredentialException.NotFound>(result.errors["cred-vanishing"])
        assertEquals(1, result.pending)
    }

    @Test
    fun testSyncAll_storedIdThatIsNotBase64url_isReportedAsError() = runTest {
        val storage = InMemoryStorageAdapter()
        storage.save(storedCredential("not base64!", contractId = null))
        val kit = createKitWith(storage)

        val result = kit.credentialManager.syncAll()

        assertEquals(mapOf("not base64!" to CredentialSyncOutcome.ERROR), result.outcomes)
        assertIs<ValidationException.InvalidInput>(result.errors["not base64!"])
        kit.close()
    }

    @Test
    fun testSyncAll_credentialUnderBothSpellings_isSyncedOnce() = runTest {
        val storage = InMemoryStorageAdapter()
        storage.save(storedCredential("AQI=", contractId = null))
        storage.save(storedCredential("AQI", contractId = null))
        val kit = createKitWith(storage, buildConstantResponseMockServer(emptyLedgerEntriesResponseJson()))

        val result = kit.credentialManager.syncAll()

        assertEquals(mapOf("AQI" to CredentialSyncOutcome.PENDING), result.outcomes)
        kit.close()
    }

    // MARK: - deleteCredential

    @Test
    fun testDeleteCredential_storageDeleteFails_throwsStorageWriteFailed() = runTest {
        val storage = FaultyStorageAdapter()
        storage.putDirectly(storedCredential("cred-delete-fail", contractId = ""))
        storage.deleteFailure = IllegalStateException("keychain locked")
        val kit = createKitWith(storage, buildConstantResponseMockServer(emptyLedgerEntriesResponseJson()))

        val ex = assertFailsWith<StorageException.WriteFailed> {
            kit.credentialManager.deleteCredential("cred-delete-fail")
        }
        assertTrue(ex.message.contains("cred-delete-fail"), "The error must name the key; got: ${ex.message}")
        assertEquals("keychain locked", ex.cause?.message)
    }

    @Test
    fun testDeleteCredential_unknownCredential_throwsNotFound() = runTest {
        val kit = createKitWith(FaultyStorageAdapter())

        assertFailsWith<CredentialException.NotFound> { kit.credentialManager.deleteCredential("cred-unknownAAA") }
    }

    @Test
    fun testDeleteCredential_passkeyControllingItsWallet_isRefused() = runTest {
        val (world, creation) = syncWorld()
        val kit = syncKit(world)
        val record = syncRecord(creation.contractId)
        kit.getStorage().save(record)

        val ex = assertFailsWith<CredentialException.Invalid> { kit.credentialManager.deleteCredential(syncCredentialId) }

        assertTrue(ex.message.contains("controls its wallet"), ex.message)
        assertEquals(record, kit.getStorage().get(syncCredentialId))
        kit.close()
    }

    @Test
    fun testDeleteCredential_syncThatThrows_isRefusedUnlessBirthIsPermanentlyUncheckable() = runTest {
        val (world, creation) = syncWorld()
        val record = syncRecord(creation.contractId)
        val claimMismatch = world.indexerJson(syncPasskeyId, listOf(world.candidateJson(creation, ledger = 901)))
        val behind = world.indexerJson(syncPasskeyId, emptyList(), indexedThroughLedger = world.latestLedger - 10)
        val missing = world.indexerJson(syncPasskeyId, emptyList())
        val malformed = """{"schema":1}"""
        // Each case: indexer answer (null without an indexer), whether the history holds the creation, deleted.
        val cases = listOf(
            Triple("claim mismatch", claimMismatch, true) to false,
            Triple("indexer behind", behind, true) to false,
            Triple("indexer malformed", malformed, true) to false,
            Triple("target missing from a current answer", missing, true) to true,
            Triple("no hash, no indexer", null, true) to true,
            Triple("history unavailable", world.indexerJson(syncPasskeyId, listOf(world.candidateJson(creation))), false) to true
        )
        for ((case, deleted) in cases) {
            val (name, answer, history) = case
            world.indexerAnswer = answer
            if (!history) {
                world.rpcTransactions.remove(creation.hash)
                world.rpcTransactions.remove(creation.outerHash)
            }
            val kit = syncKit(world, indexer = answer != null)
            kit.getStorage().save(record)

            if (deleted) {
                kit.credentialManager.deleteCredential(syncCredentialId)
                assertNull(kit.getStorage().get(syncCredentialId), name)
            } else {
                val ex = assertFailsWith<CredentialException.Invalid>(name) { kit.credentialManager.deleteCredential(syncCredentialId) }
                assertIs<WalletException>(ex.cause, name)
                assertEquals(record, kit.getStorage().get(syncCredentialId), name)
            }
        }
    }

    @Test
    fun testDeleteCredential_transportFailure_isRefused() = runTest {
        val storage = FaultyStorageAdapter()
        val record = storedCredential("cred-rpc-errorAA", contractId = null)
        storage.putDirectly(record)
        val kit = createKitWith(storage, rpcErrorMockServer())

        val ex = assertFailsWith<CredentialException.Invalid> { kit.credentialManager.deleteCredential("cred-rpc-errorAA") }

        assertIs<SorobanRpcException>(ex.cause)
        assertEquals(record, kit.credentialManager.getCredential("cred-rpc-errorAA"))
    }

    @Test
    fun testDeleteCredential_unreadableRecord_namesClearAll() = runTest {
        val storage = FaultyStorageAdapter()
        storage.putDirectly(storedCredential("cred-corruptAAA"))
        storage.getFailure = IllegalStateException("cannot decode")
        val kit = createKitWith(storage)

        val ex = assertFailsWith<StorageException.ReadFailed> { kit.credentialManager.deleteCredential("cred-corruptAAA") }

        assertTrue(ex.message.contains("clearAll()"), ex.message)
        assertIs<StorageException.ReadFailed>(ex.cause)
    }

    // MARK: - Storage Failure Translation

    @Test
    fun testCreatePendingCredential_storageSaveFails_throwsStorageWriteFailed() = runTest {
        val storage = FaultyStorageAdapter()
        storage.saveFailure = IllegalStateException("keychain locked")
        val kit = createKitWith(storage)

        val ex = assertFailsWith<StorageException.WriteFailed> {
            kit.credentialManager.createPendingCredential(
                credentialId = "cred-save-failAA",
                publicKey = testPublicKey(),
                contractId = deployedContractId
            )
        }
        assertTrue(ex.message.contains("cred-save-failAA"), "The error must name the key; got: ${ex.message}")
        assertEquals("keychain locked", ex.cause?.message)
    }

    @Test
    fun testSaveCredential_storageSaveFails_throwsStorageWriteFailed() = runTest {
        val storage = FaultyStorageAdapter()
        storage.saveFailure = IllegalStateException("keychain locked")
        val kit = createKitWith(storage)

        val ex = assertFailsWith<StorageException.WriteFailed> {
            kit.credentialManager.saveCredential(
                credentialId = "cred-save-failAA",
                publicKey = testPublicKey()
            )
        }
        assertTrue(ex.message.contains("cred-save-failAA"), "The error must name the key; got: ${ex.message}")
        assertEquals("keychain locked", ex.cause?.message)
    }

    @Test
    fun testUpdateCredential_storageUpdateFails_throwsStorageWriteFailed() = runTest {
        val storage = FaultyStorageAdapter()
        storage.putDirectly(storedCredential("cred-update-fail"))
        storage.updateFailures["cred-update-fail"] = IllegalStateException("write barrier")
        val kit = createKitWith(storage)

        val ex = assertFailsWith<StorageException.WriteFailed> {
            kit.credentialManager.updateCredential(
                "cred-update-fail",
                StoredCredentialUpdate(nickname = "New Name")
            )
        }
        assertTrue(ex.message.contains("cred-update-fail"), "The error must name the key; got: ${ex.message}")
        assertEquals("write barrier", ex.cause?.message)
    }

    @Test
    fun testGetCredentialsByContract_storageReadFails_throwsStorageReadFailed() = runTest {
        val storage = FaultyStorageAdapter()
        storage.getByContractFailure = IllegalStateException("keychain locked")
        val kit = createKitWith(storage)

        val ex = assertFailsWith<StorageException.ReadFailed> {
            kit.credentialManager.getCredentialsByContract(deployedContractId)
        }
        assertTrue(
            ex.message.contains("contract:$deployedContractId"),
            "The error must name the contract-scoped key; got: ${ex.message}"
        )
        assertEquals("keychain locked", ex.cause?.message)

        val seed = KeyPair.random().getSecretSeed()!!.concatToString()
        val error = runCatching { kit.credentialManager.getCredentialsByContract(seed) }.exceptionOrNull()
        assertTrue(error is StorageException.ReadFailed)
        assertTrue(error.message?.contains(seed) == false)
        assertTrue(error.message?.contains("a secret seed (S...)") == true)
    }

    @Test
    fun testGetAllCredentials_storageReadFails_throwsStorageReadFailed() = runTest {
        val storage = FaultyStorageAdapter()
        storage.getAllFailure = IllegalStateException("keychain locked")
        val kit = createKitWith(storage)

        val ex = assertFailsWith<StorageException.ReadFailed> { kit.credentialManager.getAllCredentials() }
        assertTrue(ex.message.contains("all"), "The error must name the enumeration key; got: ${ex.message}")
        assertEquals("keychain locked", ex.cause?.message)
    }

    @Test
    fun testGetPendingCredentials_storageReadFails_throwsStorageReadFailed() = runTest {
        val storage = FaultyStorageAdapter()
        storage.getAllFailure = IllegalStateException("keychain locked")
        val kit = createKitWith(storage)

        val ex = assertFailsWith<StorageException.ReadFailed> { kit.credentialManager.getPendingCredentials() }
        assertTrue(ex.message.contains("all"), "The error must name the enumeration key; got: ${ex.message}")
        assertEquals("keychain locked", ex.cause?.message)
    }

    @Test
    fun testClearAll_storageClearFails_throwsStorageWriteFailed() = runTest {
        val storage = FaultyStorageAdapter()
        storage.clearFailure = IllegalStateException("keychain locked")
        val kit = createKitWith(storage)

        val ex = assertFailsWith<StorageException.WriteFailed> { kit.credentialManager.clearAll() }
        assertTrue(ex.message.contains("all"), "The error must name the clear-all key; got: ${ex.message}")
        assertEquals("keychain locked", ex.cause?.message)
    }
}

/**
 * A [StorageAdapter] whose every operation can be made to raise an arbitrary failure,
 * used to drive the failure-translation branches of [OZCredentialManager].
 *
 * Failures are plain [IllegalStateException]s rather than [StorageException]s so the manager
 * has to wrap them itself.
 */
private class FaultyStorageAdapter : StorageAdapter {

    private val credentials = mutableMapOf<String, StoredCredential>()
    private var session: StoredSession? = null

    var saveFailure: Throwable? = null
    var getFailure: Throwable? = null
    var getAllFailure: Throwable? = null
    var getByContractFailure: Throwable? = null
    var deleteFailure: Throwable? = null
    var clearFailure: Throwable? = null
    var clearSessionFailure: Throwable? = null

    /** Failures raised by [update], keyed by the credential ID whose update should fail. */
    val updateFailures = mutableMapOf<String, Throwable>()

    /** Invoked before every [get], letting a test mutate the store mid-operation. */
    var onGet: ((String) -> Unit)? = null

    /** The number of [save], [delete] and [update] calls. */
    var writes = 0

    override suspend fun save(credential: StoredCredential) {
        writes++
        saveFailure?.let { throw it }
        credentials[credential.credentialId] = credential
    }

    override suspend fun get(credentialId: String): StoredCredential? {
        onGet?.invoke(credentialId)
        getFailure?.let { throw it }
        return credentials[credentialId]
    }

    override suspend fun getByContract(contractId: String): List<StoredCredential> {
        getByContractFailure?.let { throw it }
        return credentials.values.filter { it.contractId == contractId }
    }

    override suspend fun getAll(): List<StoredCredential> {
        getAllFailure?.let { throw it }
        return credentials.values.toList()
    }

    override suspend fun delete(credentialId: String) {
        writes++
        deleteFailure?.let { throw it }
        credentials.remove(credentialId)
    }

    override suspend fun update(credentialId: String, updates: StoredCredentialUpdate) {
        writes++
        updateFailures[credentialId]?.let { throw it }
        val credential = credentials[credentialId] ?: throw CredentialException.notFound(credentialId)
        credentials[credentialId] = credential.applyUpdate(updates)
    }

    override suspend fun clear() {
        clearFailure?.let { throw it }
        credentials.clear()
        session = null
    }

    override suspend fun saveSession(session: StoredSession) {
        this.session = session
    }

    override suspend fun getSession(): StoredSession? = session?.takeIf { !it.isExpired }

    override suspend fun clearSession() {
        clearSessionFailure?.let { throw it }
        session = null
    }

    /** Seeds a credential without going through the failure-injecting [save]. */
    fun putDirectly(credential: StoredCredential) {
        credentials[credential.credentialId] = credential
    }

    /** Removes a credential without going through the failure-injecting [delete]. */
    fun removeDirectly(credentialId: String) {
        credentials.remove(credentialId)
    }
}
