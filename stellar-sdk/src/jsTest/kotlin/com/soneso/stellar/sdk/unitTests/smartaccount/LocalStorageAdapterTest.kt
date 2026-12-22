//
//  LocalStorageAdapterTest.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.unitTests.smartaccount

import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.smartaccount.core.StorageException
import com.soneso.stellar.sdk.smartaccount.IndexedDBStorageAdapter
import com.soneso.stellar.sdk.smartaccount.LocalStorageAdapter
import com.soneso.stellar.sdk.smartaccount.core.CredentialException
import com.soneso.stellar.sdk.smartaccount.oz.CredentialDeploymentStatus
import com.soneso.stellar.sdk.smartaccount.oz.StorageAdapter
import com.soneso.stellar.sdk.smartaccount.oz.StoredCredential
import com.soneso.stellar.sdk.smartaccount.oz.StoredCredentialUpdate
import com.soneso.stellar.sdk.smartaccount.oz.StoredSession
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Tests for [LocalStorageAdapter] exercising the [StorageAdapter] interface contract
 * using the browser's localStorage API.
 *
 * These tests run in the Karma browser test environment where localStorage is available.
 * Each test uses a unique key prefix to avoid interference between tests, and an
 * [AfterTest] method clears all test data.
 *
 * Note: JS browser tests require Chrome to be installed (configured via Karma in Gradle).
 */
class LocalStorageAdapterTest {
    @Test
    fun deploymentHash_roundTripsThroughBothBrowserAdapters() = runTest {
        val localDescriptor = js("Object.getOwnPropertyDescriptor(globalThis, 'localStorage')")
        val indexedDescriptor = js("Object.getOwnPropertyDescriptor(globalThis, 'indexedDB')")
        val localValues = js("({})")
        val local = js("({})")
        local.getItem = { key: String -> localValues[key] ?: null }
        local.setItem = { key: String, value: String -> localValues[key] = value }
        local.removeItem = { key: String -> js("delete localValues[key]") }
        val records = js("({})")
        fun request(value: dynamic): dynamic {
            val result = js("({})")
            result.result = value
            kotlin.js.Promise.resolve(Unit).then { result.onsuccess(null); Unit }
            return result
        }
        val store = js("({})")
        store.put = { value: dynamic -> records[value.credentialId] = value; request(value.credentialId) }
        store.get = { key: String -> request(records[key] ?: null) }
        val transaction = js("({})")
        transaction.objectStore = { _: String -> store }
        val database = js("({})")
        database.transaction = { _: dynamic, _: dynamic -> transaction }
        database.close = { Unit }
        val indexed = js("({})")
        indexed.open = { _: dynamic, _: dynamic -> request(database) }
        js("Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: local })")
        js("Object.defineProperty(globalThis, 'indexedDB', { configurable: true, value: indexed })")
        try {
            for (adapter in listOf<StorageAdapter>(LocalStorageAdapter(keyPrefix = testPrefix), IndexedDBStorageAdapter())) {
                for (status in listOf(CredentialDeploymentStatus.DEPLOYED, CredentialDeploymentStatus.OCCUPIED)) {
                    val stored = fullCredential().copy(deploymentStatus = status)
                    adapter.save(stored)
                    assertEquals(stored, adapter.get(stored.credentialId), status.name)
                }
                val credential = fullCredential().copy(deploymentTransactionHash = "a".repeat(64))
                adapter.save(credential)
                assertEquals(credential, adapter.get(credential.credentialId))
                adapter.update(credential.credentialId, StoredCredentialUpdate(deploymentError = "no hash"))
                assertEquals(credential.deploymentTransactionHash, adapter.get(credential.credentialId)?.deploymentTransactionHash)
                adapter.update(credential.credentialId, StoredCredentialUpdate(deploymentTransactionHash = "b".repeat(64)))
                assertEquals("b".repeat(64), adapter.get(credential.credentialId)?.deploymentTransactionHash)
                if (adapter is IndexedDBStorageAdapter) {
                    val record = records[credential.credentialId]
                    js("delete record.deploymentTransactionHash")
                    assertNull(adapter.get(credential.credentialId)?.deploymentTransactionHash)
                    adapter.close()
                } else {
                    val keys: Array<String> = js("Object.keys(localValues)")
                    for (key in keys) {
                        val record = JSON.parse<dynamic>(localValues[key] as String)
                        js("delete record.deploymentTransactionHash")
                        localValues[key] = JSON.stringify(record)
                    }
                    assertNull(adapter.get(credential.credentialId)?.deploymentTransactionHash)
                }
            }
        } finally {
            if (localDescriptor == null) js("delete globalThis.localStorage")
            else js("Object.defineProperty(globalThis, 'localStorage', localDescriptor)")
            if (indexedDescriptor == null) js("delete globalThis.indexedDB")
            else js("Object.defineProperty(globalThis, 'indexedDB', indexedDescriptor)")
        }
    }

