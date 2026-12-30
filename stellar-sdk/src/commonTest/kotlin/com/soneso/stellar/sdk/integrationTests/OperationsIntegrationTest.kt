package com.soneso.stellar.sdk.integrationTests

import com.soneso.stellar.sdk.AccountMergeOperation
import com.soneso.stellar.sdk.AssetTypeCreditAlphaNum12
import com.soneso.stellar.sdk.AssetTypeCreditAlphaNum4
import com.soneso.stellar.sdk.AssetTypeNative
import com.soneso.stellar.sdk.BeginSponsoringFutureReservesOperation
import com.soneso.stellar.sdk.BumpSequenceOperation
import com.soneso.stellar.sdk.ChangeTrustOperation
import com.soneso.stellar.sdk.ClaimPredicate
import com.soneso.stellar.sdk.Claimant
import com.soneso.stellar.sdk.CreateAccountOperation
import com.soneso.stellar.sdk.CreateClaimableBalanceOperation
import com.soneso.stellar.sdk.CreatePassiveSellOfferOperation
import com.soneso.stellar.sdk.EndSponsoringFutureReservesOperation
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.LiquidityPool
import com.soneso.stellar.sdk.ManageDataOperation
import com.soneso.stellar.sdk.ManageSellOfferOperation
import com.soneso.stellar.sdk.MemoText
import com.soneso.stellar.sdk.MuxedAccount
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.Operation
import com.soneso.stellar.sdk.PaymentOperation
import com.soneso.stellar.sdk.Price
import com.soneso.stellar.sdk.RevokeSponsorshipOperation
import com.soneso.stellar.sdk.SetOptionsOperation
import com.soneso.stellar.sdk.SignerKey
import com.soneso.stellar.sdk.Sponsorship
import com.soneso.stellar.sdk.Transaction
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.horizon.requests.RequestBuilder
import com.soneso.stellar.sdk.horizon.responses.Predicate
import com.soneso.stellar.sdk.horizon.responses.TransactionResponse
import com.soneso.stellar.sdk.horizon.responses.effects.ClaimableBalanceClaimantCreatedEffectResponse
import com.soneso.stellar.sdk.horizon.responses.operations.AccountMergeOperationResponse
import com.soneso.stellar.sdk.horizon.responses.operations.BumpSequenceOperationResponse
import com.soneso.stellar.sdk.horizon.responses.operations.ChangeTrustOperationResponse
import com.soneso.stellar.sdk.horizon.responses.operations.CreateAccountOperationResponse
import com.soneso.stellar.sdk.horizon.responses.operations.CreateClaimableBalanceOperationResponse
import com.soneso.stellar.sdk.horizon.responses.operations.CreatePassiveSellOfferOperationResponse
import com.soneso.stellar.sdk.horizon.responses.operations.EndSponsoringFutureReservesOperationResponse
import com.soneso.stellar.sdk.horizon.responses.operations.ManageSellOfferOperationResponse
import com.soneso.stellar.sdk.horizon.responses.operations.OperationResponse
import com.soneso.stellar.sdk.horizon.responses.operations.RevokeSponsorshipOperationResponse
import com.soneso.stellar.sdk.horizon.responses.operations.SetOptionsOperationResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes
import com.soneso.stellar.sdk.horizon.responses.Asset as AssetFields
import com.soneso.stellar.sdk.horizon.responses.Price as PriceFraction

class OperationsIntegrationTest {

