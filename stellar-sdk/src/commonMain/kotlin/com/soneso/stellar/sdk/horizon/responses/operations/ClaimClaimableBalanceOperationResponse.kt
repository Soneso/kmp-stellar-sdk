package com.soneso.stellar.sdk.horizon.responses.operations

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import com.soneso.stellar.sdk.horizon.responses.TransactionResponse

/**
 * Represents ClaimClaimableBalance operation response.
 *
 * @property sponsor The sponsoring account ID, sent when Horizon identifies sponsorship created by this operation
 *
 * @see <a href="https://developers.stellar.org/docs/data/horizon/api-reference/resources/operations/object/claim-claimable-balance">Operation documentation</a>
 */
@Serializable
@SerialName("claim_claimable_balance")
data class ClaimClaimableBalanceOperationResponse(
    @SerialName("id")
    override val id: String,

    @SerialName("source_account")
    override val sourceAccount: String,

    @SerialName("source_account_muxed")
    override val sourceAccountMuxed: String? = null,

    @SerialName("source_account_muxed_id")
    override val sourceAccountMuxedId: String? = null,

    @SerialName("paging_token")
    override val pagingToken: String,

    @SerialName("created_at")
    override val createdAt: String,

    @SerialName("transaction_hash")
    override val transactionHash: String,

    @SerialName("transaction_successful")
    override val transactionSuccessful: Boolean,

    @SerialName("type")
    override val type: String,

    @SerialName("_links")
    override val links: Links,

    @SerialName("transaction")
    override val transaction: TransactionResponse? = null,

    @SerialName("balance_id")
    val balanceId: String,

    @SerialName("claimant")
    val claimant: String,

    @SerialName("claimant_muxed")
    val claimantMuxed: String? = null,

    @SerialName("claimant_muxed_id")
    val claimantMuxedId: String? = null,

    @SerialName("sponsor")
    override val sponsor: String? = null
) : OperationResponse()
