// Copyright 2025 Soneso. All rights reserved.
// Use of this source code is governed by a license that can be
// found in the LICENSE file.

package com.soneso.stellar.sdk.integrationTests.sep.sep38

import com.ionspin.kotlin.bignum.integer.BigInteger
import com.soneso.stellar.sdk.integrationTests.liveTest
import com.soneso.stellar.sdk.integrationTests.sep.ANCHOR_DOMAIN
import com.soneso.stellar.sdk.integrationTests.sep.logInAtAnchor
import com.soneso.stellar.sdk.sep.sep10.WebAuth
import com.soneso.stellar.sdk.sep.sep38.QuoteService
import com.soneso.stellar.sdk.sep.sep38.Sep38PriceResponse
import com.soneso.stellar.sdk.sep.sep38.Sep38QuoteRequest
import com.soneso.stellar.sdk.sep.sep38.exceptions.Sep38PermissionDeniedException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

class QuoteServiceIntegrationTest {

    /** The anchor names no limits for the amount. */
    private val sellAmount = "5"

    @OptIn(ExperimentalTime::class)
    @Test
    fun testPricesAndFirmQuote() = liveTest(2.minutes) {
        val service = QuoteService.fromDomain(ANCHOR_DOMAIN)

        val assets = service.info().assets.map { it.asset }
        val sellAsset = assets.first()
        val prices = service.prices(sellAsset = sellAsset, sellAmount = sellAmount)
        val buyAsset = assertNotNull(prices.buyAssets).first()
        assertContains(assets, buyAsset.asset)
        assertTrue(units(buyAsset.price, decimalsOf(buyAsset.price)) > BigInteger.ZERO, buyAsset.price)

        val context = "sep6"
        val price = service.price(context, sellAsset, buyAsset.asset, sellAmount = sellAmount)
        assertPriceFormulas(price, sellAsset, buyAsset.decimals)

        val token = WebAuth.createDefaultHttpClient().use { logInAtAnchor(it) }.token
        val expireAfter = Clock.System.now() + 1.minutes
        val request = Sep38QuoteRequest(
            context = context,
            sellAsset = sellAsset,
            buyAsset = buyAsset.asset,
            sellAmount = sellAmount,
            expireAfter = expireAfter.toString()
        )
        val quote = service.postQuote(request, token)
        assertEquals(sellAsset, quote.sellAsset)
        assertEquals(buyAsset.asset, quote.buyAsset)
        assertTrue(Instant.parse(quote.expiresAt) >= expireAfter, "${quote.expiresAt} is before $expireAfter")
        assertPriceFormulas(
            Sep38PriceResponse(quote.totalPrice, quote.price, quote.sellAmount, quote.buyAmount, quote.fee),
            sellAsset,
            buyAsset.decimals
        )
        assertEquals(quote, service.getQuote(quote.id, token))

        val invalidToken = "invalid"
        assertFailsWith<Sep38PermissionDeniedException> { service.postQuote(request, invalidToken) }
        assertFailsWith<Sep38PermissionDeniedException> { service.getQuote(quote.id, invalidToken) }
    }

    /**
     * Checks the price formulas of SEP-38 for a fee in the sold asset.
     *
     * They hold up to the decimals of the bought asset, so each product of a price and the bought
     * amount can be off by the price of one unit of its last decimal.
     */
    private fun assertPriceFormulas(exchange: Sep38PriceResponse, sellAsset: String, buyDecimals: Int) {
        assertEquals(sellAsset, exchange.fee.asset)
        val numbers = with(exchange) { listOf(totalPrice, price, sellAmount, buyAmount, fee.total) }
        val decimals = maxOf(buyDecimals, numbers.maxOf { decimalsOf(it) })
        val (totalPrice, price, sold, bought, fee) = numbers.map { units(it, decimals) }
        assertEquals(units(sellAmount, decimals), sold)

        // A product of two numbers has twice the decimals, an amount next to it gets them from this factor.
        val one = BigInteger.TEN.pow(decimals)
        val buyUnit = BigInteger.TEN.pow(decimals - buyDecimals)
        assertTrue((totalPrice * bought - sold * one).abs() <= totalPrice * buyUnit, exchange.toString())
        assertTrue((price * bought - (sold - fee) * one).abs() <= price * buyUnit, exchange.toString())
    }

    private fun decimalsOf(number: String): Int = number.substringAfter('.', "").length

    /** The [number] as a count of units of its digit number [decimals] after the point. */
    private fun units(number: String, decimals: Int): BigInteger =
        BigInteger.parseString(
            number.substringBefore('.') + number.substringAfter('.', "").padEnd(decimals, '0')
        )
}
