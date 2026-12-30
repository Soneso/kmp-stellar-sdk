package com.soneso.stellar.sdk.integrationTests

import com.soneso.stellar.sdk.AssetTypeCreditAlphaNum4
import com.soneso.stellar.sdk.AssetTypeNative
import com.soneso.stellar.sdk.BeginSponsoringFutureReservesOperation
import com.soneso.stellar.sdk.ChangeTrustOperation
import com.soneso.stellar.sdk.CreateAccountOperation
import com.soneso.stellar.sdk.EndSponsoringFutureReservesOperation
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.ManageDataOperation
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.Operation
import com.soneso.stellar.sdk.SetOptionsOperation
import com.soneso.stellar.sdk.SignerKey
import com.soneso.stellar.sdk.Transaction
import com.soneso.stellar.sdk.horizon.HorizonServer
import com.soneso.stellar.sdk.horizon.responses.AccountResponse
import com.soneso.stellar.sdk.horizon.responses.Page
import com.soneso.stellar.sdk.horizon.responses.TransactionResponse
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

class AccountIntegrationTest {

    /**
     * In one transaction [sponsor] trusts [asset], begins to sponsor [sponsored], creates it with 10 XLM and
     * lets it trust [asset]. After the end of the sponsorship it becomes a signer of the new account with
     * weight 2.
     */
    private suspend fun sponsorAccount(
        server: HorizonServer,
        sponsor: KeyPair,
        sponsored: KeyPair,
        asset: AssetTypeCreditAlphaNum4
    ): TransactionResponse {
        val sponsorId = sponsor.getAccountId()
        val sponsoredId = sponsored.getAccountId()
        return submit(
            server,
            listOf(
                ChangeTrustOperation(asset, "1000"),
                BeginSponsoringFutureReservesOperation(sponsoredId),
                CreateAccountOperation(sponsoredId, "10"),
                ChangeTrustOperation(asset, ChangeTrustOperation.MAX_LIMIT).apply { sourceAccount = sponsoredId },
                EndSponsoringFutureReservesOperation().apply { sourceAccount = sponsoredId },
                SetOptionsOperation(signer = SignerKey.ed25519PublicKey(sponsorId), signerWeight = 2)
                    .apply { sourceAccount = sponsoredId }
            ),
            source = server.loadAccount(sponsorId),
            signers = listOf(sponsor, sponsored)
        )
    }

    @OptIn(ExperimentalTime::class)
    @Test
    fun testAccountDetails() = horizonTest(3.minutes) { server ->
        val (sponsorKeyPair, issuer) = fundedKeyPairs(2, horizon = server)
        val sponsoredKeyPair = KeyPair.random()
        val sponsorId = sponsorKeyPair.getAccountId()
        val sponsoredId = sponsoredKeyPair.getAccountId()
        val iom = AssetTypeCreditAlphaNum4("IOM", issuer.getAccountId())
        val sponsorBefore = server.accounts().account(sponsorId)

        val transaction = sponsorAccount(server, sponsorKeyPair, sponsoredKeyPair, iom)
        val sponsor = readAccount(server, sponsorId, transaction.ledger)
        val sponsored = readAccount(server, sponsoredId, transaction.ledger)

        assertEquals(
            nativeStroops(sponsorBefore) - Operation.toXdrAmount("10") - transaction.feeCharged,
            nativeStroops(sponsor)
        )
        assertEquals(1, sponsor.subentryCount)
        assertEquals(3, sponsor.numSponsoring)
        assertEquals(0, sponsor.numSponsored)
        assertNull(sponsor.sponsor)
        assertEquals(listOf(AccountResponse.Signer(sponsorId, "ed25519_public_key", weight = 1)), sponsor.signers)
        assertEquals(sponsorBefore.sequenceNumber + 1, sponsor.sequenceNumber)
        assertEquals(transaction.ledger, sponsor.sequenceLedger)
        assertEquals(Instant.parse(transaction.createdAt).epochSeconds, sponsor.sequenceTime)

        assertEquals("10.0000000", balanceOf(sponsored, AssetTypeNative)?.balance)
        assertEquals(2, sponsored.subentryCount)
        assertEquals(0, sponsored.numSponsoring)
        assertEquals(3, sponsored.numSponsored)
        assertEquals(sponsorId, sponsored.sponsor)
        assertEquals(
            listOf(
                AccountResponse.Signer(sponsoredId, "ed25519_public_key", weight = 1),
                AccountResponse.Signer(sponsorId, "ed25519_public_key", weight = 2)
            ),
            sponsored.signers.sortedBy { it.weight }
        )
        // An account starts with the ledger of its creation in the upper 32 bits.
        assertEquals(transaction.ledger shl 32, sponsored.sequenceNumber)

        for ((account, limit, trustlineSponsor) in listOf(
            Triple(sponsor, "1000.0000000", null),
            Triple(sponsored, "922337203685.4775807", sponsorId)
        )) {
            val trustline = assertNotNull(balanceOf(account, iom))
            assertEquals("0.0000000", trustline.balance)
            assertEquals(limit, trustline.limit)
            assertEquals(trustlineSponsor, trustline.sponsor)
            assertEquals(AccountResponse.Thresholds(0, 0, 0), account.thresholds)
            assertEquals(
                AccountResponse.Flags(
                    authRequired = false,
                    authRevocable = false,
                    authImmutable = false,
                    authClawbackEnabled = false
                ),
                account.flags
            )
        }
    }

