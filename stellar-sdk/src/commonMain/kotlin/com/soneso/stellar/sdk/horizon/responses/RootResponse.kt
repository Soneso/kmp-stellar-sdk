package com.soneso.stellar.sdk.horizon.responses

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Represents root endpoint response.
 * This endpoint provides information about the Horizon server and the Stellar network it's connected to.
 *
 * @property horizonVersion The version of Horizon server
 * @property stellarCoreVersion The version of Stellar Core this Horizon instance is connected to
 * @property ingestLatestLedger The latest ledger ingested by Horizon
 * @property historyLatestLedger The latest ledger stored in Horizon's history database
 * @property historyLatestLedgerClosedAt The timestamp when the history latest ledger was closed
 * @property historyElderLedger The oldest ledger stored in Horizon's history database
 * @property coreLatestLedger The latest ledger known by the connected Stellar Core
 * @property networkPassphrase The network passphrase for the network this Horizon instance is connected to
 * @property currentProtocolVersion The protocol version that the network currently supports
 * @property supportedProtocolVersion The protocol version supported by this Horizon instance
 * @property coreSupportedProtocolVersion The protocol version supported by the connected Stellar Core
 * @property links HAL links to other endpoints
 *
 * @see com.soneso.stellar.sdk.horizon.HorizonServer.root
 */
@Serializable
data class RootResponse(
    @SerialName("horizon_version")
    val horizonVersion: String,

    @SerialName("core_version")
    val stellarCoreVersion: String,

    @SerialName("ingest_latest_ledger")
    val ingestLatestLedger: Long,

    @SerialName("history_latest_ledger")
    val historyLatestLedger: Long,

    @SerialName("history_latest_ledger_closed_at")
    val historyLatestLedgerClosedAt: String,

    @SerialName("history_elder_ledger")
    val historyElderLedger: Long,

    @SerialName("core_latest_ledger")
    val coreLatestLedger: Long,

    @SerialName("network_passphrase")
    val networkPassphrase: String,

    @SerialName("current_protocol_version")
    val currentProtocolVersion: Int,

    @SerialName("supported_protocol_version")
    val supportedProtocolVersion: Int,

    @SerialName("core_supported_protocol_version")
    val coreSupportedProtocolVersion: Int,

    @SerialName("_links")
    val links: Links
) : Response() {

    /**
     * Links to related endpoints.
     *
     * @property account Link to account
     * @property accounts Link to accounts
     * @property accountTransactions Link to account transactions
     * @property claimableBalances Link to claimable balances
     * @property assets Link to assets
     * @property effects Link to effects
     * @property feeStats Link to fee stats
     * @property friendbot Link to friendbot, absent unless the Horizon instance configures a friendbot
     * @property ledger Link to ledger
     * @property ledgers Link to ledgers
     * @property liquidityPools Link to liquidity pools
     * @property offer Link to offer
     * @property offers Link to offers
     * @property operation Link to operation
     * @property operations Link to operations
     * @property orderBook Link to order book
     * @property payments Link to payments
     * @property self Link to self
     * @property strictReceivePaths Link to strict receive paths
     * @property strictSendPaths Link to strict send paths
     * @property tradeAggregations Link to trade aggregations
     * @property trades Link to trades
     * @property transaction Link to transaction
     * @property transactions Link to transactions
     */
    @Serializable
    data class Links(
        @SerialName("account")
        val account: Link,

        @SerialName("accounts")
        val accounts: Link,

        @SerialName("account_transactions")
        val accountTransactions: Link,

        @SerialName("claimable_balances")
        val claimableBalances: Link,

        @SerialName("assets")
        val assets: Link,

        @SerialName("effects")
        val effects: Link,

        @SerialName("fee_stats")
        val feeStats: Link,

        @SerialName("friendbot")
        val friendbot: Link? = null,

        @SerialName("ledger")
        val ledger: Link,

        @SerialName("ledgers")
        val ledgers: Link,

        @SerialName("liquidity_pools")
        val liquidityPools: Link,

        @SerialName("offer")
        val offer: Link,

        @SerialName("offers")
        val offers: Link,

        @SerialName("operation")
        val operation: Link,

        @SerialName("operations")
        val operations: Link,

        @SerialName("order_book")
        val orderBook: Link,

        @SerialName("payments")
        val payments: Link,

        @SerialName("self")
        val self: Link,

        @SerialName("strict_receive_paths")
        val strictReceivePaths: Link,

        @SerialName("strict_send_paths")
        val strictSendPaths: Link,

        @SerialName("trade_aggregations")
        val tradeAggregations: Link,

        @SerialName("trades")
        val trades: Link,

        @SerialName("transaction")
        val transaction: Link,

        @SerialName("transactions")
        val transactions: Link
    )
}
