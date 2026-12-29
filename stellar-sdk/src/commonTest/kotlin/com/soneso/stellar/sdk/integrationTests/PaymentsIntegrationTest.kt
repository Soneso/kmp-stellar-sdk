package com.soneso.stellar.sdk.integrationTests

import com.soneso.stellar.sdk.AbstractTransaction
import com.soneso.stellar.sdk.Account
import com.soneso.stellar.sdk.AssetTypeCreditAlphaNum4
import com.soneso.stellar.sdk.AssetTypeNative
import com.soneso.stellar.sdk.ChangeTrustOperation
import com.soneso.stellar.sdk.ManageDataOperation
import com.soneso.stellar.sdk.MemoText
import com.soneso.stellar.sdk.MuxedAccount
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.Operation
import com.soneso.stellar.sdk.PaymentOperation
import com.soneso.stellar.sdk.Transaction
import com.soneso.stellar.sdk.horizon.exceptions.AccountRequiresMemoException
import com.soneso.stellar.sdk.horizon.requests.RequestBuilder
import com.soneso.stellar.sdk.horizon.responses.operations.CreateAccountOperationResponse
import com.soneso.stellar.sdk.horizon.responses.operations.PaymentOperationResponse
import com.soneso.stellar.sdk.unitTests.MuxedSourceAccount
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import com.soneso.stellar.sdk.horizon.responses.Asset as AssetFields

class PaymentsIntegrationTest {

    @Test
    fun testPaymentsWithMuxedAccounts() = horizonTest(5.minutes) { server ->
        val (sender, receiver, issuer) = fundedKeyPairs(3, horizon = server)
        val senderId = sender.getAccountId()
        val receiverId = receiver.getAccountId()
        val iom = AssetTypeCreditAlphaNum4("IOM", issuer.getAccountId())
        val senderBefore = server.accounts().account(senderId)
        val receiverBefore = server.accounts().account(receiverId)
        submit(
            server,
            listOf(
                ChangeTrustOperation(iom, "1000").apply { sourceAccount = senderId },
                ChangeTrustOperation(iom, "1000").apply { sourceAccount = receiverId },
                PaymentOperation(senderId, iom, "10")
            ),
            source = server.loadAccount(issuer.getAccountId()),
            signers = listOf(issuer, sender, receiver)
        )

        val source = MuxedAccount(senderId, 1278881UL)
        val operationSource = MuxedAccount(senderId, ULong.MAX_VALUE)
        val destination = MuxedAccount(receiverId, 9919191919UL)
        val transaction = signedTransaction(
            listOf(
                PaymentOperation(destination.address, AssetTypeNative, "1.5"),
                PaymentOperation(destination.address, iom, "2.5").apply { sourceAccount = operationSource.address }
            ),
            source = MuxedSourceAccount(source.address, senderBefore.sequenceNumber),
            signers = listOf(sender)
        )
        val envelope = transaction.toEnvelopeXdrBase64()
        val decoded = assertIs<Transaction>(AbstractTransaction.fromEnvelopeXdr(envelope, Network.TESTNET))
        assertEquals(source.address, decoded.sourceAccount)
        assertEquals(envelope, decoded.toEnvelopeXdrBase64())
        assertEquals(transaction.hashHex(), decoded.hashHex())
        val answer = server.submitTransaction(decoded.toEnvelopeXdrBase64())
        assertTrue(answer.successful)

        val byHash = readIngested { server.transactions().transaction(answer.hash) }
        val newest = server.transactions().forAccount(senderId).order(RequestBuilder.Order.DESC).limit(1).execute()
        for (record in listOf(answer, byHash, newest.records.single())) {
            assertEquals(transaction.hashHex(), record.hash)
            assertEquals(senderId, record.sourceAccount)
            assertEquals(source.address, record.accountMuxed)
            assertEquals("1278881", record.accountMuxedId)
        }

        val payments = server.payments()
            .forTransaction(answer.hash)
            .order(RequestBuilder.Order.ASC)
            .execute()
            .records
            .map { assertIs<PaymentOperationResponse>(it) }
        assertEquals(
            listOf(
                AssetFields.native() to "1.5000000",
                AssetFields("credit_alphanum4", "IOM", iom.issuer) to "2.5000000"
            ),
            payments.map { AssetFields(it.assetType, it.assetCode, it.assetIssuer) to it.amount }
        )
        assertEquals(
            listOf(source.address to "1278881", operationSource.address to "18446744073709551615"),
            payments.map { it.fromMuxed to it.fromMuxedId }
        )
        for (payment in payments) {
            assertEquals(senderId, payment.from)
            assertEquals(receiverId, payment.to)
            assertEquals(destination.address, payment.toMuxed)
            assertEquals("9919191919", payment.toMuxedId)
        }

        val byReceiver = server.payments().forAccount(receiverId).order(RequestBuilder.Order.ASC).execute().records
        assertEquals(receiverId, assertIs<CreateAccountOperationResponse>(byReceiver.first()).account)
        assertEquals(payments.map { it.id }, byReceiver.drop(1).map { it.id })
        // A page starts after its cursor, so this one starts with the first payment.
        val byLedger = server.payments()
            .forLedger(answer.ledger)
            .cursor("${payments.first().pagingToken.toLong() - 1}")
            .limit(1)
            .execute()
        assertEquals(listOf(payments.first().id), byLedger.records.map { it.id })

        val senderAfter = readAccount(server, senderId, answer.ledger)
        val receiverAfter = readAccount(server, receiverId, answer.ledger)
        val sentStroops = Operation.toXdrAmount("1.5")
        assertEquals(nativeStroops(senderBefore) - sentStroops - answer.feeCharged, nativeStroops(senderAfter))
        assertEquals(nativeStroops(receiverBefore) + sentStroops, nativeStroops(receiverAfter))
        assertEquals("7.5000000", balanceOf(senderAfter, iom)?.balance)
        assertEquals("2.5000000", balanceOf(receiverAfter, iom)?.balance)
    }

