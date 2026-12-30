package com.soneso.stellar.sdk.unitTests.horizon.requests

import com.soneso.stellar.sdk.StrKey
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.horizon.HorizonServer
import com.soneso.stellar.sdk.horizon.exceptions.BadRequestException
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The liquidity pool id the request builders put on the wire.
 *
 * Horizon serves a pool under the hexadecimal form of its id and refuses an `L...` address with
 * status 400.
 */
class LiquidityPoolRoutingTest {

    private val serverUrl = "https://horizon-testnet.stellar.org"

    private val hex = "00010af0c49fbfed084741128ba5d4fa74cf532b3df3c2019d0f6a3409f8e2cb"
    private val address = "LAAACCXQYSP373III5ARFC5F2T5HJT2TFM67HQQBTUHWUNAJ7DRMXWWC"

    /** The URLs of the six requests that name the pool [liquidityPoolId], as the client sends them. */
    private suspend fun requestedUrls(liquidityPoolId: String): List<String> {
        val urls = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            urls += request.url.toString()
            respond("{}", HttpStatusCode.BadRequest)
        })
        val server = HorizonServer(serverUrl, client, client)
        listOf<suspend () -> Any>(
            { server.liquidityPools().liquidityPool(liquidityPoolId) },
            { server.accounts().forLiquidityPool(liquidityPoolId).execute() },
            { server.effects().forLiquidityPool(liquidityPoolId).execute() },
            { server.operations().forLiquidityPool(liquidityPoolId).execute() },
            { server.trades().forLiquidityPool(liquidityPoolId).execute() },
            { server.transactions().forLiquidityPool(liquidityPoolId).execute() }
        ).forEach { request -> assertFailsWith<BadRequestException> { request() } }
        server.close()
        return urls
    }

    private fun urlsWith(sentId: String) = listOf(
        "$serverUrl/liquidity_pools/$sentId",
        "$serverUrl/accounts?liquidity_pool=$sentId",
        "$serverUrl/liquidity_pools/$sentId/effects",
        "$serverUrl/liquidity_pools/$sentId/operations",
        "$serverUrl/liquidity_pools/$sentId/trades",
        "$serverUrl/liquidity_pools/$sentId/transactions"
    )

    @Test
    fun testAnAddressIsSentAsHex() = runTest {
        assertEquals(urlsWith(hex), requestedUrls(address))
    }

    @Test
    fun testEveryOtherTextIsSentUnchanged() = runTest {
        val brokenAddress = address.dropLast(1) + "A"
        val accountAddress = StrKey.encodeEd25519PublicKey(Util.hexToBytes(hex))
        for (text in listOf(hex, hex.uppercase(), brokenAddress, address.lowercase(), accountAddress)) {
            assertEquals(urlsWith(text), requestedUrls(text))
        }
    }
}
