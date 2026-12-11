//
//  OZCancellation.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.smartaccount.oz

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

