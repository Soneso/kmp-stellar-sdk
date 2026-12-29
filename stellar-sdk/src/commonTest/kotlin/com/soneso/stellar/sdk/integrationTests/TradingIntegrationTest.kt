package com.soneso.stellar.sdk.integrationTests

import com.soneso.stellar.sdk.Account
import com.soneso.stellar.sdk.Asset
import com.soneso.stellar.sdk.AssetTypeCreditAlphaNum4
import com.soneso.stellar.sdk.AssetTypeNative
import com.soneso.stellar.sdk.BeginSponsoringFutureReservesOperation
import com.soneso.stellar.sdk.ChangeTrustOperation
import com.soneso.stellar.sdk.CreatePassiveSellOfferOperation
import com.soneso.stellar.sdk.EndSponsoringFutureReservesOperation
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.ManageBuyOfferOperation
import com.soneso.stellar.sdk.ManageSellOfferOperation
import com.soneso.stellar.sdk.MuxedAccount
import com.soneso.stellar.sdk.PathPaymentStrictReceiveOperation
import com.soneso.stellar.sdk.PathPaymentStrictSendOperation
import com.soneso.stellar.sdk.PaymentOperation
import com.soneso.stellar.sdk.Price
import com.soneso.stellar.sdk.horizon.HorizonServer
import com.soneso.stellar.sdk.horizon.requests.RequestBuilder
import com.soneso.stellar.sdk.horizon.responses.OfferResponse
import com.soneso.stellar.sdk.horizon.responses.OrderBookResponse
import com.soneso.stellar.sdk.horizon.responses.Page
import com.soneso.stellar.sdk.horizon.responses.PathResponse
import com.soneso.stellar.sdk.horizon.responses.TradeAggregationResponse
import com.soneso.stellar.sdk.horizon.responses.TradeResponse
import com.soneso.stellar.sdk.horizon.responses.operations.PathPaymentBaseOperationResponse
import com.soneso.stellar.sdk.horizon.responses.operations.PathPaymentBaseOperationResponse.PathAsset
import com.soneso.stellar.sdk.horizon.responses.operations.PathPaymentStrictReceiveOperationResponse
import com.soneso.stellar.sdk.horizon.responses.operations.PathPaymentStrictSendOperationResponse
import com.soneso.stellar.sdk.horizon.responses.toSdkAsset
import kotlinx.coroutines.delay
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import kotlin.time.TimeSource
import com.soneso.stellar.sdk.horizon.responses.Asset as AssetFields
import com.soneso.stellar.sdk.horizon.responses.Price as PriceFraction

/** What one side of a trade gave: [amount] of [asset], from an offer of [account] or from a liquidity pool. */
internal data class TradeSide(
    val account: String?,
    val offerId: Long?,
    val liquidityPoolId: String?,
    val amount: String,
    val asset: Asset
)

/**
 * The two sides of [trade], the seller first. The seller is the offer or the pool that the trade met. Without
 * an asset pair in the query Horizon decides which side is the base.
 */
internal fun sellerAndBuyer(trade: TradeResponse): Pair<TradeSide, TradeSide> {
    val base = TradeSide(
        trade.baseAccount,
        trade.baseOfferId,
        trade.baseLiquidityPoolId,
        trade.baseAmount,
        AssetFields(trade.baseAssetType, trade.baseAssetCode, trade.baseAssetIssuer).toSdkAsset()
    )
    val counter = TradeSide(
        trade.counterAccount,
        trade.counterOfferId,
        trade.counterLiquidityPoolId,
        trade.counterAmount,
        AssetFields(trade.counterAssetType, trade.counterAssetCode, trade.counterAssetIssuer).toSdkAsset()
    )
    return if (trade.baseIsSeller) base to counter else counter to base
}

/**
 * The offer ID that Horizon gives the buyer of a trade whose operation [operationId] left no offer in the
 * order book. The network assigns no ID in this case, so Horizon sets bit 62 of the operation ID.
 */
