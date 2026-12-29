package com.soneso.stellar.sdk.integrationTests

import com.soneso.stellar.sdk.AbstractTransaction
import com.soneso.stellar.sdk.AssetTypeNative
import com.soneso.stellar.sdk.BumpSequenceOperation
import com.soneso.stellar.sdk.FeeBumpTransaction
import com.soneso.stellar.sdk.FeeBumpTransactionBuilder
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.LedgerBounds
import com.soneso.stellar.sdk.MemoText
import com.soneso.stellar.sdk.MuxedAccount
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.Operation
import com.soneso.stellar.sdk.PaymentOperation
import com.soneso.stellar.sdk.SignerKey
import com.soneso.stellar.sdk.TimeBounds
import com.soneso.stellar.sdk.Transaction
import com.soneso.stellar.sdk.TransactionBuilder
import com.soneso.stellar.sdk.TransactionBuilderAccount
import com.soneso.stellar.sdk.TransactionPreconditions
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.horizon.requests.RequestBuilder
import com.soneso.stellar.sdk.horizon.responses.TransactionResponse
import com.soneso.stellar.sdk.horizon.responses.TransactionResponse.Preconditions
import com.soneso.stellar.sdk.horizon.responses.operations.CreateAccountOperationResponse
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.rpc.responses.GetTransactionStatus
import com.soneso.stellar.sdk.rpc.responses.SendTransactionStatus
import com.soneso.stellar.sdk.unitTests.MuxedSourceAccount
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

class TransactionsIntegrationTest {

    /** The signatures of [transaction] as Horizon writes them. */
    private fun signatures(transaction: AbstractTransaction): List<String> =
        transaction.signatures.map { Base64.encode(it.signature) }

    /**
     * A transaction with [preconditions], signed by [signer]. Its only operation leaves the sequence number
     * as it is.
     */
    private suspend fun transactionWith(
        preconditions: TransactionPreconditions,
        source: TransactionBuilderAccount,
        signer: KeyPair
    ): Transaction {
        val transaction = TransactionBuilder(source, Network.TESTNET)
            .addOperation(BumpSequenceOperation(0))
            .addPreconditions(preconditions)
            .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
            .build()
        transaction.sign(signer)
        return transaction
    }

    @Test
    fun testTwoSignersSentAsEnvelope() = horizonTest(3.minutes) { server ->
        val (first, second) = fundedKeyPairs(2, horizon = server)
        val firstId = first.getAccountId()
        val secondId = second.getAccountId()
        val account = server.loadAccount(firstId)
        val transaction = TransactionBuilder(account, Network.TESTNET)
            .addOperation(PaymentOperation(secondId, AssetTypeNative, "1.5"))
            .addOperation(PaymentOperation(firstId, AssetTypeNative, "3.5").apply { sourceAccount = secondId })
            .addMemo(MemoText("two signers"))
            .setTimeout(TransactionPreconditions.TIMEOUT_INFINITE)
            .setBaseFee(300)
            .build()
        transaction.sign(first)
        transaction.sign(second)
        val hash = transaction.hashHex()
        val envelope = transaction.toEnvelopeXdrBase64()
        val answer = server.submitTransaction(envelope)
        assertEquals(hash, answer.hash)

        val details = readIngested { server.transactions().transaction(hash) }
        assertTrue(details.successful)
        assertEquals(hash, details.hash)
        assertEquals(firstId, details.sourceAccount)
        assertEquals(account.sequenceNumber, details.sourceAccountSequence)
        assertEquals(2, details.operationCount)
        // The fees of a transaction are the ones per operation times their number, and the network takes at
        // least 100 for each.
        assertEquals(600L, details.maxFee)
        assertEquals(answer.feeCharged, details.feeCharged)
        assertContains(200L..600L, details.feeCharged)
        assertEquals(2, details.signatures.size)
        assertEquals(signatures(transaction), details.signatures)
        assertEquals("text", details.memoType)
        assertEquals("two signers", details.memoValue)
        assertEquals(envelope, details.envelopeXdr)

        // A page starts after its cursor, so this one starts with the transaction.
        val byLedger = server.transactions()
            .forLedger(details.ledger)
            .cursor("${details.pagingToken.toLong() - 1}")
            .limit(1)
            .execute()
        assertEquals(listOf(hash), byLedger.records.map { it.hash })

        val oldestOperation = server.operations()
            .forAccount(firstId)
            .order(RequestBuilder.Order.ASC)
            .limit(1)
            .execute()
            .records
            .single()
        val creation = assertIs<CreateAccountOperationResponse>(oldestOperation)
        assertEquals(firstId, creation.account)
        val firstPage = server.transactions().forAccount(firstId).order(RequestBuilder.Order.DESC).limit(1).execute()
        val secondPage = assertNotNull(firstPage.getNextPage<TransactionResponse>(server.httpClient))
        assertEquals(listOf(hash), firstPage.records.map { it.hash })
        assertEquals(listOf(creation.transactionHash), secondPage.records.map { it.hash })
    }

