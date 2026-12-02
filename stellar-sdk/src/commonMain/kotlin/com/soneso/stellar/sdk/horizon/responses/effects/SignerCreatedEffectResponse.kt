package com.soneso.stellar.sdk.horizon.responses.effects

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Represents signer_created effect response.
 *
 * This effect occurs when a new signer is added to an account.
 *
 * @property account The associated account address, which can be an empty string
 *
 * @see [Effect Documentation](https://developers.stellar.org/docs/data/horizon/api-reference/resources/effects)
 */
@Serializable
@SerialName("signer_created")
data class SignerCreatedEffectResponse(
    override val id: String,
    override val account: String,
    @SerialName("account_muxed")
    override val accountMuxed: String? = null,
    @SerialName("account_muxed_id")
    override val accountMuxedId: String? = null,
    override val type: String,
    @SerialName("created_at")
    override val createdAt: String,
    @SerialName("paging_token")
    override val pagingToken: String,
    @SerialName("_links")
    override val links: EffectLinks,

    @SerialName("weight")
    override val weight: Int,

    @SerialName("public_key")
    override val publicKey: String
) : SignerEffectResponse()
