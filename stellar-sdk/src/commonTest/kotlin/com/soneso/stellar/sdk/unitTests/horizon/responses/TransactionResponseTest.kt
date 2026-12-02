package com.soneso.stellar.sdk.unitTests.horizon.responses

import com.soneso.stellar.sdk.horizon.responses.Link
import com.soneso.stellar.sdk.horizon.responses.TransactionResponse
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TransactionResponseTest {

    private val json = Json { ignoreUnknownKeys = true }

    private val transactionJson = """
    {
        "id": "abc123",
        "paging_token": "abc123",
        "successful": true,
        "hash": "deadbeef",
        "ledger": 7654321,
        "created_at": "2021-01-01T00:00:00Z",
        "source_account": "GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7",
        "account_muxed": "MAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCAAAAAAAAAAAAGDFE",
        "account_muxed_id": "12345",
        "source_account_sequence": 3298702387052545,
        "fee_account": "GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7",
        "fee_charged": 100,
        "max_fee": 200,
        "operation_count": 1,
        "envelope_xdr": "AAAA",
        "result_xdr": "BBBB",
        "result_meta_xdr": "CCCC",
        "fee_meta_xdr": "DDDD",
        "signatures": ["sig1", "sig2"],
        "preconditions": {
            "timebounds": {
                "min_time": "0",
                "max_time": "1609459200"
            },
            "ledgerbounds": {
                "min_ledger": 100,
                "max_ledger": 200
            },
            "min_account_sequence": 50,
            "min_account_sequence_age": 10,
            "min_account_sequence_ledger_gap": 5,
            "extra_signers": ["signer1"]
        },
        "memo_type": "text",
        "memo": "hello",
        "_links": {
            "self": {"href": "https://horizon.stellar.org/transactions/abc123"},
            "account": {"href": "https://horizon.stellar.org/accounts/GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7"},
            "ledger": {"href": "https://horizon.stellar.org/ledgers/7654321"},
            "operations": {"href": "https://horizon.stellar.org/transactions/abc123/operations"},
            "effects": {"href": "https://horizon.stellar.org/transactions/abc123/effects"},
            "precedes": {"href": "https://horizon.stellar.org/transactions?order=asc&cursor=abc123"},
            "succeeds": {"href": "https://horizon.stellar.org/transactions?order=desc&cursor=abc123"}
        }
    }
    """.trimIndent()

    @Test
    fun testDeserialization() {
        val tx = json.decodeFromString<TransactionResponse>(transactionJson)
        assertEquals("abc123", tx.id)
        assertEquals("abc123", tx.pagingToken)
        assertTrue(tx.successful)
        assertEquals("deadbeef", tx.hash)
        assertEquals(7654321L, tx.ledger)
        assertEquals("2021-01-01T00:00:00Z", tx.createdAt)
        assertEquals("GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7", tx.sourceAccount)
        assertEquals(3298702387052545L, tx.sourceAccountSequence)
        assertEquals("GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7", tx.feeAccount)
        assertEquals(100L, tx.feeCharged)
        assertEquals(200L, tx.maxFee)
        assertEquals(1, tx.operationCount)
    }

    @Test
    fun testMuxedAccount() {
        val tx = json.decodeFromString<TransactionResponse>(transactionJson)
        assertTrue(tx.accountMuxed?.contains("MAAZI") == true)
        assertEquals("12345", tx.accountMuxedId)
    }

    @Test
    fun testXdrFields() {
        val tx = json.decodeFromString<TransactionResponse>(transactionJson)
        val requiredEnvelopeXdr: String = tx.envelopeXdr
        assertEquals("AAAA", requiredEnvelopeXdr)
        assertEquals("BBBB", tx.resultXdr)
        assertEquals("CCCC", tx.resultMetaXdr)
        assertEquals("DDDD", tx.feeMetaXdr)
    }

    @Test
    fun testSignatures() {
        val tx = json.decodeFromString<TransactionResponse>(transactionJson)
        assertEquals(2, tx.signatures.size)
        assertEquals("sig1", tx.signatures[0])
        assertEquals("sig2", tx.signatures[1])
    }

    @Test
    fun testPreconditions() {
        val tx = json.decodeFromString<TransactionResponse>(transactionJson)
        val pre = tx.preconditions!!
        assertEquals("0", pre.timeBounds?.minTime)
        assertEquals("1609459200", pre.timeBounds?.maxTime)
        assertEquals(100L, pre.ledgerBounds?.minLedger)
        assertEquals(200L, pre.ledgerBounds?.maxLedger)
        assertEquals(50L, pre.minAccountSequence)
        assertEquals(10L, pre.minAccountSequenceAge)
        assertEquals(5L, pre.minAccountSequenceLedgerGap)
        assertEquals(1, pre.extraSigners?.size)
        assertEquals("signer1", pre.extraSigners?.get(0))
    }

    @Test
    fun testMemo() {
        val tx = json.decodeFromString<TransactionResponse>(transactionJson)
        assertEquals("text", tx.memoType)
        assertEquals("hello", tx.memoValue)
        assertNull(tx.memoBytes)
    }

    @Test
    fun testLinks() {
        val tx = json.decodeFromString<TransactionResponse>(transactionJson)
        assertTrue(tx.links.self.href.contains("transactions/abc123"))
        assertTrue(tx.links.account.href.contains("accounts/"))
        assertTrue(tx.links.ledger.href.contains("ledgers/"))
        assertTrue(tx.links.operations.href.contains("operations"))
        assertTrue(tx.links.effects.href.contains("effects"))
    }

    @Test
    fun testMinimalTransactionDeserialization() {
        val minimalJson = """
        {
            "envelope_xdr": "AAAAAg==",
            "result_xdr": "AAAAAAAAAGT/////AAAAAA==",
            "fee_meta_xdr": "AAAAAA==",
            "id": "tx1",
            "paging_token": "tx1",
            "successful": false,
            "hash": "aaa",
            "ledger": 1,
            "created_at": "2021-01-01T00:00:00Z",
            "source_account": "GTEST",
            "source_account_sequence": 1,
            "fee_account": "GTEST",
            "fee_charged": 100,
            "max_fee": 100,
            "operation_count": 0,
            "signatures": [],
            "memo_type": "none",
            "_links": {
                "self": {"href": "https://example.com/self"},
                "account": {"href": "https://example.com/account"},
                "ledger": {"href": "https://example.com/ledger"},
                "operations": {"href": "https://example.com/ops"},
                "effects": {"href": "https://example.com/fx"},
                "precedes": {"href": "https://example.com/pre"},
                "succeeds": {"href": "https://example.com/suc"}
            }
        }
        """.trimIndent()
        val tx = json.decodeFromString<TransactionResponse>(minimalJson)
        assertEquals("tx1", tx.id)
        assertEquals(false, tx.successful)
        assertNull(tx.accountMuxed)
        assertNull(tx.accountMuxedId)
        assertNull(tx.feeAccountMuxed)
        assertNull(tx.feeAccountMuxedId)
        assertEquals("AAAAAg==", tx.envelopeXdr)
        assertEquals("AAAAAAAAAGT/////AAAAAA==", tx.resultXdr)
        assertNull(tx.resultMetaXdr)
        assertEquals("AAAAAA==", tx.feeMetaXdr)
        assertNull(tx.preconditions)
        assertNull(tx.feeBumpTransaction)
        assertNull(tx.innerTransaction)
        assertNull(tx.memoValue)
        assertNull(tx.memoBytes)
    }

    @Test
    fun testFeeBumpTransactionDeserialization() {
        val feeBumpJson = """
        {
            "envelope_xdr": "AAAAAg==",
            "result_xdr": "AAAAAAAAAGT/////AAAAAA==",
            "fee_meta_xdr": "AAAAAA==",
            "id": "tx1",
            "paging_token": "tx1",
            "successful": true,
            "hash": "outer_hash",
            "ledger": 1,
            "created_at": "2021-01-01T00:00:00Z",
            "source_account": "GTEST",
            "source_account_sequence": 1,
            "fee_account": "GFEE",
            "fee_charged": 200,
            "max_fee": 300,
            "operation_count": 1,
            "signatures": ["outer_sig"],
            "fee_bump_transaction": {
                "hash": "bump_hash",
                "signatures": ["bump_sig1", "bump_sig2"]
            },
            "inner_transaction": {
                "hash": "inner_hash",
                "signatures": ["inner_sig"],
                "max_fee": 100
            },
            "memo_type": "none",
            "_links": {
                "self": {"href": "self"},
                "account": {"href": "account"},
                "ledger": {"href": "ledger"},
                "operations": {"href": "ops"},
                "effects": {"href": "fx"},
                "precedes": {"href": "pre"},
                "succeeds": {"href": "suc"}
            }
        }
        """.trimIndent()
        val tx = json.decodeFromString<TransactionResponse>(feeBumpJson)
        assertEquals("bump_hash", tx.feeBumpTransaction?.hash)
        assertEquals(2, tx.feeBumpTransaction?.signatures?.size)
        assertEquals("inner_hash", tx.innerTransaction?.hash)
        assertEquals(1, tx.innerTransaction?.signatures?.size)
        assertEquals(100L, tx.innerTransaction?.maxFee)
    }

    @Test
    fun testFeeAccountMuxedAndMemoBytes() {
        val txJson = """
        {
            "envelope_xdr": "AAAAAg==",
            "result_xdr": "AAAAAAAAAGT/////AAAAAA==",
            "fee_meta_xdr": "AAAAAA==",
            "id": "abc123",
            "paging_token": "abc123",
            "successful": true,
            "hash": "deadbeef",
            "ledger": 7654321,
            "created_at": "2021-01-01T00:00:00Z",
            "source_account": "GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7",
            "source_account_sequence": 3298702387052545,
            "fee_account": "GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7",
            "fee_account_muxed": "MFEE4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCAAAAAAAAAAAAGDFE",
            "fee_account_muxed_id": "67890",
            "fee_charged": 100,
            "max_fee": 200,
            "operation_count": 1,
            "signatures": [],
            "memo_type": "text",
            "memo": "hello world",
            "memo_bytes": "aGVsbG8gd29ybGQ=",
            "_links": {
                "self": {"href": "https://horizon.stellar.org/transactions/abc123"},
                "account": {"href": "https://horizon.stellar.org/accounts/GAAZI"},
                "ledger": {"href": "https://horizon.stellar.org/ledgers/7654321"},
                "operations": {"href": "https://horizon.stellar.org/transactions/abc123/operations"},
                "effects": {"href": "https://horizon.stellar.org/transactions/abc123/effects"},
                "precedes": {"href": "https://horizon.stellar.org/transactions?order=asc&cursor=abc123"},
                "succeeds": {"href": "https://horizon.stellar.org/transactions?order=desc&cursor=abc123"}
            }
        }
        """.trimIndent()

        val tx = json.decodeFromString<TransactionResponse>(txJson)
        assertEquals("MFEE4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCAAAAAAAAAAAAGDFE", tx.feeAccountMuxed)
        assertEquals("67890", tx.feeAccountMuxedId)
        assertEquals("aGVsbG8gd29ybGQ=", tx.memoBytes)
        assertEquals("https://horizon.stellar.org/transactions?order=asc&cursor=abc123", tx.links.precedes.href)
        assertEquals("https://horizon.stellar.org/transactions?order=desc&cursor=abc123", tx.links.succeeds.href)
    }

    @Test
    fun testDirectInnerClassConstruction() {
        val links = TransactionResponse.Links(
            self = Link("https://self.com"),
            account = Link("https://account.com"),
            ledger = Link("https://ledger.com"),
            operations = Link("https://operations.com"),
            effects = Link("https://effects.com"),
            precedes = Link("https://precedes.com"),
            succeeds = Link("https://succeeds.com")
        )
        assertEquals("https://self.com", links.self.href)
        assertEquals("https://account.com", links.account.href)
        assertEquals("https://ledger.com", links.ledger.href)
        assertEquals("https://operations.com", links.operations.href)
        assertEquals("https://effects.com", links.effects.href)
        assertEquals("https://precedes.com", links.precedes.href)
        assertEquals("https://succeeds.com", links.succeeds.href)

        val timeBounds = TransactionResponse.Preconditions.TimeBounds(
            minTime = "1000",
            maxTime = "2000"
        )
        val requiredMinTime: String = timeBounds.minTime
        assertEquals("1000", requiredMinTime)
        assertEquals("2000", timeBounds.maxTime)

        val ledgerBounds = TransactionResponse.Preconditions.LedgerBounds(
            minLedger = 100L,
            maxLedger = 200L
        )
        assertEquals(100L, ledgerBounds.minLedger)
        assertEquals(200L, ledgerBounds.maxLedger)

        val preconditions = TransactionResponse.Preconditions(
            timeBounds = timeBounds,
            ledgerBounds = ledgerBounds,
            minAccountSequence = 500L,
            minAccountSequenceAge = 600L,
            minAccountSequenceLedgerGap = 10L,
            extraSigners = listOf("signer1", "signer2")
        )
        assertEquals(timeBounds, preconditions.timeBounds)
        assertEquals(ledgerBounds, preconditions.ledgerBounds)
        assertEquals(500L, preconditions.minAccountSequence)
        assertEquals(600L, preconditions.minAccountSequenceAge)
        assertEquals(10L, preconditions.minAccountSequenceLedgerGap)
        assertEquals(2, preconditions.extraSigners?.size)
        assertEquals("signer1", preconditions.extraSigners?.get(0))

        val feeBumpTx = TransactionResponse.FeeBumpTransaction(
            hash = "bumphashabc",
            signatures = listOf("bumpsig1", "bumpsig2")
        )
        assertEquals("bumphashabc", feeBumpTx.hash)
        assertEquals(2, feeBumpTx.signatures.size)
        assertEquals("bumpsig1", feeBumpTx.signatures[0])
        assertEquals("bumpsig2", feeBumpTx.signatures[1])

        val innerTx = TransactionResponse.InnerTransaction(
            hash = "innerhashabc",
            signatures = listOf("innersig1"),
            maxFee = 1000L
        )
        assertEquals("innerhashabc", innerTx.hash)
        assertEquals(1, innerTx.signatures.size)
        assertEquals("innersig1", innerTx.signatures[0])
        assertEquals(1000L, innerTx.maxFee)
    }

    @Test
    fun testPreconditionsWithNullFields() {
        val minimalPreconditionsJson = """
        {
            "envelope_xdr": "AAAAAg==",
            "result_xdr": "AAAAAAAAAGT/////AAAAAA==",
            "fee_meta_xdr": "AAAAAA==",
            "id": "minimal123",
            "paging_token": "minimal123",
            "successful": false,
            "hash": "minimalhash",
            "ledger": 100,
            "created_at": "2021-01-01T00:00:00Z",
            "source_account": "GMINIMAL",
            "source_account_sequence": 1,
            "fee_account": "GMINIMAL",
            "fee_charged": 100,
            "max_fee": 100,
            "operation_count": 0,
            "signatures": [],
            "memo_type": "none",
            "preconditions": {},
            "_links": {
                "self": {"href": "self"},
                "account": {"href": "account"},
                "ledger": {"href": "ledger"},
                "operations": {"href": "ops"},
                "effects": {"href": "fx"},
                "precedes": {"href": "pre"},
                "succeeds": {"href": "suc"}
            }
        }
        """.trimIndent()

        val tx = json.decodeFromString<TransactionResponse>(minimalPreconditionsJson)
        val preconditions = tx.preconditions
        assertNotNull(preconditions)
        assertNull(preconditions.timeBounds)
        assertNull(preconditions.ledgerBounds)
        assertNull(preconditions.minAccountSequence)
        assertNull(preconditions.minAccountSequenceAge)
        assertNull(preconditions.minAccountSequenceLedgerGap)
        assertNull(preconditions.extraSigners)
    }

    @Test
    fun testUnboundedTimeBounds() {
        val unboundedTimeBoundsJson = """
        {
            "envelope_xdr": "AAAAAg==",
            "result_xdr": "AAAAAAAAAGT/////AAAAAA==",
            "fee_meta_xdr": "AAAAAA==",
            "id": "time123",
            "paging_token": "time123",
            "successful": true,
            "hash": "timehash",
            "ledger": 200,
            "created_at": "2021-01-01T00:00:00Z",
            "source_account": "GTIME",
            "source_account_sequence": 2,
            "fee_account": "GTIME",
            "fee_charged": 100,
            "max_fee": 100,
            "operation_count": 0,
            "signatures": [],
            "memo_type": "none",
            "preconditions": {
                "timebounds": {"min_time": "0"}
            },
            "_links": {
                "self": {"href": "self"},
                "account": {"href": "account"},
                "ledger": {"href": "ledger"},
                "operations": {"href": "ops"},
                "effects": {"href": "fx"},
                "precedes": {"href": "pre"},
                "succeeds": {"href": "suc"}
            }
        }
        """.trimIndent()

        val tx = json.decodeFromString<TransactionResponse>(unboundedTimeBoundsJson)
        val timeBounds = tx.preconditions?.timeBounds
        assertNotNull(timeBounds)
        assertEquals("0", timeBounds.minTime)
        assertNull(timeBounds.maxTime)
    }

    private fun directLinks() = TransactionResponse.Links(
        self = Link("https://horizon.stellar.org/transactions/direct"),
        account = Link("https://horizon.stellar.org/accounts/GSOURCE"),
        ledger = Link("https://horizon.stellar.org/ledgers/900"),
        operations = Link("https://horizon.stellar.org/transactions/direct/operations"),
        effects = Link("https://horizon.stellar.org/transactions/direct/effects"),
        precedes = Link("https://horizon.stellar.org/transactions?order=asc&cursor=direct"),
        succeeds = Link("https://horizon.stellar.org/transactions?order=desc&cursor=direct")
    )

    private fun directTransaction() = TransactionResponse(
        id = "direct-id",
        pagingToken = "direct-token",
        successful = true,
        hash = "direct-hash",
        ledger = 900L,
        createdAt = "2024-02-03T04:05:06Z",
        sourceAccount = "GSOURCE",
        accountMuxed = "MSOURCE",
        accountMuxedId = "11",
        sourceAccountSequence = 3298702387052546L,
        feeAccount = "GFEE",
        feeAccountMuxed = "MFEE",
        feeAccountMuxedId = "22",
        feeCharged = 300L,
        maxFee = 400L,
        operationCount = 3,
        envelopeXdr = "envelope-xdr",
        resultXdr = "result-xdr",
        resultMetaXdr = "result-meta-xdr",
        feeMetaXdr = "fee-meta-xdr",
        signatures = listOf("sigA", "sigB"),
        preconditions = TransactionResponse.Preconditions(
            timeBounds = TransactionResponse.Preconditions.TimeBounds("100", "200"),
            ledgerBounds = TransactionResponse.Preconditions.LedgerBounds(10L, 20L),
            minAccountSequence = 30L,
            minAccountSequenceAge = 40L,
            minAccountSequenceLedgerGap = 50L,
            extraSigners = listOf("GEXTRA")
        ),
        feeBumpTransaction = TransactionResponse.FeeBumpTransaction("bump-hash", listOf("bump-sig")),
        innerTransaction = TransactionResponse.InnerTransaction("inner-hash", listOf("inner-sig"), 250L),
        memoType = "text",
        memoBytes = "aGk=",
        memoValue = "hi",
        links = directLinks()
    )

    private fun minimalTransaction() = TransactionResponse(
        id = "minimal-id",
        pagingToken = "minimal-token",
        successful = false,
        hash = "minimal-hash",
        ledger = 1L,
        createdAt = "2024-02-03T04:05:06Z",
        sourceAccount = "GSOURCE",
        sourceAccountSequence = 2L,
        feeAccount = "GSOURCE",
        feeCharged = 100L,
        maxFee = 100L,
        operationCount = 0,
        signatures = emptyList(),
        memoType = "none",
        links = directLinks(),
        envelopeXdr = "AAAAAg==",
        resultXdr = "AAAAAAAAAGT/////AAAAAA==",
        feeMetaXdr = "AAAAAA=="
    )

    @Test
    fun testConstructionAndSerializationRoundTrip() {
        val tx = directTransaction()

        val encoded = json.encodeToString(TransactionResponse.serializer(), tx)
        val encodedObject = json.parseToJsonElement(encoded).jsonObject

        assertEquals(
            setOf(
                "id", "paging_token", "successful", "hash", "ledger", "created_at",
                "source_account", "account_muxed", "account_muxed_id", "source_account_sequence",
                "fee_account", "fee_account_muxed", "fee_account_muxed_id", "fee_charged",
                "max_fee", "operation_count", "envelope_xdr", "result_xdr", "result_meta_xdr",
                "fee_meta_xdr", "signatures", "preconditions", "fee_bump_transaction",
                "inner_transaction", "memo_type", "memo_bytes", "memo", "_links"
            ),
            encodedObject.keys
        )
        assertEquals("direct-id", encodedObject["id"]!!.jsonPrimitive.content)
        assertEquals("direct-token", encodedObject["paging_token"]!!.jsonPrimitive.content)
        assertEquals("GSOURCE", encodedObject["source_account"]!!.jsonPrimitive.content)
        assertEquals("GFEE", encodedObject["fee_account"]!!.jsonPrimitive.content)
        assertEquals("MSOURCE", encodedObject["account_muxed"]!!.jsonPrimitive.content)
        assertEquals("MFEE", encodedObject["fee_account_muxed"]!!.jsonPrimitive.content)
        assertEquals("hi", encodedObject["memo"]!!.jsonPrimitive.content)

        val decoded = json.decodeFromString(TransactionResponse.serializer(), encoded)
        assertEquals(tx, decoded)
        assertEquals("direct-hash", decoded.hash)
        assertEquals(3298702387052546L, decoded.sourceAccountSequence)
        assertEquals(300L, decoded.feeCharged)
        assertEquals(400L, decoded.maxFee)
        assertEquals(listOf("sigA", "sigB"), decoded.signatures)
        assertEquals(20L, decoded.preconditions?.ledgerBounds?.maxLedger)
        assertEquals("bump-hash", decoded.feeBumpTransaction?.hash)
        assertEquals(250L, decoded.innerTransaction?.maxFee)
        assertEquals("aGk=", decoded.memoBytes)
        assertEquals("https://horizon.stellar.org/ledgers/900", decoded.links.ledger.href)
    }

    @Test
    fun testMinimalConstructionAppliesDefaults() {
        val tx = minimalTransaction()

        assertNull(tx.accountMuxed)
        assertNull(tx.accountMuxedId)
        assertNull(tx.feeAccountMuxed)
        assertNull(tx.feeAccountMuxedId)
        assertEquals("AAAAAg==", tx.envelopeXdr)
        assertEquals("AAAAAAAAAGT/////AAAAAA==", tx.resultXdr)
        assertNull(tx.resultMetaXdr)
        assertEquals("AAAAAA==", tx.feeMetaXdr)
        assertNull(tx.preconditions)
        assertNull(tx.feeBumpTransaction)
        assertNull(tx.innerTransaction)
        assertNull(tx.memoBytes)
        assertNull(tx.memoValue)

        val encodedObject = json.parseToJsonElement(
            json.encodeToString(TransactionResponse.serializer(), tx)
        ).jsonObject
        assertEquals(
            setOf(
                "id", "paging_token", "successful", "hash", "ledger", "created_at",
                "source_account", "source_account_sequence", "fee_account", "fee_charged",
                "max_fee", "operation_count", "signatures", "memo_type", "_links", "envelope_xdr", "result_xdr", "fee_meta_xdr"),
            encodedObject.keys
        )

        val decoded = json.decodeFromString(
            TransactionResponse.serializer(),
            json.encodeToString(TransactionResponse.serializer(), tx)
        )
        assertEquals(tx, decoded)
        assertFalse(decoded.successful)
        assertTrue(decoded.signatures.isEmpty())
    }

    @Test
    fun testInstancesWithDifferentFieldsAreNotEqual() {
        val tx = directTransaction()
        assertNotEquals(tx, minimalTransaction())
        assertNotEquals(tx, tx.copy(memoValue = null))
        assertNotEquals(tx, tx.copy(sourceAccountSequence = tx.sourceAccountSequence + 1))
        assertEquals(tx, directTransaction())
        assertEquals(tx.hashCode(), directTransaction().hashCode())
    }

    @Test
    fun testUnboundedLedgerMaximum() {
        for (maximum in listOf("", ", \"max_ledger\": null")) {
            val payload = transactionJson.replace("\"min_ledger\": 100,", "\"min_ledger\": 100$maximum")
                .replace("\"max_ledger\": 200", "")
            val response = json.decodeFromString<TransactionResponse>(payload)
            val bounds = assertNotNull(response.preconditions?.ledgerBounds)
            assertEquals(100L, bounds.minLedger)
            assertNull(bounds.maxLedger)
        }
    }

    @Test
    fun testRequiredFields() {
        val requiredFields = json.parseToJsonElement(transactionJson).jsonObject
        for (field in listOf("envelope_xdr", "result_xdr", "fee_meta_xdr")) {
            for (payload in listOf(requiredFields - field, requiredFields + (field to JsonNull))) {
                assertFailsWith<SerializationException>(field) {
                    json.decodeFromString<TransactionResponse>(JsonObject(payload).toString())
                }
            }
        }
    }

    @Test
    fun testRequiredTimeBounds() {
        val requiredFields = json.parseToJsonElement(transactionJson).jsonObject["preconditions"]!!.jsonObject["timebounds"]!!.jsonObject
        for (payload in listOf(requiredFields - "min_time", requiredFields + ("min_time" to JsonNull))) {
            assertFailsWith<SerializationException>("min_time") {
                json.decodeFromString<TransactionResponse.Preconditions.TimeBounds>(JsonObject(payload).toString())
            }
        }
    }
}
