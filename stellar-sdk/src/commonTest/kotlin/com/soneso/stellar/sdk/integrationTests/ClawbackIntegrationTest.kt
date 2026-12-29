package com.soneso.stellar.sdk.integrationTests

import com.soneso.stellar.sdk.Account
import com.soneso.stellar.sdk.Asset
import com.soneso.stellar.sdk.AssetTypeCreditAlphaNum4
import com.soneso.stellar.sdk.ChangeTrustOperation
import com.soneso.stellar.sdk.ClaimPredicate
import com.soneso.stellar.sdk.Claimant
import com.soneso.stellar.sdk.ClawbackClaimableBalanceOperation
import com.soneso.stellar.sdk.ClawbackOperation
import com.soneso.stellar.sdk.CreateClaimableBalanceOperation
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.MuxedAccount
import com.soneso.stellar.sdk.PaymentOperation
import com.soneso.stellar.sdk.SetOptionsOperation
import com.soneso.stellar.sdk.SetTrustLineFlagsOperation
import com.soneso.stellar.sdk.horizon.HorizonServer
import com.soneso.stellar.sdk.horizon.responses.AccountResponse
import com.soneso.stellar.sdk.horizon.responses.TransactionResponse
import com.soneso.stellar.sdk.horizon.responses.effects.ClaimableBalanceClawedBackEffectResponse
import com.soneso.stellar.sdk.horizon.responses.effects.TrustlineFlagsUpdatedEffectResponse
import com.soneso.stellar.sdk.horizon.responses.operations.ClawbackOperationResponse
import com.soneso.stellar.sdk.horizon.responses.operations.SetOptionsOperationResponse
import com.soneso.stellar.sdk.xdr.AccountFlagsXdr
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import com.soneso.stellar.sdk.horizon.responses.Asset as AssetFields

class ClawbackIntegrationTest {

    /**
     * Lets [issuer] pay 122.5 [iom] to [holder] and returns the answer. In the same transaction the issuer sets
     * its flags before the trustline exists, because a trustline takes over the clawback flag of the issuer
     * when it is created. The network accepts that flag only together with the revocable flag.
     */
    private suspend fun issueWithClawback(
        server: HorizonServer,
        issuer: KeyPair,
        issuerAccount: Account,
        holder: KeyPair,
        iom: Asset
    ): TransactionResponse = submit(
        server,
        listOf(
            SetOptionsOperation(
                setFlags = AccountFlagsXdr.AUTH_REVOCABLE_FLAG.value or AccountFlagsXdr.AUTH_CLAWBACK_ENABLED_FLAG.value
            ),
            ChangeTrustOperation(iom, "1000").apply { sourceAccount = holder.getAccountId() },
            PaymentOperation(holder.getAccountId(), iom, "122.5")
        ),
        source = issuerAccount,
        signers = listOf(issuer, holder)
    )

