package com.soneso.smartdemo.util

import com.soneso.stellar.sdk.smartaccount.oz.AllowCredential
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnAuthenticationResult
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnProvider
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnRegistrationResult

/**
 * Delegates to another [WebAuthnProvider] and remembers the credential id of the last failed
 * authentication that asked for exactly one passkey, so a failed multi-signer operation can name
 * the passkey that did not sign.
 */
class RecordingWebAuthnProvider(private val inner: WebAuthnProvider) : WebAuthnProvider {
    private var failedCredentialId: ByteArray? = null

    /**
     * Returns the credential id of the last authentication when it failed and asked for exactly
     * one passkey, then forgets it. Returns null after a success, a registration, or an earlier call.
     */
    fun takeFailedCredentialId(): ByteArray? {
        val id = failedCredentialId
        failedCredentialId = null
        return id
    }

    override suspend fun register(
        challenge: ByteArray,
        userId: ByteArray,
        userName: String
    ): WebAuthnRegistrationResult {
        failedCredentialId = null
        return inner.register(challenge, userId, userName)
    }

    override suspend fun authenticate(
        challenge: ByteArray,
        allowCredentials: List<AllowCredential>?
    ): WebAuthnAuthenticationResult {
        failedCredentialId = null
        try {
            return inner.authenticate(challenge, allowCredentials)
        } catch (e: Throwable) {
            // A coroutine cancellation or the user's own cancel is no passkey that refused to sign.
            if (classifyWalletOperationError(e, e.message.orEmpty()) == WalletOperationError.FAILED) {
                failedCredentialId = allowCredentials?.singleOrNull()?.id
            }
            throw e
        }
    }
}
