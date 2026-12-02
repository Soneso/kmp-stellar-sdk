package com.soneso.stellar.sdk.horizon.responses.operations

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import com.soneso.stellar.sdk.horizon.responses.Link
import com.soneso.stellar.sdk.horizon.responses.Pageable
import com.soneso.stellar.sdk.horizon.responses.Response
import com.soneso.stellar.sdk.horizon.responses.TransactionResponse

/**
 * Base class for all operation responses from the Horizon API.
 * Polymorphic deserialization is handled via a custom JsonContentPolymorphicSerializer that
 * preserves the "type" field as both a discriminator and a property.
 *
 * @property sponsor The sponsoring account ID, sent when Horizon identifies sponsorship created by the operation
 *
 * @see <a href="https://developers.stellar.org/api/resources/operations/">Operation documentation</a>
 * @see OperationResponseSerializer
 */
@Serializable(with = OperationResponseSerializer::class)
sealed class OperationResponse : Response(), Pageable {
    abstract val id: String
    abstract val sourceAccount: String
    abstract val sourceAccountMuxed: String?
    abstract val sourceAccountMuxedId: String?
    abstract override val pagingToken: String
    abstract val createdAt: String
    abstract val transactionHash: String
    abstract val transactionSuccessful: Boolean
    abstract val type: String
    abstract val links: Links
    abstract val transaction: TransactionResponse?

    abstract val sponsor: String?

    /**
     * HAL links connected to the operation.
     */
    @Serializable
    data class Links(
        @SerialName("effects")
        val effects: Link,

        @SerialName("precedes")
        val precedes: Link,

        @SerialName("self")
        val self: Link,

        @SerialName("succeeds")
        val succeeds: Link,

        @SerialName("transaction")
        val transaction: Link
    )
}
