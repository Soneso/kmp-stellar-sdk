// Copyright 2026 Soneso. All rights reserved.
// Use of this source code is governed by a license that can be
// found in the LICENSE file.

package com.soneso.stellar.sdk.integrationTests.sep.sep06

import com.soneso.stellar.sdk.Operation
import com.soneso.stellar.sdk.integrationTests.fundTestAccountAndAwaitVisibility
import com.soneso.stellar.sdk.integrationTests.horizonTest
import com.soneso.stellar.sdk.integrationTests.sep.ANCHOR_DOMAIN
import com.soneso.stellar.sdk.integrationTests.sep.logInAtAnchor
import com.soneso.stellar.sdk.sep.sep06.Sep06DepositRequest
import com.soneso.stellar.sdk.sep.sep06.Sep06Service
import com.soneso.stellar.sdk.sep.sep06.Sep06TransactionRequest
import com.soneso.stellar.sdk.sep.sep06.Sep06TransactionsRequest
import com.soneso.stellar.sdk.sep.sep06.exceptions.Sep06TransactionNotFoundException
import com.soneso.stellar.sdk.sep.sep09.NaturalPersonKYCFields
import com.soneso.stellar.sdk.sep.sep09.StandardKYCFields
import com.soneso.stellar.sdk.sep.sep10.WebAuth
import com.soneso.stellar.sdk.sep.sep12.CustomerStatus
import com.soneso.stellar.sdk.sep.sep12.GetCustomerInfoField
import com.soneso.stellar.sdk.sep.sep12.GetCustomerInfoRequest
import com.soneso.stellar.sdk.sep.sep12.KYCService
import com.soneso.stellar.sdk.sep.sep12.PutCustomerInfoRequest
import kotlinx.coroutines.delay
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class Sep06IntegrationTest {

    private val inventedWord = "Testvalue"

    @Test
    fun testDepositWithCustomerData() = horizonTest(5.minutes) { server ->
        val login = WebAuth.createDefaultHttpClient().use { logInAtAnchor(it) }
        val accountId = login.keyPair.getAccountId()
        // The anchor pays the deposit in the background once it has the data of the customer. A deposit
        // it cannot pay holds up its queue for everybody.
        fundTestAccountAndAwaitVisibility(accountId, horizon = server)
        val service = Sep06Service.fromDomain(ANCHOR_DOMAIN)

        // The account can receive the native asset without a trustline.
        val assetCode = "native"
        val amount = "1"
        val asset = assertNotNull(service.info().deposit).getValue(assetCode)
        assertTrue(asset.enabled)
        // Both limits are optional in SEP-6.
        asset.minAmount?.let { assertTrue(Operation.toXdrAmount(it) <= Operation.toXdrAmount(amount), "limit $it") }
        asset.maxAmount?.let { assertTrue(Operation.toXdrAmount(it) >= Operation.toXdrAmount(amount), "limit $it") }

        @Suppress("DEPRECATION")
        val fundingMethod = assertNotNull(asset.fields?.get("type")?.choices).first()
        // SEP-6 requires funding_method and keeps type as its deprecated name.
        @Suppress("DEPRECATION")
        val deposit = service.deposit(
            Sep06DepositRequest(
                assetCode = assetCode,
                account = accountId,
                jwt = login.token,
                type = fundingMethod,
                fundingMethod = fundingMethod,
                amount = amount
            )
        )
        val transactionRequest = Sep06TransactionRequest(id = assertNotNull(deposit.id), jwt = login.token)
        awaitStatus("pending_customer_info_update") { service.transaction(transactionRequest).transaction.status }

        sendCustomerData(deposit.id, login.token)

        val transaction = service.transaction(transactionRequest).transaction
        val history = service.transactions(Sep06TransactionsRequest(assetCode, accountId, login.token)).transactions
        for (entry in listOf(transaction, history.single())) {
            assertEquals(deposit.id, entry.id)
            assertEquals("deposit", entry.kind)
        }

        assertFailsWith<Sep06TransactionNotFoundException> {
            service.transaction(Sep06TransactionRequest(id = "unknown-id", jwt = login.token))
        }
    }

    /** Answers every request of the anchor for data of the customer until it accepts the customer. */
    private suspend fun sendCustomerData(transactionId: String, token: String) {
        val customerType = "sep6"
        val service = KYCService.fromDomain(ANCHOR_DOMAIN)
        val request = GetCustomerInfoRequest(token, type = customerType, transactionId = transactionId)
        assertEquals(CustomerStatus.NEEDS_INFO, service.getCustomerInfo(request).status)

        awaitStatus(CustomerStatus.ACCEPTED) {
            val customer = service.getCustomerInfo(request)
            val requiredFields = customer.fields.orEmpty().filterValues { it.optional != true }
            if (requiredFields.isNotEmpty()) {
                val firstName = NaturalPersonKYCFields(firstName = inventedWord)
                service.putCustomerInfo(
                    PutCustomerInfoRequest(
                        jwt = token,
                        type = customerType,
                        transactionId = transactionId,
                        kycFields = StandardKYCFields(firstName),
                        customFields = (requiredFields - firstName.fields().keys)
                            .mapValues { (name, field) -> valueFor(name, field) }
                    )
                )
            }
            customer.status
        }
    }

    /** A valid value for the SEP-9 field [name]: the first choice where the anchor lists any. */
    private fun valueFor(name: String, field: GetCustomerInfoField): String =
        field.choices?.firstOrNull() ?: when (name) {
            NaturalPersonKYCFields.BIRTH_DATE, NaturalPersonKYCFields.ID_ISSUE_DATE -> "2001-02-03"
            NaturalPersonKYCFields.ID_EXPIRATION_DATE -> "2091-02-03"
            NaturalPersonKYCFields.EMAIL_ADDRESS -> "customer@example.com"
            NaturalPersonKYCFields.ADDRESS_COUNTRY_CODE,
            NaturalPersonKYCFields.BIRTH_COUNTRY_CODE,
            NaturalPersonKYCFields.ID_COUNTRY_CODE -> "USA"
            else -> inventedWord
        }

    /** Reads the status once a second until it is [expected], at most 60 seconds. */
    private suspend fun <T> awaitStatus(expected: T, readStatus: suspend () -> T) {
        val limit = 60.seconds
        val start = TimeSource.Monotonic.markNow()
        while (true) {
            val status = readStatus()
            if (status == expected) return
            if (start.elapsedNow() > limit) fail("Not $expected within $limit, last status: $status")
            delay(1.seconds)
        }
    }
}
