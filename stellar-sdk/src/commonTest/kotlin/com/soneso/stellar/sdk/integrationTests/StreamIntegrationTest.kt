package com.soneso.stellar.sdk.integrationTests

import com.soneso.stellar.sdk.AssetTypeCreditAlphaNum4
import com.soneso.stellar.sdk.AssetTypeNative
import com.soneso.stellar.sdk.ChangeTrustOperation
import com.soneso.stellar.sdk.CreateAccountOperation
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.ManageBuyOfferOperation
import com.soneso.stellar.sdk.ManageSellOfferOperation
import com.soneso.stellar.sdk.PaymentOperation
import com.soneso.stellar.sdk.Price
import com.soneso.stellar.sdk.horizon.requests.EventListener
import com.soneso.stellar.sdk.horizon.requests.RequestBuilder
import com.soneso.stellar.sdk.horizon.requests.SSEStream
import com.soneso.stellar.sdk.horizon.responses.LedgerResponse
import com.soneso.stellar.sdk.horizon.responses.OrderBookResponse
import com.soneso.stellar.sdk.horizon.responses.Response
import com.soneso.stellar.sdk.horizon.responses.TradeResponse
import com.soneso.stellar.sdk.horizon.responses.TransactionResponse
import com.soneso.stellar.sdk.horizon.responses.operations.CreateAccountOperationResponse
import com.soneso.stellar.sdk.horizon.responses.operations.OperationResponse
import com.soneso.stellar.sdk.horizon.responses.operations.PaymentOperationResponse
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import com.soneso.stellar.sdk.horizon.responses.Price as PriceFraction

class StreamIntegrationTest {

    /** How long a test waits for what a stream has to deliver. */
    private val streamLimit = 60.seconds

    /**
     * Opens a stream of [request] for [read] and closes it afterwards.
     *
     * The events go to [read] through a channel, because an assertion that fails inside the listener does
     * not fail the test. A failure of the stream ends the channel and fails the test.
     */
    private suspend fun <T : Response, R> withStream(
        request: RequestBuilder,
        serializer: KSerializer<T>,
        reconnectTimeout: Duration = SSEStream.DEFAULT_RECONNECT_TIMEOUT,
        read: suspend (ReceiveChannel<T>) -> R
    ): R {
        val events = Channel<T>(Channel.UNLIMITED)
        val listener = object : EventListener<T> {
            override fun onEvent(event: T) {
                events.trySend(event)
            }

            override fun onFailure(error: Throwable?, responseCode: Int?) {
                events.close(AssertionError("The stream failed with HTTP status $responseCode: $error"))
            }
        }
        val stream = request.stream(serializer, listener, reconnectTimeout)
        try {
            val result = read(events)
            events.close()
            // Throws a failure that came after the last event [read] took.
            events.consumeEach { }
            return result
        } finally {
            stream.close()
        }
    }

    /** Runs [read] and fails the test when it takes longer than [streamLimit]. */
    private suspend fun <R : Any> withinLimit(read: suspend () -> R): R =
        withTimeoutOrNull(streamLimit) { read() } ?: fail("The stream did not deliver within $streamLimit")

    @Test
    fun testLedgersOverSeveralConnections() = horizonTest(3.minutes) { server ->
        val page = server.ledgers().order(RequestBuilder.Order.DESC).limit(26).execute().records.reversed()
        val expected = page.drop(1)
        assertEquals(25, expected.size)

        // Horizon ends a connection after the limit of records, so 25 records take three connections. The
        // time without an event after which the stream connects again on its own is longer than the test waits.
        val streamed = withStream(
            server.ledgers().cursor(page.first().pagingToken).limit(10),
            LedgerResponse.serializer(),
            reconnectTimeout = streamLimit * 2
        ) { ledgers -> withinLimit { List(expected.size) { ledgers.receive() } } }

        assertEquals(expected.map { it.sequence to it.hash }, streamed.map { it.sequence to it.hash })
    }