    @Test
    fun localStorage_corruptDataThrowsAndClearRemovesItByPrefix() = runTest {
        withLocalStorageShim { _, values ->
            fun keys(): Array<String> = js("Object").keys(values).unsafeCast<Array<String>>()
            val adapter = LocalStorageAdapter(keyPrefix = testPrefix)
            adapter.save(fullCredential())
            adapter.save(minimalCredential())
            val expired = StoredSession("cred-full-001", "CONTRACT", connectedAt = 1000L, expiresAt = 2000L)
            adapter.saveSession(expired)
            assertEquals(expired, adapter.getSession())
            assertEquals(expired, adapter.getSession())

            // A record whose status an earlier release cannot have written makes every read of it fail
            for (key in keys()) {
                val record = JSON.parse<dynamic>(values[key] as String)
                if (record.credentialId == "cred-minimal-001") {
                    record.deploymentStatus = "UNKNOWN"
                    values[key] = JSON.stringify(record)
                }
            }
            assertFailsWith<StorageException.ReadFailed> { adapter.get("cred-minimal-001") }
            assertFailsWith<StorageException.ReadFailed> { adapter.getAll() }
            assertFailsWith<StorageException.ReadFailed> { adapter.getByContract("CONTRACT") }

            values[testPrefix + "cred_index"] = "{"
            assertFailsWith<StorageException.ReadFailed> { adapter.getAll() }

            values["other_app_key"] = "kept"
            adapter.clear()
            assertEquals(listOf("other_app_key"), keys().toList())
        }
    }

    @Test
    fun localStorage_deleteThrowsTypedExceptionsWithTheStorageError() = runTest {
        withLocalStorageShim { local, _ ->
            val adapter = LocalStorageAdapter(keyPrefix = testPrefix)
            adapter.save(fullCredential())
            val failure = securityError()
            val removeItem = local.removeItem
            local.removeItem = { _: String -> throw failure }
            val removal = assertFailsWith<StorageException.WriteFailed> { adapter.delete("cred-full-001") }
            assertEquals("Storage write failed for key: credential:cred-full-001", removal.message)
            assertSame(failure, removal.cause)
            local.removeItem = removeItem
            val setItem = local.setItem
            local.setItem = { _: String, _: String -> throw failure }
            val indexWrite = assertFailsWith<StorageException.WriteFailed> { adapter.delete("cred-full-001") }
            assertEquals("Storage write failed for key: credential index", indexWrite.message)
            assertSame(failure, indexWrite.cause)
            // The record is removed before the index is written
            assertNull(adapter.get("cred-full-001"))
            local.setItem = setItem
            adapter.save(fullCredential())
            local.getItem = { _: String -> throw failure }
            val indexRead = assertFailsWith<StorageException.ReadFailed> { adapter.delete("cred-full-001") }
            assertEquals("Storage read failed for key: credential index", indexRead.message)
            assertSame(failure, indexRead.cause)
        }
    }