    @Test
    fun testMemoRequired() = horizonTest(5.minutes) { server ->
        val (sender, receiver) = fundedKeyPairs(2, horizon = server)
        val senderId = sender.getAccountId()
        val receiverId = receiver.getAccountId()
        val requirement = submit(
            server,
            listOf(ManageDataOperation.forString("config.memo_required", "1")),
            source = server.loadAccount(receiverId),
            signers = listOf(receiver)
        )
        readAccount(server, receiverId, requirement.ledger)

        val account = server.loadAccount(senderId)
        val toSender = PaymentOperation(senderId, AssetTypeNative, "1.5")
        val toReceiver = PaymentOperation(receiverId, AssetTypeNative, "1.5")
        // The SDK refuses before it submits, so the sequence number stays free. The copy keeps it unchanged
        // in the account of the accepted payments.
        val refused = signedTransaction(
            listOf(toSender, toReceiver),
            source = Account(senderId, account.sequenceNumber),
            signers = listOf(sender)
        )
        val refusal = assertFailsWith<AccountRequiresMemoException> {
            server.submitTransaction(refused.toEnvelopeXdrBase64())
        }
        assertEquals(receiverId, refusal.accountId)
        assertEquals(1, refusal.operationIndex)

        submit(server, listOf(toReceiver), account, listOf(sender), MemoText("sep-29"))

        // The network does not enforce the memo.
        val unchecked = signedTransaction(listOf(toReceiver), account, listOf(sender))
        val answer = server.submitTransaction(unchecked.toEnvelopeXdrBase64(), skipMemoRequiredCheck = true)
        assertTrue(answer.successful)
        assertEquals(unchecked.hashHex(), answer.hash)
    }

    @Test
    fun testTextMemoThatIsNotUtf8() = horizonTest(3.minutes) { server ->
        val (sender, receiver) = fundedKeyPairs(2, horizon = server)
        val memoBytes = byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0x20, 0x61, 0x62, 0x63)
        val transaction = signedTransaction(
            listOf(PaymentOperation(receiver.getAccountId(), AssetTypeNative, "1.5")),
            source = server.loadAccount(sender.getAccountId()),
            signers = listOf(sender),
            memo = MemoText(memoBytes)
        )
        val envelope = transaction.toEnvelopeXdrBase64()
        val answer = server.submitTransaction(envelope)
        assertTrue(answer.successful)
        assertEquals(transaction.hashHex(), answer.hash)

        val details = readIngested { server.transactions().transaction(transaction.hashHex()) }
        assertEquals(envelope, details.envelopeXdr)
        val decoded = assertIs<Transaction>(AbstractTransaction.fromEnvelopeXdr(details.envelopeXdr, Network.TESTNET))
        assertEquals(envelope, decoded.toEnvelopeXdrBase64())
        assertEquals(details.hash, decoded.hashHex())
        assertContentEquals(memoBytes, assertIs<MemoText>(decoded.memo).bytes)
        assertEquals("text", details.memoType)
        assertContentEquals(memoBytes, Base64.decode(assertNotNull(details.memoBytes)))
    }
}
