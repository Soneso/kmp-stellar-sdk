package com.soneso.stellar.sdk.integrationTests

import com.soneso.stellar.sdk.AssetTypeCreditAlphaNum4
import com.soneso.stellar.sdk.ChangeTrustOperation
import com.soneso.stellar.sdk.ClaimClaimableBalanceOperation
import com.soneso.stellar.sdk.ClaimPredicate
import com.soneso.stellar.sdk.ClaimableBalanceId
import com.soneso.stellar.sdk.Claimant
import com.soneso.stellar.sdk.CreateClaimableBalanceOperation
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.PaymentOperation
import com.soneso.stellar.sdk.SetOptionsOperation
import com.soneso.stellar.sdk.StrKey
import com.soneso.stellar.sdk.horizon.responses.Predicate
import com.soneso.stellar.sdk.horizon.responses.effects.ClaimableBalanceClaimantCreatedEffectResponse
import com.soneso.stellar.sdk.horizon.responses.effects.ClaimableBalanceClaimedEffectResponse
import com.soneso.stellar.sdk.horizon.responses.effects.ClaimableBalanceCreatedEffectResponse
import com.soneso.stellar.sdk.horizon.responses.operations.CreateClaimableBalanceOperationResponse
import com.soneso.stellar.sdk.xdr.AccountFlagsXdr
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import com.soneso.stellar.sdk.horizon.responses.Claimant as ClaimantFields

class ClaimableBalanceIntegrationTest {

    @OptIn(ExperimentalTime::class)
    @Test
    fun testClaimableBalanceFromCreationToClaim() = horizonTest(5.minutes) { server ->
        val (issuer, creator, claimer) = fundedKeyPairs(3, horizon = server)
        val creatorId = creator.getAccountId()
        val claimerId = claimer.getAccountId()
        val conditionalId = KeyPair.random().getAccountId()
        val iom = AssetTypeCreditAlphaNum4("IOM", issuer.getAccountId())
        val now = Clock.System.now().epochSeconds
        val relativeSeconds = 600L
        val firstDeadline = now + 3600
        val secondDeadline = now + 7200
        val condition = ClaimPredicate.Or(
            ClaimPredicate.And(
                ClaimPredicate.Not(ClaimPredicate.BeforeRelativeTime(relativeSeconds)),
                ClaimPredicate.BeforeAbsoluteTime(firstDeadline)
            ),
            ClaimPredicate.BeforeAbsoluteTime(secondDeadline)
        )

        // A trustline takes over the clawback flag of the issuer when it is created, and the balance takes it
        // over from the trustline. The network accepts the flag only together with the revocable flag.
        val operations = listOf(
            SetOptionsOperation(
                setFlags = AccountFlagsXdr.AUTH_REVOCABLE_FLAG.value or AccountFlagsXdr.AUTH_CLAWBACK_ENABLED_FLAG.value
            ),
            ChangeTrustOperation(iom, "1000").apply { sourceAccount = creatorId },
            ChangeTrustOperation(iom, "1000").apply { sourceAccount = claimerId },
            PaymentOperation(creatorId, iom, "10"),
            CreateClaimableBalanceOperation(
                iom,
                "2",
                listOf(Claimant(claimerId, ClaimPredicate.Unconditional), Claimant(conditionalId, condition))
            ).apply { sourceAccount = creatorId }
        )
        val creation = submit(
            server,
            operations,
            source = server.loadAccount(issuer.getAccountId()),
            signers = listOf(issuer, creator, claimer)
        )
        val strKeyId = assertNotNull(creation.getCreatedClaimableBalanceId(operations.lastIndex))
        assertTrue(StrKey.isValidClaimableBalance(strKeyId), strKeyId)
        val hexId = ClaimableBalanceId.forId(strKeyId).toPaddedHex()

        val balance = readIngested { server.claimableBalances().claimableBalance(hexId) }
        assertEquals(balance, server.claimableBalances().claimableBalance(strKeyId))
        assertEquals(hexId, balance.id)
        assertEquals("$iom", balance.assetString)
        assertEquals("2.0000000", balance.amount)
        assertEquals(creatorId, balance.sponsor)
        assertTrue(balance.flags.clawbackEnabled)
        assertEquals(creation.ledger, balance.lastModifiedLedger)
        assertEquals(creation.createdAt, balance.lastModifiedTime)
        assertEquals("${creation.ledger}-$hexId", balance.pagingToken)

        fun before(epochSeconds: Long) =
            Predicate(absBefore = "${Instant.fromEpochSeconds(epochSeconds)}", absBeforeEpoch = "$epochSeconds")

        fun claimantsWith(relativeTime: Predicate) = setOf(
            ClaimantFields(claimerId, Predicate(unconditional = true)),
            ClaimantFields(
                conditionalId,
                Predicate(
                    or = listOf(
                        Predicate(and = listOf(Predicate(not = relativeTime), before(firstDeadline))),
                        before(secondDeadline)
                    )
                )
            )
        )
        // The network adds a relative time to the close time of the creating ledger. Horizon takes the
        // claimants of the operation and of its effects from the envelope, where the time is still relative.
        val closeTime = Instant.parse(creation.createdAt).epochSeconds
        assertEquals(claimantsWith(before(closeTime + relativeSeconds)), balance.claimants.toSet())
        val claimantsAsSent = claimantsWith(Predicate(relBefore = "$relativeSeconds"))
        val operation = assertIs<CreateClaimableBalanceOperationResponse>(
            server.operations().forClaimableBalance(hexId).execute().records.single()
        )
        assertEquals(creation.hash, operation.transactionHash)
        assertEquals(claimantsAsSent, operation.claimants.toSet())
        val effects = server.effects().forTransaction(creation.hash).limit(50).execute().records
        assertEquals(hexId, effects.filterIsInstance<ClaimableBalanceCreatedEffectResponse>().single().balanceId)
        val claimantEffects = effects.filterIsInstance<ClaimableBalanceClaimantCreatedEffectResponse>()
        assertEquals(listOf(hexId, hexId), claimantEffects.map { it.balanceId })
        assertEquals(claimantsAsSent, claimantEffects.map { ClaimantFields(it.account, it.predicate) }.toSet())

        for (request in listOf(
            server.claimableBalances().forSponsor(creatorId),
            server.claimableBalances().forClaimant(conditionalId),
            server.claimableBalances().forAsset("credit_alphanum4", iom.code, iom.issuer)
        )) {
            assertEquals(listOf(balance), request.execute().records)
        }
        val transactions = server.transactions().forClaimableBalance(strKeyId).execute().records
        assertEquals(listOf(creation.hash), transactions.map { it.hash })

        val claim = submit(
            server,
            listOf(ClaimClaimableBalanceOperation(strKeyId)),
            source = server.loadAccount(claimerId),
            signers = listOf(claimer)
        )
        val claimerAccount = readIngested(
            atLeast = claim.ledger,
            ledgerOf = { balanceOf(it, iom)?.lastModifiedLedger?.toLong() ?: 0 }
        ) { server.accounts().account(claimerId) }
        assertEquals("2.0000000", balanceOf(claimerAccount, iom)?.balance)
        assertNotFound { server.claimableBalances().claimableBalance(hexId) }
        val claimed = server.effects().forTransaction(claim.hash).execute().records
            .filterIsInstance<ClaimableBalanceClaimedEffectResponse>().single()
        assertEquals(hexId, claimed.balanceId)
        assertEquals(claimerId, claimed.account)
    }
}
