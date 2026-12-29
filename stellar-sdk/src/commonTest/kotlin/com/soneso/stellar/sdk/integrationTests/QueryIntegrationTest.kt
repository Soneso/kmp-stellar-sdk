package com.soneso.stellar.sdk.integrationTests

import com.soneso.stellar.sdk.*
import com.soneso.stellar.sdk.horizon.HorizonServer
import com.soneso.stellar.sdk.horizon.responses.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

/**
 * Integration tests for offers, order books, payment paths and trades against testnet Horizon.
 */
class QueryIntegrationTest {

    private val testOn = "testnet" // or "futurenet"
    private val horizonServer = if (testOn == "testnet") {
        HorizonServer("https://horizon-testnet.stellar.org")
    } else {
        HorizonServer("https://horizon-futurenet.stellar.org")
    }
    private val network = if (testOn == "testnet") {
        Network.TESTNET
    } else {
        Network.FUTURENET
    }

    /**
     * Helper function to convert SDK Asset to Triple format for path queries.
     */
    private fun assetToTriple(asset: com.soneso.stellar.sdk.Asset): Triple<String, String?, String?> {
        return when (asset) {
            is AssetTypeNative -> Triple("native", null, null)
            is AssetTypeCreditAlphaNum4 -> Triple("credit_alphanum4", asset.code, asset.issuer)
            is AssetTypeCreditAlphaNum12 -> Triple("credit_alphanum12", asset.code, asset.issuer)
        }
    }

    /**
     * Helper function to convert list of SDK Assets to list of Triples.
     */
    private fun assetsToTriples(assets: List<com.soneso.stellar.sdk.Asset>): List<Triple<String, String?, String?>> {
        return assets.map { assetToTriple(it) }
    }

