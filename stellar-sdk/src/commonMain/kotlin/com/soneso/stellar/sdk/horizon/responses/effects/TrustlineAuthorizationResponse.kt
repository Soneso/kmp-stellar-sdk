package com.soneso.stellar.sdk.horizon.responses.effects

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Abstract base class for trustline authorization effect responses.
 *
 * This class provides common properties for trustline_authorized,
 * trustline_deauthorized, and trustline_authorized_to_maintain_liabilities effects.
 *
 * @property assetCode The code of the credit asset whose trustline authorization changes
 *
 * @see [Effect Documentation](https://developers.stellar.org/docs/data/horizon/api-reference/resources/effects)
 */
@Serializable
abstract class TrustlineAuthorizationResponse : EffectResponse() {
    /**
     * The trustor account
     */
    @SerialName("trustor")
    abstract val trustor: String

    /**
     * The credit asset type (credit_alphanum4 or credit_alphanum12)
     */
    @SerialName("asset_type")
    abstract val assetType: String

    @SerialName("asset_code")
    abstract val assetCode: String
}
