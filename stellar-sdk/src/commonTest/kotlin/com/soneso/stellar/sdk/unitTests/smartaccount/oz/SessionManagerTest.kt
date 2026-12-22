//
//  SessionManagerTest.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.unitTests.smartaccount.oz

import com.soneso.stellar.sdk.unitTests.smartaccount.assertCallerCancellation
import com.soneso.stellar.sdk.unitTests.smartaccount.TEST_ACCOUNT_WASM
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.smartaccount.core.*
import com.soneso.stellar.sdk.smartaccount.oz.*
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Unit tests for session management in the Smart Account Kit.
 *
 * Session operations are handled by the [StorageAdapter] and exposed through [OZSmartAccountKit].
 * The low-level StorageAdapter session CRUD is already tested in StorageAdapterTest.
 * SmartAccountKitTest covers connectWallet with valid session restoration.
 *
 * These tests cover session lifecycle scenarios not covered elsewhere:
 * - StoredSession.isExpired with edge cases
 * - Session save/restore/clear via kit storage
 * - clearAll hard-reset semantics (credentials and session)
 * - Session overwrite behavior
 * - Session with custom expiry configuration
 * - Kit disconnect clears session
 */
class SessionManagerTest {
    @Test
    fun testExpiredSession_isClearedBeforeSessionExpiredIsEmitted() = runTest {
        val steps = mutableListOf<String>()
        val backing = InMemoryStorageAdapter()
        val storage = object : StorageAdapter by backing {
            override suspend fun clearSession() { steps.add("clear"); backing.clearSession() }
        }
        val (kit, _) = createKit(storage = storage)
        backing.save(StoredCredential("AQID", p256GeneratorKey, testContractId, contextRuleId = 1u))
        backing.saveSession(StoredSession("AQID", testContractId, 0, 0))
        kit.events.on<SmartAccountEvent.SessionExpired> { event ->
            assertEquals(testContractId, event.contractId)
            steps.add("event")
        }
        assertNull(kit.walletOperations.connectWallet())
        assertEquals(listOf("clear", "event"), steps)
        assertNull(backing.getSession())
        assertFalse(kit.isConnected)
        kit.close()
    }

    @Test
    fun testExpiredSession_cancelledBeforeTheClear_keepsSessionAndEmitsNothing() = runTest {
        var cancel: () -> Unit = {}
        val backing = InMemoryStorageAdapter()
        val storage = object : StorageAdapter by backing {
            override suspend fun getSession(): StoredSession? = backing.getSession().also { cancel() }
        }
        val (kit, _) = createKit(storage = storage)
        backing.save(StoredCredential("AQID", p256GeneratorKey, testContractId, CredentialDeploymentStatus.DEPLOYED, birthWasmHash = TEST_ACCOUNT_WASM))
        val session = StoredSession("AQID", testContractId, 0, 0)
        backing.saveSession(session)
        var events = 0
        kit.events.on<SmartAccountEvent.SessionExpired> { events++ }
        assertCallerCancellation { cancelCall -> cancel = cancelCall; kit.walletOperations.connectWallet() }
        assertEquals(session, backing.getSession())
        assertEquals(0, events)
        kit.close()
    }

    // MARK: - Test Fixtures

    private suspend fun createKit(
        sessionExpiryMs: Long = OZConstants.DEFAULT_SESSION_EXPIRY_MS,
        storage: StorageAdapter = InMemoryStorageAdapter()
    ): Pair<OZSmartAccountKit, StorageAdapter> {
        val config = OZSmartAccountConfig(
            rpcUrl = "https://soroban-testnet.stellar.org",
            networkPassphrase = Network.TESTNET.networkPassphrase,
            accountWasmHash = "1b5f4534a76322da2ad7c745f6900857a6802b0ca79850c35a03561df997785a",
            webauthnVerifierAddress = "CAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD2KM",
            sessionExpiryMs = sessionExpiryMs,
            storage = storage
        )
        val kit = OZSmartAccountKit.create(config)
        return Pair(kit, storage)
    }

    private val testContractId = "CBCD1234" + "A".repeat(48)

    /** The P-256 generator point in uncompressed form, a key on the curve. */
    private val p256GeneratorKey = Util.hexToBytes(
        "04" + "6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296" +
            "4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5"
    )

    // MARK: - StoredSession.isExpired Edge Cases

