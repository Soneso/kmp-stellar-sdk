package com.soneso.smartdemo.util

import com.soneso.smartdemo.state.ActivityLogState
import com.soneso.stellar.sdk.smartaccount.core.ValidationException
import com.soneso.stellar.sdk.smartaccount.core.WalletException
import com.soneso.stellar.sdk.smartaccount.core.WalletProvenanceReason
import com.soneso.stellar.sdk.smartaccount.core.WebAuthnException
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
}
