package com.soneso.smartdemo.ui.screens

import com.soneso.smartdemo.config.KNOWN_POLICIES
import com.soneso.smartdemo.config.RECOGNIZED_POLICIES
import com.soneso.smartdemo.flows.EditPolicyEntry
import com.soneso.smartdemo.flows.delegatedSigner
import com.soneso.smartdemo.flows.rule
import com.soneso.smartdemo.util.CoordinationRequest
import com.soneso.stellar.sdk.smartaccount.oz.ContextRuleType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class PolicyFieldNamesTest {
    private val spendingLimit = KNOWN_POLICIES.single { it.type == "spending_limit" }

    private val legacySpendingLimit = RECOGNIZED_POLICIES.single { it.name == "Spending Limit (v0.7.0)" }

    private fun attached(id: UInt) = EditPolicyEntry(
        info = legacySpendingLimit,
        label = legacySpendingLimit.name,
        address = legacySpendingLimit.address,
        onChainId = id,
        isOriginal = true
    )

    @Test
    fun addAndEditFormsOfTheSamePolicyKindCarryDistinctNames() {
        val names = listOf("Amount", "Period (days)").flatMap { field ->
            listOf(
                newPolicyFieldName(field, spendingLimit),
                editPolicyFieldName(field, attached(2u)),
                editPolicyFieldName(field, attached(5u))
            )
        }
        assertEquals(
            listOf(
                "Amount, new Spending Limit policy",
                "Amount, Spending Limit (v0.7.0) policy #2",
                "Amount, Spending Limit (v0.7.0) policy #5",
                "Period (days), new Spending Limit policy",
                "Period (days), Spending Limit (v0.7.0) policy #2",
                "Period (days), Spending Limit (v0.7.0) policy #5"
            ),
            names
        )
    }

    @Test
    fun unknownAttachedPolicyIsNamedByItsId() {
        assertEquals("Amount, policy #3", editPolicyFieldName("Amount", attached(3u).copy(info = null)))
    }

    @Test
    fun eachRemoveButtonNamesItsSigner() {
        val address = delegatedSigner(1).address
        assertEquals(
            "Remove signer G-Address ${address.take(6)}...${address.takeLast(6)}",
            removeSignerName(delegatedSigner(1))
        )
    }

    @Test
    fun theControlsOfEachRuleCardNameTheirRule() {
        val first = rule(0u, ContextRuleType.Default, emptyList(), name = "multisig")
        val second = rule(1u, ContextRuleType.Default, emptyList(), name = "")
        assertEquals("Edit Rule #0 multisig", ruleActionName("Edit Rule", first))
        assertEquals("Edit Rule #1", ruleActionName("Edit Rule", second))
    }

    @Test
    fun theButtonsOfTwoPendingRequestsDiffer() {
        fun request(id: String) = CoordinationRequest(
            id = id, smartAccount = "CA", target = "CT", targetFn = "transfer",
            reason = 1, status = "pending", createdAt = 0
        )
        val first = request("3f2a91bc-0001")
        val second = request("7c0d44e1-0002")
        for (action in listOf("Approve", "Reject", "Retry report")) {
            assertNotEquals(requestActionName(action, first), requestActionName(action, second))
        }
        assertEquals("Approve transfer request 3f2a91bc", requestActionName("Approve", first))
    }

    @Test
    fun theButtonsOfTwoApprovedResultsDiffer() {
        val first = "9fd148e88e506e9acb524a6ac83aa7e00ce22c9ff075e9d925fe319ca4be5116"
        val second = "292b798d37e5a5a5ce881e89b1b44bbb390a502f3c7194afb255a688d5e13271"
        for (action in listOf("Copy", "View on Explorer")) {
            assertNotEquals(approvedResultActionName(action, first), approvedResultActionName(action, second))
        }
        assertEquals("Copy transaction 9fd148e8", approvedResultActionName("Copy", first))
    }
}
