// Copyright 2025 Soneso. All rights reserved.
// Use of this source code is governed by a license that can be
// found in the LICENSE file.

package com.soneso.stellar.sdk.integrationTests.sep.sep45

import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.integrationTests.TESTNET_RPC_URL
import com.soneso.stellar.sdk.integrationTests.deployContract
import com.soneso.stellar.sdk.integrationTests.fundedKeyPairs
import com.soneso.stellar.sdk.integrationTests.liveTest
import com.soneso.stellar.sdk.integrationTests.sep.ANCHOR_DOMAIN
import com.soneso.stellar.sdk.integrationTests.sep.CLIENT_DOMAIN
import com.soneso.stellar.sdk.integrationTests.sep.assertTokenTimes
import com.soneso.stellar.sdk.integrationTests.sep.signedByClientDomain
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.sep.sep45.Sep45AuthToken
import com.soneso.stellar.sdk.sep.sep45.WebAuthForContracts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes

class Sep45IntegrationTest {

    /** A contract account whose `__check_auth` accepts the signature of [signer]. */
    private class ContractAccount(val contractId: String, val signer: KeyPair)

    private companion object {
        private const val BEARER_TOKEN = "7b23fe8428e7fb9b3335ed36c39fb5649d3cd7361af8bf88c2554d62e8ca3017"

        /** The contract account of both tests. The first test that awaits it deploys it. */
        val contractAccount = CoroutineScope(Dispatchers.Default).async(start = CoroutineStart.LAZY) {
            SorobanServer(TESTNET_RPC_URL).use { server ->
                val admin = fundedKeyPairs(1, rpc = server).single()
                val signer = KeyPair.random()
                val client = deployContract(
                    server,
                    "sep_45_account",
                    source = admin,
                    constructorArgs = listOf(
                        Address(admin.getAccountId()).toSCVal(),
                        Scv.toBytes(signer.getPublicKey())
                    )
                )
                client.close()
                ContractAccount(client.contractId, signer)
            }
        }
    }

    @Test
    fun testLogin() = liveTest(5.minutes) {
        val account = contractAccount.await()
        WebAuthForContracts.createDefaultHttpClient().use { httpClient ->
            val webAuth = WebAuthForContracts.fromDomain(ANCHOR_DOMAIN, Network.TESTNET, httpClient)

            val token = webAuth.jwtToken(account.contractId, listOf(account.signer))

            assertClaims(account.contractId, token)
            assertNull(token.clientDomain)
        }
    }

    @Test
    fun testLoginWithClientDomain() = liveTest(5.minutes) {
        val account = contractAccount.await()
        WebAuthForContracts.createDefaultHttpClient().use { httpClient ->
            val webAuth = WebAuthForContracts.fromDomain(ANCHOR_DOMAIN, Network.TESTNET, httpClient)
            var signingRequests = 0

            val token = webAuth.jwtToken(
                clientAccountId = account.contractId,
                signers = listOf(account.signer),
                clientDomain = CLIENT_DOMAIN,
                clientDomainSigningDelegate = { entry ->
                    signingRequests++
                    signedByClientDomain(
                        httpClient, "Bearer $BEARER_TOKEN", "sign-sep-45", "authorization_entry", entry
                    )
                }
            )

            assertClaims(account.contractId, token)
            assertEquals(CLIENT_DOMAIN, token.clientDomain)
            assertEquals(1, signingRequests)
        }
    }

    private fun assertClaims(contractId: String, token: Sep45AuthToken) {
        assertEquals(contractId, token.account)
        // SEP-45 calls the claim a URI. The Anchor Platform writes the bare home domain.
        assertEquals(ANCHOR_DOMAIN, token.issuer)
        assertTokenTimes(token.issuedAt, token.expiresAt)
    }
}
