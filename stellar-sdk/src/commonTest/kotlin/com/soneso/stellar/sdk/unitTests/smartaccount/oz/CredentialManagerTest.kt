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
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.smartaccount.core.*
import com.soneso.stellar.sdk.smartaccount.oz.*
import com.soneso.stellar.sdk.unitTests.smartaccount.buildConstantResponseMockServer
import com.soneso.stellar.sdk.unitTests.smartaccount.buildNoRpcMockServer
import com.soneso.stellar.sdk.unitTests.smartaccount.contractInstanceEntriesResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.emptyLedgerEntriesResponseJson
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
 * - setPrimary
 * - getCredentialsByContract
 * - getForConnectedWallet
 * - sync / syncAll against on-chain contract state
 * - the storage failure translation every public method performs
 *
 * Tests are hermetic: storage is either an [InMemoryStorageAdapter] or a
 * [FaultyStorageAdapter] that injects failures, and the Soroban RPC calls made by
 * [OZCredentialManager.sync] are served by a Ktor MockEngine.
 */
class CredentialManagerTest {
    @Test
    fun testSetPrimary_cancelledBeforeDemotion_doesNotWrite() = runTest {
        assertPrimaryWriteCancellation(existingPrimary = true)
    }

    @Test
    fun testSetPrimary_cancelledBeforePromotion_doesNotWrite() = runTest {
        assertPrimaryWriteCancellation(existingPrimary = false)
    }

