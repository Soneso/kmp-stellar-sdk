// Copyright 2026 Soneso. All rights reserved.
// Use of this source code is governed by a license that can be
// found in the LICENSE file.

package com.soneso.stellar.sdk.integrationTests.sep.sep31

import com.soneso.stellar.sdk.integrationTests.liveTest
import com.soneso.stellar.sdk.integrationTests.sep.ANCHOR_DOMAIN
import com.soneso.stellar.sdk.integrationTests.sep.logInAtAnchor
import com.soneso.stellar.sdk.sep.sep10.WebAuth
import com.soneso.stellar.sdk.sep.sep31.Sep31Service
import com.soneso.stellar.sdk.sep.sep31.exceptions.Sep31TransactionNotFoundException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.minutes

class Sep31ServiceIntegrationTest {

    @Test
    fun testInfoAndUnknownTransaction() = liveTest(2.minutes) {
        val token = WebAuth.createDefaultHttpClient().use { logInAtAnchor(it) }.token
        val service = Sep31Service.fromDomain(ANCHOR_DOMAIN)
        assertEquals("https://$ANCHOR_DOMAIN/sep31", service.serviceUrl)

        // The test anchor offers no asset for SEP-31, so no transaction can be started.
        assertEquals(emptyMap(), service.info(token).receiveAssets)

        val error = assertFailsWith<Sep31TransactionNotFoundException> {
            service.getTransaction("unknown-id", token)
        }
        assertEquals(404, error.statusCode)
    }
}
