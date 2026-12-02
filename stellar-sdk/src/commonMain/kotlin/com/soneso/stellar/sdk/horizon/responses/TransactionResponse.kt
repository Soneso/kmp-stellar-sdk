package com.soneso.stellar.sdk.horizon.responses

import com.soneso.stellar.sdk.ClaimableBalanceId
import com.soneso.stellar.sdk.isFatal
import com.soneso.stellar.sdk.xdr.CreateClaimableBalanceResultXdr
import com.soneso.stellar.sdk.xdr.InnerTransactionResultResultXdr
import com.soneso.stellar.sdk.xdr.OperationResultTrXdr
import com.soneso.stellar.sdk.xdr.OperationResultXdr
import com.soneso.stellar.sdk.xdr.TransactionResultCodeXdr
import com.soneso.stellar.sdk.xdr.TransactionResultResultXdr
import com.soneso.stellar.sdk.xdr.TransactionResultXdr
import com.soneso.stellar.sdk.xdr.XdrReader
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Represents a transaction response from the Horizon API.
 *
 * @property envelopeXdr The base64-encoded transaction envelope
 * @property resultXdr The base64-encoded transaction result, including a failed result
 * @property feeMetaXdr The base64-encoded fee changes
 *
 * @see <a href="https://developers.stellar.org/api/resources/transactions/">Transaction documentation</a>
 */
