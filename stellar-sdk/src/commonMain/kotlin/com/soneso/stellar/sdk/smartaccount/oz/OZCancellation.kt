//
//  OZCancellation.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.smartaccount.oz

import com.soneso.stellar.sdk.smartaccount.core.TransactionException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.cancellation.CancellationException

internal suspend fun <T> preserveCallerCancellation(block: suspend () -> T): T {
    currentCoroutineContext().ensureActive()
    // Shared dependencies may wrap cancellation or return after the caller cancels.
    return try {
        val result = block()
        currentCoroutineContext().ensureActive()
        result
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        throw e
    }
}

/**
 * Runs a signing call. An exception it throws becomes [TransactionException.SigningFailed]
 * with [failure], its message and the exception as cause; a cancellation passes through.
 */
internal inline fun <T> signingCall(failure: String, call: () -> T): T = try {
    call()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    throw TransactionException.signingFailed("$failure: ${e.message}", e)
}
