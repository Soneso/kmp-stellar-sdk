package com.soneso.smartdemo.util

import com.soneso.smartdemo.state.ActivityLogState
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.smartaccount.core.ContractErrorCodes
import com.soneso.stellar.sdk.smartaccount.core.ValidationException
import com.soneso.stellar.sdk.smartaccount.core.WalletException
import com.soneso.stellar.sdk.smartaccount.core.WalletProvenanceReason
import com.soneso.stellar.sdk.smartaccount.core.WebAuthnException
import kotlinx.coroutines.CancellationException

/** Distinguishes caller cancellation, passkey dismissal, and an operation failure. */
enum class WalletOperationError { CANCELLED, DISMISSED, FAILED }

/** Classifies the original Kotlin [error], using [fallbackMessage] when no message is available. */
fun classifyWalletOperationError(error: Throwable?, fallbackMessage: String): WalletOperationError {
    // Coroutine cancellation ends the call; it is not a dismissed passkey prompt.
    if (error is CancellationException) return WalletOperationError.CANCELLED
    if (error is WebAuthnException.Cancelled) return WalletOperationError.DISMISSED
    return if (isUserCancellation(error?.message ?: fallbackMessage)) {
        WalletOperationError.DISMISSED
    } else {
        WalletOperationError.FAILED
    }
}

/**
 * Reports a failed connect: a dismissed passkey prompt as an activity log note, any other failure
 * through [showError] and as an activity log error.
 */
fun reportConnectFailure(error: Throwable, showError: (String) -> Unit) {
    val message = error.message ?: "Unknown error"
    if (classifyWalletOperationError(error, message) == WalletOperationError.DISMISSED) {
        ActivityLogState.info(PASSKEY_CANCELLED_MESSAGE)
    } else {
        showError(message)
        ActivityLogState.error("Connection failed: $message")
    }
}

/** Runs a screen operation, reports failures other than coroutine cancellation, and always releases its busy state. */
internal suspend fun runWalletOperation(
    call: suspend () -> Unit,
    onFailure: (Throwable) -> Unit,
    cleanup: () -> Unit
) {
    try {
        call()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        onFailure(error)
    } finally {
        cleanup()
    }
}

/**
 * Returns true if [message] indicates a user-initiated cancellation of a passkey operation.
 *
 * Checks for common patterns emitted by WebAuthn implementations across platforms:
 * - The word "cancelled" alone (covers iOS/macOS "The operation was cancelled")
 * - "user" combined with "cancel" or "abort" (covers Android and browser error messages)
 */
fun isUserCancellation(message: String): Boolean {
    return message.contains("cancelled", ignoreCase = true) ||
        (message.contains("user", ignoreCase = true) &&
            (message.contains("cancel", ignoreCase = true) ||
                message.contains("abort", ignoreCase = true)))
}

/** A connect refusal that a later attempt can overcome; the SDK exception is its cause. */
class ConnectRetryLaterException(message: String, cause: Throwable) : Exception(message, cause)

/** Provenance reasons that come from an indexer answer the indexer replaces as it catches up. */
val INDEXER_LAG_REASONS = setOf(
    WalletProvenanceReason.INDEXER_TARGET_INCOMPLETE,
    WalletProvenanceReason.INDEXER_REDUCER_ERRORS,
    WalletProvenanceReason.INDEXER_MALFORMED
)

/**
 * Tells the user to try again later when the SDK refuses a connect because the indexer's answer
 * cannot verify the wallet's creation yet ([INDEXER_LAG_REASONS]). Other failures pass through;
 * [WalletException.IndexerBehind] already says to connect again once the indexer has caught up.
 */
inline fun <T> withConnectRetryHint(block: () -> T): T {
    try {
        return block()
    } catch (e: WalletException.ProvenanceUnverified) {
        if (e.reason !in INDEXER_LAG_REASONS) throw e
        val reason = (e.message ?: "Cannot verify the wallet's creation").trimEnd('.')
        throw ConnectRetryLaterException("$reason. This can change, so try again later.", e)
    }
}

/** Explains a rule-selection failure while preserving the SDK exception as its cause. */
class ContextRuleSelectionException(message: String, cause: Throwable) : Exception(message, cause)

/** Makes only the SDK's context-rule selection error readable; other failures pass through. */
inline fun <T> withReadableRuleErrors(block: () -> T): T {
    try {
        return block()
    } catch (e: ValidationException.InvalidInput) {
        if (e.message?.startsWith("Invalid input for contextRuleIds:") != true) throw e
        throw ContextRuleSelectionException(
            "The SDK could not select one context rule for this operation. This transaction was not submitted. " +
                e.message,
            e
        )
    }
}

/** What the demo shows when the account refuses the signatures with UnvalidatedContext (#3002). */
const val UNVALIDATED_CONTEXT_MESSAGE =
    "The account did not accept the signatures. A rule without policies needs a signature from each " +
        "of its signers, and a rule with policies needs the signatures its policies require."

/** What the demo shows when the user cancels the passkey prompt. */
const val PASSKEY_CANCELLED_MESSAGE = "Passkey authentication cancelled"

/**
 * Explains a failed operation that the smart account authorizes: a user's cancellation as
 * [PASSKEY_CANCELLED_MESSAGE] without naming a passkey, the account's UnvalidatedContext refusal
 * (#3002) in plain words, and otherwise [message], naming the passkey [failedCredentialId] when
 * that passkey's prompt failed.
 */
fun describeAuthorizationFailure(message: String, failedCredentialId: ByteArray?): String {
    if (isUserCancellation(message)) return PASSKEY_CANCELLED_MESSAGE
    if (ContractErrorCodes.decodeFromMessage(message)?.code == ContractErrorCodes.UNVALIDATED_CONTEXT) {
        return UNVALIDATED_CONTEXT_MESSAGE
    }
    if (failedCredentialId != null) {
        return "Passkey ${Util.base64urlEncode(failedCredentialId).take(16)}... did not sign: $message"
    }
    return message
}
