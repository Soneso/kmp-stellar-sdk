package com.soneso.stellar.sdk.integrationTests

import com.soneso.stellar.sdk.Account
import com.soneso.stellar.sdk.AssetTypeCreditAlphaNum
import com.soneso.stellar.sdk.AssetTypeCreditAlphaNum12
import com.soneso.stellar.sdk.AssetTypeCreditAlphaNum4
import com.soneso.stellar.sdk.AssetTypeNative
import com.soneso.stellar.sdk.ChangeTrustOperation
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.LiquidityPool
import com.soneso.stellar.sdk.LiquidityPoolDepositOperation
import com.soneso.stellar.sdk.LiquidityPoolWithdrawOperation
import com.soneso.stellar.sdk.Operation
import com.soneso.stellar.sdk.PathPaymentStrictSendOperation
import com.soneso.stellar.sdk.PaymentOperation
import com.soneso.stellar.sdk.Price
import com.soneso.stellar.sdk.horizon.HorizonServer
import com.soneso.stellar.sdk.horizon.requests.RequestBuilder
import com.soneso.stellar.sdk.horizon.responses.AssetAmount
import com.soneso.stellar.sdk.horizon.responses.LiquidityPoolResponse.Reserve
import com.soneso.stellar.sdk.horizon.responses.TransactionResponse
import com.soneso.stellar.sdk.horizon.responses.effects.LiquidityPoolCreatedEffectResponse
import com.soneso.stellar.sdk.horizon.responses.effects.LiquidityPoolDepositedEffectResponse
import com.soneso.stellar.sdk.horizon.responses.effects.LiquidityPoolTradeEffectResponse
import com.soneso.stellar.sdk.horizon.responses.effects.LiquidityPoolWithdrewEffectResponse
import com.soneso.stellar.sdk.horizon.responses.effects.TrustlineCreatedEffectResponse
import com.soneso.stellar.sdk.horizon.responses.operations.ChangeTrustOperationResponse
import com.soneso.stellar.sdk.horizon.responses.operations.LiquidityPoolDepositOperationResponse
import com.soneso.stellar.sdk.horizon.responses.operations.LiquidityPoolWithdrawOperationResponse
import com.soneso.stellar.sdk.horizon.responses.operations.OperationResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes
import com.soneso.stellar.sdk.horizon.responses.Price as PriceFraction

class AMMIntegrationTest {

    /** A pool without reserves that the transaction [creation] of its [owner] created. */
    private class EmptyPool(
        val id: String,
        val owner: KeyPair,
        val ownerAccount: Account,
        val creation: TransactionResponse
    )

    /**
     * Gives [owner] 1000 of each issued asset of [pool] and the first trustline for the shares of the pool.
     * [issuers] are the issuers of these assets.
     */
    private suspend fun createPool(
        server: HorizonServer,
        pool: LiquidityPool,
        owner: KeyPair,
        issuers: List<KeyPair>
    ): EmptyPool {
        val ownerId = owner.getAccountId()
        val ownerAccount = server.loadAccount(ownerId)
        val funding = listOf(pool.assetA, pool.assetB)
            .filterIsInstance<AssetTypeCreditAlphaNum>()
            .flatMap { asset ->
                listOf(
                    ChangeTrustOperation(asset, "1000"),
                    PaymentOperation(ownerId, asset, "1000").apply { sourceAccount = asset.issuer }
                )
            }
        submit(server, funding, ownerAccount, issuers + owner)
        val creation = submit(server, listOf(ChangeTrustOperation(pool, "5000")), ownerAccount, listOf(owner))
        return EmptyPool(pool.getLiquidityPoolId(), owner, ownerAccount, creation)
    }

