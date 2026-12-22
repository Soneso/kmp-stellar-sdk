package com.soneso.smartdemo.util

import com.soneso.smartdemo.state.ActivityLogState
import com.soneso.stellar.sdk.smartaccount.core.ValidationException
import com.soneso.stellar.sdk.smartaccount.core.WalletException
import com.soneso.stellar.sdk.smartaccount.core.WalletProvenanceReason
import com.soneso.stellar.sdk.smartaccount.core.WebAuthnException
import com.soneso.stellar.sdk.smartaccount.oz.AllowCredential
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnAuthenticationResult
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnProvider
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnRegistrationResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ErrorUtilsTest {
    @Test
    fun runningCallCancellationPropagatesWithoutReportingAndCleansUp() = runTest {
        ActivityLogState.clear()
        val started = CompletableDeferred<Unit>()
        var caught: Throwable? = null
        var returned = false
        var failureCalled = false
        var dismissalMessage: String? = null
        var failureMessage: String? = null
        var busy = true
        var credential: String? = "pending-credential"
        var progress = "Deploying..."
        val job = launch {
            try {
                runWalletOperation(
                    call = {
                        started.complete(Unit)
                        awaitCancellation()
                    },
                    onFailure = { error ->
                        failureCalled = true
                        if (classifyWalletOperationError(error, "") == WalletOperationError.DISMISSED) {
                            dismissalMessage = "Passkey registration cancelled by user"
                            ActivityLogState.info(dismissalMessage!!)
                        } else {
                            failureMessage = "Retry failed: ${error.message}"
                            ActivityLogState.error(failureMessage!!)
                        }
                    },
                    cleanup = {
                        busy = false
                        credential = null
                        progress = ""
                    }
                )
                returned = true
            } catch (error: CancellationException) {
                caught = error
                throw error
            }
        }
        started.await()
        job.cancel(CancellationException("User cancelled"))
        job.join()

        assertIs<CancellationException>(caught)
        assertFalse(returned)
        assertFalse(failureCalled)
        assertNull(dismissalMessage)
        assertNull(failureMessage)
        assertTrue(ActivityLogState.entries.isEmpty())
        assertFalse(busy)
        assertNull(credential)
        assertEquals("", progress)
    }

    @Test
    fun operationFailureGuardReportsOriginalErrorThenCleansUp() = runTest {
        val failure = IllegalStateException("Deployment unavailable")
        val events = mutableListOf<String>()
        runWalletOperation(
            call = { throw failure },
            onFailure = {
                assertSame(failure, it)
                events.add("failure")
            },
            cleanup = { events.add("cleanup") }
        )
        assertEquals(listOf("failure", "cleanup"), events)
    }

    @Test
    fun operationSuccessGuardCleansUpWithoutFailure() = runTest {
        val events = mutableListOf<String>()
        runWalletOperation(
            call = { events.add("success") },
            onFailure = { events.add("failure") },
            cleanup = { events.add("cleanup") }
        )
        assertEquals(listOf("success", "cleanup"), events)
    }

    @Test
    fun classifierRecognizesTypedPasskeyDismissal() {
        assertEquals(
            WalletOperationError.DISMISSED,
            classifyWalletOperationError(WebAuthnException.Cancelled("Biometric sheet closed"), "Opaque NSError")
        )
    }

    @Test
    fun classifierChecksCancellationBeforeDismissalMessage() {
        val error = CancellationException("User cancelled")
        assertEquals(WalletOperationError.CANCELLED, classifyWalletOperationError(error, "User cancelled"))
    }

    @Test
    fun providerMessageFallbackGuardPreservesDismissalAndFailure() {
        for (message in listOf("The operation was cancelled", "User canceled", "User aborted")) {
            assertTrue(isUserCancellation(message))
            assertEquals(
                WalletOperationError.DISMISSED,
                classifyWalletOperationError(WebAuthnException.RegistrationFailed(message), "Opaque NSError")
            )
            assertEquals(WalletOperationError.DISMISSED, classifyWalletOperationError(null, message))
        }
        assertFalse(isUserCancellation("Provider unavailable"))
        assertEquals(WalletOperationError.FAILED, classifyWalletOperationError(null, "Provider unavailable"))
        assertEquals(
            WalletOperationError.FAILED,
            classifyWalletOperationError(IllegalStateException("Provider unavailable"), "User cancelled")
        )
    }

    @Test
    fun transientProvenanceRefusalTellsUserToRetryAndKeepsReason() {
        val sdkError = WalletException.provenanceUnverified(
            "CABC", WalletProvenanceReason.INDEXER_TARGET_INCOMPLETE, "the indexer lists the wallet as incomplete."
        )
        val error = assertFailsWith<ConnectRetryLaterException> {
            withConnectRetryHint { throw sdkError }
        }
        assertEquals(
            "Cannot verify the creation of smart account CABC: the indexer lists the wallet as incomplete. " +
                "This can change, so try again later.",
            error.message
        )
        assertSame(sdkError, error.cause)
    }

    @Test
    fun provenanceRefusalOutsideIndexerLagPassesThroughUnchanged() {
        val failures = listOf(
            // Not permanent, but waiting does not help: the configuration must accept the build.
            WalletException.provenanceUnverified("CABC", WalletProvenanceReason.BIRTH_BUILD_NOT_ACCEPTED, "build"),
            WalletException.provenanceUnverified("CABC", WalletProvenanceReason.CREATION_HASH_UNKNOWN, "no hash"),
            WalletException.ProvenanceUnverified("no reason", contractId = "CABC", reason = null)
        )
        for (failure in failures) {
            assertSame(failure, assertFailsWith<Throwable> {
                withConnectRetryHint { throw failure }
            })
        }
    }

    @Test
    fun ruleSelectionErrorPreservesSdkMessageAndCause() {
        val sdkError = ValidationException.invalidInput(
            "contextRuleIds",
            "Unable to resolve a unique context rule for <context>. " +
                "Pass the rule IDs through resolveContextRuleIds. Matched 2 rules: 1, 3."
        )
        val error = assertFailsWith<ContextRuleSelectionException> {
            withReadableRuleErrors { throw sdkError }
        }
        assertEquals(
            "The SDK could not select one context rule for this operation. This transaction was not submitted. " +
                sdkError.message,
            error.message
        )
        assertSame(sdkError, error.cause)
        assertFalse(isUserCancellation(error.message!!))
    }

    @Test
    fun unrelatedThrowablesPassThroughUnchanged() {
        val failures = listOf(
            ValidationException.invalidInput("amount", "Must be positive"),
            RuntimeException("Invalid input for contextRuleIds: unrelated type"),
            CancellationException("cancelled")
        )
        for (failure in failures) {
            assertSame(failure, assertFailsWith<Throwable> {
                withReadableRuleErrors { throw failure }
            })
        }
    }

    @Test
    fun theAccountsUnvalidatedContextRefusalIsExplained() {
        val message = "HostError: Error(Contract, #3002) in __check_auth"
        assertEquals(UNVALIDATED_CONTEXT_MESSAGE, describeAuthorizationFailure(message, byteArrayOf(1, 2, 3)))
        assertEquals(UNVALIDATED_CONTEXT_MESSAGE, describeAuthorizationFailure(message, null))
    }

    @Test
    fun aPasskeyThatFailedToSignIsNamed() {
        val credentialId = ByteArray(20) { it.toByte() }
        assertEquals(
            "Passkey AAECAwQFBgcICQoL... did not sign: The operation either timed out or was not allowed.",
            describeAuthorizationFailure("The operation either timed out or was not allowed.", credentialId)
        )
    }

    @Test
    fun aCancelledPasskeyPromptNamesNoPasskey() {
        assertEquals(PASSKEY_CANCELLED_MESSAGE, describeAuthorizationFailure("The operation was cancelled", byteArrayOf(1, 2, 3)))
    }

    @Test
    fun otherFailuresKeepTheirMessage() {
        assertEquals("Error(Contract, #3003)", describeAuthorizationFailure("Error(Contract, #3003)", null))
    }

    @Test
    fun theRecorderRemembersOnlyAFailedSinglePasskeyAuthenticationAndOnlyOnce() = runTest {
        val id = byteArrayOf(9, 9)
        var fail = true
        var message = "not allowed"
        var cancelled = false
        val inner = object : WebAuthnProvider {
            override suspend fun register(challenge: ByteArray, userId: ByteArray, userName: String) =
                WebAuthnRegistrationResult(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3))
            override suspend fun authenticate(challenge: ByteArray, allowCredentials: List<AllowCredential>?): WebAuthnAuthenticationResult {
                if (cancelled) throw WebAuthnException.Cancelled("Authorization error 1001")
                if (fail) throw WebAuthnException.authenticationFailed(message)
                return WebAuthnAuthenticationResult(id, byteArrayOf(), byteArrayOf(), byteArrayOf())
            }
        }
        val recorder = RecordingWebAuthnProvider(inner)

        assertFailsWith<WebAuthnException> { recorder.authenticate(byteArrayOf(), listOf(AllowCredential(id))) }
        assertTrue(id.contentEquals(recorder.takeFailedCredentialId()))
        assertNull(recorder.takeFailedCredentialId())

        // Several allowed passkeys name none.
        assertFailsWith<WebAuthnException> {
            recorder.authenticate(byteArrayOf(), listOf(AllowCredential(id), AllowCredential(byteArrayOf(7))))
        }
        assertNull(recorder.takeFailedCredentialId())

        // The user's own cancel is no failure to name.
        message = "The operation was cancelled"
        assertFailsWith<WebAuthnException> { recorder.authenticate(byteArrayOf(), listOf(AllowCredential(id))) }
        assertNull(recorder.takeFailedCredentialId())
        message = "not allowed"
        cancelled = true
        assertFailsWith<WebAuthnException> { recorder.authenticate(byteArrayOf(), listOf(AllowCredential(id))) }
        assertNull(recorder.takeFailedCredentialId())
        cancelled = false

        // A success after a failure clears it.
        assertFailsWith<WebAuthnException> { recorder.authenticate(byteArrayOf(), listOf(AllowCredential(id))) }
        fail = false
        recorder.authenticate(byteArrayOf(), listOf(AllowCredential(id)))
        assertNull(recorder.takeFailedCredentialId())
    }
}
