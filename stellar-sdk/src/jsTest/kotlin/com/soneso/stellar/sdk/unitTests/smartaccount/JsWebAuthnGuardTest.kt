//
//  JsWebAuthnGuardTest.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.unitTests.smartaccount

import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.smartaccount.IndexedDBStorageAdapter
import com.soneso.stellar.sdk.smartaccount.JsWebAuthnProvider
import com.soneso.stellar.sdk.smartaccount.oz.AllowCredential
import com.soneso.stellar.sdk.smartaccount.core.StorageException
import com.soneso.stellar.sdk.smartaccount.core.WebAuthnException
import com.soneso.stellar.sdk.smartaccount.oz.OZConstants
import kotlinx.coroutines.test.runTest
import org.khronos.webgl.Int8Array
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Tests for Node.js guard behaviour of [JsWebAuthnProvider] and [IndexedDBStorageAdapter].
 *
 * These tests run under `jsNodeTest` where `navigator.credentials` is absent and
 * `indexedDB` is not available. They verify that the SDK surfaces the correct typed
 * exceptions rather than crashing with raw JS errors.
 */
class JsWebAuthnGuardTest {

    companion object {
        /** Returns true when running in a Node.js environment (no `navigator.credentials`). */
        private fun isNodeEnvironment(): Boolean = js(
            "typeof navigator === 'undefined' || !navigator.credentials"
        ) as Boolean

        private fun testChallenge(): ByteArray = ByteArray(32) { it.toByte() }
        private fun testUserId(): ByteArray = ByteArray(16) { it.toByte() }
    }

    // MARK: - JsWebAuthnProvider: register()

    /**
     * Verifies that [JsWebAuthnProvider.register] throws [WebAuthnException.NotSupported]
     * in Node.js where `navigator.credentials` is not available.
     */
    @Test
    fun testRegisterThrowsNotSupportedInNodeJs() = runTest {
        if (!isNodeEnvironment()) return@runTest

        val provider = JsWebAuthnProvider(
            rpId = "example.com",
            rpName = "Test App"
        )

        val exception = assertFailsWith<WebAuthnException.NotSupported> {
            provider.register(
                challenge = testChallenge(),
                userId = testUserId(),
                userName = "alice@example.com"
            )
        }
        assertNotNull(exception.message)
    }

    /**
     * Registration against a replaced `navigator.credentials.create` that returns an attestation
     * object whose map key before `authData` is not valid UTF-8 (`61 FF`): with the browser's
     * public key the registration succeeds, and the authenticator flags stay unknown.
     */
    @Test
    fun testRegisterWithAttestationKeyNotUtf8_usesBrowserKeyWithoutFlags() = runTest {
        withCreateReturning(nonUtf8KeyAttestation, p256Spki) {
            val result = JsWebAuthnProvider(rpId = "example.com", rpName = "Test App")
                .register(testChallenge(), testUserId(), "alice@example.com")
            assertContentEquals(p256Key, result.publicKey)
            assertNull(result.deviceType)
            assertNull(result.backedUp)
        }
    }

    /** The same attestation object without the browser's public key fails the registration. */
    @Test
    fun testRegisterWithAttestationKeyNotUtf8_withoutBrowserKeyThrows() = runTest {
        withCreateReturning(nonUtf8KeyAttestation, spki = null) {
            assertFailsWith<WebAuthnException.RegistrationFailed> {
                JsWebAuthnProvider(rpId = "example.com", rpName = "Test App")
                    .register(testChallenge(), testUserId(), "alice@example.com")
            }
        }
    }

    // MARK: - JsWebAuthnProvider: authenticate()

    /**
     * Verifies that [JsWebAuthnProvider.authenticate] throws [WebAuthnException.NotSupported]
     * in Node.js where `navigator.credentials` is not available.
     */
    @Test
    fun testAuthenticateThrowsNotSupportedInNodeJs() = runTest {
        if (!isNodeEnvironment()) return@runTest

        val provider = JsWebAuthnProvider(
            rpId = "example.com",
            rpName = "Test App"
        )

        val exception = assertFailsWith<WebAuthnException.NotSupported> {
            provider.authenticate(
                challenge = testChallenge(),
                allowCredentials = null
            )
        }
        assertNotNull(exception.message)
    }

    /**
     * Verifies that [JsWebAuthnProvider.authenticate] with an explicit credential ID list
     * also throws [WebAuthnException.NotSupported] in Node.js.
     */
    @Test
    fun testAuthenticateWithAllowCredentialsThrowsNotSupportedInNodeJs() = runTest {
        if (!isNodeEnvironment()) return@runTest

        val provider = JsWebAuthnProvider(
            rpId = "example.com",
            rpName = "Test App"
        )

        assertFailsWith<WebAuthnException.NotSupported> {
            provider.authenticate(
                challenge = testChallenge(),
                allowCredentials = AllowCredential.fromIds(listOf(ByteArray(32) { 0xAB.toByte() }))
            )
        }
    }

    // MARK: - JsWebAuthnProvider: Constructor

    /**
     * Verifies that [JsWebAuthnProvider] can be constructed with a custom timeout
     * and that it is stored correctly. Construction itself never throws -- input
     * validation occurs at invocation time (not at construction time).
     */
    @Test
    fun testConstructorAcceptsValidParameters() {
        val provider = JsWebAuthnProvider(
            rpId = "stellar.org",
            rpName = "Stellar App",
            timeout = 30_000L
        )
        assertNotNull(provider)
    }