    @Test
    fun testDepositAndWithdrawal() = horizonTest(5.minutes) { server ->
        val (owner, coolIssuer, sonesoIssuer) = fundedKeyPairs(3, horizon = server)
        val ownerId = owner.getAccountId()
        val cool = AssetTypeCreditAlphaNum4("COOL", coolIssuer.getAccountId())
        val soneso = AssetTypeCreditAlphaNum12("SONESO", sonesoIssuer.getAccountId())
        val pool = createPool(server, LiquidityPool(cool, soneso), owner, listOf(coolIssuer, sonesoIssuer))
        val deposit = submit(
            server,
            listOf(
                LiquidityPoolDepositOperation(
                    liquidityPoolId = pool.id,
                    maxAmountA = "100",
                    maxAmountB = "400",
                    minPrice = Price.fromString("0.2"),
                    maxPrice = Price.fromString("0.5")
                )
            ),
            source = pool.ownerAccount,
            signers = listOf(owner)
        )
        val withdrawal = submit(
            server,
            listOf(LiquidityPoolWithdrawOperation(pool.id, amount = "50", minAmountA = "20", minAmountB = "80")),
            source = pool.ownerAccount,
            signers = listOf(owner)
        )

        val details = readIngested(withdrawal.ledger, { it.lastModifiedLedger }) {
            server.liquidityPools().liquidityPool(pool.id)
        }
        assertEquals(pool.id, details.id)
        assertEquals("constant_product", details.type)
        assertEquals(30, details.feeBp)
        assertEquals(1L, details.totalTrustlines)
        // The first deposit gives the root of the product, 200 shares for 100 and 400. The withdrawal of 50
        // shares takes a quarter of both reserves.
        assertEquals("150.0000000", details.totalShares)
        assertEquals(
            listOf(Reserve("75.0000000", cool.toString()), Reserve("300.0000000", soneso.toString())),
            details.reserves
        )
        assertEquals(withdrawal.ledger, details.lastModifiedLedger)
        assertEquals(withdrawal.createdAt, details.lastModifiedTime)
        for (query in listOf(
            server.liquidityPools().forReserves(cool.toString(), soneso.toString()),
            server.liquidityPools().forAccount(ownerId)
        )) {
            assertEquals(listOf(details), query.execute().records)
        }

        val account = server.accounts().forLiquidityPool(pool.id).execute().records.single()
        assertEquals(ownerId, account.accountId)
        val shareBalance = account.balances.single { it.assetType == "liquidity_pool_shares" }
        assertEquals("150.0000000", shareBalance.balance)
        assertEquals(pool.id, shareBalance.liquidityPoolId)
        assertNull(shareBalance.assetCode)
        assertNull(shareBalance.assetIssuer)

        val transactions = server.transactions().forLiquidityPool(pool.id).order(RequestBuilder.Order.ASC).execute()
        assertEquals(
            listOf(pool.creation.hash, deposit.hash, withdrawal.hash),
            transactions.records.map { it.hash }
        )

        fun amounts(ofCool: String, ofSoneso: String) =
            listOf(AssetAmount(cool.toString(), ofCool), AssetAmount(soneso.toString(), ofSoneso))
        val deposited = amounts("100.0000000", "400.0000000")
        val received = amounts("25.0000000", "100.0000000")

        val operations = server.operations().forLiquidityPool(pool.id).order(RequestBuilder.Order.ASC).execute().records
        assertEquals(3, operations.size)
        with(assertIs<ChangeTrustOperationResponse>(operations[0])) {
            assertEquals(ownerId, trustor)
            assertEquals("liquidity_pool_shares", assetType)
            assertEquals(pool.id, liquidityPoolId)
            assertEquals("5000.0000000", limit)
        }
        with(assertIs<LiquidityPoolDepositOperationResponse>(operations[1])) {
            assertEquals(pool.id, liquidityPoolId)
            assertEquals(deposited, reservesMax)
            assertEquals(deposited, reservesDeposited)
            assertEquals("0.2000000", minPrice)
            assertEquals(PriceFraction(1, 5), minPriceR)
            assertEquals("0.5000000", maxPrice)
            assertEquals(PriceFraction(1, 2), maxPriceR)
            assertEquals("200.0000000", sharesReceived)
        }
        with(assertIs<LiquidityPoolWithdrawOperationResponse>(operations[2])) {
            assertEquals(pool.id, liquidityPoolId)
            assertEquals(amounts("20.0000000", "80.0000000"), reservesMin)
            assertEquals(received, reservesReceived)
            assertEquals("50.0000000", shares)
        }

        val effects = server.effects().forLiquidityPool(pool.id).order(RequestBuilder.Order.ASC).execute().records
        assertEquals(
            listOf(
                "trustline_created",
                "liquidity_pool_created",
                "liquidity_pool_deposited",
                "liquidity_pool_withdrew"
            ),
            effects.map { it.type }
        )
        assertEquals(pool.id, assertIs<TrustlineCreatedEffectResponse>(effects[0]).liquidityPoolId)
        with(assertIs<LiquidityPoolCreatedEffectResponse>(effects[1]).liquidityPool) {
            assertEquals(pool.id, id)
            assertEquals(30, feeBP)
        }
        with(assertIs<LiquidityPoolDepositedEffectResponse>(effects[2])) {
            assertEquals(pool.id, liquidityPool.id)
            assertEquals(deposited, reservesDeposited)
            assertEquals("200.0000000", sharesReceived)
        }
        with(assertIs<LiquidityPoolWithdrewEffectResponse>(effects[3])) {
            assertEquals(pool.id, liquidityPool.id)
            assertEquals(received, reservesReceived)
            assertEquals("50.0000000", sharesRedeemed)
        }
    }