    @Test
    fun testPaymentsAndTransactionsOfAccount() = horizonTest(5.minutes) { server ->
        val payer = fundedKeyPairs(1, horizon = server).single()
        val payerId = payer.getAccountId()
        val accountId = KeyPair.random().getAccountId()
        val payerAccount = server.loadAccount(payerId)
        val creation = submit(server, listOf(CreateAccountOperation(accountId, "10")), payerAccount, listOf(payer))
        readAccount(server, accountId, creation.ledger)

        val payment = withStream(
            server.payments().forAccount(accountId),
            OperationResponse.serializer()
        ) { operations ->
            val created = assertIs<CreateAccountOperationResponse>(withinLimit { operations.receive() })
            assertEquals(creation.hash, created.transactionHash)
            assertEquals(accountId, created.account)
            assertEquals(payerId, created.funder)
            assertEquals("10.0000000", created.startingBalance)

            val sent = submit(
                server,
                listOf(PaymentOperation(accountId, AssetTypeNative, "1.5")),
                source = payerAccount,
                signers = listOf(payer)
            )
            val received = assertIs<PaymentOperationResponse>(withinLimit { operations.receive() })
            assertEquals(sent.hash, received.transactionHash)
            assertEquals(payerId, received.from)
            assertEquals(accountId, received.to)
            assertEquals("native", received.assetType)
            assertEquals("1.5000000", received.amount)
            sent
        }

        val transactions = withStream(
            server.transactions().forAccount(accountId),
            TransactionResponse.serializer()
        ) { transactions -> withinLimit { List(2) { transactions.receive() } } }
        assertEquals(listOf(creation.hash, payment.hash), transactions.map { it.hash })
    }

    @Test
    fun testOrderBookAndTrades() = horizonTest(5.minutes) { server ->
        val (seller, buyer) = fundedKeyPairs(2, horizon = server)
        val sellerId = seller.getAccountId()
        val buyerId = buyer.getAccountId()
        val iom = AssetTypeCreditAlphaNum4("IOM", sellerId)
        val price = Price(1, 4)

        val orderBook = server.orderBook().sellingAsset(iom).buyingAsset(AssetTypeNative)
        val creation = withStream(orderBook, OrderBookResponse.serializer()) { books ->
            val empty = withinLimit { books.receive() }
            assertEquals(emptyList(), empty.asks)
            assertEquals(emptyList(), empty.bids)

            val creation = submit(
                server,
                listOf(ManageSellOfferOperation(iom, AssetTypeNative, "100", price)),
                source = server.loadAccount(sellerId),
                signers = listOf(seller)
            )
            // Horizon sends the empty book again when the stream connects again.
            val filled = withinLimit {
                var book = books.receive()
                while (book.asks.isEmpty()) book = books.receive()
                book
            }
            assertEquals(
                listOf(OrderBookResponse.Row("100.0000000", "0.2500000", PriceFraction(1, 4))),
                filled.asks
            )
            assertEquals(emptyList(), filled.bids)
            creation
        }
        readIngested { server.transactions().transaction(creation.hash) }
        val offerId = server.offers().forAccount(sellerId).execute().records.single().id.toLong()

        withStream(server.trades().forOfferId(offerId), TradeResponse.serializer()) { trades ->
            val purchase = submit(
                server,
                listOf(ChangeTrustOperation(iom, "1000"), ManageBuyOfferOperation(AssetTypeNative, iom, "40", price)),
                source = server.loadAccount(buyerId),
                signers = listOf(buyer)
            )
            val trade = withinLimit { trades.receive() }
            // The operations of a transaction have the IDs after that of the transaction, the trades of an
            // operation are counted from 0 on.
            assertEquals("${purchase.pagingToken.toLong() + 2}-0", trade.id)
            // Without an asset pair in the query Horizon decides which side is the base.
            assertEquals<Map<String?, String>>(
                mapOf(sellerId to "40.0000000", buyerId to "10.0000000"),
                mapOf(trade.baseAccount to trade.baseAmount, trade.counterAccount to trade.counterAmount)
            )
        }
    }
}
