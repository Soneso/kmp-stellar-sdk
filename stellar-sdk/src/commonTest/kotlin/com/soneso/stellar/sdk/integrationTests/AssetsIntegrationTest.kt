package com.soneso.stellar.sdk.integrationTests

import com.soneso.stellar.sdk.AssetTypeCreditAlphaNum4
import com.soneso.stellar.sdk.ChangeTrustOperation
import com.soneso.stellar.sdk.PaymentOperation
import com.soneso.stellar.sdk.horizon.responses.AssetResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.minutes

class AssetsIntegrationTest {

    @Test
    fun testAssetByCodeAndIssuer() = horizonTest(3.minutes) { server ->
        val (holder, issuer) = fundedKeyPairs(2, horizon = server)
        val holderId = holder.getAccountId()
        val issuerId = issuer.getAccountId()
        val iom = AssetTypeCreditAlphaNum4("IOM", issuerId)
        val transaction = submit(
            server,
            listOf(
                ChangeTrustOperation(iom),
                PaymentOperation(holderId, iom, "20000").apply { sourceAccount = issuerId }
            ),
            source = server.loadAccount(holderId),
            signers = listOf(holder, issuer)
        )
        readAccount(server, holderId, transaction.ledger)

        val page = server.assets().forAssetCode("IOM").forAssetIssuer(issuerId).execute()
        val asset = page.records.single()
        assertEquals("credit_alphanum4", asset.assetType)
        assertEquals("IOM", asset.assetCode)
        assertEquals(issuerId, asset.assetIssuer)
        assertEquals(
            AssetResponse.Flags(
                authRequired = false,
                authRevocable = false,
                authImmutable = false,
                authClawbackEnabled = false
            ),
            asset.flags
        )
        assertEquals(
            AssetResponse.Accounts(authorized = 1, authorizedToMaintainLiabilities = 0, unauthorized = 0),
            asset.accounts
        )
        assertEquals(
            AssetResponse.Balances(
                authorized = "20000.0000000",
                authorizedToMaintainLiabilities = "0.0000000",
                unauthorized = "0.0000000"
            ),
            asset.balances
        )
        assertEquals(0, asset.numClaimableBalances)
        assertEquals("0.0000000", asset.claimableBalancesAmount)
        assertEquals(0, asset.numLiquidityPools)
        assertEquals("0.0000000", asset.liquidityPoolsAmount)
        assertEquals(0, asset.numContracts)
        assertEquals("0.0000000", asset.contractsAmount)

        val nextPage = assertNotNull(page.getNextPage<AssetResponse>(server.httpClient))
        assertEquals(emptyList(), nextPage.records)
    }
}
