// Copyright 2025 Soneso. All rights reserved.
// Use of this source code is governed by a license that can be
// found in the LICENSE file.

package com.soneso.stellar.sdk.integrationTests.sep.sep10

import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.integrationTests.liveTest
import com.soneso.stellar.sdk.integrationTests.sep.ANCHOR_DOMAIN
import com.soneso.stellar.sdk.integrationTests.sep.CLIENT_DOMAIN
import com.soneso.stellar.sdk.integrationTests.sep.assertTokenTimes
import com.soneso.stellar.sdk.integrationTests.sep.signedByClientDomain
import com.soneso.stellar.sdk.sep.sep10.AuthToken
import com.soneso.stellar.sdk.sep.sep10.WebAuth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.minutes

class WebAuthIntegrationTest {

    private val remoteSigningServiceToken =
        "Bearer 7b23fe8428e7fb9b3335ed36c39fb5649d3cd7361af8bf88c2554d62e8ca3017"

    @Test
    fun testLoginWithoutAndWithMemo() = liveTest(2.minutes) {
        WebAuth.createDefaultHttpClient().use { httpClient ->
            val webAuth = WebAuth.fromDomain(ANCHOR_DOMAIN, Network.TESTNET, httpClient)
            val user = KeyPair.random()
            val accountId = user.getAccountId()

            assertClaims(accountId, webAuth.jwtToken(accountId, listOf(user)))

            val memo = 1234567890L
            assertClaims("$accountId:$memo", webAuth.jwtToken(accountId, listOf(user), memo = memo))
        }
    }

    @Test
    fun testLoginWithClientDomain() = liveTest(2.minutes) {
        WebAuth.createDefaultHttpClient().use { httpClient ->
            val webAuth = WebAuth.fromDomain(ANCHOR_DOMAIN, Network.TESTNET, httpClient)
            val user = KeyPair.random()

            val token = webAuth.jwtToken(
                clientAccountId = user.getAccountId(),
                signers = listOf(user),
                clientDomain = CLIENT_DOMAIN,
                clientDomainSigningDelegate = { transaction ->
                    signedByClientDomain(
                        httpClient, remoteSigningServiceToken, "sign-sep-10", "transaction", transaction
                    )
                }
            )

            assertClaims(user.getAccountId(), token)
            assertEquals(CLIENT_DOMAIN, token.clientDomain)
        }
    }

    private fun assertClaims(subject: String, token: AuthToken) {
        assertEquals(subject, token.sub)
        assertEquals("https://$ANCHOR_DOMAIN/auth", token.iss)
        assertTokenTimes(assertNotNull(token.iat), assertNotNull(token.exp))
    }
}
