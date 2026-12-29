package com.soneso.stellar.sdk.integrationTests

import com.soneso.stellar.sdk.AllowTrustOperation
import com.soneso.stellar.sdk.AssetTypeCreditAlphaNum12
import com.soneso.stellar.sdk.AssetTypeCreditAlphaNum4
import com.soneso.stellar.sdk.AssetTypeNative
import com.soneso.stellar.sdk.ChangeTrustOperation
import com.soneso.stellar.sdk.ManageSellOfferOperation
import com.soneso.stellar.sdk.PaymentOperation
import com.soneso.stellar.sdk.Price
import com.soneso.stellar.sdk.SetOptionsOperation
import com.soneso.stellar.sdk.SetTrustLineFlagsOperation
import com.soneso.stellar.sdk.horizon.responses.AccountResponse
import com.soneso.stellar.sdk.horizon.responses.TransactionResponse
import com.soneso.stellar.sdk.xdr.AccountFlagsXdr
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class TrustIntegrationTest {

    @Test
    fun testAuthorizationOfTrustline() = horizonTest(5.minutes) { server ->
        val (issuerKeyPair, holderKeyPair) = fundedKeyPairs(2, horizon = server)
        val issuerId = issuerKeyPair.getAccountId()
        val holderId = holderKeyPair.getAccountId()
        val asset = AssetTypeCreditAlphaNum12("REGULATED", issuerId)
        val issuer = server.loadAccount(issuerId)
        val payment = PaymentOperation(holderId, asset, "100")

        suspend fun assertPaymentRefused() = assertEquals(
            ResultCodes("tx_failed", listOf("op_not_authorized")),
            submitRefused(server, listOf(payment), issuer, listOf(issuerKeyPair)).codes
        )

        // Checks the trustline after [transaction] and the amounts the holder offers.
        suspend fun assertTrustline(
            transaction: TransactionResponse,
            balance: String,
            isAuthorized: Boolean,
            isAuthorizedToMaintainLiabilities: Boolean,
            offers: List<String>
        ) {
            val holder = readIngested(
                atLeast = transaction.ledger,
                ledgerOf = { balanceOf(it, asset)?.lastModifiedLedger?.toLong() ?: 0 }
            ) { server.accounts().account(holderId) }
            val trustline = assertNotNull(balanceOf(holder, asset))
            assertEquals(balance, trustline.balance)
            assertEquals(isAuthorized, trustline.isAuthorized)
            assertEquals(isAuthorizedToMaintainLiabilities, trustline.isAuthorizedToMaintainLiabilities)
            assertEquals(offers, server.offers().forAccount(holderId).execute().records.map { it.amount })
        }

        val trust = submit(
            server,
            listOf(
                SetOptionsOperation(
                    setFlags = AccountFlagsXdr.AUTH_REQUIRED_FLAG.value or AccountFlagsXdr.AUTH_REVOCABLE_FLAG.value
                ),
                ChangeTrustOperation(asset, "1000").apply { sourceAccount = holderId }
            ),
            source = issuer,
            signers = listOf(issuerKeyPair, holderKeyPair)
        )
        val flags = readAccount(server, issuerId, trust.ledger).flags
        assertTrue(flags.authRequired)
        assertTrue(flags.authRevocable)
        assertPaymentRefused()
        assertTrustline(
            trust,
            balance = "0.0000000",
            isAuthorized = false,
            isAuthorizedToMaintainLiabilities = false,
            offers = emptyList()
        )

        val authorization = submit(
            server,
            listOf(
                SetTrustLineFlagsOperation(
                    holderId,
                    asset,
                    setFlags = SetTrustLineFlagsOperation.AUTHORIZED_FLAG
                ),
                payment,
                ManageSellOfferOperation(asset, AssetTypeNative, "40", Price(1, 1)).apply { sourceAccount = holderId }
            ),
            source = issuer,
            signers = listOf(issuerKeyPair, holderKeyPair)
        )
        // Horizon reports full authorization as both.
        assertTrustline(
            authorization,
            balance = "100.0000000",
            isAuthorized = true,
            isAuthorizedToMaintainLiabilities = true,
            offers = listOf("40.0000000")
        )

        val restriction = submit(
            server,
            listOf(
                AllowTrustOperation(
                    holderId,
                    "REGULATED",
                    SetTrustLineFlagsOperation.AUTHORIZED_TO_MAINTAIN_LIABILITIES_FLAG
                )
            ),
            source = issuer,
            signers = listOf(issuerKeyPair)
        )
        assertPaymentRefused()
        assertTrustline(
            restriction,
            balance = "100.0000000",
            isAuthorized = false,
            isAuthorizedToMaintainLiabilities = true,
            offers = listOf("40.0000000")
        )

        val revocation = submit(
            server,
            listOf(
                SetTrustLineFlagsOperation(
                    holderId,
                    asset,
                    clearFlags = SetTrustLineFlagsOperation.AUTHORIZED_TO_MAINTAIN_LIABILITIES_FLAG
                )
            ),
            source = issuer,
            signers = listOf(issuerKeyPair)
        )
        assertTrustline(
            revocation,
            balance = "100.0000000",
            isAuthorized = false,
            isAuthorizedToMaintainLiabilities = false,
            offers = emptyList()
        )
    }

    @Test
    fun testLimitOfEmptyTrustline() = horizonTest(3.minutes) { server ->
        val (issuer, holder) = fundedKeyPairs(2, horizon = server)
        val holderId = holder.getAccountId()
        val asset = AssetTypeCreditAlphaNum4("IOM", issuer.getAccountId())
        val source = server.loadAccount(holderId)

        suspend fun trustlineAfterChange(limit: String): AccountResponse.Balance? {
            val transaction = submit(server, listOf(ChangeTrustOperation(asset, limit)), source, listOf(holder))
            return balanceOf(readAccount(server, holderId, transaction.ledger), asset)
        }
        assertEquals("1000.0000000", trustlineAfterChange("1000")?.limit)
        assertEquals("500.0000000", trustlineAfterChange("500")?.limit)
        assertNull(trustlineAfterChange("0"))
    }
}