    @Test
    fun testStoredSession_expiresAtZero_isExpired() {
        val session = StoredSession(
            credentialId = "cred",
            contractId = testContractId,
            connectedAt = 0L,
            expiresAt = 0L
        )
        assertTrue(session.isExpired, "Session with expiresAt=0 should be expired")
    }

    @Test
    fun testStoredSession_expiresAtMaxValue_notExpired() {
        val session = StoredSession(
            credentialId = "cred",
            contractId = testContractId,
            connectedAt = 1700000000000L,
            expiresAt = Long.MAX_VALUE
        )
        assertFalse(session.isExpired, "Session with expiresAt=Long.MAX_VALUE should not be expired")
    }

    @Test
    fun testStoredSession_expiresAtInPast_isExpired() {
        val session = StoredSession(
            credentialId = "cred",
            contractId = testContractId,
            connectedAt = 1000L,
            expiresAt = 5000L // way in the past
        )
        assertTrue(session.isExpired)
    }

    // MARK: - StoredSession Data Class Properties

    @Test
    fun testStoredSession_allFieldsAccessible() {
        val session = StoredSession(
            credentialId = "cred-abc",
            contractId = "CONTRACT-XYZ",
            connectedAt = 1700000000000L,
            expiresAt = 1700604800000L
        )

        assertEquals("cred-abc", session.credentialId)
        assertEquals("CONTRACT-XYZ", session.contractId)
        assertEquals(1700000000000L, session.connectedAt)
        assertEquals(1700604800000L, session.expiresAt)
    }

    @Test
    fun testStoredSession_equalityCheck() {
        val session1 = StoredSession(
            credentialId = "cred",
            contractId = "CONTRACT",
            connectedAt = 1000L,
            expiresAt = 2000L
        )
        val session2 = StoredSession(
            credentialId = "cred",
            contractId = "CONTRACT",
            connectedAt = 1000L,
            expiresAt = 2000L
        )

        assertEquals(session1, session2)
        assertEquals(session1.hashCode(), session2.hashCode())
    }

    // MARK: - Session Save and Retrieve via Storage

    @Test
    fun testSaveSession_thenRetrieve() = runTest {
        val (_, storage) = createKit()

        val session = StoredSession(
            credentialId = "cred-session",
            contractId = testContractId,
            connectedAt = 1700000000000L,
            expiresAt = Long.MAX_VALUE
        )
        storage.saveSession(session)

        val retrieved = storage.getSession()
        assertNotNull(retrieved)
        assertEquals("cred-session", retrieved.credentialId)
        assertEquals(testContractId, retrieved.contractId)
    }

    @Test
    fun testGetSession_noneExists_returnsNull() = runTest {
        val (_, storage) = createKit()

        val result = storage.getSession()
        assertNull(result)
    }

    // MARK: - Session Overwrite Behavior

    @Test
    fun testSaveSession_overwritesPreviousSession() = runTest {
        val (_, storage) = createKit()

        val session1 = StoredSession(
            credentialId = "cred-1",
            contractId = "CONTRACT_1",
            connectedAt = 1700000000000L,
            expiresAt = Long.MAX_VALUE
        )
        storage.saveSession(session1)

        val session2 = StoredSession(
            credentialId = "cred-2",
            contractId = "CONTRACT_2",
            connectedAt = 1700001000000L,
            expiresAt = Long.MAX_VALUE
        )
        storage.saveSession(session2)

        val retrieved = storage.getSession()
        assertNotNull(retrieved)
        assertEquals("cred-2", retrieved.credentialId)
        assertEquals("CONTRACT_2", retrieved.contractId)
    }

    // MARK: - Session Clear

    @Test
    fun testClearSession_removesSession() = runTest {
        val (_, storage) = createKit()

        storage.saveSession(StoredSession(
            credentialId = "cred",
            contractId = testContractId,
            connectedAt = 1700000000000L,
            expiresAt = Long.MAX_VALUE
        ))

        storage.clearSession()

        assertNull(storage.getSession())
    }

    @Test
    fun testClearSession_whenNoneExists_noOp() = runTest {
        val (_, storage) = createKit()

        // Should not throw
        storage.clearSession()
        assertNull(storage.getSession())
    }

    // MARK: - Kit Disconnect Clears Session

