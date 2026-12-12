//
//  AppleWebAuthnProviderTest.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.unitTests.smartaccount

import com.soneso.stellar.sdk.smartaccount.AppleWebAuthnProvider
import com.soneso.stellar.sdk.smartaccount.AuthorizationRequestState
import com.soneso.stellar.sdk.smartaccount.core.WebAuthnException
import com.soneso.stellar.sdk.smartaccount.toByteArray
import com.soneso.stellar.sdk.smartaccount.toNSData
import com.soneso.stellar.sdk.smartaccount.oz.OZConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import platform.AuthenticationServices.ASAuthorizationController
import platform.AuthenticationServices.ASAuthorizationErrorCanceled
import platform.AuthenticationServices.ASAuthorizationErrorDomain
import platform.AuthenticationServices.ASAuthorizationErrorFailed
import platform.AuthenticationServices.ASAuthorizationRequest
import platform.Foundation.NSDate
import platform.Foundation.NSDefaultRunLoopMode
import platform.Foundation.NSError
import platform.Foundation.NSRunLoop
import platform.Foundation.NSThread
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runMode
import platform.Foundation.timeIntervalSinceNow
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tests for [AppleWebAuthnProvider] constructor validation, the request lifecycle of
 * register() and authenticate() with a recording controller in place of the system
 * sheet, and the internal [ByteArray.toNSData] / [NSData.toByteArray] round-trips.
 *
 * Round-trip tests verify that data is faithfully preserved through NSData conversion
 * and that copy semantics hold: mutating the source after conversion does not affect
 * the converted result.
 *
 * Lifecycle tests run on the main thread, drain the main queue through the main run
 * loop, and move the provider's timeout in virtual time. A successful passkey result
 * needs a live AuthenticationServices session and is covered by manual testing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppleWebAuthnProviderTest {

    // MARK: - Request Lifecycle

    @Test
    fun testTimeoutAfterPresentationDismissesSheetOnce() = runTest {
        val controllers = mutableListOf<RecordingController>()
        val states = mutableListOf<AuthorizationRequestState>()
        val provider = recordingProvider(controllers, states, timeout = 50L)
        var result: Result<*>? = null
        launch { result = runCatching { provider.authenticate(ByteArray(32), null) } }
        runCurrent()
        drainMainQueue()
        val controller = controllers.single()
        assertEquals(1, controller.performCount)

        advanceUntilIdle()
        drainMainQueue()
        val error = assertIs<WebAuthnException.AuthenticationFailed>(result?.exceptionOrNull())
        assertEquals("WebAuthn authentication failed: WebAuthn operation timed out after 50ms", error.message)
        assertEquals(1, controller.cancelCount)
        assertReleased(states, controller)
    }

    @Test
    fun testCallerCancellationAfterPresentationDismissesSheetOnce() = runTest {
        val controllers = mutableListOf<RecordingController>()
        val states = mutableListOf<AuthorizationRequestState>()
        val provider = recordingProvider(controllers, states)
        var result: Result<*>? = null
        val job = launch { result = runCatching { provider.authenticate(ByteArray(32), null) } }
        runCurrent()
        drainMainQueue()
        val controller = controllers.single()

        job.cancel()
        runCurrent()
        drainMainQueue()
        assertIs<CancellationException>(result?.exceptionOrNull())
        assertEquals(1, controller.cancelCount)
        assertReleased(states, controller)
    }

    @Test
    fun testTimeoutBeforePresentationPresentsNothing() = runTest {
        val controllers = mutableListOf<RecordingController>()
        val states = mutableListOf<AuthorizationRequestState>()
        val provider = recordingProvider(controllers, states, timeout = 50L)
        var result: Result<*>? = null
        launch { result = runCatching { provider.register(ByteArray(32), ByteArray(16), "alice") } }
        runCurrent()
        advanceUntilIdle()
        drainMainQueue()
        val error = assertIs<WebAuthnException.RegistrationFailed>(result?.exceptionOrNull())
        assertEquals("WebAuthn registration failed: WebAuthn operation timed out after 50ms", error.message)
        assertTrue(controllers.isEmpty())
        assertReleased(states)
    }

    @Test
    fun testCallerCancellationBeforePresentationPresentsNothing() = runTest {
        val controllers = mutableListOf<RecordingController>()
        val states = mutableListOf<AuthorizationRequestState>()
        val provider = recordingProvider(controllers, states)
        var result: Result<*>? = null
        val job = launch { result = runCatching { provider.authenticate(ByteArray(32), null) } }
        runCurrent()
        job.cancel()
        runCurrent()
        drainMainQueue()
        assertIs<CancellationException>(result?.exceptionOrNull())
        assertTrue(controllers.isEmpty())
        assertReleased(states)
    }

    @Test
    fun testDelegateErrorBeforeTimeoutCompletesWithoutCancel() = runTest {
        val controllers = mutableListOf<RecordingController>()
        val states = mutableListOf<AuthorizationRequestState>()
        val provider = recordingProvider(controllers, states, timeout = 50L)
        var result: Result<*>? = null
        launch { result = runCatching { provider.authenticate(ByteArray(32), null) } }
        runCurrent()
        drainMainQueue()
        val controller = controllers.single()
        val delegate = assertNotNull(controller.delegate)

        delegate.authorizationController(controller, didCompleteWithError = authorizationError(ASAuthorizationErrorFailed))
        runCurrent()
        val error = assertIs<WebAuthnException.AuthenticationFailed>(result?.exceptionOrNull())
        assertTrue(error.message!!.startsWith("WebAuthn authentication failed: Authenticator operation failed"))
        assertReleased(states, controller)

        delegate.authorizationController(controller, didCompleteWithError = authorizationError(ASAuthorizationErrorCanceled))
        advanceUntilIdle()
        drainMainQueue()
        assertEquals(error, result?.exceptionOrNull())
        assertEquals(0, controller.cancelCount)
    }

    @Test
    fun testCallerTimeoutPropagatesAsCallerCancellation() = runTest {
        val controllers = mutableListOf<RecordingController>()
        val states = mutableListOf<AuthorizationRequestState>()
        val provider = recordingProvider(controllers, states)
        var result: Result<*>? = null
        launch { result = runCatching { withTimeout(100L) { provider.authenticate(ByteArray(32), null) } } }
        runCurrent()
        drainMainQueue()
        val controller = controllers.single()

        advanceUntilIdle()
        drainMainQueue()
        assertIs<TimeoutCancellationException>(result?.exceptionOrNull())
        assertEquals(1, controller.cancelCount)
        assertReleased(states, controller)
    }

    // MARK: - Constructor Validation

    @Test
    fun testBlankRpIdThrows() {
        assertFailsWith<IllegalArgumentException> {
            AppleWebAuthnProvider(rpId = "", rpName = "My Wallet")
        }
    }

    @Test
    fun testBlankRpIdWhitespaceOnlyThrows() {
        assertFailsWith<IllegalArgumentException> {
            AppleWebAuthnProvider(rpId = "   ", rpName = "My Wallet")
        }
    }

    @Test
    fun testBlankRpNameThrows() {
        assertFailsWith<IllegalArgumentException> {
            AppleWebAuthnProvider(rpId = "example.com", rpName = "")
        }
    }

    @Test
    fun testBlankRpNameWhitespaceOnlyThrows() {
        assertFailsWith<IllegalArgumentException> {
            AppleWebAuthnProvider(rpId = "example.com", rpName = "   ")
        }
    }

    @Test
    fun testZeroTimeoutThrows() {
        assertFailsWith<IllegalArgumentException> {
            AppleWebAuthnProvider(rpId = "example.com", rpName = "My Wallet", timeout = 0L)
        }
    }

    @Test
    fun testNegativeTimeoutThrows() {
        assertFailsWith<IllegalArgumentException> {
            AppleWebAuthnProvider(rpId = "example.com", rpName = "My Wallet", timeout = -1L)
        }
    }

    @Test
    fun testValidConstructionWithDefaultTimeout() {
        val provider = AppleWebAuthnProvider(rpId = "example.com", rpName = "My Wallet")
        assertNotNull(provider)
    }

    @Test
    fun testValidConstructionWithExplicitTimeout() {
        val provider = AppleWebAuthnProvider(
            rpId = "stellar.example.com",
            rpName = "Stellar Smart Wallet",
            timeout = 30_000L
        )
        assertNotNull(provider)
    }

    @Test
    fun testValidConstructionViaFactoryMethod() {
        val provider = AppleWebAuthnProvider.create(
            rpId = "example.com",
            rpName = "My Wallet",
            timeout = OZConstants.WEBAUTHN_TIMEOUT_MS
        )
        assertNotNull(provider)
    }

    // MARK: - ByteArray <-> NSData Round-trips

    @Test
    fun testEmptyByteArrayRoundTrip() {
        val original = ByteArray(0)
        val nsData = original.toNSData()
        val result = nsData.toByteArray()
        assertEquals(0, result.size)
        assertContentEquals(original, result)
    }

    @Test
    fun testSingleByteRoundTrip() {
        val original = byteArrayOf(0x42)
        val result = original.toNSData().toByteArray()
        assertContentEquals(original, result)
    }

    @Test
    fun testThirtyTwoByteChallengeRoundTrip() {
        val original = ByteArray(32) { it.toByte() }
        val result = original.toNSData().toByteArray()
        assertContentEquals(original, result)
        assertEquals(32, result.size)
    }

    @Test
    fun testSixtyFiveBytePublicKeyRoundTrip() {
        // Uncompressed secp256r1 public key format: 0x04 || X (32 bytes) || Y (32 bytes)
        val original = ByteArray(65) { i ->
            if (i == 0) 0x04.toByte() else (i * 3 and 0xFF).toByte()
        }
        val result = original.toNSData().toByteArray()
        assertContentEquals(original, result)
        assertEquals(65, result.size)
        assertEquals(0x04.toByte(), result[0])
    }

    @Test
    fun testAllByteValuesRoundTrip() {
        // Ensure all possible byte values (0x00 through 0xFF) survive the conversion
        val original = ByteArray(256) { it.toByte() }
        val result = original.toNSData().toByteArray()
        assertContentEquals(original, result)
    }

    @Test
    fun testByteArrayToNSDataCopySemantics() {
        // Mutating the source byte array after conversion must not affect NSData
        val original = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val nsData = original.toNSData()
        original[0] = 0xFF.toByte()
        val result = nsData.toByteArray()
        // First byte should still be 0x01, not 0xFF
        assertEquals(0x01.toByte(), result[0])
    }

    @Test
    fun testNSDataToByteArrayCopySemantics() {
        // Mutating the returned ByteArray must not affect the source NSData
        val original = byteArrayOf(0x10, 0x20, 0x30)
        val nsData = original.toNSData()
        val result1 = nsData.toByteArray()
        result1[0] = 0xFF.toByte()
        // A second conversion from the same NSData must still yield the original value
        val result2 = nsData.toByteArray()
        assertEquals(0x10.toByte(), result2[0])
    }

    private fun recordingProvider(
        controllers: MutableList<RecordingController>,
        states: MutableList<AuthorizationRequestState>,
        timeout: Long = OZConstants.WEBAUTHN_TIMEOUT_MS
    ) = AppleWebAuthnProvider(rpId = "example.com", rpName = "My Wallet", timeout = timeout).apply {
        authorizationControllerFactory = { request -> RecordingController(request).also { controllers.add(it) } }
        requestStateFactory = { AuthorizationRequestState().also { states.add(it) } }
    }

    private fun assertReleased(states: List<AuthorizationRequestState>, controller: RecordingController? = null) {
        val state = states.single()
        assertNull(state.controller)
        assertNull(state.delegate)
        if (controller != null) assertNull(controller.delegate)
    }

    /** Runs the main run loop until a sentinel block queued behind all pending main-queue work has run. */
    private fun drainMainQueue() {
        assertTrue(NSThread.isMainThread, "the main queue drains only from the main thread")
        var drained = false
        dispatch_async(dispatch_get_main_queue()) { drained = true }
        val deadline = NSDate.dateWithTimeIntervalSinceNow(MAIN_QUEUE_DRAIN_BOUND_SECONDS)
        while (!drained && deadline.timeIntervalSinceNow > 0) {
            NSRunLoop.mainRunLoop.runMode(NSDefaultRunLoopMode, beforeDate = deadline)
        }
        assertTrue(drained, "the main queue did not drain within $MAIN_QUEUE_DRAIN_BOUND_SECONDS s")
    }
}

private const val MAIN_QUEUE_DRAIN_BOUND_SECONDS = 5.0

private fun authorizationError(code: Long) = NSError(domain = ASAuthorizationErrorDomain, code = code, userInfo = null)

/**
 * Records presentation and cancellation without showing system UI. [cancel] reports
 * the cancellation to the delegate synchronously, as the system controller may.
 */
private class RecordingController(request: ASAuthorizationRequest) :
    ASAuthorizationController(authorizationRequests = listOf(request)) {
    var performCount = 0
    var cancelCount = 0

    override fun performRequests() {
        performCount++
    }

    override fun cancel() {
        cancelCount++
        delegate?.authorizationController(this, didCompleteWithError = authorizationError(ASAuthorizationErrorCanceled))
    }
}