    @Test
    fun testOperationsOfAccount() = horizonTest(5.minutes) { server ->
        val (keyPair, issuer) = fundedKeyPairs(2, horizon = server)
        val mergedKeyPair = KeyPair.random()
        val accountId = keyPair.getAccountId()
        val issuerId = issuer.getAccountId()
        val mergedId = mergedKeyPair.getAccountId()
        val iom = AssetTypeCreditAlphaNum4("IOM", issuerId)
        val stroopsBefore = nativeStroops(server.accounts().account(accountId))

        val account = server.loadAccount(accountId)
        val bumpTo = account.sequenceNumber + 100
        val transaction = submit(
            server,
            listOf(
                CreateAccountOperation(mergedId, "100"),
                SetOptionsOperation(
                    homeDomain = "www.soneso.com",
                    masterKeyWeight = 5,
                    lowThreshold = 1,
                    mediumThreshold = 2,
                    highThreshold = 3
                ),
                ChangeTrustOperation(iom, "1000"),
                ManageSellOfferOperation(AssetTypeNative, iom, "10", Price(2, 1)),
                CreatePassiveSellOfferOperation(AssetTypeNative, iom, "20", Price(5, 2)),
                BumpSequenceOperation(bumpTo)
            ),
            source = account,
            signers = listOf(keyPair),
            memo = MemoText("operations")
        )
        assertEquals("text", transaction.memoType)
        assertEquals("operations", transaction.memoValue)

        // The network refuses to merge an account in the ledger that created it.
        val mergedAccount = readIngested { server.loadAccount(mergedId) }
        val muxedSource = MuxedAccount(mergedId, 1234567890UL)
        val muxedDestination = MuxedAccount(accountId, 9919191919UL)
        val mergeTransaction = submit(
            server,
            listOf(AccountMergeOperation(muxedDestination.address).apply { sourceAccount = muxedSource.address }),
            source = mergedAccount,
            signers = listOf(mergedKeyPair)
        )
        readIngested { server.transactions().transaction(mergeTransaction.hash) }

        val operations = server.operations()
            .forTransaction(transaction.hash)
            .order(RequestBuilder.Order.ASC)
            .execute()
            .records
        assertEquals(
            listOf(
                "create_account",
                "set_options",
                "change_trust",
                "manage_sell_offer",
                "create_passive_sell_offer",
                "bump_sequence"
            ),
            operations.map { it.type }
        )
        val xlmFields = AssetFields.native()
        val iomFields = AssetFields("credit_alphanum4", "IOM", issuerId)
        with(assertIs<CreateAccountOperationResponse>(operations[0])) {
            assertEquals(accountId, funder)
            assertEquals(mergedId, this.account)
            assertEquals("100.0000000", startingBalance)
        }
        with(assertIs<SetOptionsOperationResponse>(operations[1])) {
            assertEquals("www.soneso.com", homeDomain)
            assertEquals(5, masterKeyWeight)
            assertEquals(1, lowThreshold)
            assertEquals(2, medThreshold)
            assertEquals(3, highThreshold)
        }
        with(assertIs<ChangeTrustOperationResponse>(operations[2])) {
            assertEquals(accountId, trustor)
            assertEquals(issuerId, trustee)
            assertEquals(iomFields, AssetFields(assetType, assetCode, assetIssuer))
            assertEquals("1000.0000000", limit)
        }
        with(assertIs<ManageSellOfferOperationResponse>(operations[3])) {
            assertEquals(0L, offerId)
            assertEquals(xlmFields, AssetFields(sellingAssetType, sellingAssetCode, sellingAssetIssuer))
            assertEquals(iomFields, AssetFields(buyingAssetType, buyingAssetCode, buyingAssetIssuer))
            assertEquals("10.0000000", amount)
            assertEquals("2.0000000", price)
            assertEquals(PriceFraction(2, 1), priceR)
        }
        with(assertIs<CreatePassiveSellOfferOperationResponse>(operations[4])) {
            assertEquals(xlmFields, AssetFields(sellingAssetType, sellingAssetCode, sellingAssetIssuer))
            assertEquals(iomFields, AssetFields(buyingAssetType, buyingAssetCode, buyingAssetIssuer))
            assertEquals("20.0000000", amount)
            assertEquals("2.5000000", price)
            assertEquals(PriceFraction(5, 2), priceR)
        }
        assertEquals(bumpTo, assertIs<BumpSequenceOperationResponse>(operations[5]).bumpTo)

        val merge = assertIs<AccountMergeOperationResponse>(
            server.operations().forTransaction(mergeTransaction.hash).execute().records.single()
        )
        assertEquals("account_merge", merge.type)
        assertEquals(mergedId, merge.account)
        assertEquals(muxedSource.address, merge.accountMuxed)
        assertEquals("1234567890", merge.accountMuxedId)
        assertEquals(accountId, merge.into)
        assertEquals(muxedDestination.address, merge.intoMuxed)
        assertEquals("9919191919", merge.intoMuxedId)

        val firstPage = server.operations()
            .forAccount(accountId)
            .order(RequestBuilder.Order.DESC)
            .limit(4)
            .execute()
        val secondPage = assertNotNull(firstPage.getNextPage<OperationResponse>(server.httpClient))
        assertEquals(4, firstPage.records.size)
        assertEquals(4, secondPage.records.size)
        val ownCreation = assertIs<CreateAccountOperationResponse>(secondPage.records.last())
        assertEquals(accountId, ownCreation.account)
        assertEquals(
            listOf(merge.id) + operations.reversed().map { it.id },
            (firstPage.records + secondPage.records).dropLast(1).map { it.id }
        )

        // A page starts after its cursor, so this one starts with the merge.
        val byLedger = server.operations()
            .forLedger(mergeTransaction.ledger)
            .cursor("${merge.pagingToken.toLong() - 1}")
            .limit(1)
            .execute()
        assertEquals(listOf(merge.id), byLedger.records.map { it.id })
        assertEquals<OperationResponse>(merge, server.operations().operation(merge.id.toLong()))

        val accountAfter = readAccount(server, accountId, mergeTransaction.ledger)
        assertEquals("www.soneso.com", accountAfter.homeDomain)
        assertEquals(5, accountAfter.signers.single().weight)
        assertEquals(1, accountAfter.thresholds.lowThreshold)
        assertEquals(2, accountAfter.thresholds.medThreshold)
        assertEquals(3, accountAfter.thresholds.highThreshold)
        assertEquals(bumpTo, accountAfter.sequenceNumber)
        // The 100 XLM of the merged account came from this one and return without the fee of the merge.
        assertEquals(
            stroopsBefore - transaction.feeCharged - mergeTransaction.feeCharged,
            nativeStroops(accountAfter)
        )
        assertNotFound { server.accounts().account(mergedId) }
    }