@Serializable
data class TransactionResponse(
    @SerialName("id")
    val id: String,

    @SerialName("paging_token")
    override val pagingToken: String,

    @SerialName("successful")
    val successful: Boolean,

    @SerialName("hash")
    val hash: String,

    @SerialName("ledger")
    val ledger: Long,

    @SerialName("created_at")
    val createdAt: String,

    @SerialName("source_account")
    val sourceAccount: String,

    @SerialName("account_muxed")
    val accountMuxed: String? = null,

    @SerialName("account_muxed_id")
    val accountMuxedId: String? = null,

    @SerialName("source_account_sequence")
    val sourceAccountSequence: Long,

    @SerialName("fee_account")
    val feeAccount: String,

    @SerialName("fee_account_muxed")
    val feeAccountMuxed: String? = null,

    @SerialName("fee_account_muxed_id")
    val feeAccountMuxedId: String? = null,

    @SerialName("fee_charged")
    val feeCharged: Long,

    @SerialName("max_fee")
    val maxFee: Long,

    @SerialName("operation_count")
    val operationCount: Int,

    @SerialName("envelope_xdr")
    val envelopeXdr: String,

    @SerialName("result_xdr")
    val resultXdr: String,

    @SerialName("result_meta_xdr")
    val resultMetaXdr: String? = null,

    @SerialName("fee_meta_xdr")
    val feeMetaXdr: String,

    @SerialName("signatures")
    val signatures: List<String>,

    @SerialName("preconditions")
    val preconditions: Preconditions? = null,

    @SerialName("fee_bump_transaction")
    val feeBumpTransaction: FeeBumpTransaction? = null,

    @SerialName("inner_transaction")
    val innerTransaction: InnerTransaction? = null,

    @SerialName("memo_type")
    val memoType: String,

    @SerialName("memo_bytes")
    val memoBytes: String? = null,

    @SerialName("memo")
    val memoValue: String? = null,

    @SerialName("_links")
    val links: Links
) : Response(), Pageable {

    /**
     * The id of the claimable balance the operation at [operationIndex] created, as a `B...`
     * strkey.
     *
     * A fee bump transaction carries no operations of its own, so the inner transaction's
     * operation results are read for it.
     *
     * @param operationIndex the position of the CreateClaimableBalance operation within the
     * transaction, 0 for the first
     * @return the created balance id, or null when the transaction did not succeed, when
     * [resultXdr] cannot be decoded, when no operation sits at [operationIndex],
     * or when the operation there is not a CreateClaimableBalance
     */
    @OptIn(ExperimentalEncodingApi::class)
    fun getCreatedClaimableBalanceId(operationIndex: Int = 0): String? {
        val result = try {
            TransactionResultXdr.decode(XdrReader(Base64.decode(resultXdr)))
        } catch (e: Throwable) {
            if (isFatal(e)) throw e
            return null
        }

        val operationResults = when (val outcome = result.result) {
            is TransactionResultResultXdr.Results -> {
                if (outcome.discriminant != TransactionResultCodeXdr.txSUCCESS) return null
                outcome.value
            }
            is TransactionResultResultXdr.InnerResultPair -> {
                if (outcome.discriminant != TransactionResultCodeXdr.txFEE_BUMP_INNER_SUCCESS) {
                    return null
                }
                when (val inner = outcome.value.result.result) {
                    is InnerTransactionResultResultXdr.Results -> {
                        if (inner.discriminant != TransactionResultCodeXdr.txSUCCESS) return null
                        inner.value
                    }
                    is InnerTransactionResultResultXdr.Void -> return null
                }
            }
            is TransactionResultResultXdr.Void -> return null
        }

        val operationResult = operationResults.getOrNull(operationIndex) ?: return null
        if (operationResult !is OperationResultXdr.Tr) return null
        val inner = operationResult.value
        if (inner !is OperationResultTrXdr.CreateClaimableBalanceResult) return null
        val created = inner.value
        if (created !is CreateClaimableBalanceResultXdr.BalanceID) return null
        return ClaimableBalanceId.fromXdr(created.value).toStrKey()
    }

    /**
     * Preconditions of a transaction per CAP-21.
     *
     * @see <a href="https://github.com/stellar/stellar-protocol/blob/master/core/cap-0021.md#specification">CAP-21</a>
     */
    @Serializable
    data class Preconditions(
        @SerialName("timebounds")
        val timeBounds: TimeBounds? = null,

        @SerialName("ledgerbounds")
        val ledgerBounds: LedgerBounds? = null,

        @SerialName("min_account_sequence")
        val minAccountSequence: Long? = null,

        @SerialName("min_account_sequence_age")
        val minAccountSequenceAge: Long? = null,

        @SerialName("min_account_sequence_ledger_gap")
        val minAccountSequenceLedgerGap: Long? = null,

        @SerialName("extra_signers")
        val extraSigners: List<String>? = null
    ) {
        /**
         * Time limits for inclusion of the transaction.
         *
         * @property minTime The lower Unix timestamp in seconds, "0" when there is no lower bound
         * @property maxTime The upper Unix timestamp in seconds, null when unbounded
         */
        @Serializable
        data class TimeBounds(
            @SerialName("min_time")
            val minTime: String,

            @SerialName("max_time")
            val maxTime: String? = null
        )

        /**
         * Ledger limits for inclusion of the transaction.
         *
         * @property minLedger The first ledger in which the transaction can be included
         * @property maxLedger The exclusive upper limit, or null when Horizon omits an unbounded maximum
         */
        @Serializable
        data class LedgerBounds(
            @SerialName("min_ledger")
            val minLedger: Long,

            @SerialName("max_ledger")
            val maxLedger: Long? = null
        )
    }

    /**
     * FeeBumpTransaction is only present in a TransactionResponse if the transaction
     * is a fee bump transaction or is wrapped by a fee bump transaction.
     */
    @Serializable
    data class FeeBumpTransaction(
        @SerialName("hash")
        val hash: String,

        @SerialName("signatures")
        val signatures: List<String>
    )

    /**
     * InnerTransaction is only present in a TransactionResponse if the transaction
     * is a fee bump transaction or is wrapped by a fee bump transaction.
     */
    @Serializable
    data class InnerTransaction(
        @SerialName("hash")
        val hash: String,

        @SerialName("signatures")
        val signatures: List<String>,

        @SerialName("max_fee")
        val maxFee: Long
    )

    /**
     * HAL links connected to the transaction.
     */
    @Serializable
    data class Links(
        @SerialName("self")
        val self: Link,

        @SerialName("account")
        val account: Link,

        @SerialName("ledger")
        val ledger: Link,

        @SerialName("operations")
        val operations: Link,

        @SerialName("effects")
        val effects: Link,

        @SerialName("precedes")
        val precedes: Link,

        @SerialName("succeeds")
        val succeeds: Link
    )
}