    @Test
    fun localStorage_readAndClearThrowTypedExceptionsWithTheStorageError() = runTest {
        withLocalStorageShim { local, _ ->
            val adapter = LocalStorageAdapter(keyPrefix = testPrefix)
            adapter.save(fullCredential())
            adapter.saveSession(StoredSession("cred-full-001", "CONTRACT", connectedAt = 1000L, expiresAt = 2000L))
            val failure = securityError()
            val getItem = local.getItem
            local.getItem = { _: String -> throw failure }
            val reads = listOf<Pair<String, suspend () -> Unit>>(
                "credential:cred-full-001" to { adapter.get("cred-full-001") },
                "credential:cred-full-001" to { adapter.update("cred-full-001", StoredCredentialUpdate(nickname = "n")) },
                "credential index" to { adapter.getAll() },
                "credential index" to { adapter.getByContract("CONTRACT") },
                "session" to { adapter.getSession() }
            )
            for ((key, read) in reads) {
                val error = assertFailsWith<StorageException.ReadFailed>(key) { read() }
                assertEquals("Storage read failed for key: $key", error.message)
                assertSame(failure, error.cause, key)
            }
            // save converts the raw error of its index read itself
            val save = assertFailsWith<StorageException.WriteFailed> { adapter.save(fullCredential()) }
            assertEquals("Storage write failed for key: credential:cred-full-001", save.message)
            assertEquals("The operation is insecure.", save.cause?.message)

            local.getItem = getItem
            adapter.save(minimalCredential())
            suspend fun assertClearKeepsEverything() {
                val error = assertFailsWith<StorageException.WriteFailed> { adapter.clear() }
                assertEquals("Storage write failed for key: credentials:clear", error.message)
                assertSame(failure, error.cause)
                assertNotNull(adapter.get("cred-full-001"))
                assertNotNull(adapter.get("cred-minimal-001"))
                assertNotNull(adapter.getSession())
            }
            val lengthDescriptor = js("Object").getOwnPropertyDescriptor(local, "length")
            val throwingLength = js("({ configurable: true })")
            throwingLength.get = { throw failure }
            js("Object").defineProperty(local, "length", throwingLength)
            assertClearKeepsEverything()
            js("Object").defineProperty(local, "length", lengthDescriptor)
            val key = local.key
            local.key = { _: Int -> throw failure }
            assertClearKeepsEverything()
            local.key = key
            val removeItem = local.removeItem
            fun failRemoval(call: Int) {
                var calls = 0
                local.removeItem = { key: String -> if (++calls == call) throw failure else removeItem(key) }
            }
            // Removals: cred-full-001, the index (its key has the credential prefix), cred-minimal-001,
            // the index again, the session
            failRemoval(3)
            val laterRemoval = assertFailsWith<StorageException.WriteFailed> { adapter.clear() }
            assertEquals("Storage write failed for key: credentials:clear", laterRemoval.message)
            assertSame(failure, laterRemoval.cause)
            assertNull(adapter.get("cred-full-001"))
            assertNotNull(adapter.get("cred-minimal-001"))
            assertNotNull(adapter.getSession())
            // Removals: cred-minimal-001, the index, the session
            failRemoval(2)
            val indexRemoval = assertFailsWith<StorageException.WriteFailed> { adapter.clear() }
            assertEquals("Storage write failed for key: credentials:clear", indexRemoval.message)
            assertSame(failure, indexRemoval.cause)
            assertNull(adapter.get("cred-minimal-001"))
            assertNotNull(adapter.getSession())

            local.removeItem = { _: String -> throw failure }
            val clearSession = assertFailsWith<StorageException.WriteFailed> { adapter.clearSession() }
            assertEquals("Storage write failed for key: session:clear", clearSession.message)
            assertSame(failure, clearSession.cause)

            // A thrown value that is no Error becomes the message of the cause
            local.removeItem = js("(function() { throw 'blocked'; })")
            val thrownString = assertFailsWith<StorageException.WriteFailed> { adapter.clearSession() }
            assertEquals("blocked", thrownString.cause?.message)
        }
    }

    @Test
    fun indexedDb_corruptRecordThrowsAndExpiredSessionIsReturned() = runTest {
        val descriptor = js("Object.getOwnPropertyDescriptor(globalThis, 'indexedDB')")
        val records = js("({})")
        fun request(value: dynamic): dynamic {
            val result = js("({})")
            result.result = value
            kotlin.js.Promise.resolve(Unit).then { result.onsuccess(null); Unit }
            return result
        }
        val store = js("({})")
        store.put = { value: dynamic ->
            val key = value.key ?: value.credentialId
            records[key] = value
            request(key)
        }
        store.get = { key: String -> request(records[key] ?: null) }
        val transaction = js("({})")
        transaction.objectStore = { _: String -> store }
        val database = js("({})")
        database.transaction = { _: dynamic, _: dynamic -> transaction }
        database.close = { Unit }
        val indexed = js("({})")
        indexed.open = { _: dynamic, _: dynamic -> request(database) }
        js("Object.defineProperty(globalThis, 'indexedDB', { configurable: true, value: indexed })")
        try {
            val adapter = IndexedDBStorageAdapter()
            val expired = StoredSession("cred-full-001", "CONTRACT", connectedAt = 1000L, expiresAt = 2000L)
            adapter.saveSession(expired)
            assertEquals(expired, adapter.getSession())
            assertEquals(expired, adapter.getSession())

            // Each value a release cannot have written makes the read fail instead of being dropped
            val corruptions = listOf<(dynamic) -> Unit>(
                { record -> record.deploymentStatus = "UNKNOWN" },
                { record -> record.contextRuleId = 1.5 },
                { record -> record.contextRuleId = -1 },
                { record -> record.birthWasmHash = 7 },
                { record -> record.contextRuleId = 4294967296.0 },
                { record -> record.contextRuleId = "2" }
            )
            for ((index, corrupt) in corruptions.withIndex()) {
                adapter.save(fullCredential())
                corrupt(records["cred-full-001"])
                val error = assertFailsWith<StorageException.ReadFailed>("corruption $index") { adapter.get("cred-full-001") }
                assertTrue(error.message.contains("cred-full-001"))
            }
            adapter.close()
        } finally {
            if (descriptor == null) js("delete globalThis.indexedDB")
            else js("Object.defineProperty(globalThis, 'indexedDB', descriptor)")
        }
    }

