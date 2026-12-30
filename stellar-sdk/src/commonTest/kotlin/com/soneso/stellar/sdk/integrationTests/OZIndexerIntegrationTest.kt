package com.soneso.stellar.sdk.integrationTests

import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.StrKey
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.secureRandomBytes
import com.soneso.stellar.sdk.smartaccount.core.IndexerException
import com.soneso.stellar.sdk.smartaccount.oz.OZIndexerClient
import kotlinx.coroutines.test.TestResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** The lookups use new random identifiers, which no indexed wallet has, so the answers are known. */
class OZIndexerIntegrationTest {

    private fun indexerTest(body: suspend (OZIndexerClient) -> Unit): TestResult =
        liveTest(1.minutes) { testnetIndexer().use { body(it) } }

    @Test
    fun testDefaultIndexer_isHealthy() = indexerTest { indexer ->
        assertTrue(indexer.isHealthy())
    }

    @Test
    fun testStats_countEventsAndContracts() = indexerTest { indexer ->
        val stats = indexer.getStats().stats
        assertTrue(stats.totalEvents > 0)
        assertTrue(stats.uniqueContracts > 0)
    }

    @Test
    fun testLookupOfAnUnknownCredentialId_isEmpty() = indexerTest { indexer ->
        val credentialId = secureRandomBytes(32)
        val answer = indexer.lookupByCredentialId(Util.base64urlEncode(credentialId))
        assertEquals(Util.bytesToHex(credentialId), answer.credentialId)
        assertEquals(0, answer.count)
        assertEquals(emptyList(), answer.contracts)
        assertEquals(2, answer.schema)
        assertTrue(answer.indexedThroughLedger > 0)
    }

    @Test
    fun testLookupOfAnUnknownAddress_isEmpty() = indexerTest { indexer ->
        val address = KeyPair.random().getAccountId()
        val answer = indexer.lookupByAddress(address)
        assertEquals(address, answer.signerAddress)
        assertEquals(0, answer.count)
        assertEquals(emptyList(), answer.contracts)
    }

    @Test
    fun testUnknownContract_isRefusedWithStatus404() = indexerTest { indexer ->
        val refusal = assertFailsWith<IndexerException.RequestFailed> {
            indexer.getContract(StrKey.encodeContract(secureRandomBytes(32)))
        }
        assertTrue(refusal.message.startsWith("Indexer request failed: HTTP 404:"), refusal.message)
    }
}