internal fun syntheticOfferId(operationId: Long): Long = operationId or (1L shl 62)

class TradingIntegrationTest {

    /** A new [asset], a [seller] who holds 10000 of it and a [buyer] who trusts it. */
    private class Market(
        val asset: Asset,
        val issuer: KeyPair,
        val seller: KeyPair,
        val sellerAccount: Account,
        val buyer: KeyPair
    )

    private suspend fun createMarket(server: HorizonServer, assetCode: String): Market {
        val (issuer, seller, buyer) = fundedKeyPairs(3, horizon = server)
        val asset = Asset.createNonNativeAsset(assetCode, issuer.getAccountId())
        val sellerAccount = server.loadAccount(seller.getAccountId())
        submit(
            server,
            listOf(
                ChangeTrustOperation(asset, "10000"),
                ChangeTrustOperation(asset, "10000").apply { sourceAccount = buyer.getAccountId() },
                PaymentOperation(seller.getAccountId(), asset, "10000")
                    .apply { sourceAccount = issuer.getAccountId() }
            ),
            source = sellerAccount,
            signers = listOf(seller, buyer, issuer)
        )
        return Market(asset, issuer, seller, sellerAccount, buyer)
    }

    /** Offers [amount] of [asset] at [price] XLM each. */
    private fun sellOffer(asset: Asset, amount: String, price: String, offerId: Long = 0) =
        ManageSellOfferOperation(asset, AssetTypeNative, amount, Price.fromString(price), offerId)

    /** Asks for [amount] of [asset] at up to [price] XLM each. */
    private fun buyOffer(asset: Asset, amount: String, price: String, offerId: Long = 0) =
        ManageBuyOfferOperation(AssetTypeNative, asset, amount, Price.fromString(price), offerId)

    /** The fields of an offer that follow from the transaction that wrote it. */
    private data class OfferFacts(
        val seller: String,
        val selling: Asset,
        val buying: Asset,
        val amount: String,
        val priceR: PriceFraction,
        val price: String,
        val sponsor: String?,
        val lastModifiedLedger: Long
    )

    private fun facts(offer: OfferResponse) = OfferFacts(
        offer.seller,
        offer.selling,
        offer.buying,
        offer.amount,
        offer.priceR,
        offer.price,
        offer.sponsor,
        offer.lastModifiedLedger
    )