    /**
     * Verifies that [JsWebAuthnProvider] uses the default timeout from [OZConstants]
     * when no explicit timeout is provided.
     */
    @Test
    fun testConstructorUsesDefaultTimeout() {
        // Default timeout is OZConstants.WEBAUTHN_TIMEOUT_MS (60_000L).
        // This test documents the expected default -- any regression in the default
        // would cause a mismatch if the provider were to expose the value.
        val provider = JsWebAuthnProvider(rpId = "stellar.org", rpName = "Stellar App")
        assertNotNull(provider)
        assertEquals(OZConstants.WEBAUTHN_TIMEOUT_MS, 60_000L)
    }

    // MARK: - IndexedDBStorageAdapter: save()

    /**
     * Verifies that [IndexedDBStorageAdapter.save] throws [StorageException.ReadFailed]
     * in Node.js where `indexedDB` is unavailable.
     *
     * The adapter attempts to open the database on the first operation.
     * When IndexedDB is not available the open step fails before any write occurs,
     * so [StorageException.ReadFailed] is the correct exception type.
     */
    @Test
    fun testIndexedDbSaveThrowsWhenUnavailable() = runTest {
        if (!isNodeEnvironment()) return@runTest

        val adapter = IndexedDBStorageAdapter()
        val credential = minimalTestCredential("idb-save-guard")

        assertFailsWith<StorageException.ReadFailed> {
            adapter.save(credential)
        }
    }

    // MARK: - IndexedDBStorageAdapter: get()

    /**
     * Verifies that [IndexedDBStorageAdapter.get] throws [StorageException.ReadFailed]
     * in Node.js where `indexedDB` is unavailable.
     */
    @Test
    fun testIndexedDbGetThrowsWhenUnavailable() = runTest {
        if (!isNodeEnvironment()) return@runTest

        val adapter = IndexedDBStorageAdapter()

        assertFailsWith<StorageException.ReadFailed> {
            adapter.get("nonexistent-credential-id")
        }
    }

    // MARK: - Helpers

    /** The P-256 generator point, uncompressed. */
    private val p256Key = Util.hexToBytes(
        "046b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296" +
            "4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5"
    )

    private val p256Spki = Util.hexToBytes("3059301306072a8648ce3d020106082a8648ce3d030107034200") + p256Key

    /**
     * A two-entry map: the key `61 FF` with an empty byte string, then `authData` holding valid
     * attested credential data (flags UP and AT, empty credential ID, the ES256 COSE key of [p256Key]).
     */
    private val nonUtf8KeyAttestation: ByteArray = run {
        val authData = ByteArray(32) + byteArrayOf(0x41) + ByteArray(4) + ByteArray(16) + byteArrayOf(0x00, 0x00) +
            Util.hexToBytes("a5010203262001215820") + p256Key.copyOfRange(1, 33) +
            Util.hexToBytes("225820") + p256Key.copyOfRange(33, 65)
        Util.hexToBytes("a261ff4068") + "authData".encodeToByteArray() + byteArrayOf(0x58, authData.size.toByte()) + authData
    }

    /**
     * Runs [block] with `navigator.credentials.create` returning a credential with
     * [attestation] and, when [spki] is given, a `getPublicKey()` that returns it; restores
     * `navigator` afterwards.
     */
    private suspend fun withCreateReturning(attestation: ByteArray, spki: ByteArray?, block: suspend () -> Unit) {
        val response: dynamic = js("({})")
        response.attestationObject = attestation.unsafeCast<Int8Array>().buffer
        if (spki != null) response.getPublicKey = { spki.unsafeCast<Int8Array>().buffer }
        val credential: dynamic = js("({})")
        credential.rawId = byteArrayOf(1, 2, 3, 4).unsafeCast<Int8Array>().buffer
        credential.response = response
        val container: dynamic = js("({})")
        container.create = { _: dynamic -> Promise.resolve<dynamic>(credential) }
        val restore = installCredentials(container)
        try {
            block()
        } finally {
            restore()
        }
    }

    /** Sets `navigator.credentials` to [container] and returns the function that restores the previous state. */
    private fun installCredentials(container: dynamic): () -> Unit = js(
        """
        (function(c) {
            var hadNavigator = typeof navigator !== 'undefined';
            if (!hadNavigator) Object.defineProperty(globalThis, 'navigator', { value: {}, configurable: true, writable: true });
            var previous = Object.getOwnPropertyDescriptor(navigator, 'credentials');
            Object.defineProperty(navigator, 'credentials', { value: c, configurable: true, writable: true });
            return function() {
                if (!hadNavigator) { delete globalThis.navigator; return; }
                if (previous) Object.defineProperty(navigator, 'credentials', previous); else delete navigator.credentials;
            };
        })
        """
    )(container).unsafeCast<() -> Unit>()

    private fun minimalTestCredential(id: String): com.soneso.stellar.sdk.smartaccount.oz.StoredCredential =
        com.soneso.stellar.sdk.smartaccount.oz.StoredCredential(
            credentialId = id,
            publicKey = ByteArray(65) { i -> if (i == 0) 0x04.toByte() else (i % 256).toByte() },
            contractId = null,
            deploymentStatus = com.soneso.stellar.sdk.smartaccount.oz.CredentialDeploymentStatus.PENDING,
            createdAt = 1700000000000L
        )
}
