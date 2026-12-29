// Copyright 2026 Soneso. All rights reserved.
// Use of this source code is governed by a license that can be
// found in the LICENSE file.

package com.soneso.stellar.sdk.integrationTests.sep.sep24

import com.soneso.stellar.sdk.integrationTests.liveTest
import com.soneso.stellar.sdk.integrationTests.sep.ANCHOR_DOMAIN
import com.soneso.stellar.sdk.integrationTests.sep.logInAtAnchor
import com.soneso.stellar.sdk.sep.sep10.WebAuth
import com.soneso.stellar.sdk.sep.sep24.Sep24DepositRequest
import com.soneso.stellar.sdk.sep.sep24.Sep24InteractiveResponse
import com.soneso.stellar.sdk.sep.sep24.Sep24Service
import com.soneso.stellar.sdk.sep.sep24.Sep24TransactionRequest
import com.soneso.stellar.sdk.sep.sep24.Sep24TransactionsRequest
import com.soneso.stellar.sdk.sep.sep24.Sep24WithdrawRequest
import com.soneso.stellar.sdk.sep.sep24.exceptions.Sep24TransactionNotFoundException
import io.ktor.http.URLProtocol
import io.ktor.http.parseUrl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class Sep24IntegrationTest {

    @Test
    fun testStartHostedDepositAndWithdrawal() = liveTest(2.minutes) {
        val token = WebAuth.createDefaultHttpClient().use { logInAtAnchor(it) }.token
        val service = Sep24Service.fromDomain(ANCHOR_DOMAIN)

        val info = service.info()
        val depositAssets = assertNotNull(info.depositAssets)
        val withdrawAssets = assertNotNull(info.withdrawAssets)
        val assetCode = depositAssets.keys.first {
            depositAssets.getValue(it).enabled && withdrawAssets[it]?.enabled == true
        }

        // The lower limit of an asset can be 0, so the amounts are the upper limits. The limits and
        // the amount are optional in SEP-24.
        val deposit = service.deposit(
            Sep24DepositRequest(assetCode, token, amount = depositAssets.getValue(assetCode).maxAmount)
        )
        val withdrawal = service.withdraw(
            Sep24WithdrawRequest(assetCode, token, amount = withdrawAssets.getValue(assetCode).maxAmount)
        )

        for ((interaction, kind) in listOf(deposit to "deposit", withdrawal to "withdrawal")) {
            assertCustomerInfoNeeded(interaction)
            val transaction = service.transaction(Sep24TransactionRequest(token, interaction.id)).transaction
            assertEquals(interaction.id, transaction.id)
            assertEquals(kind, transaction.kind)
            assertEquals("incomplete", transaction.status)
        }

        val history = service.transactions(Sep24TransactionsRequest(assetCode, token)).transactions
        assertEquals(listOf(deposit.id, withdrawal.id).sorted(), history.map { it.id }.sorted())

        assertFailsWith<Sep24TransactionNotFoundException> {
            service.transaction(Sep24TransactionRequest(token, "unknown-id"))
        }
    }

    /**
     * Checks the type and the URL of an answer. The URL can hold a token, so no failure message may
     * show it: the checks compare to a Boolean, and [parseUrl] gives null where the constructor of
     * a URL throws an exception with the text.
     */
    private fun assertCustomerInfoNeeded(interaction: Sep24InteractiveResponse) {
        assertEquals("interactive_customer_info_needed", interaction.type)
        val url = parseUrl(interaction.url)
        assertTrue(url?.protocol == URLProtocol.HTTPS, "The scheme of the interactive URL is https")
        assertTrue(url?.host?.isNotEmpty() == true, "The interactive URL has a host")
        assertTrue(
            url?.parameters?.get("transaction_id") == interaction.id,
            "The interactive URL names the transaction"
        )
    }
}
