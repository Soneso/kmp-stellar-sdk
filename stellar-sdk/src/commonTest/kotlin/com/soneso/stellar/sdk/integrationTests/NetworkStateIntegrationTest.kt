package com.soneso.stellar.sdk.integrationTests

import com.soneso.stellar.sdk.AbstractTransaction
import com.soneso.stellar.sdk.Operation
import com.soneso.stellar.sdk.horizon.requests.RequestBuilder
import com.soneso.stellar.sdk.horizon.responses.HealthResponse
import com.soneso.stellar.sdk.horizon.responses.LedgerResponse
import com.soneso.stellar.sdk.xdr.LedgerHeaderXdr
import com.soneso.stellar.sdk.xdr.XdrReader
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class NetworkStateIntegrationTest {

    @Test
    fun testHealth() = horizonTest(1.minutes) { server ->
        val health = server.health().execute()

        assertEquals(HealthResponse(databaseConnected = true, coreUp = true, coreSynced = true), health)
        assertTrue(health.isHealthy)
    }

    @Test
    fun testRoot() = horizonTest(1.minutes) { server ->
        val root = server.root().execute()
        val newestLedger = server.ledgers().order(RequestBuilder.Order.DESC).limit(1).execute().records.single()

        assertEquals("Test SDF Network ; September 2015", root.networkPassphrase)
        assertEquals(newestLedger.protocolVersion, root.currentProtocolVersion)
        assertTrue(root.supportedProtocolVersion >= root.currentProtocolVersion)
        assertTrue(root.coreSupportedProtocolVersion >= root.currentProtocolVersion)
        assertTrue(root.historyElderLedger > 0)
        assertTrue(root.historyLatestLedger > root.historyElderLedger)
        assertTrue(root.ingestLatestLedger >= root.historyLatestLedger)
        // Horizon asks Core on its own schedule, so the latest ledger of Core can be on either side of the
        // latest one of the history.
        assertTrue(root.coreLatestLedger > root.historyElderLedger)
    }

    @Test
    fun testFeeStats() = horizonTest(1.minutes) { server ->
        val stats = server.feeStats().execute()

        assertTrue(stats.lastLedger > 0)
        assertTrue(stats.lastLedgerBaseFee >= AbstractTransaction.MIN_BASE_FEE)
        assertTrue(stats.ledgerCapacityUsage.toDouble() >= 0)
        for (distribution in listOf(stats.feeCharged, stats.maxFee)) {
            val fees = with(distribution) { listOf(min, p10, p20, p30, p40, p50, p60, p70, p80, p90, p95, p99, max) }
            assertTrue(fees.first() >= AbstractTransaction.MIN_BASE_FEE, "$distribution")
            assertEquals(fees.sorted(), fees)
            assertContains(distribution.min..distribution.max, distribution.mode)
        }
    }

    @Test
    fun testLedgerChain() = horizonTest(1.minutes) { server ->
        val limit = 10
        val firstPage = server.ledgers().order(RequestBuilder.Order.DESC).limit(limit).execute()
        val secondPage = assertNotNull(firstPage.getNextPage<LedgerResponse>(server.httpClient))
        assertEquals(limit, firstPage.records.size)
        assertEquals(limit, secondPage.records.size)
        val ledgers = firstPage.records + secondPage.records
        ledgers.zipWithNext { newer, older ->
            assertEquals(newer.sequence - 1, older.sequence)
            assertEquals(newer.prevHash, older.hash)
        }

        val listed = ledgers.last()
        val ledger = server.ledgers().ledger(listed.sequence)
        assertEquals(listed, ledger)

        val header = LedgerHeaderXdr.decode(XdrReader(Base64.decode(ledger.headerXdr)))
        assertEquals(ledger.sequence, header.ledgerSeq.value.toLong())
        assertEquals(Operation.toXdrAmount(ledger.totalCoins), header.totalCoins.value)
        assertEquals(Operation.toXdrAmount(ledger.feePool), header.feePool.value)
        assertEquals(ledger.baseFeeInStroops, header.baseFee.value.toString())
        assertEquals(ledger.baseReserveInStroops, header.baseReserve.value.toString())
        assertEquals(ledger.protocolVersion, header.ledgerVersion.value.toInt())
    }
}