    @Test
    fun testOffersAndOrderBook() = horizonTest(5.minutes) { server ->
        val market = createMarket(server, "IOM")
        val iom = market.asset
        val sellerId = market.seller.getAccountId()
        val buyerId = market.buyer.getAccountId()
        val issuerId = market.issuer.getAccountId()
        val creation = submit(
            server,
            listOf(
                sellOffer(iom, "100", "0.5"),
                CreatePassiveSellOfferOperation(iom, AssetTypeNative, "100", Price.fromString("0.25")),
                BeginSponsoringFutureReservesOperation(sellerId).apply { sourceAccount = issuerId },
                sellOffer(iom, "100", "0.4"),
                EndSponsoringFutureReservesOperation(),
                buyOffer(iom, "80", "0.125").apply { sourceAccount = buyerId }
            ),
            source = market.sellerAccount,
            signers = listOf(market.seller, market.buyer, market.issuer)
        )
        readIngested { server.transactions().transaction(creation.hash) }

        val atHalf = OfferFacts(
            seller = sellerId,
            selling = iom,
            buying = AssetTypeNative,
            amount = "100.0000000",
            priceR = PriceFraction(1, 2),
            price = "0.5000000",
            sponsor = null,
            lastModifiedLedger = creation.ledger
        )
        val passive = atHalf.copy(priceR = PriceFraction(1, 4), price = "0.2500000")
        val sponsored = atHalf.copy(priceR = PriceFraction(2, 5), price = "0.4000000", sponsor = issuerId)
        // The network keeps a buy offer as the sell offer of the other asset: 80 IOM at 1/8 are 10 XLM at 8/1.
        val ofBuyer = OfferFacts(
            seller = buyerId,
            selling = AssetTypeNative,
            buying = iom,
            amount = "10.0000000",
            priceR = PriceFraction(8, 1),
            price = "8.0000000",
            sponsor = null,
            lastModifiedLedger = creation.ledger
        )

        val firstPage = server.offers().forAccount(sellerId).limit(2).execute()
        assertEquals(listOf(atHalf, passive), firstPage.records.map(::facts))
        val secondPage = assertNotNull(firstPage.getNextPage<OfferResponse>(server.httpClient))
        assertEquals(listOf(sponsored), secondPage.records.map(::facts))
        val thirdPage = assertNotNull(secondPage.getNextPage<OfferResponse>(server.httpClient))
        assertEquals(emptyList(), thirdPage.records)

        fun iomForXlm() = server.offers().forSellingAsset(iom).forBuyingAsset(AssetTypeNative)
        assertEquals(listOf(atHalf, passive, sponsored), iomForXlm().execute().records.map(::facts))
        assertEquals(listOf(sponsored), iomForXlm().forSponsor(issuerId).execute().records.map(::facts))
        val buyerOffer = server.offers().forSellingAsset(AssetTypeNative).forBuyingAsset(iom).execute().records.single()
        assertEquals(ofBuyer, facts(buyerOffer))

        val (halfId, passiveId) = firstPage.records.map { it.id.toLong() }
        val buyerOfferId = buyerOffer.id.toLong()
        assertEquals(firstPage.records[1], server.offers().offer(passiveId))

        suspend fun orderBook(selling: Asset, buying: Asset) =
            server.orderBook().sellingAsset(selling).buyingAsset(buying).execute()

        fun row(amount: String, price: String, numerator: Long, denominator: Long) =
            OrderBookResponse.Row(amount, price, PriceFraction(numerator, denominator))

        val iomFields = AssetFields("credit_alphanum4", "IOM", issuerId)
        val xlmFields = AssetFields.native()
        // The amount of a bid is in the asset the bidder pays with.
        assertEquals(
            OrderBookResponse(
                baseAsset = iomFields,
                counterAsset = xlmFields,
                asks = listOf(
                    row("100.0000000", "0.2500000", 1, 4),
                    row("100.0000000", "0.4000000", 2, 5),
                    row("100.0000000", "0.5000000", 1, 2)
                ),
                bids = listOf(row("10.0000000", "0.1250000", 1, 8))
            ),
            orderBook(iom, AssetTypeNative)
        )

        val change = submit(
            server,
            listOf(
                sellOffer(iom, "200", "0.3", halfId),
                sellOffer(iom, "50", "0.25", passiveId),
                buyOffer(iom, "160", "0.125", buyerOfferId).apply { sourceAccount = buyerId }
            ),
            source = market.sellerAccount,
            signers = listOf(market.seller, market.buyer)
        )
        val atThreeTenths = atHalf.copy(
            amount = "200.0000000",
            priceR = PriceFraction(3, 10),
            price = "0.3000000",
            lastModifiedLedger = change.ledger
        )
        for ((id, expected) in listOf(
            halfId to atThreeTenths,
            passiveId to passive.copy(amount = "50.0000000", lastModifiedLedger = change.ledger),
            buyerOfferId to ofBuyer.copy(amount = "20.0000000", lastModifiedLedger = change.ledger)
        )) {
            val offer = readIngested(change.ledger, { it.lastModifiedLedger }) { server.offers().offer(id) }
            assertEquals(id.toString(), offer.id)
            assertEquals(expected, facts(offer))
        }
        assertEquals(
            OrderBookResponse(
                baseAsset = iomFields,
                counterAsset = xlmFields,
                asks = listOf(
                    row("50.0000000", "0.2500000", 1, 4),
                    row("200.0000000", "0.3000000", 3, 10),
                    row("100.0000000", "0.4000000", 2, 5)
                ),
                bids = listOf(row("20.0000000", "0.1250000", 1, 8))
            ),
            orderBook(iom, AssetTypeNative)
        )
        assertEquals(
            OrderBookResponse(
                baseAsset = xlmFields,
                counterAsset = iomFields,
                asks = listOf(row("20.0000000", "8.0000000", 8, 1)),
                bids = listOf(
                    row("50.0000000", "4.0000000", 4, 1),
                    row("200.0000000", "3.3333333", 10, 3),
                    row("100.0000000", "2.5000000", 5, 2)
                )
            ),
            orderBook(AssetTypeNative, iom)
        )

        // An amount of 0 deletes an offer.
        val deletion = submit(
            server,
            listOf(
                sellOffer(iom, "0", "0.25", passiveId),
                buyOffer(iom, "0", "0.125", buyerOfferId).apply { sourceAccount = buyerId }
            ),
            source = market.sellerAccount,
            signers = listOf(market.seller, market.buyer)
        )
        readAccount(server, sellerId, deletion.ledger)
        assertNotFound { server.offers().offer(passiveId) }
        assertNotFound { server.offers().offer(buyerOfferId) }
        assertEquals(
            listOf(atThreeTenths, sponsored),
            server.offers().forAccount(sellerId).execute().records.map(::facts)
        )
        assertEquals(
            OrderBookResponse(
                baseAsset = iomFields,
                counterAsset = xlmFields,
                asks = listOf(row("200.0000000", "0.3000000", 3, 10), row("100.0000000", "0.4000000", 2, 5)),
                bids = emptyList()
            ),
            orderBook(iom, AssetTypeNative)
        )
    }

