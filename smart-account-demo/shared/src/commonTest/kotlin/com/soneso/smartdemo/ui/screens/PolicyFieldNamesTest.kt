package com.soneso.smartdemo.ui.screens

import com.soneso.smartdemo.config.KNOWN_POLICIES
import com.soneso.smartdemo.config.RECOGNIZED_POLICIES
import com.soneso.smartdemo.flows.EditPolicyEntry
import kotlin.test.Test
import kotlin.test.assertEquals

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
}
