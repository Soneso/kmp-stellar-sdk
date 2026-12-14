package com.soneso.smartdemo.flows

import com.soneso.smartdemo.config.DemoConfig
import com.soneso.smartdemo.state.ActivityLogState
import com.soneso.smartdemo.state.DemoState
import com.soneso.stellar.sdk.smartaccount.core.ExternalSigner
import com.soneso.stellar.sdk.smartaccount.oz.InMemoryStorageAdapter
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountKit
import com.soneso.stellar.sdk.smartaccount.oz.SelectedSigner
import com.soneso.stellar.sdk.smartaccount.oz.StorageAdapter
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ContextRuleEditFlowTest {
    /** Records every credential lookup and deletion. */
    private class RecordingStorage(private val inner: InMemoryStorageAdapter = InMemoryStorageAdapter()) :
        StorageAdapter by inner {
        val calls = mutableListOf<String>()

        override suspend fun get(credentialId: String) = inner.get(credentialId).also { calls += "get $credentialId" }

        override suspend fun delete(credentialId: String) {
            calls += "delete $credentialId"
            inner.delete(credentialId)
        }
    }

    // The secp256r1 generator point as a 65-byte uncompressed public key (0x04 || X || Y).
    private val publicKey = byteArrayOf(0x04) +
        hex("6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296") +
        hex("4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5")

    @BeforeTest
    fun before() {
        DemoState.reset()
        ActivityLogState.clear()
    }

    @AfterTest
    fun after() {
        DemoState.reset()
        ActivityLogState.clear()
    }

    @Test
    fun addedPasskeyKeepsNoLocalRecordAndNeedsNoCleanup() = runTest {
        val storage = RecordingStorage()
        val kit = OZSmartAccountKit.create(buildDemoKitConfig(storage = storage))
        try {
            DemoState.setKitInstance(kit)
            val passkey = EditSignerEntry(
                signer = ExternalSigner.webAuthn(DemoConfig.WEBAUTHN_VERIFIER_ADDRESS, publicKey, byteArrayOf(1, 2, 3)),
                onChainId = null,
                isOriginal = false
            )
            val diff = ContextRuleEditDiff(
                ruleId = 1u, nameChanged = false, newName = null, newSigners = listOf(passkey),
                removedSigners = emptyList(), newPolicies = emptyList(), removedPolicies = emptyList(),
                modifiedPolicies = emptyList(), expiryChanged = false, newExpiry = null
            )
            val added = mutableListOf<EditSignerEntry>()

            val result = submitContextRuleEdits(diff, emptyList(), onProgress = {}) { ruleId, entry, _ ->
                assertEquals(1u, ruleId)
                added += entry
                ContextRuleResult(success = true, hash = "a".repeat(64), error = null)
            }

            assertTrue(result.success)
            assertEquals(1, result.completedOperations)
            assertEquals(listOf("a".repeat(64)), result.transactionHashes)
            assertEquals(listOf(passkey), added)
            assertEquals(emptyList(), storage.calls)
            assertEquals(emptyList(), storage.getAll())
            assertEquals(
                listOf("All 1 edit operations completed successfully"),
                ActivityLogState.entries.map { it.message }
            )
        } finally {
            kit.close()
        }
    }

    /** Runs a two-signer edit whose second step sees [after] as the requirement; returns the result and each step's signers. */
    private suspend fun runTwoStepEdit(
        before: SignerRequirement?,
        after: SignerRequirement?,
        reselect: suspend (SignerChoice) -> List<SelectedSigner>?,
        load: suspend () -> SignerChoice = { SignerChoice(emptyList(), after, emptySet()) }
    ): Pair<ContextRuleEditResult, List<List<SelectedSigner>>> {
        val kit = OZSmartAccountKit.create(buildDemoKitConfig())
        try {
            DemoState.setKitInstance(kit)
            val entries = listOf(delegatedSigner(7), delegatedSigner(8)).map {
                EditSignerEntry(signer = it, onChainId = null, isOriginal = false)
            }
            val diff = ContextRuleEditDiff(
                ruleId = 0u, nameChanged = false, newName = null, newSigners = entries,
                removedSigners = emptyList(), newPolicies = emptyList(), removedPolicies = emptyList(),
                modifiedPolicies = emptyList(), expiryChanged = false, newExpiry = null
            )
            val stepSigners = mutableListOf<List<SelectedSigner>>()
            val result = submitContextRuleEdits(
                diff, initialSelection, onProgress = {},
                addSigner = { _, _, selected ->
                    stepSigners += selected
                    ContextRuleResult(success = true, hash = "a".repeat(64), error = null)
                },
                refresh = EditSignerRefresh(selectedFor = before, load = load, reselect = reselect)
            )
            return result to stepSigners
        } finally {
            kit.close()
        }
    }

    private val initialSelection = listOf<SelectedSigner>(SelectedSigner.Wallet(delegatedSigner(1).address))
    private val freshSelection = listOf<SelectedSigner>(SelectedSigner.Wallet(delegatedSigner(2).address))
    private val ruleZero = SignerRequirement(0u, "Default", listOf(delegatedSigner(1)))

    @Test
    fun aStepThatChangedTheRequirementAsksForFreshSignersBeforeTheNextStep() = runTest {
        val changed = SignerRequirement(0u, "Default", listOf(delegatedSigner(1), delegatedSigner(7)))
        val asked = mutableListOf<SignerChoice>()
        val (result, stepSigners) = runTwoStepEdit(before = ruleZero, after = changed, reselect = {
            asked += it
            freshSelection
        })
        assertTrue(result.success)
        assertEquals(listOf(initialSelection, freshSelection), stepSigners)
        assertEquals(listOf(changed), asked.map { it.requirement })
    }

    @Test
    fun anUnchangedRequirementKeepsTheSelection() = runTest {
        var asked = 0
        val (result, stepSigners) = runTwoStepEdit(before = ruleZero, after = ruleZero, reselect = {
            asked++
            freshSelection
        })
        assertTrue(result.success)
        assertEquals(listOf(initialSelection, initialSelection), stepSigners)
        assertEquals(0, asked)
    }

    @Test
    fun aDeclinedReselectionStopsTheEditBeforeTheNextStep() = runTest {
        val changed = SignerRequirement(0u, "Default", listOf(delegatedSigner(1), delegatedSigner(7)))
        val (result, stepSigners) = runTwoStepEdit(before = ruleZero, after = changed, reselect = { null })
        assertFalse(result.success)
        assertEquals(1, result.completedOperations)
        assertEquals("Adding signer 2 of 2", result.failedStep)
        assertEquals(
            "The earlier changes changed the signers this edit needs. Edit the rule again to apply the remaining changes.",
            result.error
        )
        assertEquals(listOf(initialSelection), stepSigners)
    }

    @Test
    fun aFailedReloadSubmitsNoFurtherStep() = runTest {
        val (result, stepSigners) = runTwoStepEdit(
            before = ruleZero, after = ruleZero, reselect = { freshSelection },
            load = { throw IllegalStateException("rpc down") }
        )
        assertFalse(result.success)
        assertEquals(1, result.completedOperations)
        assertEquals(
            "The signers could not be loaded: rpc down. Edit the rule again to apply the remaining changes.",
            result.error
        )
        assertEquals(listOf(initialSelection), stepSigners)
    }

    private fun hex(value: String) = ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
