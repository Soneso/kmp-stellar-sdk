package com.soneso.stellar.sdk.integrationTests.sep.sep02

import com.soneso.stellar.sdk.integrationTests.liveTest
import com.soneso.stellar.sdk.sep.sep02.FederationResponse
import com.soneso.stellar.sdk.sep.sep02.FederationService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

class FederationServiceIntegrationTest {

    @Test
    fun testResolveAddressAndAccountId() = liveTest(2.minutes) {
        val bob = FederationResponse(
            stellarAddress = "bob*soneso.com",
            accountId = "GBVPKXWMAB3FIUJB6T7LF66DABKKA2ZHRHDOQZ25GBAEFZVHTBPJNOJI",
            memoType = "text",
            memo = "hello memo text"
        )

        assertEquals(bob, FederationService.resolveStellarAddress("bob*soneso.com"))
        assertEquals(bob, FederationService.fromDomain("soneso.com").resolveAccountId(bob.accountId))
    }
}
