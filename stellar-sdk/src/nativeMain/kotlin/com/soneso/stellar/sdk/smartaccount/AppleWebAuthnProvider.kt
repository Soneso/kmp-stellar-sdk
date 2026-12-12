//
//  AppleWebAuthnProvider.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.smartaccount

import com.soneso.stellar.sdk.smartaccount.core.SmartAccountUtils
import com.soneso.stellar.sdk.smartaccount.core.WebAuthnCborParser
import com.soneso.stellar.sdk.smartaccount.oz.OZConstants
import com.soneso.stellar.sdk.smartaccount.core.WebAuthnException
import com.soneso.stellar.sdk.smartaccount.oz.AllowCredential
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnAuthenticationResult
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnProvider
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnRegistrationResult
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import platform.AuthenticationServices.ASAuthorizationControllerDelegateProtocol
import platform.AuthenticationServices.ASAuthorizationControllerPresentationContextProvidingProtocol
import platform.AuthenticationServices.ASAuthorization
import platform.AuthenticationServices.ASAuthorizationController
import platform.AuthenticationServices.ASAuthorizationRequest
import platform.AuthenticationServices.ASPresentationAnchor
import platform.AuthenticationServices.ASAuthorizationPlatformPublicKeyCredentialAssertion
import platform.AuthenticationServices.ASAuthorizationPlatformPublicKeyCredentialProvider
import platform.AuthenticationServices.ASAuthorizationPlatformPublicKeyCredentialRegistration
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSSelectorFromString
import platform.Foundation.create
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.posix.memcpy
import kotlin.concurrent.AtomicInt
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Apple-native WebAuthn provider using AuthenticationServices framework.
 *
 * This provider implements WebAuthn passkey operations for iOS 16+ and macOS 13+
 * using Apple's ASAuthorizationPlatformPublicKeyCredentialProvider. It provides
 * biometric-secured credential creation and assertion for Stellar smart account
 * operations.
 *
 * The provider handles:
 * - Passkey creation with platform authenticator (Touch ID / Face ID)
 * - Passkey assertion for transaction signing
 * - Automatic public key extraction from attestation data
 * - Proper bridging of delegate callbacks to Kotlin coroutines
 *
 * Usage:
 * ```kotlin
 * val provider = AppleWebAuthnProvider(
 *     rpId = "example.com",
 *     rpName = "My Stellar Wallet"
 * )
 *
 * val config = OZSmartAccountConfig.builder(...)
 *     .webauthnProvider(provider)
 *     .build()
 * ```
 *
 * Note on macOS: ASAuthorizationController requires a presentation context provider
 * (ASAuthorizationControllerPresentationContextProviding) to specify the window in which
 * to present the authorization sheet. On iOS this is handled automatically. On macOS,
 * callers should set the presentationContextProvider on the controller via a platform-specific
 * integration point (e.g., a SwiftUI bridge or AppKit delegate). A future API revision may
 * accept an optional presentation context parameter.
 *
 * @property rpId The WebAuthn Relying Party identifier. Must match the domain where
 *           credentials are registered. For iOS apps, this must be an associated domain.
 * @property rpName Human-readable name displayed during authentication prompts.
 * @property timeout Operation timeout in milliseconds. Defaults to
 *           [OZConstants.WEBAUTHN_TIMEOUT_MS] (60 seconds). When it expires, the provider
 *           throws [WebAuthnException.RegistrationFailed] or
 *           [WebAuthnException.AuthenticationFailed]. On iOS 16 and macOS 13 or later, the
 *           provider dismisses the passkey sheet. On older systems, the sheet stays open and
 *           later results are ignored.
 */
