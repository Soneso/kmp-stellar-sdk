package com.soneso.smartdemo.flows

import com.soneso.stellar.sdk.smartaccount.core.SmartAccountBuilders
import com.soneso.stellar.sdk.smartaccount.oz.ContextRuleType
import com.soneso.stellar.sdk.smartaccount.oz.ParsedContextRule
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SignerRequirementTest {

    private val token = ContextRuleType.CallContract("CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC")
    private val otherContract = ContextRuleType.CallContract("CB26VN37RCVNTHJZDEPK6IRO2MMTS3Z2IEO5JD5BINY2OOJ5KKJG7NKY")
    private val connected = passkeySigner(1)
    private val stored = passkeySigner(2)
    private val unknown = passkeySigner(3)
    private val account = delegatedSigner(4)
    private val connectedId = SmartAccountBuilders.getCredentialIdStringFromSigner(connected)!!
    private val storedId = SmartAccountBuilders.getCredentialIdStringFromSigner(stored)!!

    private class Source(
        private val rules: List<ParsedContextRule>,
        private val ledger: Long = 100,
        private val stored: Set<String> = emptySet(),
        private val unreadable: Set<String> = emptySet()
    ) : SignerSource {
        var ledgerReads = 0
        override suspend fun contextRules(): List<ParsedContextRule> = rules
        override suspend fun latestLedger(): Long = ledger.also { ledgerReads++ }
        override suspend fun isStored(credentialId: String): Boolean {
            if (credentialId in unreadable) throw IllegalStateException("storage locked")
            return credentialId in stored
        }
    }

    @Test
    fun theOnlyMatchingPolicyFreeRuleRequiresEveryOneOfItsSigners() {
        val rules = listOf(
            rule(0u, ContextRuleType.Default, listOf(connected, stored), name = "Default"),
            rule(1u, otherContract, listOf(unknown))
        )
        assertEquals(
            SignerRequirement(0u, "Default", listOf(connected, stored)),
            signerRequirementFor(rules, token, latestLedger = 100)
        )
    }

    @Test
    fun aRuleWithPoliciesRequiresNothingBeforehand() {
        val rules = listOf(rule(0u, ContextRuleType.Default, listOf(connected, stored), policies = listOf("CPOLICY")))
        assertNull(signerRequirementFor(rules, token, latestLedger = 100))
    }

    @Test
    fun severalMatchingRulesRequireNothingBeforehand() {
        val rules = listOf(
            rule(0u, ContextRuleType.Default, listOf(connected)),
            rule(1u, token, listOf(connected, stored))
        )
        assertNull(signerRequirementFor(rules, token, latestLedger = 100))
    }

    @Test
    fun aRuleExpiredBeforeTheLatestLedgerDoesNotMatch() {
        val rules = listOf(
            rule(0u, ContextRuleType.Default, listOf(connected)),
            rule(1u, token, listOf(connected, stored), validUntil = 99u)
        )
        assertEquals(SignerRequirement(0u, "Rule 0", listOf(connected)), signerRequirementFor(rules, token, latestLedger = 100))
        // Valid until the latest ledger still authorizes in it.
        assertNull(signerRequirementFor(rules, token, latestLedger = 99))
        // Without a ledger no rule counts as expired.
        assertNull(signerRequirementFor(rules, token, latestLedger = null))
    }

    @Test
    fun onlyTheConnectedPasskeyMaySkipTheDialog() {
        assertTrue(isConnectedPasskeyOnly(emptyList(), connectedId))
        assertTrue(isConnectedPasskeyOnly(listOf(connected), connectedId))
        assertFalse(isConnectedPasskeyOnly(listOf(stored), connectedId))
        assertFalse(isConnectedPasskeyOnly(listOf(account), connectedId))
        assertFalse(isConnectedPasskeyOnly(listOf(connected, stored), connectedId))
        assertFalse(isConnectedPasskeyOnly(listOf(connected), null))
        // Without a connected passkey the SDK refuses the single-passkey path.
        assertFalse(isConnectedPasskeyOnly(emptyList(), null))
    }

    @Test
    fun onlyAnEmptyListWithoutAConnectedPasskeyNeedsAPasskeyConnection() {
        assertTrue(needsPasskeyConnection(emptyList(), null))
        assertFalse(needsPasskeyConnection(listOf(account), null))
        assertFalse(needsPasskeyConnection(emptyList(), connectedId))
    }

    @Test
    fun theDialogPreselectsTheConnectedPasskeyAndTheRequiredSignersTheDemoCanSignWith() {
        val requirement = SignerRequirement(0u, "Default", listOf(connected, stored, unknown, account))
        val selection = initialSignerSelection(
            signers = listOf(connected, stored, unknown, account),
            requirement = requirement,
            storedCredentialIds = setOf(storedId),
            connectedCredentialId = connectedId,
            connectedWalletAddress = account.address
        )
        assertEquals(setOf(connected.uniqueKey, stored.uniqueKey, account.uniqueKey), selection)
        assertEquals(listOf(unknown), missingRequiredSigners(requirement, selection))
        assertFalse(canConfirmSignerSelection(requirement, selection))
        assertTrue(canConfirmSignerSelection(requirement, selection + unknown.uniqueKey))
    }

    @Test
    fun withoutARequirementOnlyTheConnectedPasskeyIsPreselected() {
        val selection = initialSignerSelection(
            signers = listOf(connected, stored, account),
            requirement = null,
            storedCredentialIds = setOf(storedId),
            connectedCredentialId = connectedId,
            connectedWalletAddress = account.address
        )
        assertEquals(setOf(connected.uniqueKey), selection)
        assertTrue(canConfirmSignerSelection(null, selection))
        assertFalse(canConfirmSignerSelection(null, emptySet()))
    }

    @Test
    fun loadingReadsTheRulesOnceAndTheStoredRequiredPasskeys() = runTest {
        val source = Source(
            rules = listOf(rule(0u, ContextRuleType.Default, listOf(connected, stored, unknown), name = "Default")),
            stored = setOf(storedId),
            unreadable = setOf(SmartAccountBuilders.getCredentialIdStringFromSigner(unknown)!!)
        )
        val choice = loadSignerChoice(token, source)
        assertEquals(listOf(connected, stored, unknown), choice.signers)
        assertEquals(SignerRequirement(0u, "Default", listOf(connected, stored, unknown)), choice.requirement)
        // An unreadable entry counts as not stored.
        assertEquals(setOf(storedId), choice.storedCredentialIds)
        assertEquals(1, source.ledgerReads)
    }

    @Test
    fun aLedgerReadFailurePropagates() = runTest {
        val source = object : SignerSource {
            override suspend fun contextRules() = listOf(rule(0u, ContextRuleType.Default, listOf(connected)))
            override suspend fun latestLedger(): Long = throw IllegalStateException("rpc down")
            override suspend fun isStored(credentialId: String) = false
        }
        assertEquals("rpc down", assertFailsWith<IllegalStateException> { loadSignerChoice(token, source) }.message)
    }

    @Test
    fun requirementsAreTheSameOnlyForTheSameRuleAndSigners() {
        val a = SignerRequirement(0u, "Default", listOf(connected, stored))
        assertTrue(sameRequiredSigners(a, SignerRequirement(0u, "Renamed", listOf(stored, connected))))
        assertFalse(sameRequiredSigners(a, SignerRequirement(0u, "Default", listOf(connected))))
        assertFalse(sameRequiredSigners(a, SignerRequirement(1u, "Default", listOf(connected, stored))))
        assertFalse(sameRequiredSigners(a, null))
        assertTrue(sameRequiredSigners(null, null))
    }
}
