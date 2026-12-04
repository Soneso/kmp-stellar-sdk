package com.soneso.smartdemo.util

import com.soneso.stellar.sdk.smartaccount.core.ValidationException
import kotlinx.coroutines.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame

class ErrorUtilsTest {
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
