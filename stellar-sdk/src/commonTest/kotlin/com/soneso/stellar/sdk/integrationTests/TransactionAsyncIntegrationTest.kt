package com.soneso.stellar.sdk.integrationTests

import com.soneso.stellar.sdk.AbstractTransaction
import com.soneso.stellar.sdk.Account
import com.soneso.stellar.sdk.BumpSequenceOperation
import com.soneso.stellar.sdk.FeeBumpTransactionBuilder
import com.soneso.stellar.sdk.horizon.exceptions.BadRequestException
import com.soneso.stellar.sdk.horizon.responses.SubmitTransactionAsyncResponse.TransactionStatus
import com.soneso.stellar.sdk.xdr.TransactionResultCodeXdr
import com.soneso.stellar.sdk.xdr.TransactionResultXdr
import com.soneso.stellar.sdk.xdr.fromXdrBase64
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class TransactionAsyncIntegrationTest {

    // Leaves the sequence number as it is.
    private val operations = listOf(BumpSequenceOperation(0))

    @Test
    fun testAsyncSubmission() = horizonTest(3.minutes) { server ->
        val keyPair = fundedKeyPairs(1, horizon = server).single()
        val account = server.loadAccount(keyPair.getAccountId())

        suspend fun assertApplied(transaction: AbstractTransaction) {
            val answer = server.submitTransactionAsync(transaction.toEnvelopeXdrBase64())
            assertEquals(TransactionStatus.PENDING, answer.txStatus)
            assertEquals(201, answer.httpResponseCode)
            assertEquals(transaction.hashHex(), answer.hash)
            val details = readIngested { server.transactions().transaction(transaction.hashHex()) }
            assertTrue(details.successful)
        }

        assertApplied(signedTransaction(operations, account, listOf(keyPair)))

        val feeBump = FeeBumpTransactionBuilder(signedTransaction(operations, account, listOf(keyPair)))
            .setBaseFee(200)
            .setFeeSource(keyPair.getAccountId())
            .build()
        feeBump.sign(keyPair)
        assertApplied(feeBump)
    }

    @Test
    fun testAsyncRefusals() = horizonTest(3.minutes) { server ->
        val keyPair = fundedKeyPairs(1, horizon = server).single()
        // An account starts with the ledger of its creation in the upper 32 bits of its sequence number.
        val account = Account(keyPair.getAccountId(), sequenceNumber = 1)
        val transaction = signedTransaction(operations, account, listOf(keyPair))
        val answer = server.submitTransactionAsync(transaction.toEnvelopeXdrBase64())
        assertEquals(TransactionStatus.ERROR, answer.txStatus)
        assertEquals(400, answer.httpResponseCode)
        val result = TransactionResultXdr.fromXdrBase64(assertNotNull(answer.errorResultXdr))
        assertEquals(TransactionResultCodeXdr.txBAD_SEQ, result.result.discriminant)

        val malformed = assertFailsWith<BadRequestException> { server.submitTransactionAsync("no envelope") }
        assertEquals(400, malformed.code)
        assertContains(assertNotNull(malformed.body), "Transaction Malformed")
    }
}