    @Test
    fun indexedDbKeyPositionMessagesHideSeeds() = runTest {
        val descriptor = js("Object.getOwnPropertyDescriptor(globalThis, 'indexedDB')")
        val database = js("({})")
        database.transaction = { _: dynamic, _: dynamic -> throw IllegalStateException("index failed") }
        val fakeIndexedDb = js("({})")
        fakeIndexedDb.open = { _: dynamic, _: dynamic ->
            val request = js("({})")
            request.result = database
            kotlin.js.Promise.resolve(Unit).then {
                request.onsuccess(null)
                Unit
            }
            request
        }
        js("Object.defineProperty(globalThis, 'indexedDB', { configurable: true, value: fakeIndexedDb })")
        try {
            val adapter = IndexedDBStorageAdapter()
            val seed = KeyPair.random().getSecretSeed()!!.concatToString()
            val error = runCatching { adapter.getByContract(seed) }.exceptionOrNull()
            assertTrue(error is StorageException.ReadFailed)
            assertTrue(error.message?.contains(seed) == false)
            assertTrue(error.message?.contains("a secret seed (S...)") == true)
        } finally {
            if (descriptor == null) js("delete globalThis.indexedDB")
            else js("Object.defineProperty(globalThis, 'indexedDB', descriptor)")
        }
    }

    companion object {
        /** Returns true if we are running in a browser environment with localStorage available. */
        private fun isBrowserEnvironment(): Boolean = js(
            "typeof window !== 'undefined' && typeof window.localStorage !== 'undefined'"
        ) as Boolean
    }

    // Use a unique prefix per test run to avoid collisions with other test suites
    private val testPrefix = "test_ls_${kotlin.random.Random.nextInt(100000)}_"

    private fun newAdapter(): LocalStorageAdapter = LocalStorageAdapter(keyPrefix = testPrefix)

    /** A `DOMException` of the kind browsers throw from localStorage. */
    private fun securityError(): Throwable =
        js("new DOMException('The operation is insecure.', 'SecurityError')").unsafeCast<Throwable>()

    /**
     * Runs [block] with an in-memory localStorage on the global object and its backing values, which
     * [block] may change, and restores the original property afterwards.
     */
    private suspend fun withLocalStorageShim(block: suspend (local: dynamic, values: dynamic) -> Unit) {
        val descriptor = js("Object.getOwnPropertyDescriptor(globalThis, 'localStorage')")
        val values = js("({})")
        val local = js("({})")
        local.getItem = { key: String -> values[key] ?: null }
        local.setItem = { key: String, value: String -> values[key] = value }
        local.removeItem = { key: String -> js("Reflect").deleteProperty(values, key) }
        fun keys(): Array<String> = js("Object").keys(values).unsafeCast<Array<String>>()
        local.key = { index: Int -> keys()[index] }
        val lengthProperty = js("({})")
        lengthProperty.get = { keys().size }
        lengthProperty.configurable = true
        js("Object").defineProperty(local, "length", lengthProperty)
        js("Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: local })")
        try {
            block(local, values)
        } finally {
            if (descriptor == null) js("delete globalThis.localStorage")
            else js("Object.defineProperty(globalThis, 'localStorage', descriptor)")
        }
    }

    // MARK: - Test Data Helpers

    /**
     * Creates a test public key (65 bytes, uncompressed secp256r1 format starting with 0x04).
     */
    private fun testPublicKey(seed: Int = 0): ByteArray {
        return ByteArray(65) { i ->
            if (i == 0) 0x04.toByte()
            else ((i + seed) % 256).toByte()
        }
    }