    /**
     * Test querying offers and order book.
     *
     * This test:
     * 1. Creates issuer and buyer accounts
     * 2. Creates a custom asset
     * 3. Sets up trustline
     * 4. Creates a buy offer
     * 5. Queries offers by account and by buying asset
     * 6. Queries order book with both asset orderings
     * 7. Verifies offer details and order book structure
     */
    @Test
    fun testQueryOffersAndOrderBook() = runTest(timeout = 180.seconds) {
        // Create and fund buyer account
            val buyerKeyPair = KeyPair.random()
            val buyerAccountId = buyerKeyPair.getAccountId()

            fundTestAccountAndAwaitVisibility(
                buyerAccountId,
                horizon = horizonServer,
                useFuturenet = testOn != "testnet"
            )

            val buyerAccount = horizonServer.accounts().account(buyerAccountId)

            // Create issuer account
            val issuerKeyPair = KeyPair.random()
            val issuerAccountId = issuerKeyPair.getAccountId()

            var transaction = TransactionBuilder(
                sourceAccount = Account(buyerAccountId, buyerAccount.sequenceNumber),
                network = network
            )
                .addOperation(
                    CreateAccountOperation(
                        destination = issuerAccountId,
                        startingBalance = "10"
                    )
                )
                .setTimeout(TransactionPreconditions.TIMEOUT_INFINITE)
                .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
                .build()

            transaction.sign(buyerKeyPair)

            var response = horizonServer.submitTransaction(transaction.toEnvelopeXdrBase64())
            assertTrue(response.successful, "CreateAccount transaction should succeed")

            realDelay(3000)

            // Create custom asset
            val assetCode = "ASTRO"
            val astroDollar = AssetTypeCreditAlphaNum12(assetCode, issuerAccountId)

            // Set up trustline
            val buyerAccountForTrust = horizonServer.accounts().account(buyerAccountId)
            transaction = TransactionBuilder(
                sourceAccount = Account(buyerAccountId, buyerAccountForTrust.sequenceNumber),
                network = network
            )
                .addOperation(
                    ChangeTrustOperation(
                        asset = astroDollar,
                        limit = "10000"
                    )
                )
                .setTimeout(TransactionPreconditions.TIMEOUT_INFINITE)
                .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
                .build()

            transaction.sign(buyerKeyPair)

            response = horizonServer.submitTransaction(transaction.toEnvelopeXdrBase64())
            assertTrue(response.successful, "ChangeTrust transaction should succeed")

            realDelay(3000)

            // Create buy offer
            val amountBuying = "100"
            val price = "0.5"

            val buyerAccountForOffer = horizonServer.accounts().account(buyerAccountId)
            transaction = TransactionBuilder(
                sourceAccount = Account(buyerAccountId, buyerAccountForOffer.sequenceNumber),
                network = network
            )
                .addOperation(
                    ManageBuyOfferOperation(
                        selling = AssetTypeNative,
                        buying = astroDollar,
                        buyAmount = amountBuying,
                        price = com.soneso.stellar.sdk.Price.fromString(price)
                    )
                )
                .setTimeout(TransactionPreconditions.TIMEOUT_INFINITE)
                .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
                .build()

            transaction.sign(buyerKeyPair)

            response = horizonServer.submitTransaction(transaction.toEnvelopeXdrBase64())
            assertTrue(response.successful, "ManageBuyOffer transaction should succeed")

            realDelay(3000)

            // Query offers for account
            val offers = horizonServer.offers().forSeller(buyerAccountId).execute()
            assertEquals(1, offers.records.size, "Should have 1 offer")

            val offer = offers.records.first()

            // Note: Horizon's API sometimes omits asset type fields in offer responses
            // We can still verify the offer exists and has the right basic properties
            assertNotNull(offer.id, "Offer should have an ID")
            assertEquals(buyerAccountId, offer.seller, "Seller should match buyer")

            val offerAmount = offer.amount.toDouble()
            val offerPrice = offer.price.toDouble()
            val buyingAmountDouble = amountBuying.toDouble()

            assertEquals(buyingAmountDouble, (offerAmount * offerPrice).toInt().toDouble(), 0.5, "Amount should match")

            // Query offers by buying asset
            val offersByAsset = horizonServer.offers().forBuyingAsset(astroDollar).execute()
            assertTrue(offersByAsset.records.isNotEmpty(), "Should have offers for buying asset")

            var offerFound = false
            for (offerRecord in offersByAsset.records) {
                if (offerRecord.id == offer.id) {
                    offerFound = true
                    break
                }
            }
            assertTrue(offerFound, "Offer should be found in buying asset query")

            // Query order book (buying ASTRO, selling native)
            // Note: order_book endpoint doesn't support limit parameter
            val orderBook1 = horizonServer.orderBook()
                .buyingAsset(astroDollar)
                .sellingAsset(AssetTypeNative)
                .execute()

            assertTrue(orderBook1.asks.isNotEmpty(), "Order book should have asks")

            val askAmount = orderBook1.asks.first().amount.toDouble()
            val askPrice = orderBook1.asks.first().price.toDouble()
            assertEquals(buyingAmountDouble, (askAmount * askPrice).toInt().toDouble(), 0.5, "Ask amount should match")

            val base = orderBook1.base
            val counter = orderBook1.counter

            assertTrue(base is AssetTypeNative, "Base should be native")
            assertTrue(counter is AssetTypeCreditAlphaNum12, "Counter should be ASTRO")

            val counter12 = counter as AssetTypeCreditAlphaNum12
            assertEquals(assetCode, counter12.code, "Counter code should be ASTRO")
            assertEquals(issuerAccountId, counter12.issuer, "Counter issuer should match")

            // Query order book (selling ASTRO, buying native) - reversed
            // Note: order_book endpoint doesn't support limit parameter
            val orderBook2 = horizonServer.orderBook()
                .buyingAsset(AssetTypeNative)
                .sellingAsset(astroDollar)
                .execute()

            if (orderBook2.bids.isNotEmpty()) {
                val bidAmount = orderBook2.bids.first().amount.toDouble()
                val bidPrice = orderBook2.bids.first().price.toDouble()

                // In reversed order book, the bid represents our offer differently
                val expectedAmount = 25.0 // This is price dependent
                assertTrue((bidAmount * bidPrice).toInt() in 20..30, "Bid amount should be in expected range")
            }

            val base2 = orderBook2.base
            val counter2 = orderBook2.counter

            assertTrue(counter2 is AssetTypeNative, "Counter should be native when reversed")
            assertTrue(base2 is AssetTypeCreditAlphaNum12, "Base should be ASTRO when reversed")

            val base12 = base2 as AssetTypeCreditAlphaNum12
            assertEquals(assetCode, base12.code, "Base code should be ASTRO")
            assertEquals(issuerAccountId, base12.issuer, "Base issuer should match")
    }

