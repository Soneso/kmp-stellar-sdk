package com.soneso.stellar.sdk.horizon.responses.effects

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Represents account_home_domain_updated effect response.
 *
 * This effect occurs when an account's home domain is updated.
 *
 * @property account The associated account address, which can be an empty string
 *
 * @see [Effect Documentation](https://developers.stellar.org/docs/data/horizon/api-reference/resources/effects)
 */
@Serializable
@SerialName("account_home_domain_updated")
data class AccountHomeDomainUpdatedEffectResponse(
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

    /**
     * The home domain of the account
     */
    @SerialName("home_domain")
    val homeDomain: String
) : EffectResponse()