class AppleWebAuthnProvider(
    private val rpId: String,
    private val rpName: String,
    private val timeout: Long = OZConstants.WEBAUTHN_TIMEOUT_MS
) : WebAuthnProvider {

    /**
     * Creates the controller that presents a request. Tests replace it to observe
     * presentation and cancellation without system UI.
     */
    internal var authorizationControllerFactory: (ASAuthorizationRequest) -> ASAuthorizationController =
        { ASAuthorizationController(authorizationRequests = listOf(it)) }

    /** Creates the state of each request. Tests replace it to check that a request released its references. */
    internal var requestStateFactory: () -> AuthorizationRequestState = { AuthorizationRequestState() }

    /**
     * Optional presentation context provider for the authorization controller.
     *
     * On macOS, ASAuthorizationController requires a presentation context provider
     * that returns the window (ASPresentationAnchor / NSWindow) in which to display
     * the passkey sheet. Without this, macOS will fail with error code 1004
     * ("No host window provided").
     *
     * On iOS, this is not required — the system automatically presents the sheet.
     *
     * Set this property before calling any registration or authentication methods
     * on macOS. The provider holds a strong reference to the context provider.
     *
     * Example from Swift (macOS):
     * ```swift
     * class WindowProvider: NSObject, ASAuthorizationControllerPresentationContextProviding {
     *     func presentationAnchor(for controller: ASAuthorizationController) -> ASPresentationAnchor {
     *         return NSApplication.shared.keyWindow ?? NSWindow()
     *     }
     * }
     * provider.presentationContextProvider = WindowProvider()
     * ```
     */
    var presentationContextProvider: ASAuthorizationControllerPresentationContextProvidingProtocol? = null

    init {
        require(rpId.isNotBlank()) { "rpId must not be blank" }
        require(rpName.isNotBlank()) { "rpName must not be blank" }
        require(timeout > 0) { "timeout must be positive" }
    }

    /**
     * Registers a new WebAuthn credential (passkey creation) using Apple's
     * AuthenticationServices framework.
     *
     * Triggers the platform authenticator (Touch ID / Face ID) to create a new
     * secp256r1 passkey. The resulting credential is bound to the configured
     * Relying Party ID and can be used to deploy and operate a smart account.
     *
     * The challenge bytes are passed directly to the platform authenticator
     * without modification.
     *
     * @param challenge The challenge bytes to bind to the credential (typically 32 bytes)
     * @param userId User identifier bytes for the credential (used for discoverable credentials)
     * @param userName Human-readable name displayed in the passkey creation dialog
     * @return [WebAuthnRegistrationResult] with credential ID, public key, attestation object,
     *         transport hints, device type, and backup status
     * @throws WebAuthnException.Cancelled if the user dismissed the authentication dialog
     * @throws WebAuthnException.NotSupported if passkeys are not available on this device
     * @throws WebAuthnException.RegistrationFailed if credential creation fails for any other reason
     */
    @OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
    override suspend fun register(
        challenge: ByteArray,
        userId: ByteArray,
        userName: String
    ): WebAuthnRegistrationResult {
        val challengeData = challenge.toNSData()
        val userIdData = userId.toNSData()

        val provider = ASAuthorizationPlatformPublicKeyCredentialProvider(rpId)
        val request = provider.createCredentialRegistrationRequestWithChallenge(
            challenge = challengeData,
            name = userName,
            userID = userIdData
        )

        val authorization = performAuthorizationRequest(request, isRegistration = true)
        val credential = authorization.credential

        if (credential !is ASAuthorizationPlatformPublicKeyCredentialRegistration) {
            throw WebAuthnException.registrationFailed(
                "Unexpected credential type: ${credential::class.simpleName}"
            )
        }

        val credentialId = credential.credentialID.toByteArray()
        val rawAttestationObject = credential.rawAttestationObject
            ?: throw WebAuthnException.registrationFailed(
                "Attestation object is null"
            )
        val attestationBytes = rawAttestationObject.toByteArray()

        // Extract public key from attestation object using SmartAccountUtils
        // which handles CBOR parsing and COSE key extraction.
        val publicKey = try {
            SmartAccountUtils.extractPublicKeyFromAttestationObject(attestationBytes)
        } catch (e: Exception) {
            throw WebAuthnException.registrationFailed(
                "Failed to extract public key from attestation: ${e.message}",
                e
            )
        }

        // Parse authenticator data from the attestation object to determine
        // device type and backup status from the flags byte.
        val authData = WebAuthnCborParser.extractAuthenticatorDataFromAttestation(attestationBytes)
        val parsedFlags = WebAuthnCborParser.parseAuthenticatorFlags(authData)
        val deviceType = parsedFlags.deviceType
        val backedUp = parsedFlags.backedUp

        return WebAuthnRegistrationResult(
            credentialId = credentialId,
            publicKey = publicKey,
            attestationObject = attestationBytes,
            transports = listOf("internal"),
            deviceType = deviceType,
            backedUp = backedUp
        )
    }

    /**
     * Authenticates with an existing WebAuthn credential (passkey assertion) using
     * Apple's AuthenticationServices framework.
     *
     * Triggers the platform authenticator (Touch ID / Face ID) to sign the provided
     * challenge with an existing passkey. The resulting signature can be used to
     * authorize Stellar smart account transactions.
     *
     * The challenge bytes are passed directly to the platform authenticator
     * without modification.
     *
     * Transport hints in [AllowCredential.transports] are intentionally ignored.
     * [ASAuthorizationPlatformPublicKeyCredentialDescriptor] has no API for transport
     * hints — Apple manages hybrid and cross-device flows at the OS level.
     *
     * @param challenge The challenge bytes to sign (authorization payload hash, typically 32 bytes)
     * @param allowCredentials Optional list of [AllowCredential] entries to restrict authentication
     *        to specific passkeys. Only the credential ID is used; transport hints are ignored.
     *        If null or empty, all registered passkeys for the relying party are eligible.
     * @return [WebAuthnAuthenticationResult] with credential ID, authenticator data,
     *         client data JSON, and DER-encoded signature
     * @throws WebAuthnException.Cancelled if the user dismissed the authentication dialog
     * @throws WebAuthnException.NotSupported if passkeys are not available on this device
     * @throws WebAuthnException.AuthenticationFailed if assertion fails for any other reason
     */
    @OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
    override suspend fun authenticate(
        challenge: ByteArray,
        allowCredentials: List<AllowCredential>?
    ): WebAuthnAuthenticationResult {
        val challengeData = challenge.toNSData()

        val provider = ASAuthorizationPlatformPublicKeyCredentialProvider(rpId)
        val request = provider.createCredentialAssertionRequestWithChallenge(challengeData)

        // Require user verification so the authenticator sets the UV bit in the
        // authenticator data flags. The OZ WebAuthn verifier contract checks UV=true
        // (error #3117 VerifiedBitNotSet). On macOS with the default "preferred" setting,
        // the system may return UV=false even after Touch ID — setting "required" forces it.
        request.userVerificationPreference =
            platform.AuthenticationServices.ASAuthorizationPublicKeyCredentialUserVerificationPreferenceRequired

        // Set allowed credentials to restrict which passkeys the system presents.
        // Without this, macOS shows a picker for all passkeys matching the RP ID.
        // Transport hints (AllowCredential.transports) are intentionally not passed to
        // ASAuthorizationPlatformPublicKeyCredentialDescriptor — that API has no transport
        // parameter; Apple handles hybrid/cross-device transport selection at the OS level.
        if (!allowCredentials.isNullOrEmpty()) {
            val descriptors = allowCredentials.map { allowCredential ->
                platform.AuthenticationServices.ASAuthorizationPlatformPublicKeyCredentialDescriptor(
                    credentialID = allowCredential.id.toNSData()
                )
            }
            request.allowedCredentials = descriptors
        }

        val authorization = performAuthorizationRequest(request, isRegistration = false)
        val credential = authorization.credential

        if (credential !is ASAuthorizationPlatformPublicKeyCredentialAssertion) {
            throw WebAuthnException.authenticationFailed(
                "Unexpected credential type: ${credential::class.simpleName}"
            )
        }

        val credentialId = credential.credentialID.toByteArray()
        val rawAuthenticatorData = credential.rawAuthenticatorData
            ?: throw WebAuthnException.authenticationFailed(
                "Authenticator data is null"
            )
        val authenticatorData = rawAuthenticatorData.toByteArray()
        val clientDataJSON = credential.rawClientDataJSON.toByteArray()
        val signatureData = credential.signature
            ?: throw WebAuthnException.authenticationFailed(
                "Signature is null"
            )
        val signature = signatureData.toByteArray()

        return WebAuthnAuthenticationResult(
            credentialId = credentialId,
            authenticatorData = authenticatorData,
            clientDataJSON = clientDataJSON,
            signature = signature
        )
    }

    // MARK: - Private Implementation

    /**
     * Executes an ASAuthorization request and suspends until the delegate receives
     * a result or an error.
     *
     * This bridges Apple's delegate-based ASAuthorizationController API to Kotlin
     * coroutines using [suspendCancellableCoroutine]. The coroutine is resumed
     * when the delegate receives either a successful authorization or an error.
     *
     * The operation is bounded by the configured [timeout]. When the timeout expires or the
     * caller's coroutine is cancelled first, the provider stops waiting and ignores later
     * delegate callbacks. On iOS 16 and macOS 13 or later, the provider dismisses the passkey
     * sheet with `ASAuthorizationController.cancel()`. On older systems, the sheet stays open
     * and later results are ignored. The provider's own timeout throws a [WebAuthnException];
     * a cancellation of the caller, including the caller's own timeout, propagates unchanged.
     *
     * @param request The ASAuthorization request to perform
     * @param isRegistration True if this is a registration ceremony, false for authentication.
     *        Used to select the appropriate error type in [mapAuthorizationError].
     * @return The successful [ASAuthorization] result
     * @throws WebAuthnException.Cancelled if the user cancelled the operation
     * @throws WebAuthnException.NotSupported if passkeys are not supported
     * @throws WebAuthnException.RegistrationFailed or [WebAuthnException.AuthenticationFailed]
     *         on timeout and for other failures
     */
    @OptIn(BetaInteropApi::class)
    private suspend fun performAuthorizationRequest(
        request: ASAuthorizationRequest,
        isRegistration: Boolean
    ): ASAuthorization = withTimeoutOrNull(timeout) {
        suspendCancellableCoroutine { continuation ->
            val state = requestStateFactory()
            state.delegate = AuthorizationDelegate(
                onSuccess = { authorization ->
                    if (state.claim()) {
                        state.release()
                        continuation.resume(authorization)
                    }
                },
                onError = { error ->
                    if (state.claim()) {
                        state.release()
                        continuation.resumeWithException(mapAuthorizationError(error, isRegistration))
                    }
                }
            )

            // ASAuthorizationController must be created and perform requests on
            // the main thread. On macOS, performing requests from a background
            // thread causes the system to reject the authorization sheet with
            // error code 1004 ("Told not to present authorization sheet").
            // Presentation and dismissal both run on the main queue, so a dismissal
            // always sees the controller of a request that was presented.
            dispatch_async(dispatch_get_main_queue()) {
                if (state.isClaimed) return@dispatch_async
                val controller = authorizationControllerFactory(request)
                controller.delegate = state.delegate
                presentationContextProvider?.let {
                    controller.presentationContextProvider = it
                }
                state.controller = controller
                controller.performRequests()
            }

            continuation.invokeOnCancellation {
                if (state.claim()) {
                    dispatch_async(dispatch_get_main_queue()) { state.dismiss() }
                }
            }
        }
    } ?: throw if (isRegistration) {
        WebAuthnException.registrationFailed("WebAuthn operation timed out after ${timeout}ms")
    } else {
        WebAuthnException.authenticationFailed("WebAuthn operation timed out after ${timeout}ms")
    }

    /**
     * Maps ASAuthorization errors to the appropriate [WebAuthnException] subtype.
     *
     * Error code mapping (from ASAuthorizationError):
     * - 1000: Unknown error
     * - 1001: Cancelled by user
     * - 1002: Invalid response
     * - 1003: Not handled
     * - 1004: Failed
     * - 1005: Not interactive (macOS)
     *
     * @param error The NSError from the authorization controller
     * @param isRegistration True if this error occurred during registration, false for
     *        authentication. Determines whether [WebAuthnException.RegistrationFailed]
     *        or [WebAuthnException.AuthenticationFailed] is returned.
     * @return The corresponding [WebAuthnException]
     */
    private fun mapAuthorizationError(error: NSError, isRegistration: Boolean): WebAuthnException {
        // ASAuthorizationError codes (ASAuthorizationErrorDomain)
        return when (error.code) {
            1001L -> WebAuthnException.cancelled()
            1002L -> {
                val msg = "Invalid response from authenticator: ${error.localizedDescription}"
                if (isRegistration) WebAuthnException.registrationFailed(msg)
                else WebAuthnException.authenticationFailed(msg)
            }
            1003L -> WebAuthnException.notSupported(
                "Passkey operation not handled: ${error.localizedDescription}"
            )
            1004L -> {
                val msg = "Authenticator operation failed: ${error.localizedDescription}"
                if (isRegistration) WebAuthnException.registrationFailed(msg)
                else WebAuthnException.authenticationFailed(msg)
            }
            else -> {
                val msg = "Authorization error (code ${error.code}): ${error.localizedDescription}"
                if (isRegistration) WebAuthnException.registrationFailed(msg)
                else WebAuthnException.authenticationFailed(msg)
            }
        }
    }

    companion object {
        /**
         * Creates an AppleWebAuthnProvider for the given relying party configuration.
         *
         * This is a convenience factory method. On iOS, the rpId must match an
         * associated domain configured in the app's entitlements. On macOS, the rpId
         * must match a domain associated with the app.
         *
         * @param rpId The WebAuthn Relying Party identifier (domain)
         * @param rpName Human-readable name for the relying party
         * @param timeout Operation timeout in milliseconds (default:
         *        [OZConstants.WEBAUTHN_TIMEOUT_MS])
         * @return A configured [AppleWebAuthnProvider] instance
         */
        fun create(
            rpId: String,
            rpName: String,
            timeout: Long = OZConstants.WEBAUTHN_TIMEOUT_MS
        ): AppleWebAuthnProvider = AppleWebAuthnProvider(rpId, rpName, timeout)
    }
}

