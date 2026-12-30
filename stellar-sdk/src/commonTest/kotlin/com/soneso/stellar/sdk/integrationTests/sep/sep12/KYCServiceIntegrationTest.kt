// Copyright 2025 Soneso. All rights reserved.
// Use of this source code is governed by a license that can be
// found in the LICENSE file.

package com.soneso.stellar.sdk.integrationTests.sep.sep12

import com.soneso.stellar.sdk.integrationTests.liveTest
import com.soneso.stellar.sdk.integrationTests.sep.ANCHOR_DOMAIN
import com.soneso.stellar.sdk.integrationTests.sep.logInAtAnchor
import com.soneso.stellar.sdk.sep.sep09.FinancialAccountKYCFields
import com.soneso.stellar.sdk.sep.sep09.NaturalPersonKYCFields
import com.soneso.stellar.sdk.sep.sep09.StandardKYCFields
import com.soneso.stellar.sdk.sep.sep10.WebAuth
import com.soneso.stellar.sdk.sep.sep12.CustomerStatus
import com.soneso.stellar.sdk.sep.sep12.FieldStatus
import com.soneso.stellar.sdk.sep.sep12.GetCustomerInfoRequest
import com.soneso.stellar.sdk.sep.sep12.KYCService
import com.soneso.stellar.sdk.sep.sep12.PutCustomerInfoRequest
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class KYCServiceIntegrationTest {

    @Test
    fun testCustomerFromFirstDataToDeletion() = liveTest(2.minutes) {
        val login = WebAuth.createDefaultHttpClient().use { logInAtAnchor(it) }
        val service = KYCService.fromDomain(ANCHOR_DOMAIN)
        val request = GetCustomerInfoRequest(login.token)

        val start = service.getCustomerInfo(request)
        assertEquals(CustomerStatus.NEEDS_INFO, start.status)
        assertTrue(start.fields.orEmpty().isNotEmpty(), "The anchor asks for no field")

        val firstFields = NaturalPersonKYCFields(
            firstName = "Jane",
            financialAccountKYCFields = FinancialAccountKYCFields(bankAccountNumber = "123456789")
        )
        val firstData = PutCustomerInfoRequest(login.token, kycFields = StandardKYCFields(firstFields))
        val customerId = service.putCustomerInfo(firstData).id

        val moreFields = NaturalPersonKYCFields(lastName = "Doe", emailAddress = "jane.doe@example.com")
        val update = PutCustomerInfoRequest(
            login.token,
            id = customerId,
            kycFields = StandardKYCFields(moreFields)
        )
        assertEquals(customerId, service.putCustomerInfo(update).id)

        val customer = service.getCustomerInfo(request)
        assertEquals(customerId, customer.id)
        assertEquals(CustomerStatus.ACCEPTED, customer.status)
        assertEquals(
            (firstFields.fields().keys + moreFields.fields().keys).associateWith { FieldStatus.ACCEPTED },
            customer.providedFields?.mapValues { it.value.status }
        )

        assertEquals(customerId, service.putCustomerInfo(firstData).id)
        assertEquals(customer, service.getCustomerInfo(request))

        val deletion = service.deleteCustomer(login.keyPair.getAccountId(), jwt = login.token)
        assertEquals(HttpStatusCode.OK, deletion.status)
        val deleted = service.getCustomerInfo(request)
        assertEquals(CustomerStatus.NEEDS_INFO, deleted.status)
        assertEquals(start.fields, deleted.fields)
    }
}
