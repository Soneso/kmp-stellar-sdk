package com.soneso.stellar.sdk.horizon.responses

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Represents an amount of an asset.
 *
 * @property asset The canonical asset, or null when Horizon cannot determine it for a failed operation
 * @property amount The amount of the asset as a string (to preserve precision)
 */
@Serializable
data class AssetAmount(
    @SerialName("asset")
    val asset: String? = null,

    @SerialName("amount")
    val amount: String
)