    @Test
    fun testSponsorshipAndRevocation() = horizonTest(5.minutes) { server ->
        val sponsorKeyPair = fundedKeyPairs(1, horizon = server).single()
        val sponsoredKeyPair = KeyPair.random()
        val sponsorId = sponsorKeyPair.getAccountId()
        val sponsoredId = sponsoredKeyPair.getAccountId()
        val claimantId = KeyPair.random().getAccountId()
        val token = AssetTypeCreditAlphaNum12("TOKEN", sponsorId)
        val dataName = "soneso"
        val hashSigner = SignerKey.hashX(Util.hash("preimage".encodeToByteArray()))
        val keySigner = SignerKey.ed25519PublicKey(KeyPair.random().getAccountId())
        val predicate = ClaimPredicate.Or(
            ClaimPredicate.Unconditional,
            ClaimPredicate.BeforeAbsoluteTime(2_000_000_000)
        )

        val sponsor = server.loadAccount(sponsorId)
        val sponsorship = submit(
            server,
            listOf(
                BeginSponsoringFutureReservesOperation(sponsoredId),
                CreateAccountOperation(sponsoredId, "10"),
                ManageDataOperation.forString(dataName, "is super").apply { sourceAccount = sponsoredId },
                ChangeTrustOperation(token, "1000").apply { sourceAccount = sponsoredId },
                PaymentOperation(sponsoredId, token, "100"),
                ManageSellOfferOperation(token, AssetTypeNative, "10", Price(1, 1))
                    .apply { sourceAccount = sponsoredId },
                CreateClaimableBalanceOperation(AssetTypeNative, "2", listOf(Claimant(claimantId, predicate)))
                    .apply { sourceAccount = sponsoredId },
                SetOptionsOperation(signer = hashSigner, signerWeight = 1).apply { sourceAccount = sponsoredId },
                SetOptionsOperation(signer = keySigner, signerWeight = 1).apply { sourceAccount = sponsoredId },
                EndSponsoringFutureReservesOperation().apply { sourceAccount = sponsoredId }
            ),
            source = sponsor,
            signers = listOf(sponsorKeyPair, sponsoredKeyPair)
        )
        val balanceId = assertNotNull(sponsorship.getCreatedClaimableBalanceId(operationIndex = 6))

        // Checks who carries the reserves after [transaction]. The offer and the claimable balance name the
        // sponsor in each case; the account, its data entry, its trustline and its added signers name
        // [entrySponsor].
        suspend fun assertSponsors(
            transaction: TransactionResponse,
            entrySponsor: String?,
            numSponsored: Int,
            numSponsoring: Int
        ) {
            val sponsoredAccount = readAccount(server, sponsoredId, transaction.ledger)
            assertEquals(entrySponsor, sponsoredAccount.sponsor)
            assertEquals(numSponsored, sponsoredAccount.numSponsored)
            assertEquals(0, sponsoredAccount.numSponsoring)
            assertEquals(entrySponsor, assertNotNull(balanceOf(sponsoredAccount, token)).sponsor)
            assertEquals(
                mapOf(
                    sponsoredId to null,
                    hashSigner.encodeSignerKey() to entrySponsor,
                    keySigner.encodeSignerKey() to entrySponsor
                ),
                sponsoredAccount.signers.associate { it.key to it.sponsor }
            )
            assertEquals(entrySponsor, server.accounts().accountData(sponsoredId, dataName).sponsor)

            val sponsorAccount = readAccount(server, sponsorId, transaction.ledger)
            assertEquals(numSponsoring, sponsorAccount.numSponsoring)
            assertEquals(0, sponsorAccount.numSponsored)
            assertEquals(sponsorId, server.offers().forAccount(sponsoredId).execute().records.single().sponsor)
            assertEquals(sponsorId, server.claimableBalances().claimableBalance(balanceId).sponsor)
        }

        // Two entries for the account, one each for data, trustline, offer and both signers. The claimable
        // balance counts one for its claimant, only at the sponsor.
        assertSponsors(sponsorship, entrySponsor = sponsorId, numSponsored = 7, numSponsoring = 8)

        val predicateFields = Predicate(
            or = listOf(
                Predicate(unconditional = true),
                Predicate(absBefore = "2033-05-18T03:33:20Z", absBeforeEpoch = "2000000000")
            )
        )
        val balance = server.claimableBalances().claimableBalance(balanceId)
        assertEquals(predicateFields, balance.claimants.single().predicate)
        val balanceCreation = server.operations().forTransaction(sponsorship.hash).execute().records
            .filterIsInstance<CreateClaimableBalanceOperationResponse>().single()
        assertEquals(predicateFields, balanceCreation.claimants.single().predicate)
        assertEquals(sponsorId, balanceCreation.sponsor)
        val claimantCreation = server.effects().forAccount(claimantId).execute().records
            .filterIsInstance<ClaimableBalanceClaimantCreatedEffectResponse>().single()
        assertEquals(predicateFields, claimantCreation.predicate)

        val revocation = submit(
            server,
            listOf(
                Sponsorship.Account(sponsoredId),
                Sponsorship.Data(sponsoredId, dataName),
                Sponsorship.TrustLine(sponsoredId, token),
                Sponsorship.Signer(sponsoredId, hashSigner),
                Sponsorship.Signer(sponsoredId, keySigner)
            ).map { RevokeSponsorshipOperation(it) },
            source = sponsor,
            signers = listOf(sponsorKeyPair)
        )
        // The offer and the claimant of the balance remain.
        assertSponsors(revocation, entrySponsor = null, numSponsored = 1, numSponsoring = 2)
    }