    @OptIn(ExperimentalTime::class)
    @Test
    fun testTradesAndAggregation() = horizonTest(5.minutes) { server ->
        val market = createMarket(server, "SONESO")
        val soneso = market.asset
        val sellerId = market.seller.getAccountId()
        val buyerId = market.buyer.getAccountId()
        val issuerId = market.issuer.getAccountId()
        val creation = submit(
            server,
            listOf(sellOffer(soneso, "100", "0.25"), sellOffer(soneso, "100", "0.4")),
            source = market.sellerAccount,
            signers = listOf(market.seller)
        )
        readIngested { server.transactions().transaction(creation.hash) }
        val (quarterId, twoFifthsId) = server.offers().forAccount(sellerId).execute().records.map { it.id.toLong() }

        val purchase = submit(
            server,
            listOf(buyOffer(soneso, "150", "0.5")),
            source = server.loadAccount(buyerId),
            signers = listOf(market.buyer)
        )
        readIngested { server.transactions().transaction(purchase.hash) }

        // The first operation of a transaction has the ID after that of the transaction.
        val operationId = purchase.pagingToken.toLong() + 1
        val tradeIds = listOf("$operationId-0", "$operationId-1")
        val trades = server.trades()
            .forBaseAsset("credit_alphanum12", "SONESO", issuerId)
            .forCounterAsset("native")
            .order(RequestBuilder.Order.ASC)
            .execute()
            .records
        assertEquals(tradeIds, trades.map { it.id })
        for (trade in trades) {
            assertEquals("orderbook", trade.tradeType)
            assertTrue(trade.baseIsSeller)
        }
        // The purchase takes the cheapest offer first, each at the price of the offer.
        assertEquals(listOf(PriceFraction(1, 4), PriceFraction(2, 5)), trades.map { it.price })
        val bought = TradeSide(buyerId, syntheticOfferId(operationId), null, "25.0000000", AssetTypeNative)
        assertEquals(
            listOf(
                TradeSide(sellerId, quarterId, null, "100.0000000", soneso) to bought,
                TradeSide(sellerId, twoFifthsId, null, "50.0000000", soneso) to bought.copy(amount = "20.0000000")
            ),
            trades.map(::sellerAndBuyer)
        )

        val byBuyer = server.trades().forAccount(buyerId).order(RequestBuilder.Order.ASC).execute()
        assertEquals(tradeIds, byBuyer.records.map { it.id })
        val byOffer = server.trades().forOfferId(quarterId).execute()
        assertEquals(listOf(tradeIds[0]), byOffer.records.map { it.id })

        val day = 1.days.inWholeMilliseconds
        val dayStart = Instant.parse(purchase.createdAt).toEpochMilliseconds() / day * day
        val aggregations = server.tradeAggregations(
            baseAssetType = "credit_alphanum12",
            baseAssetCode = "SONESO",
            baseAssetIssuer = issuerId,
            counterAssetType = "native",
            counterAssetCode = null,
            counterAssetIssuer = null,
            startTime = dayStart,
            endTime = dayStart + day,
            resolution = day
        ).execute()
        assertEquals(
            TradeAggregationResponse(
                timestamp = dayStart,
                tradeCount = 2,
                baseVolume = "150.0000000",
                counterVolume = "45.0000000",
                // Weighted by volume: 45 XLM for 150 SONESO.
                avg = "0.3000000",
                high = "0.4000000",
                highR = PriceFraction(2, 5),
                low = "0.2500000",
                lowR = PriceFraction(1, 4),
                open = "0.2500000",
                openR = PriceFraction(1, 4),
                close = "0.4000000",
                closeR = PriceFraction(2, 5)
            ),
            aggregations.records.single()
        )
    }

