package com.soneso.smartdemo.util

import com.soneso.smartdemo.state.ActivityLogState
import com.soneso.smartdemo.state.DemoState
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountKit
import com.soneso.stellar.sdk.smartaccount.oz.ParsedContextRule
import kotlinx.coroutines.CancellationException

/**
 * Fetches all context rules from the connected smart account.
 *
 * Delegates to [OZContextRuleManager.listContextRules] which handles the count-then-fetch
 * iteration and full SDK-level parsing including [ParsedContextRule.signerIds] and
 * [ParsedContextRule.policyIds].
 *
 * Coroutine cancellation propagates instead of reporting an empty rule list.
 *
 * @param kit The initialized [OZSmartAccountKit] instance.
 * @throws IllegalStateException if kit is not initialized.
 */
suspend fun fetchAllContextRules(kit: OZSmartAccountKit): List<ParsedContextRule> {
    return try {
        kit.contextRuleManager.listContextRules()
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        ActivityLogState.error("Failed to fetch context rules: ${e.message}")
        emptyList()
    }
}

/**
 * Convenience overload that reads the kit from [DemoState].
 *
 * @throws IllegalStateException if DemoState.kit is null.
 */
suspend fun fetchAllContextRules(): List<ParsedContextRule> {
    val kit = DemoState.kit ?: throw IllegalStateException("Kit not initialized")
    return fetchAllContextRules(kit)
}