    @Test
    fun testPoolShareSponsorshipAndRefusals() = horizonTest(5.minutes) { server ->
        val sponsorKeyPair = fundedKeyPairs(1, horizon = server).single()
        val sponsoredKeyPair = KeyPair.random()
        val sponsorId = sponsorKeyPair.getAccountId()
        val sponsoredId = sponsoredKeyPair.getAccountId()
        val rich = AssetTypeCreditAlphaNum4("RICH", sponsorId)
        val pool = LiquidityPool(AssetTypeNative, rich)
        val poolId = pool.getLiquidityPoolId()

        val sponsor = server.loadAccount(sponsorId)
        val sponsorship = submit(
            server,
            listOf(
                BeginSponsoringFutureReservesOperation(sponsoredId),
                CreateAccountOperation(sponsoredId, "10"),
                ChangeTrustOperation(rich, "1000").apply { sourceAccount = sponsoredId },
                ChangeTrustOperation(liquidityPool = pool).apply { sourceAccount = sponsoredId },
                EndSponsoringFutureReservesOperation().apply { sourceAccount = sponsoredId }
            ),
            source = sponsor,
            signers = listOf(sponsorKeyPair, sponsoredKeyPair)
        )
        // Horizon does not name the sponsor of a pool share trustline, but counts it: two entries for the
        // account, one for the trustline of RICH and two for the pool shares.
        assertEquals(5, readAccount(server, sponsoredId, sponsorship.ledger).numSponsored)

        val poolShare = RevokeSponsorshipOperation(Sponsorship.TrustLine.forLiquidityPool(sponsoredId, poolId))
        val revocation = submit(server, listOf(poolShare), sponsor, listOf(sponsorKeyPair))
        assertEquals(3, readAccount(server, sponsoredId, revocation.ledger).numSponsored)
        assertEquals(poolShare, decodedOperation(revocation))
        val revocationRecord = assertIs<RevokeSponsorshipOperationResponse>(
            server.operations().forTransaction(revocation.hash).execute().records.single()
        )
        assertEquals(poolId, revocationRecord.trustlineLiquidityPoolId)
        assertEquals(sponsoredId, revocationRecord.trustlineAccountId)
        assertNull(revocationRecord.trustlineAsset)

        // No account can hold a signer with an empty payload.
        val emptyPayload = RevokeSponsorshipOperation(
            Sponsorship.Signer(sponsorId, SignerKey.ed25519SignedPayload(sponsorId, ByteArray(0)))
        )
        val revocationRefusal = submitRefused(server, listOf(emptyPayload), sponsor, listOf(sponsorKeyPair))
        assertEquals(ResultCodes("tx_failed", listOf("op_does_not_exist")), revocationRefusal.codes)
        val failedRevocation = readIngested { server.transactions().transaction(revocationRefusal.transactionHash) }
        assertFalse(failedRevocation.successful)
        assertEquals(emptyPayload, decodedOperation(failedRevocation))

        val end = EndSponsoringFutureReservesOperation()
        val endRefusal = submitRefused(server, listOf(end), sponsor, listOf(sponsorKeyPair))
        assertEquals(ResultCodes("tx_failed", listOf("op_not_sponsored")), endRefusal.codes)
        readIngested { server.transactions().transaction(endRefusal.transactionHash) }
        val failedEnd = assertIs<EndSponsoringFutureReservesOperationResponse>(
            server.operations()
                .forTransaction(endRefusal.transactionHash)
                .includeFailed(true)
                .execute()
                .records
                .single()
        )
        assertFalse(failedEnd.transactionSuccessful)
        assertNull(failedEnd.beginSponsor)
        assertEquals(sponsorId, failedEnd.sourceAccount)
    }

    /** The only operation in the envelope of [response]. */
    private fun decodedOperation(response: TransactionResponse): Operation =
        Transaction.fromEnvelopeXdr(response.envelopeXdr, Network.TESTNET).operations.single()
}