    /**
     * Repeats [search] until it finds a path, for at most 15 seconds. Horizon searches an order book that it
     * keeps in memory and updates on its own, so a search can miss offers that Horizon already serves.
     */
    private suspend fun awaitPaths(search: suspend () -> Page<PathResponse>): List<PathResponse> {
        val limit = 15.seconds
        val start = TimeSource.Monotonic.markNow()
        while (true) {
            val paths = search().records
            if (paths.isNotEmpty()) return paths
            if (start.elapsedNow() > limit) fail("Horizon found no path within $limit")
            delay(1.seconds)
        }
    }

    @Test
    fun testPathPayments() = horizonTest(7.minutes) { server ->
        val (iomIssuer, eurIssuer, maker) = fundedKeyPairs(3, horizon = server)
        val iomIssuerId = iomIssuer.getAccountId()
        val eurIssuerId = eurIssuer.getAccountId()
        val makerId = maker.getAccountId()
        val iom = AssetTypeCreditAlphaNum4("IOM", iomIssuerId)
        val mid = AssetTypeCreditAlphaNum4("MID", iomIssuerId)
        val eur = AssetTypeCreditAlphaNum4("EUR", eurIssuerId)
        submit(
            server,
            listOf(
                ChangeTrustOperation(iom, "1000"),
                ChangeTrustOperation(mid, "1000"),
                ChangeTrustOperation(eur, "1000"),
                PaymentOperation(makerId, mid, "100").apply { sourceAccount = iomIssuerId },
                PaymentOperation(makerId, eur, "1000").apply { sourceAccount = eurIssuerId },
                ManageSellOfferOperation(AssetTypeNative, iom, "100", Price.fromString("1")),
                ManageSellOfferOperation(eur, AssetTypeNative, "500", Price.fromString("0.5")),
                ManageSellOfferOperation(mid, iom, "100", Price.fromString("1")),
                ManageSellOfferOperation(eur, mid, "500", Price.fromString("0.4"))
            ),
            source = server.loadAccount(makerId),
            signers = listOf(maker, iomIssuer, eurIssuer)
        )

        // Funding after the offers gives the order book of the path search time to take them in.
        val (sender, receiver) = fundedKeyPairs(2, horizon = server)
        val senderId = sender.getAccountId()
        val receiverId = receiver.getAccountId()
        val senderAccount = server.loadAccount(senderId)
        val preparation = submit(
            server,
            listOf(
                ChangeTrustOperation(iom, "1000"),
                ChangeTrustOperation(eur, "1000").apply { sourceAccount = receiverId },
                PaymentOperation(senderId, iom, "100").apply { sourceAccount = iomIssuerId }
            ),
            source = senderAccount,
            signers = listOf(sender, receiver, iomIssuer)
        )
        readIngested { server.transactions().transaction(preparation.hash) }

        val iomFields = AssetFields("credit_alphanum4", "IOM", iomIssuerId)
        val midFields = AssetFields("credit_alphanum4", "MID", iomIssuerId)
        val eurFields = AssetFields("credit_alphanum4", "EUR", eurIssuerId)
        val xlmFields = AssetFields.native()
        fun path(
            sourceAmount: String,
            source: AssetFields,
            destinationAmount: String,
            destination: AssetFields,
            vararg through: AssetFields
        ) = PathResponse(
            destinationAmount = destinationAmount,
            destinationAssetType = destination.assetType,
            destinationAssetCode = destination.assetCode,
            destinationAssetIssuer = destination.assetIssuer,
            sourceAmount = sourceAmount,
            sourceAssetType = source.assetType,
            sourceAssetCode = source.assetCode,
            sourceAssetIssuer = source.assetIssuer,
            path = through.toList()
        )

        // 10 IOM buy 10 XLM or 10 MID. A EUR costs 0.5 XLM or 0.4 MID, so they give 20 or 25 EUR, and 20 EUR
        // cost 10 or 8 IOM.
        val sendThroughMid = path("10.0000000", iomFields, "25.0000000", eurFields, midFields)
        val sendThroughXlm = path("10.0000000", iomFields, "20.0000000", eurFields, xlmFields)
        val receiveThroughMid = path("8.0000000", iomFields, "20.0000000", eurFields, midFields)
        val receiveThroughXlm = path("10.0000000", iomFields, "20.0000000", eurFields, xlmFields)
        fun send() = server.strictSendPaths().sourceAsset("credit_alphanum4", "IOM", iomIssuerId).sourceAmount("10")
        fun receive() =
            server.strictReceivePaths().destinationAsset("credit_alphanum4", "EUR", eurIssuerId).destinationAmount("20")

        // Horizon always lists the best path between two assets. The one through XLM is there only if the search
        // came to it first, and Horizon's internal order of the assets decides that.
        val toEur =
            awaitPaths { send().destinationAssets(listOf(Triple("credit_alphanum4", "EUR", eurIssuerId))).execute() }
        assertEquals(listOf(sendThroughMid), toEur - sendThroughXlm)
        val fromIom =
            awaitPaths { receive().sourceAssets(listOf(Triple("credit_alphanum4", "IOM", iomIssuerId))).execute() }
        assertEquals(listOf(receiveThroughMid), fromIom - receiveThroughXlm)
        // An account stands for all assets it holds or trusts, XLM among them.
        val toReceiver = awaitPaths { send().destinationAccount(receiverId).execute() }
        assertEquals(
            listOf(path("10.0000000", iomFields, "10.0000000", xlmFields), sendThroughMid),
            (toReceiver - sendThroughXlm).sortedBy { it.path.size }
        )
        val fromSender = awaitPaths { receive().sourceAccount(senderId).execute() }
        assertEquals(
            listOf(path("10.0000000", xlmFields, "20.0000000", eurFields), receiveThroughMid),
            (fromSender - receiveThroughXlm).sortedBy { it.path.size }
        )

        val muxedSender = MuxedAccount(senderId, 1234567890UL)
        val muxedReceiver = MuxedAccount(receiverId, 9919191919UL)
        val foundPath = (fromIom - receiveThroughXlm).single().path.map { it.toSdkAsset() }
        val transaction = submit(
            server,
            listOf(
                PathPaymentStrictSendOperation(iom, "10", muxedReceiver.address, eur, "19", listOf(AssetTypeNative))
                    .apply { sourceAccount = muxedSender.address },
                PathPaymentStrictReceiveOperation(iom, "11", muxedReceiver.address, eur, "20", foundPath)
                    .apply { sourceAccount = muxedSender.address }
            ),
            source = senderAccount,
            signers = listOf(sender)
        )
        for ((accountId, asset, balance) in listOf(
            Triple(senderId, iom, "82.0000000"),
            Triple(receiverId, eur, "40.0000000")
        )) {
            val account = readIngested(
                transaction.ledger,
                { balanceOf(it, asset)!!.lastModifiedLedger!!.toLong() }
            ) { server.accounts().account(accountId) }
            assertEquals(balance, balanceOf(account, asset)?.balance)
        }

        val payments = server.operations()
            .forTransaction(transaction.hash)
            .order(RequestBuilder.Order.ASC)
            .execute()
            .records
            .map { assertIs<PathPaymentBaseOperationResponse>(it) }
        assertEquals(2, payments.size)
        for (payment in payments) {
            assertEquals(senderId, payment.from)
            assertEquals(muxedSender.address, payment.fromMuxed)
            assertEquals("1234567890", payment.fromMuxedId)
            assertEquals(receiverId, payment.to)
            assertEquals(muxedReceiver.address, payment.toMuxed)
            assertEquals("9919191919", payment.toMuxedId)
            assertEquals(
                iomFields,
                AssetFields(payment.sourceAssetType, payment.sourceAssetCode, payment.sourceAssetIssuer)
            )
            assertEquals(eurFields, AssetFields(payment.assetType, payment.assetCode, payment.assetIssuer))
            assertEquals("20.0000000", payment.amount)
        }
        with(assertIs<PathPaymentStrictSendOperationResponse>(payments[0])) {
            assertEquals("10.0000000", sourceAmount)
            assertEquals("19.0000000", destinationMin)
            assertEquals(listOf(PathAsset("native")), path)
        }
        with(assertIs<PathPaymentStrictReceiveOperationResponse>(payments[1])) {
            assertEquals("8.0000000", sourceAmount)
            assertEquals("11.0000000", sourceMax)
            assertEquals(listOf(PathAsset("credit_alphanum4", "MID", iomIssuerId)), path)
        }

        val (xlmForIom, eurForXlm, midForIom, eurForMid) =
            server.offers().forAccount(makerId).execute().records.map { it.id.toLong() }
        val (sendId, receiveId) = payments.map { it.id.toLong() }
        val trades = server.trades().forAccount(makerId).order(RequestBuilder.Order.ASC).execute().records
        assertEquals(
            listOf("$sendId-0", "$sendId-1", "$receiveId-0", "$receiveId-1"),
            trades.map { it.id }
        )
        fun sold(offerId: Long, amount: String, asset: Asset) = TradeSide(makerId, offerId, null, amount, asset)
        fun paid(operationId: Long, amount: String, asset: Asset) =
            TradeSide(senderId, syntheticOfferId(operationId), null, amount, asset)
        // The network lists the trades of a path payment in the order of the path.
        assertEquals(
            listOf(
                sold(xlmForIom, "10.0000000", AssetTypeNative) to paid(sendId, "10.0000000", iom),
                sold(eurForXlm, "20.0000000", eur) to paid(sendId, "10.0000000", AssetTypeNative),
                sold(midForIom, "8.0000000", mid) to paid(receiveId, "8.0000000", iom),
                sold(eurForMid, "20.0000000", eur) to paid(receiveId, "8.0000000", mid)
            ),
            trades.map(::sellerAndBuyer)
        )
    }
}
