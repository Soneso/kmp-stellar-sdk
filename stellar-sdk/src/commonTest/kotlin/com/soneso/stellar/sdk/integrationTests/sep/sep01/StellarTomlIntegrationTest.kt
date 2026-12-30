// Copyright 2025 Soneso. All rights reserved.
// Use of this source code is governed by a license that can be
// found in the LICENSE file.

package com.soneso.stellar.sdk.integrationTests.sep.sep01

import com.soneso.stellar.sdk.integrationTests.liveTest
import com.soneso.stellar.sdk.sep.sep01.StellarToml
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.minutes

class StellarTomlIntegrationTest {

    @Test
    fun testStellarTomlAndLinkedCurrency() = liveTest(2.minutes) {
        val stellarToml = StellarToml.fromDomain("soneso.com")

        assertEquals("https://stellarid.io/federation/", stellarToml.generalInformation.federationServer)
        val currencyUrl = "https://soneso.com/.well-known/TESTC.toml"
        assertContains(assertNotNull(stellarToml.currencies).map { it.toml }, currencyUrl)

        val currency = StellarToml.currencyFromUrl(currencyUrl)

        assertEquals("TESTC", currency.code)
        assertEquals("GCPWPTAX6QVJQIQARN2WESISHVLN65D4HAGQECHLCAV22UST3W2Q6QTA", currency.issuer)
    }
}