    @OptIn(ExperimentalTime::class)
    @Test
    fun testPreconditions() = horizonTest(5.minutes) { server ->
        val keyPair = fundedKeyPairs(1, horizon = server).single()
        val account = server.loadAccount(keyPair.getAccountId())

        // Zero stands for an open upper bound.
        val openBounds = transactionWith(
            TransactionPreconditions(timeBounds = TimeBounds(0, 0), ledgerBounds = LedgerBounds(0, 0)),
            account,
            keyPair
        )
        val previous = server.submitTransaction(openBounds.toEnvelopeXdrBase64())
        val previousSequenceNumber = account.sequenceNumber
        assertEquals(openBounds.hashHex(), previous.hash)
        assertEquals(
            Preconditions(
                timeBounds = Preconditions.TimeBounds(minTime = "0", maxTime = null),
                ledgerBounds = Preconditions.LedgerBounds(minLedger = 0, maxLedger = null)
            ),
            readIngested { server.transactions().transaction(previous.hash) }.preconditions
        )

        // The network compares age and ledger gap with the last change of the sequence number and counts the
        // age in whole seconds, so the wait goes by the close time. The next ledger can have the same second.
        readIngested(
            atLeast = Instant.parse(previous.createdAt).epochSeconds + 1,
            ledgerOf = { Instant.parse(it.closedAt).epochSeconds }
        ) { server.ledgers().order(RequestBuilder.Order.DESC).limit(1).execute().records.single() }

        val now = Clock.System.now().epochSeconds
        val minTime = now - 3600
        val maxTime = now + 3600
        val minLedger = previous.ledger
        val maxLedger = minLedger + 100_000
        val preimage = "preimage".encodeToByteArray()
        val hashSigner = SignerKey.hashX(Util.hash(preimage))
        val transaction = transactionWith(
            TransactionPreconditions(
                timeBounds = TimeBounds(minTime, maxTime),
                ledgerBounds = LedgerBounds(minLedger.toInt(), maxLedger.toInt()),
                minSequenceNumber = previousSequenceNumber,
                minSequenceAge = 1,
                minSequenceLedgerGap = 1,
                extraSigners = listOf(hashSigner)
            ),
            account,
            keyPair
        )
        transaction.signHashX(preimage)
        val answer = server.submitTransaction(transaction.toEnvelopeXdrBase64())
        assertTrue(answer.successful)
        assertEquals(transaction.hashHex(), answer.hash)

        assertEquals(
            Preconditions(
                timeBounds = Preconditions.TimeBounds("$minTime", "$maxTime"),
                ledgerBounds = Preconditions.LedgerBounds(minLedger, maxLedger),
                minAccountSequence = previousSequenceNumber,
                minAccountSequenceAge = 1,
                minAccountSequenceLedgerGap = 1,
                extraSigners = listOf(hashSigner.encodeSignerKey())
            ),
            readIngested { server.transactions().transaction(answer.hash) }.preconditions
        )
    }

