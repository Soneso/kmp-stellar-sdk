package com.soneso.smartdemo.util

import com.soneso.stellar.sdk.smartaccount.core.ValidationException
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
