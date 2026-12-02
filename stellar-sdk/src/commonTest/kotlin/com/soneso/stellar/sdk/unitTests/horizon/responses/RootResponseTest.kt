package com.soneso.stellar.sdk.unitTests.horizon.responses

import com.soneso.stellar.sdk.horizon.responses.Link
import com.soneso.stellar.sdk.horizon.responses.RootResponse
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RootResponseTest {

    private val json = Json { ignoreUnknownKeys = true }

    private val rootJson = """
    {
        "horizon_version": "2.26.0",
        "core_version": "stellar-core 19.10.0 (236556c6768e6a4e1e7dd2a78d5f0e3b87a09f9e)",
        "ingest_latest_ledger": 7505182,
        "history_latest_ledger": 7505182,
        "history_latest_ledger_closed_at": "2021-01-01T00:00:00Z",
        "history_elder_ledger": 1,
        "core_latest_ledger": 7505183,
        "network_passphrase": "Test SDF Network ; September 2015",
        "current_protocol_version": 18,
        "supported_protocol_version": 18,
        "core_supported_protocol_version": 18,
        "_links": {
            "claimable_balances": {"href": "https://horizon-testnet.stellar.org/claimable_balances"},
            "liquidity_pools": {"href": "https://horizon-testnet.stellar.org/liquidity_pools"},
            "offer": {"href": "https://horizon-testnet.stellar.org/offers/{offer_id}"},
            "offers": {"href": "https://horizon-testnet.stellar.org/offers"},
            "operation": {"href": "https://horizon-testnet.stellar.org/operations/{id}"},
            "operations": {"href": "https://horizon-testnet.stellar.org/operations"},
            "order_book": {"href": "https://horizon-testnet.stellar.org/order_book"},
            "payments": {"href": "https://horizon-testnet.stellar.org/payments"},
            "strict_receive_paths": {"href": "https://horizon-testnet.stellar.org/paths/strict-receive"},
            "strict_send_paths": {"href": "https://horizon-testnet.stellar.org/paths/strict-send"},
            "trade_aggregations": {"href": "https://horizon-testnet.stellar.org/trade_aggregations"},
            "trades": {"href": "https://horizon-testnet.stellar.org/trades"},
            "transaction": {"href": "https://horizon-testnet.stellar.org/transactions/{hash}"},
            "account": {"href": "https://horizon.stellar.org/accounts/{account_id}", "templated": true},
            "accounts": {"href": "https://horizon.stellar.org/accounts{?signer,sponsor,asset,liquidity_pool,cursor,limit,order}", "templated": true},
            "account_transactions": {"href": "https://horizon.stellar.org/accounts/{account_id}/transactions{?cursor,limit,order}", "templated": true},
            "assets": {"href": "https://horizon.stellar.org/assets{?asset_code,asset_issuer,cursor,limit,order}", "templated": true},
            "effects": {"href": "https://horizon.stellar.org/effects{?cursor,limit,order}", "templated": true},
            "fee_stats": {"href": "https://horizon.stellar.org/fee_stats"},
            "friendbot": {"href": "https://friendbot.stellar.org/?addr={account}", "templated": true},
            "ledger": {"href": "https://horizon.stellar.org/ledgers/{sequence}", "templated": true},
            "ledgers": {"href": "https://horizon.stellar.org/ledgers{?cursor,limit,order}", "templated": true},
            "self": {"href": "https://horizon.stellar.org/"},
            "transactions": {"href": "https://horizon.stellar.org/transactions{?cursor,limit,order}", "templated": true}
        }
    }
    """.trimIndent()

    @Test
    fun testDeserialization() {
        val root = json.decodeFromString<RootResponse>(rootJson)
        assertEquals("2.26.0", root.horizonVersion)
        assertTrue(root.stellarCoreVersion.contains("19.10.0"))
        val requiredIngestLatestLedger: Long = root.ingestLatestLedger
        assertEquals(7505182L, requiredIngestLatestLedger)
        assertEquals(7505182L, root.historyLatestLedger)
        assertEquals("2021-01-01T00:00:00Z", root.historyLatestLedgerClosedAt)
        assertEquals(1L, root.historyElderLedger)
        assertEquals(7505183L, root.coreLatestLedger)
        assertEquals("Test SDF Network ; September 2015", root.networkPassphrase)
        assertEquals(18, root.currentProtocolVersion)
        assertEquals(18, root.supportedProtocolVersion)
        assertEquals(18, root.coreSupportedProtocolVersion)
    }

    @Test
    fun testLinks() {
        val root = json.decodeFromString<RootResponse>(rootJson)
        val requiredAccount: Link = root.links.account
        assertTrue(requiredAccount.templated == true)
        assertTrue(root.links.accounts.href.contains("accounts"))
        assertTrue(root.links.assets.href.contains("assets"))
        assertTrue(root.links.effects.href.contains("effects"))
        assertEquals("https://horizon.stellar.org/fee_stats", root.links.feeStats.href)
        assertTrue(root.links.friendbot?.href?.contains("friendbot") == true)
        assertTrue(root.links.ledger.href.contains("ledgers"))
        assertTrue(root.links.ledgers.href.contains("ledgers"))
        assertEquals("https://horizon.stellar.org/", root.links.self.href)
    }

    @Test
    fun testMinimalLinks() {
        val minimalJson = """
        {
            "ingest_latest_ledger": 0,
            "horizon_version": "1.0",
            "core_version": "core",
            "history_latest_ledger": 1,
            "history_latest_ledger_closed_at": "2021-01-01T00:00:00Z",
            "history_elder_ledger": 1,
            "core_latest_ledger": 1,
            "network_passphrase": "test",
            "current_protocol_version": 1,
            "supported_protocol_version": 1,
            "core_supported_protocol_version": 1,
            "_links": {
                "account": {"href": "https://horizon-testnet.stellar.org/accounts/{account_id}"},
                "accounts": {"href": "https://horizon-testnet.stellar.org/accounts"},
                "account_transactions": {"href": "https://horizon-testnet.stellar.org/accounts/{account_id}/transactions"},
                "claimable_balances": {"href": "https://horizon-testnet.stellar.org/claimable_balances"},
                "assets": {"href": "https://horizon-testnet.stellar.org/assets"},
                "effects": {"href": "https://horizon-testnet.stellar.org/effects"},
                "fee_stats": {"href": "https://horizon-testnet.stellar.org/fee_stats"},
                "ledger": {"href": "https://horizon-testnet.stellar.org/ledgers/{sequence}"},
                "ledgers": {"href": "https://horizon-testnet.stellar.org/ledgers"},
                "liquidity_pools": {"href": "https://horizon-testnet.stellar.org/liquidity_pools"},
                "offer": {"href": "https://horizon-testnet.stellar.org/offers/{offer_id}"},
                "offers": {"href": "https://horizon-testnet.stellar.org/offers"},
                "operation": {"href": "https://horizon-testnet.stellar.org/operations/{id}"},
                "operations": {"href": "https://horizon-testnet.stellar.org/operations"},
                "order_book": {"href": "https://horizon-testnet.stellar.org/order_book"},
                "payments": {"href": "https://horizon-testnet.stellar.org/payments"},
                "self": {"href": "https://horizon-testnet.stellar.org/"},
                "strict_receive_paths": {"href": "https://horizon-testnet.stellar.org/paths/strict-receive"},
                "strict_send_paths": {"href": "https://horizon-testnet.stellar.org/paths/strict-send"},
                "trade_aggregations": {"href": "https://horizon-testnet.stellar.org/trade_aggregations"},
                "trades": {"href": "https://horizon-testnet.stellar.org/trades"},
                "transaction": {"href": "https://horizon-testnet.stellar.org/transactions/{hash}"},
                "transactions": {"href": "https://horizon-testnet.stellar.org/transactions"}
            }
        }
        """.trimIndent()
        val root = json.decodeFromString<RootResponse>(minimalJson)
        assertEquals(0L, root.ingestLatestLedger)
        assertEquals(Link("https://horizon-testnet.stellar.org/accounts/{account_id}"), root.links.account)
        assertEquals(Link("https://horizon-testnet.stellar.org/accounts"), root.links.accounts)
        assertEquals(Link("https://horizon-testnet.stellar.org/claimable_balances"), root.links.claimableBalances)
        assertEquals(Link("https://horizon-testnet.stellar.org/liquidity_pools"), root.links.liquidityPools)
        assertEquals(Link("https://horizon-testnet.stellar.org/offers"), root.links.offers)
        assertEquals(Link("https://horizon-testnet.stellar.org/operations"), root.links.operations)
        assertEquals(Link("https://horizon-testnet.stellar.org/order_book"), root.links.orderBook)
        assertEquals(Link("https://horizon-testnet.stellar.org/payments"), root.links.payments)
        assertEquals(Link("https://horizon-testnet.stellar.org/paths/strict-receive"), root.links.strictReceivePaths)
        assertEquals(Link("https://horizon-testnet.stellar.org/paths/strict-send"), root.links.strictSendPaths)
        assertEquals(Link("https://horizon-testnet.stellar.org/trade_aggregations"), root.links.tradeAggregations)
        assertEquals(Link("https://horizon-testnet.stellar.org/trades"), root.links.trades)
        assertEquals(Link("https://horizon-testnet.stellar.org/transactions/{hash}"), root.links.transaction)
        assertEquals(Link("https://horizon-testnet.stellar.org/transactions"), root.links.transactions)
    }

    @Test
    fun testRootResponseLinksProperties() {
        val fullLinksJson = """
        {
            "horizon_version": "2.18.0",
            "core_version": "19.6.0",
            "ingest_latest_ledger": 42345678,
            "history_latest_ledger": 42345677,
            "history_latest_ledger_closed_at": "2023-01-01T12:00:00Z",
            "history_elder_ledger": 1,
            "core_latest_ledger": 42345678,
            "network_passphrase": "Public Global Stellar Network ; September 2015",
            "current_protocol_version": 19,
            "supported_protocol_version": 19,
            "core_supported_protocol_version": 19,
            "_links": {
                "account": {"href": "https://horizon.stellar.org/accounts/{account_id}"},
                "accounts": {"href": "https://horizon.stellar.org/accounts"},
                "account_transactions": {"href": "https://horizon.stellar.org/accounts/{account_id}/transactions"},
                "claimable_balances": {"href": "https://horizon.stellar.org/claimable_balances"},
                "assets": {"href": "https://horizon.stellar.org/assets"},
                "effects": {"href": "https://horizon.stellar.org/effects"},
                "fee_stats": {"href": "https://horizon.stellar.org/fee_stats"},
                "friendbot": {"href": "https://friendbot.stellar.org/"},
                "ledger": {"href": "https://horizon.stellar.org/ledgers/{sequence}"},
                "ledgers": {"href": "https://horizon.stellar.org/ledgers"},
                "liquidity_pools": {"href": "https://horizon.stellar.org/liquidity_pools"},
                "offer": {"href": "https://horizon.stellar.org/offers/{offer_id}"},
                "offers": {"href": "https://horizon.stellar.org/offers"},
                "operation": {"href": "https://horizon.stellar.org/operations/{id}"},
                "operations": {"href": "https://horizon.stellar.org/operations"},
                "order_book": {"href": "https://horizon.stellar.org/order_book"},
                "payments": {"href": "https://horizon.stellar.org/payments"},
                "self": {"href": "https://horizon.stellar.org/"},
                "strict_receive_paths": {"href": "https://horizon.stellar.org/paths/strict-receive"},
                "strict_send_paths": {"href": "https://horizon.stellar.org/paths/strict-send"},
                "trade_aggregations": {"href": "https://horizon.stellar.org/trade_aggregations"},
                "trades": {"href": "https://horizon.stellar.org/trades"},
                "transaction": {"href": "https://horizon.stellar.org/transactions/{hash}"},
                "transactions": {"href": "https://horizon.stellar.org/transactions"}
            }
        }
        """.trimIndent()

        val rootResponse = json.decodeFromString<RootResponse>(fullLinksJson)

        assertEquals("2.18.0", rootResponse.horizonVersion)
        assertEquals("19.6.0", rootResponse.stellarCoreVersion)
        assertEquals(42345678L, rootResponse.ingestLatestLedger)
        assertEquals(42345677L, rootResponse.historyLatestLedger)
        assertEquals("2023-01-01T12:00:00Z", rootResponse.historyLatestLedgerClosedAt)
        assertEquals(1L, rootResponse.historyElderLedger)
        assertEquals(42345678L, rootResponse.coreLatestLedger)
        assertEquals("Public Global Stellar Network ; September 2015", rootResponse.networkPassphrase)
        assertEquals(19, rootResponse.currentProtocolVersion)

        val links = rootResponse.links
        assertNotNull(links)
        assertEquals("https://horizon.stellar.org/accounts/{account_id}", links.account.href)
        assertEquals("https://horizon.stellar.org/accounts", links.accounts.href)
        assertEquals("https://horizon.stellar.org/accounts/{account_id}/transactions", links.accountTransactions.href)
        assertEquals("https://horizon.stellar.org/claimable_balances", links.claimableBalances.href)
        assertEquals("https://horizon.stellar.org/assets", links.assets.href)
        assertEquals("https://horizon.stellar.org/effects", links.effects.href)
        assertEquals("https://horizon.stellar.org/fee_stats", links.feeStats.href)
        assertEquals("https://friendbot.stellar.org/", links.friendbot?.href)
        assertEquals("https://horizon.stellar.org/ledgers/{sequence}", links.ledger.href)
        assertEquals("https://horizon.stellar.org/ledgers", links.ledgers.href)
        assertEquals("https://horizon.stellar.org/liquidity_pools", links.liquidityPools.href)
        assertEquals("https://horizon.stellar.org/offers/{offer_id}", links.offer.href)
        assertEquals("https://horizon.stellar.org/offers", links.offers.href)
        assertEquals("https://horizon.stellar.org/operations/{id}", links.operation.href)
        assertEquals("https://horizon.stellar.org/operations", links.operations.href)
        assertEquals("https://horizon.stellar.org/order_book", links.orderBook.href)
        assertEquals("https://horizon.stellar.org/payments", links.payments.href)
        assertEquals("https://horizon.stellar.org/", links.self.href)
        assertEquals("https://horizon.stellar.org/paths/strict-receive", links.strictReceivePaths.href)
        assertEquals("https://horizon.stellar.org/paths/strict-send", links.strictSendPaths.href)
        assertEquals("https://horizon.stellar.org/trade_aggregations", links.tradeAggregations.href)
        assertEquals("https://horizon.stellar.org/trades", links.trades.href)
        assertEquals("https://horizon.stellar.org/transactions/{hash}", links.transaction.href)
        assertEquals("https://horizon.stellar.org/transactions", links.transactions.href)
    }

    @Test
    fun testRootResponseWithoutFriendbot() {
        val emptyLinksJson = """
        {
            "ingest_latest_ledger": 0,
            "horizon_version": "1.0.0",
            "core_version": "18.0.0",
            "history_latest_ledger": 100,
            "history_latest_ledger_closed_at": "2022-01-01T00:00:00Z",
            "history_elder_ledger": 1,
            "core_latest_ledger": 100,
            "network_passphrase": "Test SDF Network ; September 2015",
            "current_protocol_version": 18,
            "supported_protocol_version": 18,
            "core_supported_protocol_version": 18,
            "_links": {
                "account": {"href": "https://horizon-testnet.stellar.org/accounts/{account_id}"},
                "accounts": {"href": "https://horizon-testnet.stellar.org/accounts"},
                "account_transactions": {"href": "https://horizon-testnet.stellar.org/accounts/{account_id}/transactions"},
                "claimable_balances": {"href": "https://horizon-testnet.stellar.org/claimable_balances"},
                "assets": {"href": "https://horizon-testnet.stellar.org/assets"},
                "effects": {"href": "https://horizon-testnet.stellar.org/effects"},
                "fee_stats": {"href": "https://horizon-testnet.stellar.org/fee_stats"},
                "ledger": {"href": "https://horizon-testnet.stellar.org/ledgers/{sequence}"},
                "ledgers": {"href": "https://horizon-testnet.stellar.org/ledgers"},
                "liquidity_pools": {"href": "https://horizon-testnet.stellar.org/liquidity_pools"},
                "offer": {"href": "https://horizon-testnet.stellar.org/offers/{offer_id}"},
                "offers": {"href": "https://horizon-testnet.stellar.org/offers"},
                "operation": {"href": "https://horizon-testnet.stellar.org/operations/{id}"},
                "operations": {"href": "https://horizon-testnet.stellar.org/operations"},
                "order_book": {"href": "https://horizon-testnet.stellar.org/order_book"},
                "payments": {"href": "https://horizon-testnet.stellar.org/payments"},
                "self": {"href": "https://horizon-testnet.stellar.org/"},
                "strict_receive_paths": {"href": "https://horizon-testnet.stellar.org/paths/strict-receive"},
                "strict_send_paths": {"href": "https://horizon-testnet.stellar.org/paths/strict-send"},
                "trade_aggregations": {"href": "https://horizon-testnet.stellar.org/trade_aggregations"},
                "trades": {"href": "https://horizon-testnet.stellar.org/trades"},
                "transaction": {"href": "https://horizon-testnet.stellar.org/transactions/{hash}"},
                "transactions": {"href": "https://horizon-testnet.stellar.org/transactions"}
            }
        }
        """.trimIndent()

        val rootResponse = json.decodeFromString<RootResponse>(emptyLinksJson)

        assertEquals(0L, rootResponse.ingestLatestLedger)

        val links = rootResponse.links
        assertNotNull(links)
        assertEquals(Link("https://horizon-testnet.stellar.org/accounts/{account_id}"), links.account)
        assertEquals(Link("https://horizon-testnet.stellar.org/accounts"), links.accounts)
        assertEquals(Link("https://horizon-testnet.stellar.org/accounts/{account_id}/transactions"), links.accountTransactions)
        assertEquals(Link("https://horizon-testnet.stellar.org/claimable_balances"), links.claimableBalances)
        assertEquals(Link("https://horizon-testnet.stellar.org/assets"), links.assets)
        assertEquals(Link("https://horizon-testnet.stellar.org/effects"), links.effects)
        assertEquals(Link("https://horizon-testnet.stellar.org/fee_stats"), links.feeStats)
        assertNull(links.friendbot)
        assertEquals(Link("https://horizon-testnet.stellar.org/ledgers/{sequence}"), links.ledger)
        assertEquals(Link("https://horizon-testnet.stellar.org/ledgers"), links.ledgers)
        assertEquals(Link("https://horizon-testnet.stellar.org/liquidity_pools"), links.liquidityPools)
        assertEquals(Link("https://horizon-testnet.stellar.org/offers/{offer_id}"), links.offer)
        assertEquals(Link("https://horizon-testnet.stellar.org/offers"), links.offers)
        assertEquals(Link("https://horizon-testnet.stellar.org/operations/{id}"), links.operation)
        assertEquals(Link("https://horizon-testnet.stellar.org/operations"), links.operations)
        assertEquals(Link("https://horizon-testnet.stellar.org/order_book"), links.orderBook)
        assertEquals(Link("https://horizon-testnet.stellar.org/payments"), links.payments)
        assertEquals(Link("https://horizon-testnet.stellar.org/"), links.self)
        assertEquals(Link("https://horizon-testnet.stellar.org/paths/strict-receive"), links.strictReceivePaths)
        assertEquals(Link("https://horizon-testnet.stellar.org/paths/strict-send"), links.strictSendPaths)
        assertEquals(Link("https://horizon-testnet.stellar.org/trade_aggregations"), links.tradeAggregations)
        assertEquals(Link("https://horizon-testnet.stellar.org/trades"), links.trades)
        assertEquals(Link("https://horizon-testnet.stellar.org/transactions/{hash}"), links.transaction)
        assertEquals(Link("https://horizon-testnet.stellar.org/transactions"), links.transactions)
    }

    @Test
    fun testDirectLinksConstruction() {
        val links = RootResponse.Links(
            account = Link("https://account.com"),
            accounts = Link("https://accounts.com"),
            accountTransactions = Link("https://account-tx.com"),
            claimableBalances = Link("https://claimable.com"),
            assets = Link("https://assets.com"),
            effects = Link("https://effects.com"),
            feeStats = Link("https://fees.com"),
            friendbot = Link("https://friendbot.com"),
            ledger = Link("https://ledger.com"),
            ledgers = Link("https://ledgers.com"),
            liquidityPools = Link("https://pools.com"),
            offer = Link("https://offer.com"),
            offers = Link("https://offers.com"),
            operation = Link("https://operation.com"),
            operations = Link("https://operations.com"),
            orderBook = Link("https://orderbook.com"),
            payments = Link("https://payments.com"),
            self = Link("https://self.com"),
            strictReceivePaths = Link("https://strict-receive.com"),
            strictSendPaths = Link("https://strict-send.com"),
            tradeAggregations = Link("https://aggregations.com"),
            trades = Link("https://trades.com"),
            transaction = Link("https://transaction.com"),
            transactions = Link("https://transactions.com")
        )

        assertEquals("https://account.com", links.account.href)
        assertEquals("https://accounts.com", links.accounts.href)
        assertEquals("https://account-tx.com", links.accountTransactions.href)
        assertEquals("https://claimable.com", links.claimableBalances.href)
        assertEquals("https://assets.com", links.assets.href)
        assertEquals("https://effects.com", links.effects.href)
        assertEquals("https://fees.com", links.feeStats.href)
        assertEquals("https://friendbot.com", links.friendbot?.href)
        assertEquals("https://ledger.com", links.ledger.href)
        assertEquals("https://ledgers.com", links.ledgers.href)
        assertEquals("https://pools.com", links.liquidityPools.href)
        assertEquals("https://offer.com", links.offer.href)
        assertEquals("https://offers.com", links.offers.href)
        assertEquals("https://operation.com", links.operation.href)
        assertEquals("https://operations.com", links.operations.href)
        assertEquals("https://orderbook.com", links.orderBook.href)
        assertEquals("https://payments.com", links.payments.href)
        assertEquals("https://self.com", links.self.href)
        assertEquals("https://strict-receive.com", links.strictReceivePaths.href)
        assertEquals("https://strict-send.com", links.strictSendPaths.href)
        assertEquals("https://aggregations.com", links.tradeAggregations.href)
        assertEquals("https://trades.com", links.trades.href)
        assertEquals("https://transaction.com", links.transaction.href)
        assertEquals("https://transactions.com", links.transactions.href)
    }

    @Test
    fun testLinksConstructionWithoutFriendbot() {
        val linksWithoutFriendbot = RootResponse.Links(
            self = Link("https://horizon.stellar.org/"),
            accounts = Link("https://horizon.stellar.org/accounts"),
            transactions = Link("https://horizon.stellar.org/transactions"),
            account = Link("https://horizon-testnet.stellar.org/accounts/{account_id}"),
            accountTransactions = Link("https://horizon-testnet.stellar.org/accounts/{account_id}/transactions"),
            claimableBalances = Link("https://horizon-testnet.stellar.org/claimable_balances"),
            assets = Link("https://horizon-testnet.stellar.org/assets"),
            effects = Link("https://horizon-testnet.stellar.org/effects"),
            feeStats = Link("https://horizon-testnet.stellar.org/fee_stats"),
            ledger = Link("https://horizon-testnet.stellar.org/ledgers/{sequence}"),
            ledgers = Link("https://horizon-testnet.stellar.org/ledgers"),
            liquidityPools = Link("https://horizon-testnet.stellar.org/liquidity_pools"),
            offer = Link("https://horizon-testnet.stellar.org/offers/{offer_id}"),
            offers = Link("https://horizon-testnet.stellar.org/offers"),
            operation = Link("https://horizon-testnet.stellar.org/operations/{id}"),
            operations = Link("https://horizon-testnet.stellar.org/operations"),
            orderBook = Link("https://horizon-testnet.stellar.org/order_book"),
            payments = Link("https://horizon-testnet.stellar.org/payments"),
            strictReceivePaths = Link("https://horizon-testnet.stellar.org/paths/strict-receive"),
            strictSendPaths = Link("https://horizon-testnet.stellar.org/paths/strict-send"),
            tradeAggregations = Link("https://horizon-testnet.stellar.org/trade_aggregations"),
            trades = Link("https://horizon-testnet.stellar.org/trades"),
            transaction = Link("https://horizon-testnet.stellar.org/transactions/{hash}")
        )

        assertEquals("https://horizon.stellar.org/", linksWithoutFriendbot.self.href)
        assertEquals("https://horizon.stellar.org/accounts", linksWithoutFriendbot.accounts.href)
        assertEquals("https://horizon.stellar.org/transactions", linksWithoutFriendbot.transactions.href)
        
        assertEquals(Link("https://horizon-testnet.stellar.org/accounts/{account_id}"), linksWithoutFriendbot.account)
        assertEquals(Link("https://horizon-testnet.stellar.org/accounts/{account_id}/transactions"), linksWithoutFriendbot.accountTransactions)
        assertEquals(Link("https://horizon-testnet.stellar.org/claimable_balances"), linksWithoutFriendbot.claimableBalances)
        assertEquals(Link("https://horizon-testnet.stellar.org/assets"), linksWithoutFriendbot.assets)
        assertEquals(Link("https://horizon-testnet.stellar.org/effects"), linksWithoutFriendbot.effects)
        assertEquals(Link("https://horizon-testnet.stellar.org/fee_stats"), linksWithoutFriendbot.feeStats)
        assertNull(linksWithoutFriendbot.friendbot)
        assertEquals(Link("https://horizon-testnet.stellar.org/ledgers/{sequence}"), linksWithoutFriendbot.ledger)
        assertEquals(Link("https://horizon-testnet.stellar.org/ledgers"), linksWithoutFriendbot.ledgers)
        assertEquals(Link("https://horizon-testnet.stellar.org/liquidity_pools"), linksWithoutFriendbot.liquidityPools)
        assertEquals(Link("https://horizon-testnet.stellar.org/offers/{offer_id}"), linksWithoutFriendbot.offer)
        assertEquals(Link("https://horizon-testnet.stellar.org/offers"), linksWithoutFriendbot.offers)
        assertEquals(Link("https://horizon-testnet.stellar.org/operations/{id}"), linksWithoutFriendbot.operation)
        assertEquals(Link("https://horizon-testnet.stellar.org/operations"), linksWithoutFriendbot.operations)
        assertEquals(Link("https://horizon-testnet.stellar.org/order_book"), linksWithoutFriendbot.orderBook)
        assertEquals(Link("https://horizon-testnet.stellar.org/payments"), linksWithoutFriendbot.payments)
        assertEquals(Link("https://horizon-testnet.stellar.org/paths/strict-receive"), linksWithoutFriendbot.strictReceivePaths)
        assertEquals(Link("https://horizon-testnet.stellar.org/paths/strict-send"), linksWithoutFriendbot.strictSendPaths)
        assertEquals(Link("https://horizon-testnet.stellar.org/trade_aggregations"), linksWithoutFriendbot.tradeAggregations)
        assertEquals(Link("https://horizon-testnet.stellar.org/trades"), linksWithoutFriendbot.trades)
        assertEquals(Link("https://horizon-testnet.stellar.org/transactions/{hash}"), linksWithoutFriendbot.transaction)
    }

    @Test
    fun testTestnetRootResponse() {
        val testnetRootJson = """
        {
            "horizon_version": "2.17.1",
            "core_version": "19.5.1",
            "ingest_latest_ledger": 1500000,
            "history_latest_ledger": 1499999,
            "history_latest_ledger_closed_at": "2023-06-01T15:30:45Z",
            "history_elder_ledger": 1,
            "core_latest_ledger": 1500000,
            "network_passphrase": "Test SDF Network ; September 2015",
            "current_protocol_version": 19,
            "supported_protocol_version": 19,
            "core_supported_protocol_version": 19,
            "_links": {
                "account": {"href": "https://horizon-testnet.stellar.org/accounts/{account_id}"},
                "account_transactions": {"href": "https://horizon-testnet.stellar.org/accounts/{account_id}/transactions"},
                "claimable_balances": {"href": "https://horizon-testnet.stellar.org/claimable_balances"},
                "assets": {"href": "https://horizon-testnet.stellar.org/assets"},
                "effects": {"href": "https://horizon-testnet.stellar.org/effects"},
                "fee_stats": {"href": "https://horizon-testnet.stellar.org/fee_stats"},
                "ledger": {"href": "https://horizon-testnet.stellar.org/ledgers/{sequence}"},
                "ledgers": {"href": "https://horizon-testnet.stellar.org/ledgers"},
                "liquidity_pools": {"href": "https://horizon-testnet.stellar.org/liquidity_pools"},
                "offer": {"href": "https://horizon-testnet.stellar.org/offers/{offer_id}"},
                "offers": {"href": "https://horizon-testnet.stellar.org/offers"},
                "operation": {"href": "https://horizon-testnet.stellar.org/operations/{id}"},
                "operations": {"href": "https://horizon-testnet.stellar.org/operations"},
                "order_book": {"href": "https://horizon-testnet.stellar.org/order_book"},
                "payments": {"href": "https://horizon-testnet.stellar.org/payments"},
                "strict_receive_paths": {"href": "https://horizon-testnet.stellar.org/paths/strict-receive"},
                "strict_send_paths": {"href": "https://horizon-testnet.stellar.org/paths/strict-send"},
                "trade_aggregations": {"href": "https://horizon-testnet.stellar.org/trade_aggregations"},
                "trades": {"href": "https://horizon-testnet.stellar.org/trades"},
                "transaction": {"href": "https://horizon-testnet.stellar.org/transactions/{hash}"},
                "self": {"href": "https://horizon-testnet.stellar.org/"},
                "friendbot": {"href": "https://friendbot.stellar.org/"},
                "accounts": {"href": "https://horizon-testnet.stellar.org/accounts"},
                "transactions": {"href": "https://horizon-testnet.stellar.org/transactions"}
            }
        }
        """.trimIndent()

        val rootResponse = json.decodeFromString<RootResponse>(testnetRootJson)

        assertEquals("Test SDF Network ; September 2015", rootResponse.networkPassphrase)
        assertEquals("2.17.1", rootResponse.horizonVersion)
        assertEquals(1500000L, rootResponse.ingestLatestLedger)
        assertEquals(1499999L, rootResponse.historyLatestLedger)

        val links = rootResponse.links
        assertEquals("https://horizon-testnet.stellar.org/", links.self.href)
        assertEquals("https://friendbot.stellar.org/", links.friendbot?.href)
        assertEquals("https://horizon-testnet.stellar.org/accounts", links.accounts.href)
        assertEquals("https://horizon-testnet.stellar.org/transactions", links.transactions.href)

        assertEquals(Link("https://horizon-testnet.stellar.org/accounts/{account_id}"), links.account)
        assertEquals(Link("https://horizon-testnet.stellar.org/assets"), links.assets)
        assertEquals(Link("https://horizon-testnet.stellar.org/effects"), links.effects)
        assertEquals(Link("https://horizon-testnet.stellar.org/ledgers"), links.ledgers)
    }

    private fun directLinks() = RootResponse.Links(
        self = Link("https://horizon.stellar.org/"),
        accounts = Link("https://horizon.stellar.org/accounts"),
        friendbot = Link("https://friendbot.stellar.org/{?addr}", true),
        transactions = Link("https://horizon.stellar.org/transactions"),
        account = Link("https://horizon-testnet.stellar.org/accounts/{account_id}"),
        accountTransactions = Link("https://horizon-testnet.stellar.org/accounts/{account_id}/transactions"),
        claimableBalances = Link("https://horizon-testnet.stellar.org/claimable_balances"),
        assets = Link("https://horizon-testnet.stellar.org/assets"),
        effects = Link("https://horizon-testnet.stellar.org/effects"),
        feeStats = Link("https://horizon-testnet.stellar.org/fee_stats"),
        ledger = Link("https://horizon-testnet.stellar.org/ledgers/{sequence}"),
        ledgers = Link("https://horizon-testnet.stellar.org/ledgers"),
        liquidityPools = Link("https://horizon-testnet.stellar.org/liquidity_pools"),
        offer = Link("https://horizon-testnet.stellar.org/offers/{offer_id}"),
        offers = Link("https://horizon-testnet.stellar.org/offers"),
        operation = Link("https://horizon-testnet.stellar.org/operations/{id}"),
        operations = Link("https://horizon-testnet.stellar.org/operations"),
        orderBook = Link("https://horizon-testnet.stellar.org/order_book"),
        payments = Link("https://horizon-testnet.stellar.org/payments"),
        strictReceivePaths = Link("https://horizon-testnet.stellar.org/paths/strict-receive"),
        strictSendPaths = Link("https://horizon-testnet.stellar.org/paths/strict-send"),
        tradeAggregations = Link("https://horizon-testnet.stellar.org/trade_aggregations"),
        trades = Link("https://horizon-testnet.stellar.org/trades"),
        transaction = Link("https://horizon-testnet.stellar.org/transactions/{hash}")
    )

    private fun directRoot() = RootResponse(
        horizonVersion = "2.31.0",
        stellarCoreVersion = "21.3.1",
        ingestLatestLedger = 51500L,
        historyLatestLedger = 51499L,
        historyLatestLedgerClosedAt = "2024-07-08T09:10:11Z",
        historyElderLedger = 2L,
        coreLatestLedger = 51501L,
        networkPassphrase = "Public Global Stellar Network ; September 2015",
        currentProtocolVersion = 21,
        supportedProtocolVersion = 21,
        coreSupportedProtocolVersion = 22,
        links = directLinks()
    )

    @Test
    fun testConstructionAndSerializationRoundTrip() {
        val root = directRoot()

        val encoded = json.encodeToString(RootResponse.serializer(), root)
        val encodedObject = json.parseToJsonElement(encoded).jsonObject

        assertEquals(
            setOf(
                "horizon_version", "core_version", "ingest_latest_ledger", "history_latest_ledger",
                "history_latest_ledger_closed_at", "history_elder_ledger", "core_latest_ledger",
                "network_passphrase", "current_protocol_version", "supported_protocol_version",
                "core_supported_protocol_version", "_links"
            ),
            encodedObject.keys
        )
        assertEquals("2.31.0", encodedObject["horizon_version"]!!.jsonPrimitive.content)
        assertEquals("21.3.1", encodedObject["core_version"]!!.jsonPrimitive.content)
        assertEquals("51500", encodedObject["ingest_latest_ledger"]!!.jsonPrimitive.content)
        assertEquals("51499", encodedObject["history_latest_ledger"]!!.jsonPrimitive.content)
        assertEquals("51501", encodedObject["core_latest_ledger"]!!.jsonPrimitive.content)
        assertEquals("21", encodedObject["supported_protocol_version"]!!.jsonPrimitive.content)
        assertEquals("22", encodedObject["core_supported_protocol_version"]!!.jsonPrimitive.content)

        val decoded = json.decodeFromString(RootResponse.serializer(), encoded)
        assertEquals(root, decoded)
        assertEquals("Public Global Stellar Network ; September 2015", decoded.networkPassphrase)
        assertEquals(2L, decoded.historyElderLedger)
        assertEquals(21, decoded.currentProtocolVersion)
        assertEquals("https://friendbot.stellar.org/{?addr}", decoded.links.friendbot?.href)
        assertEquals(true, decoded.links.friendbot?.templated)
        assertEquals(Link("https://horizon-testnet.stellar.org/assets"), decoded.links.assets)
    }

    @Test
    fun testMinimalConstructionAppliesDefaults() {
        val root = RootResponse(
            horizonVersion = "2.31.0",
            stellarCoreVersion = "21.3.1",
            historyLatestLedger = 51499L,
            historyLatestLedgerClosedAt = "2024-07-08T09:10:11Z",
            historyElderLedger = 2L,
            coreLatestLedger = 51501L,
            networkPassphrase = "Test SDF Network ; September 2015",
            currentProtocolVersion = 21,
            supportedProtocolVersion = 21,
            coreSupportedProtocolVersion = 22,
            links = directLinks().copy(
                self = Link("https://horizon-testnet.stellar.org/"),
                accounts = Link("https://horizon-testnet.stellar.org/accounts"),
                transactions = Link("https://horizon-testnet.stellar.org/transactions"),
                friendbot = null
            ),
            ingestLatestLedger = 0L
        )

        assertEquals(0L, root.ingestLatestLedger)
        assertEquals(Link("https://horizon-testnet.stellar.org/"), root.links.self)
        assertEquals(Link("https://horizon-testnet.stellar.org/accounts"), root.links.accounts)
        assertNull(root.links.friendbot)

        val encoded = json.encodeToString(RootResponse.serializer(), root)
        val encodedObject = json.parseToJsonElement(encoded).jsonObject
        assertEquals(
            setOf(
                "horizon_version", "core_version", "history_latest_ledger",
                "history_latest_ledger_closed_at", "history_elder_ledger", "core_latest_ledger",
                "network_passphrase", "current_protocol_version", "supported_protocol_version",
                "core_supported_protocol_version", "_links", "ingest_latest_ledger"),
            encodedObject.keys
        )
        assertEquals(23, encodedObject["_links"]!!.jsonObject.size)
        assertEquals(root, json.decodeFromString(RootResponse.serializer(), encoded))
    }

    @Test
    fun testInstancesWithDifferentFieldsAreNotEqual() {
        val root = directRoot()
        assertNotEquals(root, root.copy(ingestLatestLedger = 0L))
        assertNotEquals(root, root.copy(coreSupportedProtocolVersion = 23))
        assertNotEquals(root, root.copy(links = directLinks().copy(friendbot = null)))
        assertEquals(root, directRoot())
        assertEquals(root.hashCode(), directRoot().hashCode())
    }

    @Test
    fun testRequiredFields() {
        val requiredFields = json.parseToJsonElement(rootJson).jsonObject
        for (payload in listOf(requiredFields - "ingest_latest_ledger", requiredFields + ("ingest_latest_ledger" to JsonNull))) {
            assertFailsWith<SerializationException>("ingest_latest_ledger") {
                json.decodeFromString<RootResponse>(JsonObject(payload).toString())
            }
        }
    }

    @Test
    fun testRequiredLinks() {
        val requiredFields = json.parseToJsonElement(rootJson).jsonObject["_links"]!!.jsonObject
        for (field in listOf("account", "accounts", "account_transactions", "claimable_balances", "assets", "effects", "fee_stats", "ledger", "ledgers", "liquidity_pools", "offer", "offers", "operation", "operations", "order_book", "payments", "self", "strict_receive_paths", "strict_send_paths", "trade_aggregations", "trades", "transaction", "transactions")) {
            for (payload in listOf(requiredFields - field, requiredFields + (field to JsonNull))) {
                assertFailsWith<SerializationException>(field) {
                    json.decodeFromString<RootResponse.Links>(JsonObject(payload).toString())
                }
            }
        }
    }
}