    @Test
    fun testClawbackFromAccount() = horizonTest(5.minutes) { server ->
        val (issuer, holder) = fundedKeyPairs(2, horizon = server)
        val issuerId = issuer.getAccountId()
        val holderId = holder.getAccountId()
        val iom = AssetTypeCreditAlphaNum4("IOM", issuerId)
        val issuerAccount = server.loadAccount(issuerId)
        val issuance = issueWithClawback(server, issuer, issuerAccount, holder, iom)

        suspend fun trustlineAfter(transaction: TransactionResponse): AccountResponse.Balance {
            val account = readIngested(
                atLeast = transaction.ledger,
                ledgerOf = { balanceOf(it, iom)?.lastModifiedLedger?.toLong() ?: 0 }
            ) { server.accounts().account(holderId) }
            return assertNotNull(balanceOf(account, iom))
        }

        val muxedHolder = MuxedAccount(holderId, 9919191919UL)
        val clawback = ClawbackOperation(muxedHolder.address, iom, "2.5")
        val clawbackTransaction = submit(server, listOf(clawback), issuerAccount, listOf(issuer))
        val trustline = trustlineAfter(clawbackTransaction)
        assertEquals("120.0000000", trustline.balance)
        assertEquals(true, trustline.isClawbackEnabled)

        val options = server.operations().forTransaction(issuance.hash).execute().records
            .filterIsInstance<SetOptionsOperationResponse>().single()
        assertEquals(setOf("auth_revocable", "auth_clawback_enabled"), options.setFlagStrings?.toSet())
        val operation = assertIs<ClawbackOperationResponse>(
            server.operations().forTransaction(clawbackTransaction.hash).execute().records.single()
        )
        assertEquals(
            AssetFields("credit_alphanum4", "IOM", issuerId),
            AssetFields(operation.assetType, operation.assetCode, operation.assetIssuer)
        )
        assertEquals("2.5000000", operation.amount)
        assertEquals(holderId, operation.from)
        assertEquals(muxedHolder.address, operation.fromMuxed)
        assertEquals("9919191919", operation.fromMuxedId)

        val clearing = submit(
            server,
            listOf(
                SetTrustLineFlagsOperation(
                    holderId,
                    iom,
                    clearFlags = SetTrustLineFlagsOperation.TRUSTLINE_CLAWBACK_ENABLED_FLAG
                )
            ),
            source = issuerAccount,
            signers = listOf(issuer)
        )
        // Horizon leaves the flag out when it is false.
        assertNull(trustlineAfter(clearing).isClawbackEnabled)
        val flagsUpdated = server.effects().forTransaction(clearing.hash).execute().records
            .filterIsInstance<TrustlineFlagsUpdatedEffectResponse>().single()
        assertEquals(holderId, flagsUpdated.trustor)
        assertEquals(false, flagsUpdated.clawbackEnabledFlag)

        assertEquals(
            ResultCodes("tx_failed", listOf("op_not_clawback_enabled")),
            submitRefused(server, listOf(clawback), issuerAccount, listOf(issuer)).codes
        )
    }

    @Test
    fun testClawbackOfClaimableBalance() = horizonTest(5.minutes) { server ->
        val (issuer, holder) = fundedKeyPairs(2, horizon = server)
        val iom = AssetTypeCreditAlphaNum4("IOM", issuer.getAccountId())
        val issuerAccount = server.loadAccount(issuer.getAccountId())
        issueWithClawback(server, issuer, issuerAccount, holder, iom)

        val claimantId = KeyPair.random().getAccountId()
        val creation = submit(
            server,
            listOf(
                CreateClaimableBalanceOperation(iom, "1", listOf(Claimant(claimantId, ClaimPredicate.Unconditional)))
            ),
            source = server.loadAccount(holder.getAccountId()),
            signers = listOf(holder)
        )
        val balanceId = assertNotNull(creation.getCreatedClaimableBalanceId())
        val balance = readIngested { server.claimableBalances().claimableBalance(balanceId) }
        assertEquals("$iom", balance.assetString)
        assertEquals("1.0000000", balance.amount)
        assertTrue(balance.flags.clawbackEnabled)
        assertEquals(listOf(balance), server.claimableBalances().forClaimant(claimantId).execute().records)

        val clawback = submit(
            server,
            listOf(ClawbackClaimableBalanceOperation(balanceId)),
            source = issuerAccount,
            signers = listOf(issuer)
        )
        readIngested { server.transactions().transaction(clawback.hash) }
        assertNotFound { server.claimableBalances().claimableBalance(balanceId) }
        assertEquals(emptyList(), server.claimableBalances().forClaimant(claimantId).execute().records)
        val clawedBack = server.effects().forTransaction(clawback.hash).execute().records
            .filterIsInstance<ClaimableBalanceClawedBackEffectResponse>().single()
        assertEquals(balance.id, clawedBack.balanceId)
    }
}