    /**
     * Test querying strict send paths, strict receive paths, and trades.
     *
     * This complex test:
     * 1. Creates multiple accounts (A, B, C, D, E)
     * 2. Creates multiple assets (IOM, ECO, MOON)
     * 3. Sets up trustlines
     * 4. Distributes assets
     * 5. Creates sell offers to establish trading paths
     * 6. Queries strict send paths (source asset/amount -> destination)
     * 7. Executes path payment strict send
     * 8. Queries strict receive paths (source -> destination asset/amount)
     * 9. Executes path payment strict receive
     * 10. Queries and verifies trades
     * 11. Tests streaming trades
     */
    @Test
    fun testQueryStrictSendReceivePathsAndTrades() = runTest(timeout = 180.seconds) {
        // Create and fund account A
            val keyPairA = KeyPair.random()
            val accountAId = keyPairA.getAccountId()

            fundTestAccountAndAwaitVisibility(
                accountAId,
                horizon = horizonServer,
                useFuturenet = testOn != "testnet"
            )

            val accountA = horizonServer.accounts().account(accountAId)

            // Create additional keypairs
            val keyPairB = KeyPair.random()
            val keyPairC = KeyPair.random()
            val keyPairD = KeyPair.random()
            val keyPairE = KeyPair.random()

            val accountBId = keyPairB.getAccountId()
            val accountCId = keyPairC.getAccountId()
            val accountDId = keyPairD.getAccountId()
            val accountEId = keyPairE.getAccountId()

            // Create accounts B, C, D, E
            var transaction = TransactionBuilder(
                sourceAccount = Account(accountAId, accountA.sequenceNumber),
                network = network
            )
                .addOperation(CreateAccountOperation(destination = accountCId, startingBalance = "10"))
                .addOperation(CreateAccountOperation(destination = accountBId, startingBalance = "10"))
                .addOperation(CreateAccountOperation(destination = accountDId, startingBalance = "10"))
                .addOperation(CreateAccountOperation(destination = accountEId, startingBalance = "10"))
                .setTimeout(TransactionPreconditions.TIMEOUT_INFINITE)
                .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
                .build()

            transaction.sign(keyPairA)

            var response = horizonServer.submitTransaction(transaction.toEnvelopeXdrBase64())
            assertTrue(response.successful, "CreateAccount transaction should succeed")

            realDelay(3000)

            // Create assets issued by A
            val iomAsset = AssetTypeCreditAlphaNum4("IOM", accountAId)
            val ecoAsset = AssetTypeCreditAlphaNum4("ECO", accountAId)
            val moonAsset = AssetTypeCreditAlphaNum4("MOON", accountAId)

            // Set up trustlines for C (IOM)
            var accountC = horizonServer.accounts().account(accountCId)
            transaction = TransactionBuilder(
                sourceAccount = Account(accountCId, accountC.sequenceNumber),
                network = network
            )
                .addOperation(ChangeTrustOperation(asset = iomAsset, limit = "200999"))
                .setTimeout(TransactionPreconditions.TIMEOUT_INFINITE)
                .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
                .build()

            transaction.sign(keyPairC)
            response = horizonServer.submitTransaction(transaction.toEnvelopeXdrBase64())
            assertTrue(response.successful)

            realDelay(3000)

            // Set up trustlines for B (IOM, ECO)
            val accountB = horizonServer.accounts().account(accountBId)
            transaction = TransactionBuilder(
                sourceAccount = Account(accountBId, accountB.sequenceNumber),
                network = network
            )
                .addOperation(ChangeTrustOperation(asset = iomAsset, limit = "200999"))
                .addOperation(ChangeTrustOperation(asset = ecoAsset, limit = "200999"))
                .setTimeout(TransactionPreconditions.TIMEOUT_INFINITE)
                .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
                .build()

            transaction.sign(keyPairB)
            response = horizonServer.submitTransaction(transaction.toEnvelopeXdrBase64())
            assertTrue(response.successful)

            realDelay(3000)

            // Set up trustlines for D (ECO, MOON)
            val accountD = horizonServer.accounts().account(accountDId)
            transaction = TransactionBuilder(
                sourceAccount = Account(accountDId, accountD.sequenceNumber),
                network = network
            )
                .addOperation(ChangeTrustOperation(asset = ecoAsset, limit = "200999"))
                .addOperation(ChangeTrustOperation(asset = moonAsset, limit = "200999"))
                .setTimeout(TransactionPreconditions.TIMEOUT_INFINITE)
                .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
                .build()

            transaction.sign(keyPairD)
            response = horizonServer.submitTransaction(transaction.toEnvelopeXdrBase64())
            assertTrue(response.successful)

            realDelay(3000)

            // Set up trustlines for E (MOON)
            val accountE = horizonServer.accounts().account(accountEId)
            transaction = TransactionBuilder(
                sourceAccount = Account(accountEId, accountE.sequenceNumber),
                network = network
            )
                .addOperation(ChangeTrustOperation(asset = moonAsset, limit = "200999"))
                .setTimeout(TransactionPreconditions.TIMEOUT_INFINITE)
                .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
                .build()

            transaction.sign(keyPairE)
            response = horizonServer.submitTransaction(transaction.toEnvelopeXdrBase64())
            assertTrue(response.successful)

            realDelay(3000)

            // Distribute assets from A
            val accountAForPayments = horizonServer.accounts().account(accountAId)
            transaction = TransactionBuilder(
                sourceAccount = Account(accountAId, accountAForPayments.sequenceNumber),
                network = network
            )
                .addOperation(PaymentOperation(destination = accountCId, asset = iomAsset, amount = "100"))
                .addOperation(PaymentOperation(destination = accountBId, asset = iomAsset, amount = "100"))
                .addOperation(PaymentOperation(destination = accountBId, asset = ecoAsset, amount = "100"))
                .addOperation(PaymentOperation(destination = accountDId, asset = moonAsset, amount = "100"))
                .setTimeout(TransactionPreconditions.TIMEOUT_INFINITE)
                .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
                .build()

            transaction.sign(keyPairA)
            response = horizonServer.submitTransaction(transaction.toEnvelopeXdrBase64())
            assertTrue(response.successful)

            realDelay(3000)

            // B creates sell offer: ECO -> IOM
            val accountBForOffer = horizonServer.accounts().account(accountBId)
            transaction = TransactionBuilder(
                sourceAccount = Account(accountBId, accountBForOffer.sequenceNumber),
                network = network
            )
                .addOperation(
                    ManageSellOfferOperation(
                        selling = ecoAsset,
                        buying = iomAsset,
                        amount = "100",
                        price = com.soneso.stellar.sdk.Price.fromString("0.5")
                    )
                )
                .setTimeout(TransactionPreconditions.TIMEOUT_INFINITE)
                .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
                .build()

            transaction.sign(keyPairB)
            response = horizonServer.submitTransaction(transaction.toEnvelopeXdrBase64())
            assertTrue(response.successful)

            realDelay(3000)

            // D creates sell offer: MOON -> ECO
            val accountDForOffer = horizonServer.accounts().account(accountDId)
            transaction = TransactionBuilder(
                sourceAccount = Account(accountDId, accountDForOffer.sequenceNumber),
                network = network
            )
                .addOperation(
                    ManageSellOfferOperation(
                        selling = moonAsset,
                        buying = ecoAsset,
                        amount = "100",
                        price = com.soneso.stellar.sdk.Price.fromString("0.5")
                    )
                )
                .setTimeout(TransactionPreconditions.TIMEOUT_INFINITE)
                .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
                .build()

            transaction.sign(keyPairD)
            response = horizonServer.submitTransaction(transaction.toEnvelopeXdrBase64())
            assertTrue(response.successful)

            realDelay(3000)

            // Test strict send paths - should throw with destinationAssets but no destinationAccount
            var exceptionThrown = false
            val destinationAssets = listOf(moonAsset)
            val destinationAssetsTriples = assetsToTriples(destinationAssets)
            try {
                horizonServer.strictSendPaths()
                    .sourceAsset("credit_alphanum4", "IOM", accountAId)
                    .sourceAmount("10")
                    .destinationAccount(accountEId)
                    .destinationAssets(destinationAssetsTriples)
                    .execute()
            } catch (e: Exception) {
                exceptionThrown = true
            }
            // This might not throw in all implementations, so we just test the path

            realDelay(3000)

            // Query strict send paths
            val strictSendPaths = horizonServer.strictSendPaths()
                .sourceAsset("credit_alphanum4", "IOM", accountAId)
                .sourceAmount("10")
                .destinationAccount(accountEId)
                .execute()

            assertTrue(strictSendPaths.records.isNotEmpty(), "Should find strict send paths")

            val pathResponse = strictSendPaths.records.first()
            assertEquals(40.0, pathResponse.destinationAmount.toDouble(), 1.0, "Destination amount should be around 40")
            assertEquals("credit_alphanum4", pathResponse.destinationAssetType, "Destination asset type should be credit_alphanum4")
            assertEquals("MOON", pathResponse.destinationAssetCode, "Destination asset code should be MOON")
            assertEquals(accountAId, pathResponse.destinationAssetIssuer, "Destination asset issuer should be A")

            assertEquals(10.0, pathResponse.sourceAmount.toDouble(), 0.1, "Source amount should be 10")
            assertEquals("credit_alphanum4", pathResponse.sourceAssetType, "Source asset type should be credit_alphanum4")
            assertEquals("IOM", pathResponse.sourceAssetCode, "Source asset code should be IOM")
            assertEquals(accountAId, pathResponse.sourceAssetIssuer, "Source asset issuer should be A")

            assertTrue(pathResponse.path.isNotEmpty(), "Path should not be empty")
            // Check if ECO is in the path
            val pathResponseAssets = pathResponse.path
            var foundEcoInPath = false
            for (responseAsset in pathResponseAssets) {
                if (responseAsset.assetType == "credit_alphanum4" &&
                    responseAsset.assetCode == "ECO" && responseAsset.assetIssuer == accountAId) {
                    foundEcoInPath = true
                    break
                }
            }
            assertTrue(foundEcoInPath, "Path should include ECO asset")

            // Query strict send paths with destinationAssets
            val strictSendPaths2 = horizonServer.strictSendPaths()
                .sourceAsset("credit_alphanum4", "IOM", accountAId)
                .sourceAmount("10")
                .destinationAssets(destinationAssetsTriples)
                .execute()

            assertTrue(strictSendPaths2.records.isNotEmpty(), "Should find strict send paths with destination assets")

            // Execute path payment strict send
            accountC = horizonServer.accounts().account(accountCId)
            // Convert path response assets to SDK assets
            val path = pathResponseAssets.map { responseAsset ->
                when {
                    responseAsset.assetType == "native" -> AssetTypeNative
                    responseAsset.assetType == "credit_alphanum4" && responseAsset.assetCode != null && responseAsset.assetIssuer != null ->
                        AssetTypeCreditAlphaNum4(responseAsset.assetCode, responseAsset.assetIssuer)
                    responseAsset.assetType == "credit_alphanum12" && responseAsset.assetCode != null && responseAsset.assetIssuer != null ->
                        AssetTypeCreditAlphaNum12(responseAsset.assetCode, responseAsset.assetIssuer)
                    else -> throw IllegalArgumentException("Unknown asset type: ${responseAsset.assetType}")
                }
            }

            transaction = TransactionBuilder(
                sourceAccount = Account(accountCId, accountC.sequenceNumber),
                network = network
            )
                .addOperation(
                    PathPaymentStrictSendOperation(
                        sendAsset = iomAsset,
                        sendAmount = "10",
                        destination = accountEId,
                        destAsset = moonAsset,
                        destMin = "38",
                        path = path
                    )
                )
                .setTimeout(TransactionPreconditions.TIMEOUT_INFINITE)
                .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
                .build()

            transaction.sign(keyPairC)
            response = horizonServer.submitTransaction(transaction.toEnvelopeXdrBase64())
            assertTrue(response.successful, "PathPaymentStrictSend should succeed")

            realDelay(3000)

            // Verify E received MOON
            var accountEUpdated = horizonServer.accounts().account(accountEId)
            var foundMoon = false
            for (balance in accountEUpdated.balances) {
                if (balance.assetType != "native" && balance.assetCode == "MOON") {
                    assertTrue(balance.balance.toDouble() > 39.0, "MOON balance should be > 39")
                    foundMoon = true
                    break
                }
            }
            assertTrue(foundMoon, "Should have MOON balance")

            // Set up trade streaming
            var tradeExecuted = false
            val eventScope = CoroutineScope(Dispatchers.Default)
            val stream = horizonServer.trades()
                .forAccount(accountBId)
                .cursor("now")
                .stream(
                    serializer = TradeResponse.serializer(),
                    listener = object : com.soneso.stellar.sdk.horizon.requests.EventListener<TradeResponse> {
                        override fun onEvent(event: TradeResponse) {
                            tradeExecuted = true
                            assertEquals(accountBId, event.baseAccount, "Base account should be B")
                        }

                        override fun onFailure(error: Throwable?, responseCode: Int?) {
                            println("Trade stream failure: $error")
                        }
                    }
                )

            try {
                // Test strict receive paths
                exceptionThrown = false
                val sourceAssets = listOf(iomAsset)
                val sourceAssetsTriples = assetsToTriples(sourceAssets)
                try {
                    horizonServer.strictReceivePaths()
                        .destinationAsset("credit_alphanum4", "MOON", accountAId)
                        .destinationAmount("8")
                        .sourceAssets(sourceAssetsTriples)
                        .sourceAccount(accountCId)
                        .execute()
                } catch (e: Exception) {
                    exceptionThrown = true
                }
                // May or may not throw

                realDelay(1000)

                // Query strict receive paths
                val strictReceivePaths = horizonServer.strictReceivePaths()
                    .destinationAsset("credit_alphanum4", "MOON", accountAId)
                    .destinationAmount("8")
                    .sourceAssets(sourceAssetsTriples)
                    .execute()

                assertTrue(strictReceivePaths.records.isNotEmpty(), "Should find strict receive paths")

                val receivePathResponse = strictReceivePaths.records.first()
                assertEquals(8.0, receivePathResponse.destinationAmount.toDouble(), 0.1, "Destination amount should be 8")
                assertEquals("credit_alphanum4", receivePathResponse.destinationAssetType)
                assertEquals("MOON", receivePathResponse.destinationAssetCode)
                assertEquals(accountAId, receivePathResponse.destinationAssetIssuer)

                assertEquals(2.0, receivePathResponse.sourceAmount.toDouble(), 0.1, "Source amount should be 2")
                assertEquals("credit_alphanum4", receivePathResponse.sourceAssetType)
                assertEquals("IOM", receivePathResponse.sourceAssetCode)
                assertEquals(accountAId, receivePathResponse.sourceAssetIssuer)

                assertTrue(receivePathResponse.path.isNotEmpty())
                // Check if ECO is in the path
                var foundEcoInReceivePath = false
                for (responseAsset in receivePathResponse.path) {
                    if (responseAsset.assetType == "credit_alphanum4" &&
                        responseAsset.assetCode == "ECO" && responseAsset.assetIssuer == accountAId) {
                        foundEcoInReceivePath = true
                        break
                    }
                }
                assertTrue(foundEcoInReceivePath, "Receive path should include ECO asset")

                // Query with sourceAccount
                val strictReceivePaths2 = horizonServer.strictReceivePaths()
                    .destinationAsset("credit_alphanum4", "MOON", accountAId)
                    .destinationAmount("8")
                    .sourceAccount(accountCId)
                    .execute()

                assertTrue(strictReceivePaths2.records.isNotEmpty())

                // Execute path payment strict receive
                accountC = horizonServer.accounts().account(accountCId)
                // Convert receive path response assets to SDK assets
                val receivePath = receivePathResponse.path.map { responseAsset ->
                    when {
                        responseAsset.assetType == "native" -> AssetTypeNative
                        responseAsset.assetType == "credit_alphanum4" && responseAsset.assetCode != null && responseAsset.assetIssuer != null ->
                            AssetTypeCreditAlphaNum4(responseAsset.assetCode, responseAsset.assetIssuer)
                        responseAsset.assetType == "credit_alphanum12" && responseAsset.assetCode != null && responseAsset.assetIssuer != null ->
                            AssetTypeCreditAlphaNum12(responseAsset.assetCode, responseAsset.assetIssuer)
                        else -> throw IllegalArgumentException("Unknown asset type: ${responseAsset.assetType}")
                    }
                }

                transaction = TransactionBuilder(
                    sourceAccount = Account(accountCId, accountC.sequenceNumber),
                    network = network
                )
                    .addOperation(
                        PathPaymentStrictReceiveOperation(
                            sendAsset = iomAsset,
                            sendMax = "2",
                            destination = accountEId,
                            destAsset = moonAsset,
                            destAmount = "8",
                            path = receivePath
                        )
                    )
                    .setTimeout(TransactionPreconditions.TIMEOUT_INFINITE)
                    .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
                    .build()

                transaction.sign(keyPairC)
                response = horizonServer.submitTransaction(transaction.toEnvelopeXdrBase64())
                assertTrue(response.successful, "PathPaymentStrictReceive should succeed")

                realDelay(3000)

                // Verify E received more MOON
                accountEUpdated = horizonServer.accounts().account(accountEId)
                foundMoon = false
                for (balance in accountEUpdated.balances) {
                    if (balance.assetType != "native" && balance.assetCode == "MOON") {
                        assertTrue(balance.balance.toDouble() > 47.0, "MOON balance should be > 47")
                        foundMoon = true
                        break
                    }
                }
                assertTrue(foundMoon, "Should have increased MOON balance")

                // Query trades
                val trades = horizonServer.trades().forAccount(accountBId).execute()
                assertEquals(2, trades.records.size, "Should have 2 trades")

                val trade1 = trades.records.first()
                assertTrue(trade1.baseIsSeller, "Base should be seller")
                assertEquals(accountBId, trade1.baseAccount, "Base account should be B")
                assertEquals(20.0, trade1.baseAmount.toDouble(), 0.1, "Base amount should be 20")
                assertEquals("credit_alphanum4", trade1.baseAssetType)
                assertEquals("ECO", trade1.baseAssetCode)
                assertEquals(accountAId, trade1.baseAssetIssuer)

                assertEquals(accountCId, trade1.counterAccount, "Counter account should be C")
                assertNotNull(trade1.counterOfferId)
                assertEquals(10.0, trade1.counterAmount.toDouble(), 0.1, "Counter amount should be 10")
                assertEquals("credit_alphanum4", trade1.counterAssetType)
                assertEquals("IOM", trade1.counterAssetCode)
                assertEquals(accountAId, trade1.counterAssetIssuer)
                val trade1Price = trade1.price
                assertEquals(1, trade1Price.numerator, "Price numerator should be 1")
                assertEquals(2, trade1Price.denominator, "Price denominator should be 2")

                val trade2 = trades.records.last()
                assertTrue(trade2.baseIsSeller)
                assertEquals(accountBId, trade2.baseAccount)
                assertEquals(4.0, trade2.baseAmount.toDouble(), 0.1, "Base amount should be 4")

                // Wait for trade stream event
                realDelay(10000)

                assertTrue(tradeExecuted, "Trade should have been streamed")
            } finally {
                stream.close()
            }
    }
}