    /**
     * Creates a credential with all fields populated.
     */
    private fun fullCredential(
        id: String = "cred-full-001",
        contractId: String = "CBCD1234EFGH5678IJKL9012MNOP3456QRST7890UVWX1234YZAB5678"
    ): StoredCredential = StoredCredential(
        credentialId = id,
        publicKey = testPublicKey(1),
        contractId = contractId,
        deploymentStatus = CredentialDeploymentStatus.PENDING,
        deploymentError = null,
        createdAt = 1700000000000L,
        lastUsedAt = 1700001000000L,
        nickname = "MacBook Pro Touch ID",
        isPrimary = true,
        transports = listOf("internal", "usb"),
        deviceType = "multiDevice",
        backedUp = true,
        contextRuleId = 2u,
        birthWasmHash = "1b5f4534a76322da2ad7c745f6900857a6802b0ca79850c35a03561df997785a"
    )

    /**
     * Creates a credential with only required fields (all nullable fields as null).
     */
    private fun minimalCredential(
        id: String = "cred-minimal-001"
    ): StoredCredential = StoredCredential(
        credentialId = id,
        publicKey = testPublicKey(2),
        contractId = null,
        deploymentStatus = CredentialDeploymentStatus.PENDING,
        deploymentError = null,
        createdAt = 1700000000000L,
        lastUsedAt = null,
        nickname = null,
        isPrimary = false,
        transports = null,
        deviceType = null,
        backedUp = null
    )

    @AfterTest
    fun cleanup() {
        // Clear all localStorage keys with our test prefix
        val storage = js("(typeof localStorage !== 'undefined') ? localStorage : null")
        if (storage != null) {
            val keysToRemove = mutableListOf<String>()
            val length = storage.length as Int
            for (i in 0 until length) {
                val key = storage.key(i) as? String
                if (key != null && key.startsWith(testPrefix)) {
                    keysToRemove.add(key)
                }
            }
            for (key in keysToRemove) {
                storage.removeItem(key)
            }
        }
    }

    // MARK: - Credential: Save and Retrieve

    @Test
    fun testSaveAndRetrieveCredential() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()
        val credential = fullCredential()

        adapter.save(credential)

