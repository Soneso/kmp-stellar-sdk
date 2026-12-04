package com.soneso.smartdemo.util

import com.soneso.stellar.sdk.smartaccount.core.ValidationException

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
