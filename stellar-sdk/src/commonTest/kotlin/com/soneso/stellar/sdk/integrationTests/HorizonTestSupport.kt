package com.soneso.stellar.sdk.integrationTests

import com.soneso.stellar.sdk.AbstractTransaction
import com.soneso.stellar.sdk.Asset
import com.soneso.stellar.sdk.AssetTypeNative
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Memo
import com.soneso.stellar.sdk.MemoNone
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.Operation
import com.soneso.stellar.sdk.Transaction
import com.soneso.stellar.sdk.TransactionBuilder
import com.soneso.stellar.sdk.TransactionBuilderAccount
import com.soneso.stellar.sdk.TransactionPreconditions
import com.soneso.stellar.sdk.horizon.HorizonServer
import com.soneso.stellar.sdk.horizon.exceptions.BadRequestException
import com.soneso.stellar.sdk.horizon.responses.AccountResponse
import com.soneso.stellar.sdk.horizon.responses.TradeResponse
import com.soneso.stellar.sdk.horizon.responses.TransactionResponse
import com.soneso.stellar.sdk.horizon.responses.toSdkAsset
import com.soneso.stellar.sdk.xdr.LedgerEntryChangesXdr
import com.soneso.stellar.sdk.xdr.TransactionEnvelopeXdr
import com.soneso.stellar.sdk.xdr.TransactionResultXdr
import com.soneso.stellar.sdk.xdr.XdrReader
import com.soneso.stellar.sdk.xdr.XdrWriter
import com.soneso.stellar.sdk.xdr.fromXdrBase64
import com.soneso.stellar.sdk.xdr.toXdrBase64
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestResult
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlin.io.encoding.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import com.soneso.stellar.sdk.horizon.responses.Asset as AssetFields

/** Runs [body] as a [liveTest] with a testnet Horizon client of its own and closes the client. */
fun horizonTest(timeout: Duration, body: suspend (HorizonServer) -> Unit): TestResult = liveTest(timeout) {
    val server = HorizonServer("https://horizon-testnet.stellar.org")
    try {
        body(server)
    } finally {
        server.close()
    }
}

/**
 * Submits a testnet transaction signed by each of [signers] and returns Horizon's answer. A refusal
 * fails the test with the reason.
 *
 * Building the transaction raises the sequence number of [source], so a test passes the same account
 * object to consecutive calls. A reload can reach a Horizon replica that has not taken in the last
 * transaction, and its sequence number gives `tx_bad_seq`.
 *
 * The hash has to be the one the SDK computes, and the XDR values of the answer have to survive
 * decoding and encoding. The result meta is not among them, because Horizon of testnet does not send it.
 */
suspend fun submit(
    server: HorizonServer,
    operations: List<Operation>,
    source: TransactionBuilderAccount,
    signers: List<KeyPair>,
    memo: Memo = MemoNone
): TransactionResponse {
    val transaction = signedTransaction(operations, source, signers, memo)
    val response = try {
        server.submitTransaction(transaction.toEnvelopeXdrBase64())
    } catch (e: BadRequestException) {
        fail(problemOf(e).toString())
    }

    assertTrue(response.successful)
    assertEquals(transaction.hashHex(), response.hash)
    assertEquals(response.envelopeXdr, TransactionEnvelopeXdr.fromXdrBase64(response.envelopeXdr).toXdrBase64())
    assertEquals(response.resultXdr, TransactionResultXdr.fromXdrBase64(response.resultXdr).toXdrBase64())
    val feeMeta = XdrWriter()
    LedgerEntryChangesXdr.decode(XdrReader(Base64.decode(response.feeMetaXdr))).encode(feeMeta)
    assertEquals(response.feeMetaXdr, Base64.encode(feeMeta.toByteArray()))
    return response
}

/** The result codes Horizon gives for a refused transaction and for each of its operations. */
@Serializable
data class ResultCodes(val transaction: String, val operations: List<String> = emptyList())

/** A transaction the network refused. */
class Refusal(val transactionHash: String, val codes: ResultCodes)

/** Submits a testnet transaction the network has to refuse, in the same way as [submit]. */
suspend fun submitRefused(
    server: HorizonServer,
    operations: List<Operation>,
    source: TransactionBuilderAccount,
    signers: List<KeyPair>
): Refusal {
    val transaction = signedTransaction(operations, source, signers)
    val problem = problemOf(
        assertFailsWith<BadRequestException> { server.submitTransaction(transaction.toEnvelopeXdrBase64()) }
    )
    return Refusal(transaction.hashHex(), problem.extras?.resultCodes ?: fail(problem.toString()))
}