    @Test
    fun testKitDisconnect_clearsSession() = runTest {
        val (kit, storage) = createKit()

        // Manually save a session
        storage.saveSession(StoredSession(
            credentialId = "cred-1AA",
            contractId = testContractId,
            connectedAt = 1700000000000L,
            expiresAt = Long.MAX_VALUE
        ))

        // Connect the kit state
        kit.setConnectedState("cred-1", testContractId)
        assertTrue(kit.isConnected)

        // Disconnect should clear session
        kit.disconnect()
        assertFalse(kit.isConnected)
        assertNull(storage.getSession(), "Session should be cleared after disconnect")
    }

    // MARK: - clearAll Hard Reset

    @Test
    fun testClearAllRemovesCredentialsAndSession() = runTest {
        val (kit, storage) = createKit()

        // Save a credential and a session
        kit.credentialManager.createPendingCredential(
            credentialId = "cred-1AA",
            publicKey = p256GeneratorKey,
            contractId = testContractId
        )

        storage.saveSession(StoredSession(
            credentialId = "cred-1AA",
            contractId = testContractId,
            connectedAt = 1700000000000L,
            expiresAt = Long.MAX_VALUE
        ))

        // clearAll is a hard reset of the storage contents
        kit.credentialManager.clearAll()

        // Both the credentials and the session are gone
        assertTrue(kit.credentialManager.getAllCredentials().isEmpty())
        assertNull(storage.getSession(), "Session must be cleared by clearAll()")
    }

    @Test
    fun testClearSessionDoesNotAffectCredentials() = runTest {
        val (kit, storage) = createKit()

        kit.credentialManager.createPendingCredential(
            credentialId = "cred-1AA",
            publicKey = p256GeneratorKey,
            contractId = testContractId
        )

        storage.saveSession(StoredSession(
            credentialId = "cred-1AA",
            contractId = testContractId,
            connectedAt = 1700000000000L,
            expiresAt = Long.MAX_VALUE
        ))

        storage.clearSession()

        // Credentials should remain
        val cred = kit.credentialManager.getCredential("cred-1AA")
        assertNotNull(cred)
        assertEquals("cred-1AA", cred.credentialId)
    }

    // MARK: - Config SessionExpiryMs

    @Test
    fun testConfigSessionExpiryMs_default() {
        val config = OZSmartAccountConfig(
            rpcUrl = "https://soroban-testnet.stellar.org",
            networkPassphrase = Network.TESTNET.networkPassphrase,
            accountWasmHash = "1b5f4534a76322da2ad7c745f6900857a6802b0ca79850c35a03561df997785a",
            webauthnVerifierAddress = "CAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD2KM"
        )

        assertEquals(OZConstants.DEFAULT_SESSION_EXPIRY_MS, config.sessionExpiryMs)
    }

    @Test
    fun testConfigSessionExpiryMs_custom() {
        val oneDayMs = 86400000L
        val config = OZSmartAccountConfig(
            rpcUrl = "https://soroban-testnet.stellar.org",
            networkPassphrase = Network.TESTNET.networkPassphrase,
            accountWasmHash = "1b5f4534a76322da2ad7c745f6900857a6802b0ca79850c35a03561df997785a",
            webauthnVerifierAddress = "CAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD2KM",
            sessionExpiryMs = oneDayMs
        )

        assertEquals(oneDayMs, config.sessionExpiryMs)
    }

    // MARK: - Kit Connected State

    @Test
    fun testKitIsConnected_initiallyFalse() = runTest {
        val (kit, _) = createKit()
        assertFalse(kit.isConnected)
    }

    @Test
    fun testKitIsConnected_afterSetConnectedState() = runTest {
        val (kit, _) = createKit()
        kit.setConnectedState("cred-1", testContractId)
        assertTrue(kit.isConnected)
    }

    @Test
    fun testKitIsConnected_afterDisconnect() = runTest {
        val (kit, _) = createKit()
        kit.setConnectedState("cred-1", testContractId)
        assertTrue(kit.isConnected)

        kit.disconnect()
        assertFalse(kit.isConnected)
    }

    @Test
    fun testKitRequireConnected_throwsWhenNotConnected() = runTest {
        val (kit, _) = createKit()

        assertFalse(kit.isConnected)

        // requireConnected is tested in SmartAccountKitTest already, but verify the exception type
        kotlin.test.assertFailsWith<WalletException.NotConnected> {
            kit.requireConnected()
        }
    }
}