    @Test
    fun testAccountsByAssetSignerAndSponsor() = horizonTest(3.minutes) { server ->
        val (sponsor, issuer) = fundedKeyPairs(2, horizon = server)
        val sponsored = KeyPair.random()
        val sponsorId = sponsor.getAccountId()
        val sponsoredId = sponsored.getAccountId()
        val iom = AssetTypeCreditAlphaNum4("IOM", issuer.getAccountId())
        val transaction = sponsorAccount(server, sponsor, sponsored, iom)
        readAccount(server, sponsoredId, transaction.ledger)

        fun ids(page: Page<AccountResponse>) = page.records.map { it.accountId }
        val both = listOf(sponsorId, sponsoredId).sorted()
        assertEquals(both, ids(server.accounts().forAsset(iom.code, iom.issuer).execute()).sorted())
        assertEquals(both, ids(server.accounts().forSigner(sponsorId).execute()).sorted())
        assertEquals(listOf(sponsoredId), ids(server.accounts().forSponsor(sponsorId).execute()))

        val firstPage = server.accounts().forSigner(sponsorId).limit(1).execute()
        val secondPage = assertNotNull(firstPage.getNextPage<AccountResponse>(server.httpClient))
        assertEquals(1, firstPage.records.size)
        assertEquals(both, (ids(firstPage) + ids(secondPage)).sorted())
        val thirdPage = assertNotNull(secondPage.getNextPage<AccountResponse>(server.httpClient))
        assertEquals(emptyList(), thirdPage.records)
    }

    @Test
    fun testDataEntry() = horizonTest(3.minutes) { server ->
        val keyPair = fundedKeyPairs(1, horizon = server).single()
        val accountId = keyPair.getAccountId()
        val account = server.loadAccount(accountId)
        val name = "soneso"
        val value = "is süper"
        // A single space is a valid name too.
        val entries = listOf(ManageDataOperation.forString(name, value), ManageDataOperation.forString(" ", "v"))

        val creation = submit(server, entries, account, listOf(keyPair))
        val envelope = Transaction.fromEnvelopeXdr(creation.envelopeXdr, Network.TESTNET)
        assertEquals<List<Operation>>(entries, envelope.operations)
        assertEquals(creation.hash, envelope.hashHex())
        val entry = readIngested { server.accounts().accountData(accountId, name) }
        assertContentEquals(value.encodeToByteArray(), entry.decodedValue)
        assertEquals(value, entry.decodedString)

        val deletion = submit(server, listOf(ManageDataOperation(name)), account, listOf(keyPair))
        val accountAfter = readAccount(server, accountId, deletion.ledger)
        assertEquals(setOf(" "), accountAfter.data.keys)
        assertNotFound { server.accounts().accountData(accountId, name) }
    }
}