/** A testnet transaction of [operations] with the minimum fee and no time limit, signed by each of [signers]. */
suspend fun signedTransaction(
    operations: List<Operation>,
    source: TransactionBuilderAccount,
    signers: List<KeyPair>,
    memo: Memo = MemoNone
): Transaction {
    val transaction = TransactionBuilder(source, Network.TESTNET)
        .addOperations(operations)
        .addMemo(memo)
        .setTimeout(TransactionPreconditions.TIMEOUT_INFINITE)
        .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
        .build()
    signers.forEach { transaction.sign(it) }
    return transaction
}

/** The body of an error answer of Horizon. Only the answer to a failed transaction has result codes. */
@Serializable
private class Problem(val title: String, val detail: String, val extras: Extras? = null) {
    @Serializable
    class Extras(@SerialName("result_codes") val resultCodes: ResultCodes? = null)

    override fun toString(): String = "$title: ${extras?.resultCodes ?: detail}"
}

/** The [Problem] in the body of [error], or the status and the body as they are when it holds none. */
private fun problemOf(error: BadRequestException): Problem =
    try {
        HorizonServer.defaultJson.decodeFromString(error.body.orEmpty())
    } catch (_: SerializationException) {
        Problem(title = "HTTP ${error.code}", detail = "'${error.body}'")
    }

/**
 * Reads what the test has just written until three answers in a row, one second apart, hold it, and
 * returns the last one.
 *
 * The Horizon replicas of testnet take in a ledger at different times. After a single good answer the
 * next request, such as a list, can still reach one that lags.
 *
 * A 404 starts the count again: the replica does not have what the write created. For something that
 * existed before, [ledgerOf] gives the ledger of the last change in the answer and [atLeast] is the
 * ledger of the write; an older state starts the count again too. That ledger has to be independent of
 * the values the test checks, because a wrong value has to fail at once. Every other error is thrown at
 * once. After 60 seconds, requests included, the test fails with the last answer.
 */
suspend fun <T> readIngested(
    atLeast: Long = 0,
    ledgerOf: (T) -> Long = { atLeast },
    read: suspend () -> T
): T {
    val limit = 60.seconds
    val start = TimeSource.Monotonic.markNow()
    var goodAnswers = 0
    while (true) {
        val lastAnswer = try {
            val value = read()
            val ledger = ledgerOf(value)
            if (ledger < atLeast) {
                goodAnswers = 0
                "state of ledger $ledger, expected $atLeast or later"
            } else {
                goodAnswers++
                if (goodAnswers == 3) return value
                "good answer $goodAnswers of 3 in a row"
            }
        } catch (e: BadRequestException) {
            if (e.code != 404) throw e
            goodAnswers = 0
            problemOf(e).toString()
        }
        if (start.elapsedNow() > limit) {
            fail("Horizon did not serve the written state within $limit, last answer: $lastAnswer")
        }
        delay(1.seconds)
    }
}

/** Reads the account [accountId] as [readIngested] does, in the state of ledger [atLeast] or a later one. */
suspend fun readAccount(server: HorizonServer, accountId: String, atLeast: Long): AccountResponse =
    readIngested(atLeast, { it.lastModifiedLedger.toLong() }) { server.accounts().account(accountId) }

/**
 * Reads the trustline of [accountId] for [asset] as [readIngested] does, in the state of ledger [atLeast] or a
 * later one. A payment of the asset changes the trustline and not the account entry, so [readAccount] does not
 * wait for it.
 */
suspend fun readTrustline(
    server: HorizonServer,
    accountId: String,
    asset: Asset,
    atLeast: Long
): AccountResponse.Balance =
    readIngested(atLeast, { it?.lastModifiedLedger?.toLong() ?: 0 }) {
        balanceOf(server.accounts().account(accountId), asset)
    }!!

/** The entry of [asset] in the balances of [account], null when there is none. */
fun balanceOf(account: AccountResponse, asset: Asset): AccountResponse.Balance? =
    account.balances
        .filter { it.assetType != "liquidity_pool_shares" }
        .singleOrNull { Asset.create(it.assetType, it.assetCode, it.assetIssuer) == asset }

/** The XLM balance of [account] in stroops, for calculations with amounts and fees. */
fun nativeStroops(account: AccountResponse): Long =
    Operation.toXdrAmount(balanceOf(account, AssetTypeNative)!!.balance)

/** Checks that Horizon answers [read] with 404. */
suspend fun assertNotFound(read: suspend () -> Unit) {
    assertEquals(404, assertFailsWith<BadRequestException> { read() }.code)
}

/** What one side of a trade gave: [amount] of [asset], from an offer of [account] or from a liquidity pool. */
data class TradeSide(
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
fun sellerAndBuyer(trade: TradeResponse): Pair<TradeSide, TradeSide> {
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
fun syntheticOfferId(operationId: Long): Long = operationId or (1L shl 62)