    @Test
    fun testTradeThroughPool() = horizonTest(5.minutes) { server ->
        val (owner, issuer) = fundedKeyPairs(2, horizon = server)
        val ownerId = owner.getAccountId()
        val cool = AssetTypeCreditAlphaNum4("COOL", issuer.getAccountId())
        val pool = createPool(server, LiquidityPool(AssetTypeNative, cool), owner, listOf(issuer))
        val one = Price(1, 1)
        val deposits = submit(
            server,
            listOf("600", "400").map { LiquidityPoolDepositOperation(pool.id, it, it, one, one) },
            source = pool.ownerAccount,
            signers = listOf(owner)
        )
        readIngested(deposits.ledger, { it.lastModifiedLedger }) { server.liquidityPools().liquidityPool(pool.id) }
        val details = server.liquidityPools().forReserves("native", cool.toString()).execute().records.single()
        assertEquals(pool.id, details.id)
        // The root of 600 * 600, then 600 shares * 400 / 600.
        assertEquals("1000.0000000", details.totalShares)
        assertEquals(
            listOf(Reserve("1000.0000000", "native"), Reserve("1000.0000000", cool.toString())),
            details.reserves
        )

        val payment = submit(
            server,
            listOf(PathPaymentStrictSendOperation(AssetTypeNative, "10", ownerId, cool, "9")),
            source = pool.ownerAccount,
            signers = listOf(owner)
        )
        readIngested { server.transactions().transaction(payment.hash) }

        // CAP-38 with a fee of 30 basis points, in stroops:
        // floor(9970 * 10^10 * 10^8 / (10^4 * 10^10 + 9970 * 10^8)) = 98715803
        val paidByPool = "9.8715803"
        val paidByOwner = "10.0000000"
        val trade = server.trades().forLiquidityPool(pool.id).execute().records.single()
        assertEquals("liquidity_pool", trade.tradeType)
        assertEquals(30, trade.liquidityPoolFeeBP)
        val buyerOfferId = syntheticOfferId(payment.pagingToken.toLong() + 1)
        assertEquals(
            TradeSide(null, null, pool.id, paidByPool, cool) to
                TradeSide(ownerId, buyerOfferId, null, paidByOwner, AssetTypeNative),
            sellerAndBuyer(trade)
        )

        val effect = server.effects().forTransaction(payment.hash).execute().records
            .filterIsInstance<LiquidityPoolTradeEffectResponse>().single()
        assertEquals(pool.id, effect.liquidityPool.id)
        assertEquals(AssetAmount(cool.toString(), paidByPool), effect.sold)
        assertEquals(AssetAmount("native", paidByOwner), effect.bought)
    }

    /** Submits [operation], for which the owner of [pool] holds too little, and returns its record. */
    private suspend fun underfundedOperation(
        server: HorizonServer,
        operation: Operation,
        pool: EmptyPool
    ): OperationResponse {
        val refusal = submitRefused(server, listOf(operation), pool.ownerAccount, listOf(pool.owner))
        assertEquals(ResultCodes("tx_failed", listOf("op_underfunded")), refusal.codes)
        assertFalse(readIngested { server.transactions().transaction(refusal.transactionHash) }.successful)
        val record = server.operations()
            .forTransaction(refusal.transactionHash)
            .includeFailed(true)
            .execute()
            .records
            .single()
        assertFalse(record.transactionSuccessful)
        return record
    }

    @Test
    fun testFailedPoolOperationsWithUnknownReserveAssets() = horizonTest(5.minutes) { server ->
        val (owner, coolIssuer, sonesoIssuer) = fundedKeyPairs(3, horizon = server)
        val cool = AssetTypeCreditAlphaNum4("COOL", coolIssuer.getAccountId())
        val soneso = AssetTypeCreditAlphaNum12("SONESO", sonesoIssuer.getAccountId())
        val pool = createPool(server, LiquidityPool(cool, soneso), owner, listOf(coolIssuer, sonesoIssuer))

        // Horizon takes the assets of the reserves from the change of the pool, and a failed operation has none.
        fun unknownAssets(amount: String) = List(2) { AssetAmount(asset = null, amount = amount) }

        val deposit = LiquidityPoolDepositOperation(pool.id, "2000", "2000", Price(1, 1), Price(1, 1))
        with(assertIs<LiquidityPoolDepositOperationResponse>(underfundedOperation(server, deposit, pool))) {
            assertEquals(pool.id, liquidityPoolId)
            assertEquals(unknownAssets("2000.0000000"), reservesMax)
            assertEquals(unknownAssets("0.0000000"), reservesDeposited)
            assertEquals("0.0000000", sharesReceived)
        }
        val withdrawal = LiquidityPoolWithdrawOperation(pool.id, "1", "0", "0")
        with(assertIs<LiquidityPoolWithdrawOperationResponse>(underfundedOperation(server, withdrawal, pool))) {
            assertEquals(pool.id, liquidityPoolId)
            assertEquals(unknownAssets("0.0000000"), reservesMin)
            assertEquals(unknownAssets("0.0000000"), reservesReceived)
            assertEquals("1.0000000", shares)
        }
    }
}