        val retrieved = adapter.get(credential.credentialId)
        assertNotNull(retrieved)
        assertEquals(credential.credentialId, retrieved.credentialId)
        assertTrue(credential.publicKey.contentEquals(retrieved.publicKey))
        assertEquals(credential.contractId, retrieved.contractId)
        assertEquals(credential.deploymentStatus, retrieved.deploymentStatus)
        assertEquals(credential.nickname, retrieved.nickname)
        assertEquals(credential.isPrimary, retrieved.isPrimary)
    }

    @Test
    fun testSaveCredentialWithAllFieldsPopulated() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()
        val credential = fullCredential()

        adapter.save(credential)
        val retrieved = adapter.get(credential.credentialId)

        assertNotNull(retrieved)
        assertEquals("cred-full-001", retrieved.credentialId)
        assertTrue(testPublicKey(1).contentEquals(retrieved.publicKey))
        assertEquals("CBCD1234EFGH5678IJKL9012MNOP3456QRST7890UVWX1234YZAB5678", retrieved.contractId)
        assertEquals(CredentialDeploymentStatus.PENDING, retrieved.deploymentStatus)
        assertNull(retrieved.deploymentError)
        assertEquals(1700000000000L, retrieved.createdAt)
        assertEquals(1700001000000L, retrieved.lastUsedAt)
        assertEquals("MacBook Pro Touch ID", retrieved.nickname)
        assertTrue(retrieved.isPrimary)
        assertEquals(listOf("internal", "usb"), retrieved.transports)
        assertEquals("multiDevice", retrieved.deviceType)
        assertEquals(true, retrieved.backedUp)
    }

    @Test
    fun testSaveCredentialWithMinimalFields() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()
        val credential = minimalCredential()

        adapter.save(credential)
        val retrieved = adapter.get(credential.credentialId)

        assertNotNull(retrieved)
        assertEquals("cred-minimal-001", retrieved.credentialId)
        assertTrue(testPublicKey(2).contentEquals(retrieved.publicKey))
        assertNull(retrieved.contractId)
        assertEquals(CredentialDeploymentStatus.PENDING, retrieved.deploymentStatus)
        assertNull(retrieved.deploymentError)
        assertNull(retrieved.lastUsedAt)
        assertNull(retrieved.nickname)
        assertEquals(false, retrieved.isPrimary)
        assertNull(retrieved.transports)
        assertNull(retrieved.deviceType)
        assertNull(retrieved.backedUp)
    }

    @Test
    fun testGetNonexistentCredentialReturnsNull() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()
        val result = adapter.get("nonexistent-id")
        assertNull(result)
    }

    // MARK: - Credential: Upsert Behavior

    @Test
    fun testSaveExistingCredentialOverwrites() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()
        val original = StoredCredential(
            credentialId = "cred-upsert",
            publicKey = testPublicKey(10),
            contractId = "CONTRACT_A",
            deploymentStatus = CredentialDeploymentStatus.PENDING,
            createdAt = 1700000000000L,
            nickname = "Original Name"
        )
        adapter.save(original)

        val replacement = StoredCredential(
            credentialId = "cred-upsert",
            publicKey = testPublicKey(20),
            contractId = "CONTRACT_B",
            deploymentStatus = CredentialDeploymentStatus.FAILED,
            createdAt = 1700002000000L,
            nickname = "Replaced Name",
            deploymentError = "Insufficient balance"
        )
        adapter.save(replacement)

        val retrieved = adapter.get("cred-upsert")
        assertNotNull(retrieved)
        assertTrue(testPublicKey(20).contentEquals(retrieved.publicKey))
        assertEquals("CONTRACT_B", retrieved.contractId)
        assertEquals(CredentialDeploymentStatus.FAILED, retrieved.deploymentStatus)
        assertEquals("Replaced Name", retrieved.nickname)
        assertEquals("Insufficient balance", retrieved.deploymentError)

        // Upsert should not duplicate entries
        val all = adapter.getAll()
        assertEquals(1, all.size)
    }

    // MARK: - Credential: Delete

    @Test
    fun testDeleteCredential() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()
        adapter.save(fullCredential())

        adapter.delete("cred-full-001")

        val result = adapter.get("cred-full-001")
        assertNull(result)
    }

    @Test
    fun testDeleteNonexistentCredentialDoesNotThrow() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()
        // Should not throw - silent no-op
        adapter.delete("nonexistent-id")
    }

    @Test
    fun testDeleteRemovesOnlyTargetCredential() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()
        adapter.save(fullCredential("cred-a"))
        adapter.save(fullCredential("cred-b"))
        adapter.save(fullCredential("cred-c"))

        adapter.delete("cred-b")

        assertNotNull(adapter.get("cred-a"))
        assertNull(adapter.get("cred-b"))
        assertNotNull(adapter.get("cred-c"))
        assertEquals(2, adapter.getAll().size)
    }

    // MARK: - Credential: Get All

    @Test
    fun testGetAllEmptyReturnsEmptyList() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()
        val all = adapter.getAll()
        assertTrue(all.isEmpty())
    }

    @Test
    fun testGetAllWithMultipleCredentials() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()
        adapter.save(fullCredential("cred-1"))
        adapter.save(fullCredential("cred-2"))
        adapter.save(minimalCredential("cred-3"))

        val all = adapter.getAll()
        assertEquals(3, all.size)

        val ids = all.map { it.credentialId }.toSet()
        assertTrue(ids.contains("cred-1"))
        assertTrue(ids.contains("cred-2"))
        assertTrue(ids.contains("cred-3"))
    }

    // MARK: - Credential: Get by Contract ID

    @Test
    fun testGetByContractIdReturnsMatchingCredentials() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()
        val contractA = "CAAA1234AAAA5678AAAA9012AAAA3456AAAA7890AAAA1234AAAA5678"
        val contractB = "CBBB1234BBBB5678BBBB9012BBBB3456BBBB7890BBBB1234BBBB5678"

        adapter.save(fullCredential("cred-a1", contractA))
        adapter.save(fullCredential("cred-a2", contractA))
        adapter.save(fullCredential("cred-b1", contractB))

        val resultA = adapter.getByContract(contractA)
        assertEquals(2, resultA.size)
        val idsA = resultA.map { it.credentialId }.toSet()
        assertTrue(idsA.contains("cred-a1"))
        assertTrue(idsA.contains("cred-a2"))

        val resultB = adapter.getByContract(contractB)
        assertEquals(1, resultB.size)
        assertEquals("cred-b1", resultB[0].credentialId)
    }

    @Test
    fun testGetByContractIdNoMatchReturnsEmptyList() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()
        adapter.save(fullCredential())

        val result = adapter.getByContract("NONEXISTENT_CONTRACT_ID")
        assertTrue(result.isEmpty())
    }

    // MARK: - Credential: Update

    @Test
    fun testUpdateCredentialDeploymentStatus() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()
        adapter.save(fullCredential())

        adapter.update("cred-full-001", StoredCredentialUpdate(
            deploymentStatus = CredentialDeploymentStatus.FAILED,
            deploymentError = "Transaction failed: insufficient balance"
        ))

        val updated = adapter.get("cred-full-001")
        assertNotNull(updated)
        assertEquals(CredentialDeploymentStatus.FAILED, updated.deploymentStatus)
        assertEquals("Transaction failed: insufficient balance", updated.deploymentError)
        // Other fields remain unchanged
        assertEquals("MacBook Pro Touch ID", updated.nickname)
        assertTrue(updated.isPrimary)
    }

    @Test
    fun testUpdateCredentialNickname() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()
        adapter.save(fullCredential())

        adapter.update("cred-full-001", StoredCredentialUpdate(
            nickname = "YubiKey 5"
        ))

        val updated = adapter.get("cred-full-001")
        assertNotNull(updated)
        assertEquals("YubiKey 5", updated.nickname)
        // Other fields remain unchanged
        assertEquals(1700001000000L, updated.lastUsedAt)
        assertTrue(updated.isPrimary)
    }

    @Test
    fun testUpdateNonexistentCredentialThrows() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()

        assertFailsWith<CredentialException.NotFound> {
            adapter.update("nonexistent-id", StoredCredentialUpdate(
                nickname = "Should fail"
            ))
        }
    }

    // MARK: - Credential: Clear

    @Test
    fun testClearRemovesAllCredentials() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()
        adapter.save(fullCredential("cred-1"))
        adapter.save(fullCredential("cred-2"))
        adapter.save(minimalCredential("cred-3"))

        adapter.clear()

        val all = adapter.getAll()
        assertTrue(all.isEmpty())
        assertNull(adapter.get("cred-1"))
        assertNull(adapter.get("cred-2"))
        assertNull(adapter.get("cred-3"))
    }

    @Test
    fun testClearOnEmptyAdapterDoesNotThrow() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()
        // Should not throw
        adapter.clear()
        assertTrue(adapter.getAll().isEmpty())
    }

    // MARK: - Session: Save and Retrieve

    @Test
    fun testSaveAndRetrieveSession() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()
        val session = StoredSession(
            credentialId = "cred-session-001",
            contractId = "CSESS1234CONT5678RACT9012ADDR3456GOES7890HERE1234ABCD5678",
            connectedAt = 1700000000000L,
            expiresAt = Long.MAX_VALUE
        )

        adapter.saveSession(session)

        val retrieved = adapter.getSession()
        assertNotNull(retrieved)
        assertEquals("cred-session-001", retrieved.credentialId)
        assertEquals("CSESS1234CONT5678RACT9012ADDR3456GOES7890HERE1234ABCD5678", retrieved.contractId)
        assertEquals(1700000000000L, retrieved.connectedAt)
    }

    @Test
    fun testGetSessionWhenNoneExistsReturnsNull() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()
        val result = adapter.getSession()
        assertNull(result)
    }

    @Test
    fun testSaveSessionOverwritesPrevious() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()

        val session1 = StoredSession(
            credentialId = "cred-session-1",
            contractId = "CONTRACT_1",
            connectedAt = 1700000000000L,
            expiresAt = Long.MAX_VALUE
        )
        adapter.saveSession(session1)

        val session2 = StoredSession(
            credentialId = "cred-session-2",
            contractId = "CONTRACT_2",
            connectedAt = 1700001000000L,
            expiresAt = Long.MAX_VALUE
        )
        adapter.saveSession(session2)

        val retrieved = adapter.getSession()
        assertNotNull(retrieved)
        assertEquals("cred-session-2", retrieved.credentialId)
        assertEquals("CONTRACT_2", retrieved.contractId)
    }

    // MARK: - Session: Clear

    @Test
    fun testClearSession() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()
        adapter.saveSession(StoredSession(
            credentialId = "cred-session",
            contractId = "CONTRACT",
            connectedAt = 1700000000000L,
            expiresAt = Long.MAX_VALUE
        ))

        adapter.clearSession()

        val result = adapter.getSession()
        assertNull(result)
    }

    @Test
    fun testClearSessionWhenNoneExistsDoesNotThrow() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()
        // Should not throw
        adapter.clearSession()
        assertNull(adapter.getSession())
    }

    // MARK: - Credential: Get by Contract ID (null contractId exclusion)

    @Test
    fun testGetByContractExcludesNullContractId() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()

        // Save a credential without a contract ID
        adapter.save(minimalCredential("cred-no-contract"))

        // Query for any contract ID should not return the undeployed credential
        val contractId = "CAAA1234AAAA5678AAAA9012AAAA3456AAAA7890AAAA1234AAAA5678"
        val result = adapter.getByContract(contractId)
        assertTrue(result.isEmpty())

        // Sanity: the credential is still present via getAll()
        val all = adapter.getAll()
        assertEquals(1, all.size)
        assertNull(all[0].contractId)
    }

    // MARK: - Credential: Update (field-level)

    @Test
    fun testUpdateIsPrimary() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()
        val credential = StoredCredential(
            credentialId = "cred-update-primary",
            publicKey = testPublicKey(5),
            deploymentStatus = CredentialDeploymentStatus.PENDING,
            createdAt = 1700000000000L,
            isPrimary = false
        )
        adapter.save(credential)

        adapter.update("cred-update-primary", StoredCredentialUpdate(isPrimary = true))

        val updated = adapter.get("cred-update-primary")
        assertNotNull(updated)
        assertTrue(updated.isPrimary)
        // Unrelated fields remain unchanged
        assertEquals(CredentialDeploymentStatus.PENDING, updated.deploymentStatus)
    }

    @Test
    fun testUpdateTransports() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()
        val credential = StoredCredential(
            credentialId = "cred-update-transports",
            publicKey = testPublicKey(6),
            deploymentStatus = CredentialDeploymentStatus.PENDING,
            createdAt = 1700000000000L,
            transports = null
        )
        adapter.save(credential)

        adapter.update("cred-update-transports", StoredCredentialUpdate(
            transports = listOf("internal", "hybrid")
        ))

        val updated = adapter.get("cred-update-transports")
        assertNotNull(updated)
        assertEquals(listOf("internal", "hybrid"), updated.transports)
        // Unrelated fields remain unchanged
        assertNull(updated.contractId)
    }

    @Test
    fun testUpdateContractId() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()
        val credential = StoredCredential(
            credentialId = "cred-update-contract",
            publicKey = testPublicKey(7),
            deploymentStatus = CredentialDeploymentStatus.PENDING,
            createdAt = 1700000000000L,
            contractId = null
        )
        adapter.save(credential)

        val newContractId = "CBBB5678BBBB1234BBBB9012BBBB3456BBBB7890BBBB1234BBBB5678"
        adapter.update("cred-update-contract", StoredCredentialUpdate(contractId = newContractId))

        val updated = adapter.get("cred-update-contract")
        assertNotNull(updated)
        assertEquals(newContractId, updated.contractId)

        // The updated credential is now returned by getByContract
        val byContract = adapter.getByContract(newContractId)
        assertEquals(1, byContract.size)
        assertEquals("cred-update-contract", byContract[0].credentialId)
    }

    @Test
    fun testUpdateLastUsedAt() = runTest {
        if (!isBrowserEnvironment()) return@runTest
        val adapter = newAdapter()
        val credential = StoredCredential(
            credentialId = "cred-update-lastused",
            publicKey = testPublicKey(8),
            deploymentStatus = CredentialDeploymentStatus.PENDING,
            createdAt = 1700000000000L,
            lastUsedAt = null
        )
        adapter.save(credential)

        val usedAt = 1700005000000L
        adapter.update("cred-update-lastused", StoredCredentialUpdate(lastUsedAt = usedAt))

        val updated = adapter.get("cred-update-lastused")
        assertNotNull(updated)
        assertEquals(usedAt, updated.lastUsedAt)
        // createdAt is immutable and must not be altered by the update
        assertEquals(1700000000000L, updated.createdAt)
    }

    // MARK: - Interface Conformance

    @Test
    fun testLocalStorageAdapterImplementsStorageAdapterInterface() {
        if (!isBrowserEnvironment()) return
        val adapter: StorageAdapter = LocalStorageAdapter(keyPrefix = testPrefix)
        // Compilation check: LocalStorageAdapter can be assigned to StorageAdapter
        assertNotNull(adapter)
    }
}
