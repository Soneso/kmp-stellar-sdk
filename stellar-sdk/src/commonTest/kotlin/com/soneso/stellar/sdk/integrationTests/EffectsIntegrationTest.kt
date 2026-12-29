package com.soneso.stellar.sdk.integrationTests

import com.soneso.stellar.sdk.ManageDataOperation
import com.soneso.stellar.sdk.horizon.requests.RequestBuilder
import com.soneso.stellar.sdk.horizon.responses.effects.AccountCreatedEffectResponse
import com.soneso.stellar.sdk.horizon.responses.effects.DataCreatedEffectResponse
import com.soneso.stellar.sdk.horizon.responses.effects.EffectResponse
import com.soneso.stellar.sdk.horizon.responses.effects.SignerCreatedEffectResponse
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class EffectsIntegrationTest {

    @Test
    fun testEffectOfTransactionInEveryList() = horizonTest(3.minutes) { server ->
        val keyPair = fundedKeyPairs(1, horizon = server).single()
        val accountId = keyPair.getAccountId()
        val transaction = submit(
            server,
            listOf(ManageDataOperation.forString("soneso", "is super")),
            source = server.loadAccount(accountId),
            signers = listOf(keyPair)
        )
        readIngested { server.transactions().transaction(transaction.hash) }

        val byAccount = server.effects().forAccount(accountId).order(RequestBuilder.Order.DESC).execute().records
        assertEquals(listOf("data_created", "signer_created", "account_created"), byAccount.map { it.type })
        val dataCreated = assertIs<DataCreatedEffectResponse>(byAccount[0])
        assertEquals("soneso", dataCreated.name)
        assertEquals(Base64.encode("is super".encodeToByteArray()), dataCreated.value)
        val signerCreated = assertIs<SignerCreatedEffectResponse>(byAccount[1])
        assertEquals(accountId, signerCreated.publicKey)
        assertEquals(1, signerCreated.weight)
        assertIs<AccountCreatedEffectResponse>(byAccount[2])

        val operationId = server.operations().forTransaction(transaction.hash).execute().records.single().id
        // The cursor stands before the first effect of the operation, so effects of other transactions in
        // the ledger do not matter.
        val byLedger = server.effects().forLedger(transaction.ledger).cursor("$operationId-0").limit(1)
        for (request in listOf(
            server.effects().forOperation(operationId.toLong()),
            server.effects().forTransaction(transaction.hash),
            byLedger
        )) {
            assertEquals(listOf(dataCreated.id), request.execute().records.map { it.id })
        }
    }

    @Test
    fun testNewestEffectsOfNetwork() = horizonTest(1.minutes) { server ->
        val limit = 200
        val firstPage = server.effects().order(RequestBuilder.Order.DESC).limit(limit).execute()
        val secondPage = assertNotNull(firstPage.getNextPage<EffectResponse>(server.httpClient))
        assertEquals(limit, firstPage.records.size)
        assertEquals(limit, secondPage.records.size)

        // Effect IDs are padded with zeros, so their text order is their order in the history.
        (firstPage.records + secondPage.records).map { it.id }.zipWithNext { newer, older ->
            assertTrue(older < newer, "$older follows $newer")
        }
    }
}