    private suspend fun assertPrimaryWriteCancellation(existingPrimary: Boolean) {
        var cancel: () -> Unit = {}
        var writes = 0
        val storage = object : StorageAdapter by InMemoryStorageAdapter() {
            override suspend fun get(credentialId: String) = storedCredential(credentialId)
            override suspend fun getByContract(contractId: String): List<StoredCredential> {
                cancel()
                return if (existingPrimary) listOf(storedCredential("previous", isPrimary = true)) else emptyList()
            }
            override suspend fun update(credentialId: String, updates: StoredCredentialUpdate) { writes++ }
        }
        val kit = createKitWith(storage)
        assertCallerCancellation { cancelCall -> cancel = cancelCall; kit.credentialManager.setPrimary("credentialAA") }
        assertEquals(0, writes)
        kit.close()
    }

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
        val credential = storedCredential("credentialAA")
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
    fun testSync_dependencyCancellationWithActiveCaller_returnsFalse() = runTest {
        // Guard: a dependency cancellation keeps the existing best-effort result.
        val storage = InMemoryStorageAdapter()
        storage.save(storedCredential("credentialAA"))
        val kit = createKitWith(storage, buildConstantResponseMockServer(
            contractInstanceEntriesResponseJson(deployedContractId)
        ) { throw CancellationException("RPC cancelled") })
        assertFalse(kit.credentialManager.sync("credentialAA"))
        assertNotNull(storage.get("credentialAA"))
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
    fun testSetPrimary_recordUnderPaddedSpellingIsTheTargetNotAnotherPrimary() = runTest {
        val backing = InMemoryStorageAdapter()
        val updatedIds = mutableListOf<String>()
        val storage = object : StorageAdapter by backing {
            override suspend fun update(credentialId: String, updates: StoredCredentialUpdate) {
                updatedIds.add(credentialId)
                backing.update(credentialId, updates)
            }
        }
        backing.save(storedCredential("AQI=", isPrimary = true))
        backing.save(storedCredential("AQID", isPrimary = true))
        val kit = createKitWith(storage)

        kit.credentialManager.setPrimary("AQI")

        assertEquals(listOf("AQID"), updatedIds)
        assertEquals(false, backing.get("AQID")?.isPrimary)
        assertEquals(true, backing.get("AQI")?.isPrimary)
        assertNull(backing.get("AQI="))
    }

    @Test
    fun testCredentialIds_ofTwoUnapprovedSpellingsTheCanonicalRecordWins() = runTest {
        val kit = createKitWith(InMemoryStorageAdapter())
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
        kit.credentialManager.clearAll()
        // Should not throw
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

    // MARK: - setPrimary Tests

    @Test
    fun testSetPrimary_unsetsPreviousPrimary() = runTest {
        val kit = createKit()

        kit.credentialManager.createPendingCredential(
            credentialId = "cred-aAA",
            publicKey = testPublicKey(),
            contractId = testContractId
        )

        // saveCredential does not check for duplicates, so we can use it for a second
        kit.credentialManager.saveCredential(
            credentialId = "cred-bAA",
            publicKey = testPublicKey(),
            contractId = testContractId
        )

        // Both credentials are stored non-primary, so cred-a has to be promoted first for the
        // handover to have something to unset.
        kit.credentialManager.setPrimary("cred-aAA")
        assertEquals(true, kit.credentialManager.getCredential("cred-aAA")?.isPrimary)

        kit.credentialManager.setPrimary("cred-bAA")

        val credA = kit.credentialManager.getCredential("cred-aAA")
        val credB = kit.credentialManager.getCredential("cred-bAA")

        assertNotNull(credA)
        assertNotNull(credB)
        assertEquals(false, credA.isPrimary, "Promoting cred-b must unset the previous primary")
        assertEquals(true, credB.isPrimary)
    }

    @Test
    fun testSetPrimary_nonExistentThrows() = runTest {
        val kit = createKit()

        assertFailsWith<CredentialException.NotFound> {
            kit.credentialManager.setPrimary("nonexistentA")
        }
    }

    @Test
    fun testSetPrimary_sameContract_unsetsOnlyTheOtherPrimary() = runTest {
        val storage = FaultyStorageAdapter()
        storage.putDirectly(storedCredential("cred-old-primary", isPrimary = true))
        storage.putDirectly(storedCredential("cred-secondaryAA", isPrimary = false))
        storage.putDirectly(storedCredential("cred-targetA", isPrimary = true))
        val kit = createKitWith(storage)

        kit.credentialManager.setPrimary("cred-targetA")

        val oldPrimary = kit.credentialManager.getCredential("cred-old-primary")
        val secondary = kit.credentialManager.getCredential("cred-secondaryAA")
        val target = kit.credentialManager.getCredential("cred-targetA")
        assertNotNull(oldPrimary)
        assertNotNull(secondary)
        assertNotNull(target)

        assertFalse(oldPrimary.isPrimary, "The previous primary for this contract must be unset")
        assertFalse(secondary.isPrimary, "A non-primary credential must stay non-primary")
        assertTrue(target.isPrimary, "The target credential must become primary")
    }

    @Test
    fun testSetPrimary_credentialWithoutContract_unsetsPrimariesAcrossAllCredentials() = runTest {
        val storage = FaultyStorageAdapter()
        storage.putDirectly(storedCredential("cred-targetA", contractId = null, isPrimary = false))
        storage.putDirectly(storedCredential("cred-orphan-primaryA", contractId = null, isPrimary = true))
        // A primary belonging to a different contract is also unset: with no contract to scope
        // the search to, setPrimary falls back to every stored credential.
        storage.putDirectly(storedCredential("cred-other-contract-primaryA", isPrimary = true))
        val kit = createKitWith(storage)

        kit.credentialManager.setPrimary("cred-targetA")

        val target = kit.credentialManager.getCredential("cred-targetA")
        val orphanPrimary = kit.credentialManager.getCredential("cred-orphan-primaryA")
        val otherContractPrimary = kit.credentialManager.getCredential("cred-other-contract-primaryA")
        assertNotNull(target)
        assertNotNull(orphanPrimary)
        assertNotNull(otherContractPrimary)

        assertTrue(target.isPrimary)
        assertFalse(orphanPrimary.isPrimary)
        assertFalse(otherContractPrimary.isPrimary)
    }

    @Test
    fun testSetPrimary_unsettingPreviousPrimaryFails_newPrimaryStillSet() = runTest {
        val storage = FaultyStorageAdapter()
        storage.putDirectly(storedCredential("cred-stuck-primaryAA", isPrimary = true))
        storage.putDirectly(storedCredential("cred-new-primary", isPrimary = false))
        storage.updateFailures["cred-stuck-primaryAA"] = IllegalStateException("write barrier")
        val kit = createKitWith(storage)

        kit.credentialManager.setPrimary("cred-new-primary")

        val newPrimary = kit.credentialManager.getCredential("cred-new-primary")
        val stuckPrimary = kit.credentialManager.getCredential("cred-stuck-primaryAA")
        assertNotNull(newPrimary)
        assertNotNull(stuckPrimary)

        assertTrue(newPrimary.isPrimary, "The new primary must be set even if unsetting the old one failed")
        assertTrue(
            stuckPrimary.isPrimary,
            "A failed unset is non-fatal and leaves the stale primary flag in place"
        )
    }

    @Test
    fun testSetPrimary_storageUpdateFails_throwsStorageWriteFailed() = runTest {
        val storage = FaultyStorageAdapter()
        storage.putDirectly(storedCredential("cred-primary-failAAA"))
        storage.updateFailures["cred-primary-failAAA"] = IllegalStateException("write barrier")
        val kit = createKitWith(storage)

        val ex = assertFailsWith<StorageException.WriteFailed> {
            kit.credentialManager.setPrimary("cred-primary-failAAA")
        }
        assertTrue(ex.message.contains("cred-primary-failAAA"), "The error must name the key; got: ${ex.message}")
        assertEquals("write barrier", ex.cause?.message)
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
    fun testSync_credentialWithoutContractAddress_returnsFalseWithoutRpc() = runTest {
        val storage = FaultyStorageAdapter()
        storage.putDirectly(storedCredential("cred-null-contractAA", contractId = null))
        storage.putDirectly(storedCredential("cred-empty-contractA", contractId = ""))
        // A server that fails on any request proves no on-chain lookup is attempted.
        val kit = createKitWith(storage, buildNoRpcMockServer())

        assertFalse(kit.credentialManager.sync("cred-null-contractAA"))
        assertFalse(kit.credentialManager.sync("cred-empty-contractA"))

        assertNotNull(
            kit.credentialManager.getCredential("cred-null-contractAA"),
            "A credential without a contract address must survive the sync"
        )
        assertNotNull(kit.credentialManager.getCredential("cred-empty-contractA"))
    }

    @Test
    fun testSync_contractNotOnChain_returnsFalseAndKeepsCredential() = runTest {
        val storage = FaultyStorageAdapter()
        storage.putDirectly(storedCredential("cred-undeployedA"))
        val kit = createKitWith(storage, buildConstantResponseMockServer(emptyLedgerEntriesResponseJson()))

        assertFalse(kit.credentialManager.sync("cred-undeployedA"))

        assertNotNull(
            kit.credentialManager.getCredential("cred-undeployedA"),
            "An undeployed credential must remain pending in storage"
        )
    }

    @Test
    fun testSync_contractOnChain_returnsTrueAndDeletesCredential() = runTest {
        val storage = FaultyStorageAdapter()
        storage.putDirectly(storedCredential("cred-deployedAAA"))
        val kit = createKitWith(
            storage,
            buildConstantResponseMockServer(contractInstanceEntriesResponseJson(deployedContractId))
        )

        assertTrue(kit.credentialManager.sync("cred-deployedAAA"))

        assertNull(
            kit.credentialManager.getCredential("cred-deployedAAA"),
            "A credential confirmed on-chain must be removed from storage"
        )
    }

    @Test
    fun testSync_rpcFailure_returnsFalseAndKeepsCredential() = runTest {
        val storage = FaultyStorageAdapter()
        storage.putDirectly(storedCredential("cred-rpc-errorAA"))
        val kit = createKitWith(storage, rpcErrorMockServer())

        assertFalse(
            kit.credentialManager.sync("cred-rpc-errorAA"),
            "A failing RPC lookup must be treated as not-yet-deployed"
        )
        assertNotNull(kit.credentialManager.getCredential("cred-rpc-errorAA"))
    }

    // MARK: - syncAll

    @Test
    fun testSyncAll_emptyStorage_returnsZeroCounts() = runTest {
        val kit = createKitWith(FaultyStorageAdapter())

        assertEquals(SyncResult(deployed = 0, pending = 0, failed = 0), kit.credentialManager.syncAll())
    }

    @Test
    fun testSyncAll_mixedStatuses_countsDeployedPendingAndFailed() = runTest {
        val storage = FaultyStorageAdapter()
        // Only the credential carrying a contract address reaches the RPC; the other two
        // short-circuit on their empty contract address.
        storage.putDirectly(storedCredential("cred-deployedAAA"))
        storage.putDirectly(storedCredential("cred-pending", contractId = ""))
        storage.putDirectly(
            storedCredential(
                "cred-failedA",
                contractId = "",
                deploymentStatus = CredentialDeploymentStatus.FAILED
            )
        )
        val kit = createKitWith(
            storage,
            buildConstantResponseMockServer(contractInstanceEntriesResponseJson(deployedContractId))
        )

        assertEquals(
            SyncResult(deployed = 1, pending = 1, failed = 1),
            kit.credentialManager.syncAll()
        )

        assertNull(kit.credentialManager.getCredential("cred-deployedAAA"), "The deployed credential is removed")
        assertNotNull(kit.credentialManager.getCredential("cred-pending"))
        assertNotNull(kit.credentialManager.getCredential("cred-failedA"))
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
    fun testSyncAll_credentialRemovedMidRun_isCountedWithoutFailing() = runTest {
        val storage = FaultyStorageAdapter()
        storage.putDirectly(storedCredential("cred-vanishing", contractId = ""))
        storage.putDirectly(storedCredential("cred-survivorAAA", contractId = ""))
        val kit = createKitWith(storage)

        // Simulate a concurrent deletion between the enumeration and the per-credential read.
        storage.onGet = { id -> if (id == "cred-vanishing") storage.removeDirectly(id) }

        val result = kit.credentialManager.syncAll()
        storage.onGet = null

        assertEquals(
            SyncResult(deployed = 0, pending = 2, failed = 0),
            result,
            "A credential that disappears mid-run must not abort the sync"
        )
        assertNull(kit.credentialManager.getCredential("cred-vanishing"))
        assertNotNull(kit.credentialManager.getCredential("cred-survivorAAA"))
    }

    // MARK: - deleteCredential

    @Test
    fun testDeleteCredential_storageDeleteFails_throwsStorageWriteFailed() = runTest {
        val storage = FaultyStorageAdapter()
        storage.putDirectly(storedCredential("cred-delete-fail", contractId = ""))
        storage.deleteFailure = IllegalStateException("keychain locked")
        val kit = createKitWith(storage)

        val ex = assertFailsWith<StorageException.WriteFailed> {
            kit.credentialManager.deleteCredential("cred-delete-fail")
        }
        assertTrue(ex.message.contains("cred-delete-fail"), "The error must name the key; got: ${ex.message}")
        assertEquals("keychain locked", ex.cause?.message)
    }

    @Test
    fun testDeleteCredential_deployedContract_throwsCredentialInvalid() = runTest {
        val storage = FaultyStorageAdapter()
        storage.putDirectly(storedCredential("cred-deployedAAA"))
        val kit = createKitWith(
            storage,
            buildConstantResponseMockServer(contractInstanceEntriesResponseJson(deployedContractId))
        )

        val ex = assertFailsWith<CredentialException.Invalid> {
            kit.credentialManager.deleteCredential("cred-deployedAAA")
        }
        assertTrue(
            ex.message.contains("deployed credential"),
            "The error must explain the wallet exists on-chain; got: ${ex.message}"
        )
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

    /** Failures raised by [update], keyed by the credential ID whose update should fail. */
    val updateFailures = mutableMapOf<String, Throwable>()

    /** Invoked before every [get], letting a test mutate the store mid-operation. */
    var onGet: ((String) -> Unit)? = null

    override suspend fun save(credential: StoredCredential) {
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
        deleteFailure?.let { throw it }
        credentials.remove(credentialId)
    }

    override suspend fun update(credentialId: String, updates: StoredCredentialUpdate) {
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
