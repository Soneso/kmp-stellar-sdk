// Copyright 2026 Soneso. All rights reserved.
// Use of this source code is governed by a license that can be
// found in the LICENSE file.

package com.soneso.stellar.sdk.integrationTests.sep.sep08

import com.soneso.stellar.sdk.*
import com.soneso.stellar.sdk.horizon.HorizonServer
import com.soneso.stellar.sdk.integrationTests.fundTestAccountAndAwaitVisibility
import com.soneso.stellar.sdk.integrationTests.realDelay
import com.soneso.stellar.sdk.sep.sep01.StellarToml
import com.soneso.stellar.sdk.sep.sep08.RegulatedAsset
import com.soneso.stellar.sdk.sep.sep08.Sep08Service
import com.soneso.stellar.sdk.xdr.AccountFlagsXdr
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

/**
 * Checks [Sep08Service.authorizationRequired] against live testnet accounts, with and without
 * the authorization flags that SEP-8 asks of the issuer of a regulated asset.
 *
 * Reference:
 * - SEP-8 Specification: https://github.com/stellar/stellar-protocol/blob/master/ecosystem/sep-0008.md
 */
class Sep08IntegrationTest {

    private val network = Network.TESTNET
    private val horizonUrl = "https://horizon-testnet.stellar.org"
    private val horizonServer = HorizonServer(horizonUrl)

    /**
     * Funds a testnet account via FriendBot and returns once Horizon serves it.
     */
    private suspend fun fundAccount(accountId: String) {
        fundTestAccountAndAwaitVisibility(accountId, horizon = horizonServer)
    }

    /**
     * Sets AUTH_REQUIRED and AUTH_REVOCABLE flags on an issuer account.
     *
     * Loads the account from Horizon, builds and signs a SetOptions transaction
     * with the combined flag value, submits it, and waits for processing.
     */
    private suspend fun setAuthFlags(issuerKeyPair: KeyPair) {
        val issuerId = issuerKeyPair.getAccountId()
        val issuerAccount = horizonServer.accounts().account(issuerId)

        val setFlagsValue = AccountFlagsXdr.AUTH_REQUIRED_FLAG.value or
            AccountFlagsXdr.AUTH_REVOCABLE_FLAG.value

        val transaction = TransactionBuilder(
            sourceAccount = Account(issuerId, issuerAccount.sequenceNumber),
            network = network
        )
            .addOperation(SetOptionsOperation(setFlags = setFlagsValue))
            .setTimeout(TransactionPreconditions.TIMEOUT_INFINITE)
            .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
            .build()

        transaction.sign(issuerKeyPair)

        val response = horizonServer.submitTransaction(transaction.toEnvelopeXdrBase64())
        assertTrue(response.successful, "SetOptions transaction should succeed")

        realDelay(5000)
    }

    /**
     * Verifies that authorizationRequired returns true for an issuer account
     * with AUTH_REQUIRED and AUTH_REVOCABLE flags set.
     *
     * Steps:
     * 1. Generate random keypair for issuer
     * 2. Fund via FriendBot
     * 3. Set AUTH_REQUIRED + AUTH_REVOCABLE flags via SetOptionsOperation
     * 4. Create RegulatedAsset referencing the issuer
     * 5. Call authorizationRequired and assert it returns true
     */
    @Test
    fun testAuthorizationRequiredWithRegulatedIssuer() = runTest(timeout = 180.seconds) {
        val issuerKeyPair = KeyPair.random()
        val issuerId = issuerKeyPair.getAccountId()

        println("Issuer account: $issuerId")

        fundAccount(issuerId)
        setAuthFlags(issuerKeyPair)

        // Verify flags were set on the account
        val updatedAccount = horizonServer.accounts().account(issuerId)
        assertTrue(updatedAccount.flags.authRequired, "AUTH_REQUIRED should be set")
        assertTrue(updatedAccount.flags.authRevocable, "AUTH_REVOCABLE should be set")

        val regulatedAsset = RegulatedAsset(
            code = "REG",
            issuer = issuerId,
            approvalServer = "https://example.com/tx_approve"
        )

        val emptyToml = StellarToml.parse("")
        val sep08Service = Sep08Service(
            tomlData = emptyToml,
            regulatedAssets = listOf(regulatedAsset),
            network = network,
            horizonServer = horizonServer
        )

        val result = sep08Service.authorizationRequired(regulatedAsset)
        assertTrue(result, "authorizationRequired should return true for regulated issuer")

        println("authorizationRequired correctly returned true for regulated issuer")
    }

    /**
     * Verifies that authorizationRequired returns false for an account
     * without authorization flags.
     *
     * Steps:
     * 1. Generate random keypair
     * 2. Fund via FriendBot (no auth flags set)
     * 3. Create RegulatedAsset referencing the account as issuer
     * 4. Call authorizationRequired and assert it returns false
     */
    @Test
    fun testAuthorizationNotRequiredWithoutFlags() = runTest(timeout = 180.seconds) {
        val keyPair = KeyPair.random()
        val accountId = keyPair.getAccountId()

        println("Account without flags: $accountId")

        fundAccount(accountId)

        // Verify flags are not set
        val account = horizonServer.accounts().account(accountId)
        assertFalse(account.flags.authRequired, "AUTH_REQUIRED should not be set")
        assertFalse(account.flags.authRevocable, "AUTH_REVOCABLE should not be set")

        val regulatedAsset = RegulatedAsset(
            code = "TEST",
            issuer = accountId,
            approvalServer = "https://example.com/tx_approve"
        )

        val emptyToml = StellarToml.parse("")
        val sep08Service = Sep08Service(
            tomlData = emptyToml,
            regulatedAssets = listOf(regulatedAsset),
            network = network,
            horizonServer = horizonServer
        )

        val result = sep08Service.authorizationRequired(regulatedAsset)
        assertFalse(result, "authorizationRequired should return false without auth flags")

        println("authorizationRequired correctly returned false for unregulated issuer")
    }
}