// MARK: - ASAuthorizationController Delegate

/**
 * Internal delegate implementation for ASAuthorizationController that bridges
 * Apple's callback-based API to Kotlin lambda callbacks.
 *
 * This class implements [ASAuthorizationControllerDelegateProtocol] and forwards
 * authorization results and errors to the provided callback functions.
 *
 * The delegate must be kept alive (held by a strong reference) for the duration
 * of the authorization operation, as ASAuthorizationController holds a weak
 * reference to its delegate.
 */
@Suppress("CONFLICTING_OVERLOADS")
private class AuthorizationDelegate(
    private val onSuccess: (ASAuthorization) -> Unit,
    private val onError: (NSError) -> Unit
) : NSObject(), ASAuthorizationControllerDelegateProtocol {

    /**
     * Called when authorization completes successfully.
     */
    override fun authorizationController(
        controller: ASAuthorizationController,
        didCompleteWithAuthorization: ASAuthorization
    ) {
        onSuccess(didCompleteWithAuthorization)
    }

    /**
     * Called when authorization fails with an error.
     */
    override fun authorizationController(
        controller: ASAuthorizationController,
        didCompleteWithError: NSError
    ) {
        onError(didCompleteWithError)
    }
}

/**
 * The state of one authorization request.
 *
 * The first of the delegate callback, the provider's timeout and the caller's cancellation
 * claims the request; every later one is ignored. The controller holds its delegate weakly,
 * so this state holds it until the request ends; the pending presentation block and the
 * continuation's cancellation handler keep this state reachable. [controller], [release]
 * and [dismiss] are used on the main queue only.
 */