    @Test
    fun testFeeBump() = horizonTest(5.minutes) { server ->
        val (sender, receiver, payer) = fundedKeyPairs(3, horizon = server)
        val (senderBefore, receiverBefore, payerBefore) =
            listOf(sender, receiver, payer).map { server.accounts().account(it.getAccountId()) }
        val muxedSender = MuxedAccount(sender.getAccountId(), 1278881UL)
        val muxedPayer = MuxedAccount(payer.getAccountId(), 9919191919UL)

        // The minimum fee per operation is 100, and so the maximum fee of this transaction.
        val inner = signedTransaction(
            listOf(PaymentOperation(receiver.getAccountId(), AssetTypeNative, "1.5")),
            source = MuxedSourceAccount(muxedSender.address, senderBefore.sequenceNumber),
            signers = listOf(sender)
        )
        // The network counts a fee bump as one more operation, so 200 per operation are 400 at most.
        val feeBump = FeeBumpTransactionBuilder(inner).setBaseFee(200).setFeeSource(muxedPayer.address).build()
        feeBump.sign(payer)
        val envelope = feeBump.toEnvelopeXdrBase64()
        val decoded = assertIs<FeeBumpTransaction>(AbstractTransaction.fromEnvelopeXdr(envelope, Network.TESTNET))
        assertEquals(muxedSender.address, decoded.innerTransaction.sourceAccount)
        assertEquals(inner.hashHex(), decoded.innerTransaction.hashHex())
        assertEquals(feeBump.hashHex(), decoded.hashHex())
        assertEquals(envelope, decoded.toEnvelopeXdrBase64())
        val answer = server.submitTransaction(decoded.toEnvelopeXdrBase64())
        assertTrue(answer.successful)
        assertEquals(feeBump.hashHex(), answer.hash)

        for (requested in listOf(feeBump, inner)) {
            val details = readIngested { server.transactions().transaction(requested.hashHex()) }
            assertEquals(requested.hashHex(), details.id)
            assertEquals(requested.hashHex(), details.hash)
            assertEquals(signatures(requested), details.signatures)
            assertEquals(sender.getAccountId(), details.sourceAccount)
            assertEquals(muxedSender.address, details.accountMuxed)
            assertEquals("1278881", details.accountMuxedId)
            assertEquals(payer.getAccountId(), details.feeAccount)
            assertEquals(muxedPayer.address, details.feeAccountMuxed)
            assertEquals("9919191919", details.feeAccountMuxedId)
            assertEquals(400L, details.maxFee)
            assertEquals(answer.feeCharged, details.feeCharged)
            assertEquals(
                TransactionResponse.FeeBumpTransaction(feeBump.hashHex(), signatures(feeBump)),
                details.feeBumpTransaction
            )
            assertEquals(
                TransactionResponse.InnerTransaction(inner.hashHex(), signatures(inner), maxFee = 100),
                details.innerTransaction
            )
        }

        val sentStroops = Operation.toXdrAmount("1.5")
        for ((before, change) in listOf(
            senderBefore to -sentStroops,
            receiverBefore to sentStroops,
            payerBefore to -answer.feeCharged
        )) {
            val after = readAccount(server, before.accountId, answer.ledger)
            assertEquals(nativeStroops(before) + change, nativeStroops(after))
        }
    }

    @Test
    fun testPreconditionsAtXdrLimits() = horizonTest(5.minutes) { server ->
        SorobanServer("https://soroban-testnet.stellar.org").use { rpc ->
            val keyPair = fundedKeyPairs(1, rpc, server).single()
            val account = server.loadAccount(keyPair.getAccountId())

            for (preconditions in listOf(
                TransactionPreconditions(timeBounds = TimeBounds.ofUnsigned(0uL, ULong.MAX_VALUE)),
                TransactionPreconditions(ledgerBounds = LedgerBounds.ofUnsigned(0u, UInt.MAX_VALUE)),
                TransactionPreconditions(minSequenceNumber = -1)
            )) {
                val transaction = transactionWith(preconditions, account, keyPair)
                // Horizon refuses a negative minimum sequence number itself, the network accepts it.
                if (preconditions.minSequenceNumber == null) {
                    val answer = server.submitTransaction(transaction.toEnvelopeXdrBase64())
                    assertEquals(transaction.hashHex(), answer.hash)
                } else {
                    val sent = rpc.sendTransaction(transaction)
                    assertEquals(SendTransactionStatus.PENDING, sent.status, "${sent.errorResultXdr}")
                    assertEquals(GetTransactionStatus.SUCCESS, rpc.pollTransaction(transaction.hashHex()).status)
                }

                val details = readIngested { server.transactions().transaction(transaction.hashHex()) }
                assertTrue(details.successful)
                val decoded =
                    assertIs<Transaction>(AbstractTransaction.fromEnvelopeXdr(details.envelopeXdr, Network.TESTNET))
                assertEquals(details.envelopeXdr, decoded.toEnvelopeXdrBase64())
                assertEquals(details.hash, decoded.hashHex())
                assertEquals(preconditions, decoded.preconditions)
                // Horizon reports a maximum time above 2^63-1 as 2^63-1, so the time bounds are compared only in
                // the envelope.
                assertEquals(
                    preconditions.ledgerBounds?.maxLedgerExact?.toLong(),
                    details.preconditions?.ledgerBounds?.maxLedger
                )
                assertEquals(preconditions.minSequenceNumber, details.preconditions?.minAccountSequence)
            }
        }
    }
}
