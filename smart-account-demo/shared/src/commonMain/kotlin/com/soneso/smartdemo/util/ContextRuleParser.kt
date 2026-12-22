package com.soneso.smartdemo.util

import com.soneso.smartdemo.state.DemoState
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountKit
import com.soneso.stellar.sdk.smartaccount.oz.ParsedContextRule

/**
 * Fetches all context rules from the connected smart account.
 *
 * Delegates to [OZContextRuleManager.listContextRules] which handles the count-then-fetch
 * iteration and full SDK-level parsing including [ParsedContextRule.signerIds] and
 * [ParsedContextRule.policyIds].
 *
 * A failed read propagates, so a caller never mistakes it for an account without rules.
 *
 * @param kit The initialized [OZSmartAccountKit] instance.
 * @throws Exception the SDK's error when the rules cannot be read or parsed.
 */
suspend fun fetchAllContextRules(kit: OZSmartAccountKit): List<ParsedContextRule> =
    kit.contextRuleManager.listContextRules()

/**
 * Convenience overload that reads the kit from [DemoState].
 *
 * @throws IllegalStateException if DemoState.kit is null.
 * @throws Exception the SDK's error when the rules cannot be read or parsed.
 */
suspend fun fetchAllContextRules(): List<ParsedContextRule> {
    val kit = DemoState.kit ?: throw IllegalStateException("Kit not initialized")
    return fetchAllContextRules(kit)
}