internal class AuthorizationRequestState {
    private val claimed = AtomicInt(0)
    var delegate: ASAuthorizationControllerDelegateProtocol? = null
    var controller: ASAuthorizationController? = null

    val isClaimed: Boolean get() = claimed.value != 0

    fun claim(): Boolean = claimed.compareAndSet(0, 1)

    fun release() {
        controller?.delegate = null
        controller = null
        delegate = null
    }

    /**
     * Dismisses the sheet of a presented request, then releases it. `cancel()` exists from
     * iOS 16 and macOS 13; on older systems the sheet stays open until the user closes it,
     * and its result is ignored.
     */
    @OptIn(ExperimentalForeignApi::class)
    fun dismiss() {
        controller?.let {
            if (it.respondsToSelector(NSSelectorFromString("cancel"))) it.cancel()
        }
        release()
    }
}

// MARK: - NSData / ByteArray Extensions

/**
 * Converts a [ByteArray] to [NSData].
 *
 * Creates a new NSData instance containing a copy of the byte array contents.
 * The data is copied, so modifications to the original byte array do not affect
 * the returned NSData.
 *
 * @return NSData containing the byte array contents
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal fun ByteArray.toNSData(): NSData {
    if (isEmpty()) return NSData()
    return usePinned { pinned ->
        NSData.create(
            bytes = pinned.addressOf(0),
            length = size.toULong()
        )
    }
}

/**
 * Converts an [NSData] to [ByteArray].
 *
 * Creates a new ByteArray containing a copy of the NSData contents.
 * The data is copied, so modifications to the returned byte array do not affect
 * the original NSData.
 *
 * @return ByteArray containing the NSData contents
 */
@OptIn(ExperimentalForeignApi::class)
internal fun NSData.toByteArray(): ByteArray {
    val length = this.length.toInt()
    if (length == 0) return ByteArray(0)
    val bytes = ByteArray(length)
    bytes.usePinned { pinned ->
        memcpy(pinned.addressOf(0), this.bytes, this.length)
    }
    return bytes
}
