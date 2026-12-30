// Copyright 2026 Soneso. All rights reserved.
// Use of this source code is governed by a license that can be
// found in the LICENSE file.

package com.soneso.stellar.sdk.integrationTests.sep.sep08

import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.SetOptionsOperation
import com.soneso.stellar.sdk.integrationTests.fundedKeyPairs
import com.soneso.stellar.sdk.integrationTests.horizonTest
import com.soneso.stellar.sdk.integrationTests.readAccount
import com.soneso.stellar.sdk.integrationTests.submit
import com.soneso.stellar.sdk.sep.sep01.StellarToml
import com.soneso.stellar.sdk.sep.sep08.RegulatedAsset
import com.soneso.stellar.sdk.sep.sep08.Sep08Service
import com.soneso.stellar.sdk.xdr.AccountFlagsXdr
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

class Sep08IntegrationTest {

    @Test
    fun testAuthorizationRequired() = horizonTest(4.minutes) { server ->
        val (regulatedIssuer, openIssuer) = fundedKeyPairs(2, horizon = server)
        val regulatedIssuerId = regulatedIssuer.getAccountId()
        val setFlags = submit(
            server,
            listOf(
                SetOptionsOperation(
                    setFlags = AccountFlagsXdr.AUTH_REQUIRED_FLAG.value or AccountFlagsXdr.AUTH_REVOCABLE_FLAG.value
                )
            ),
            source = server.loadAccount(regulatedIssuerId),
            signers = listOf(regulatedIssuer)
        )
        readAccount(server, regulatedIssuerId, atLeast = setFlags.ledger)

        val assets = listOf(regulatedIssuerId, openIssuer.getAccountId()).map { issuerId ->
            RegulatedAsset(code = "REG", issuer = issuerId, approvalServer = "https://example.com/tx_approve")
        }
        val service = Sep08Service(StellarToml.parse(""), assets, Network.TESTNET, server)

        assertEquals(listOf(true, false), assets.map { service.authorizationRequired(it) })
    }
}
