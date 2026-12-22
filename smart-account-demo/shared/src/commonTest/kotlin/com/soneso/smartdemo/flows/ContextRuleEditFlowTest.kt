package com.soneso.smartdemo.flows

import com.soneso.smartdemo.config.DemoConfig
import com.soneso.smartdemo.state.ActivityLogState
import com.soneso.smartdemo.state.DemoState
import com.soneso.smartdemo.state.LogLevel
import com.soneso.stellar.sdk.smartaccount.core.ExternalSigner
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountSigner
import com.soneso.stellar.sdk.smartaccount.oz.ContextRuleType
import com.soneso.stellar.sdk.smartaccount.oz.InMemoryStorageAdapter
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountKit
import com.soneso.stellar.sdk.smartaccount.oz.SelectedSigner
import com.soneso.stellar.sdk.smartaccount.oz.StorageAdapter
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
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
        load: suspend () -> SignerChoice = { SignerChoice(after?.signers.orEmpty(), after, emptySet()) }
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
                // Without a connected passkey, as for a wallet opened by its address.
                refresh = EditSignerRefresh(
                    selectedFor = before, load = load, reselect = reselect, connectedCredentialId = { null }
                )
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
    fun withoutAConnectedPasskeyRemovingTheLastSignerOfAPolicyRuleStopsBeforeTheExpiryStep() = runTest {
        // The rule keeps a policy, so it has no requirement before and after the removal; only the
        // empty signer list tells that the selection names a signer the wallet no longer has.
        val kit = OZSmartAccountKit.create(buildDemoKitConfig())
        try {
            DemoState.setKitInstance(kit)
            DemoState.applyConnection(WALLET, null)
            val lastSigner = EditSignerEntry(signer = delegatedSigner(7), onChainId = 3u, isOriginal = true)
            val diff = ContextRuleEditDiff(
                ruleId = 1u, nameChanged = false, newName = null, newSigners = emptyList(),
                removedSigners = listOf(lastSigner), newPolicies = emptyList(), removedPolicies = emptyList(),
                modifiedPolicies = emptyList(), expiryChanged = true, newExpiry = 5_000u
            )
            val removals = mutableListOf<List<SelectedSigner>>()
            val progressLines = mutableListOf<String>()
            var asked = 0

            val result = submitContextRuleEdits(
                diff, initialSelection, onProgress = { progressLines += it },
                refresh = EditSignerRefresh(
                    selectedFor = null,
                    load = { SignerChoice(emptyList(), null, emptySet()) },
                    reselect = { asked++; freshSelection }
                ),
                removeSigner = { _, _, selected ->
                    removals += selected
                    ContextRuleResult(success = true, hash = "a".repeat(64), error = null)
                },
                passkeys = FakePasskeySource(),
                addSigner = { _, _, _ -> error("no signer is added") }
            )

            assertFalse(result.success)
            assertEquals(1, result.completedOperations)
            assertEquals(2, result.totalOperations)
            assertEquals(listOf("a".repeat(64)), result.transactionHashes)
            assertEquals("Updating expiration", result.failedStep)
            assertEquals("Editing a context rule needs a connection with a passkey.", result.error)
            assertEquals(listOf(initialSelection), removals)
            // The expiry step announces itself only right before its SDK call.
            assertEquals(listOf("Removing signer 1 of 1..."), progressLines)
            assertEquals(0, asked)
        } finally {
            kit.close()
        }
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

    /**
     * Runs an edit of rule 1 that removes [removed] and adds [added] (each tagged as registered when
     * [registered] holds it), plus a policy change when [withPolicyChange]. Additions listed in
     * [failingAdds] fail; the addition of [cancelAfterAdd] succeeds and cancels the edit. Returns
     * the result and the order of the submitted removals and additions.
     */
    private suspend fun runPasskeyEdit(
        source: FakePasskeySource,
        removed: List<SmartAccountSigner> = emptyList(),
        added: List<ExternalSigner> = emptyList(),
        registered: Set<ExternalSigner> = added.toSet(),
        failingAdds: Set<ExternalSigner> = emptySet(),
        withPolicyChange: Boolean = false,
        cancelAfterAdd: ExternalSigner? = null,
        refresh: EditSignerRefresh? = null,
        progress: ContextRuleEditProgress = ContextRuleEditProgress()
    ): Pair<ContextRuleEditResult, List<String>> {
        val kit = OZSmartAccountKit.create(buildDemoKitConfig())
        try {
            DemoState.setKitInstance(kit)
            DemoState.applyConnection(WALLET, passkeyId(1))
            val diff = ContextRuleEditDiff(
                ruleId = 1u, nameChanged = false, newName = null,
                newSigners = added.map { EditSignerEntry(it, onChainId = null, isOriginal = false, registeredHere = it in registered) },
                removedSigners = removed.mapIndexed { i, signer -> EditSignerEntry(signer, onChainId = i.toUInt(), isOriginal = true) },
                newPolicies = if (withPolicyChange) {
                    listOf(EditPolicyEntry(info = null, label = "Policy", address = "CPOLICY", onChainId = null, isOriginal = false))
                } else {
                    emptyList()
                },
                removedPolicies = emptyList(), modifiedPolicies = emptyList(), expiryChanged = false, newExpiry = null
            )
            val steps = mutableListOf<String>()
            val result = submitContextRuleEdits(
                diff, emptyList(), onProgress = {}, refresh = refresh,
                removeSigner = { _, signerId, _ ->
                    yield()
                    steps += "remove $signerId"
                    ContextRuleResult(success = true, hash = "r".repeat(64), error = null)
                },
                passkeys = source,
                progress = progress
            ) { _, entry, _ ->
                yield()
                steps += "add ${passkeyCredentialId(entry.signer)}"
                if (entry.signer == cancelAfterAdd) currentCoroutineContext().cancel()
                if (entry.signer in failingAdds) {
                    ContextRuleResult(success = false, hash = null, error = "add refused")
                } else {
                    ContextRuleResult(success = true, hash = "a".repeat(64), error = null)
                }
            }
            return result to steps
        } finally {
            kit.close()
        }
    }

    private fun newPasskeyOffer(seed: Int) =
        PasskeyConfirmationOffer(passkeyId(seed), "Passkey ${passkeyId(seed).take(16)}...", NEW_PASSKEY_OFFER_NOTE)

    private fun stillSignerOffer(seed: Int, ruleId: Int) = PasskeyConfirmationOffer(
        passkeyId(seed), "Passkey ${passkeyId(seed).take(16)}...",
        "This passkey is still a signer of rule #$ruleId. Let it connect on this device."
    )

    private fun infoLines() = ActivityLogState.entries.filter { it.level == LogLevel.INFO }.map { it.message }.reversed()

    @Test
    fun anAddedRegisteredPasskeyIsOfferedAndAPickedOneIsNot() = runTest {
        val (result, _) = runPasskeyEdit(
            FakePasskeySource(), added = listOf(passkeySigner(2), passkeySigner(3)), registered = setOf(passkeySigner(2))
        )
        assertTrue(result.success)
        assertEquals(listOf(newPasskeyOffer(2)), result.confirmationOffers)
    }

    @Test
    fun skippedPolicyChangesKeepTheOffersOfTheAddedPasskeys() = runTest {
        val (result, _) = runPasskeyEdit(FakePasskeySource(), added = listOf(passkeySigner(2)), withPolicyChange = true)
        assertTrue(result.partialDueToAuthGuard)
        assertEquals(listOf(newPasskeyOffer(2)), result.confirmationOffers)
    }

    @Test
    fun aFailedAdditionOffersOnlyThePasskeysAddedBeforeIt() = runTest {
        val (result, steps) = runPasskeyEdit(
            FakePasskeySource(), added = listOf(passkeySigner(2), passkeySigner(3)), failingAdds = setOf(passkeySigner(3))
        )
        assertFalse(result.success)
        assertEquals("Adding signer 2 of 2", result.failedStep)
        assertEquals(listOf("add ${passkeyId(2)}", "add ${passkeyId(3)}"), steps)
        assertEquals(listOf(newPasskeyOffer(2)), result.confirmationOffers)
    }

    @Test
    fun aRemovedPasskeyWithARecordForTheWalletLosesItAndAnotherRuleHoldingItGetsAnOffer() = runTest {
        val source = FakePasskeySource(
            records = mutableMapOf(passkeyId(2) to storedRecord(passkeyId(2)), passkeyId(5) to storedRecord(passkeyId(5), contractId = "COTHER")),
            rules = listOf(
                rule(4u, ContextRuleType.Default, listOf(passkeySigner(2))),
                rule(3u, ContextRuleType.Default, listOf(passkeySigner(2), passkeySigner(9)))
            )
        )
        val (result, _) = runPasskeyEdit(source, removed = listOf(passkeySigner(2), passkeySigner(5), delegatedSigner(7)))
        assertTrue(result.success)
        assertEquals(listOf("delete ${passkeyId(2)}"), source.calls.filter { it.startsWith("delete") })
        assertEquals(setOf(passkeyId(5)), source.records.keys)
        assertEquals(listOf(stillSignerOffer(2, 3)), result.confirmationOffers)
    }

    @Test
    fun aRefusedDeletionIsLoggedAsInfoAndOffersNothing() = runTest {
        val source = FakePasskeySource(
            records = mutableMapOf(passkeyId(2) to storedRecord(passkeyId(2))),
            rules = listOf(rule(3u, ContextRuleType.Default, listOf(passkeySigner(2))))
        ).apply { deleteFailure = IllegalStateException("Cannot delete credential: its wallet cannot be checked: rpc down") }
        val (result, _) = runPasskeyEdit(source, removed = listOf(passkeySigner(2)))
        assertTrue(result.success)
        assertEquals(emptyList(), result.confirmationOffers)
        assertEquals(setOf(passkeyId(2)), source.records.keys)
        assertEquals(listOf("Cannot delete credential: its wallet cannot be checked: rpc down"), infoLines())
        assertTrue(ActivityLogState.entries.none { it.level == LogLevel.ERROR })
    }

    @Test
    fun aDeletedRecordGetsNoOfferWithoutAnotherUnexpiredRuleHoldingThePasskeyOnce() = runTest {
        val source = FakePasskeySource(
            records = mutableMapOf(passkeyId(2) to storedRecord(passkeyId(2))),
            rules = listOf(
                rule(1u, ContextRuleType.Default, listOf(passkeySigner(2))),
                rule(3u, ContextRuleType.Default, listOf(passkeySigner(2)), validUntil = 999u),
                rule(5u, ContextRuleType.Default, listOf(passkeySigner(2), passkeySigner(2)))
            )
        )
        val (result, _) = runPasskeyEdit(source, removed = listOf(passkeySigner(2)))
        assertEquals(emptyList(), result.confirmationOffers)
        assertEquals(
            listOf(
                "Deleted this device's record of Passkey ${passkeyId(2).take(16)}...",
                "No new confirmation offered for Passkey ${passkeyId(2).take(16)}...: no other unexpired context rule holds it once"
            ),
            infoLines()
        )
    }

    @Test
    fun aFailedRuleReloadOffersNothingAndIsLogged() = runTest {
        val source = FakePasskeySource(records = mutableMapOf(passkeyId(2) to storedRecord(passkeyId(2))))
            .apply { rulesFailure = IllegalStateException("rpc down") }
        val (result, _) = runPasskeyEdit(source, removed = listOf(passkeySigner(2)))
        assertEquals(emptyList(), result.confirmationOffers)
        assertEquals(
            "No new confirmation offered for Passkey ${passkeyId(2).take(16)}...: the context rules could not be read: rpc down",
            infoLines().last()
        )
    }

    @Test
    fun aDeletedRecordOfThePasskeyThatCreatedTheWalletGetsNoOffer() = runTest {
        val source = FakePasskeySource(
            records = mutableMapOf(passkeyId(2) to storedRecord(passkeyId(2))),
            creators = mapOf(passkeyId(2) to WALLET),
            rules = listOf(rule(3u, ContextRuleType.Default, listOf(passkeySigner(2))))
        )
        val (result, _) = runPasskeyEdit(source, removed = listOf(passkeySigner(2)))
        assertEquals(emptyList(), result.confirmationOffers)
        assertFalse("rules" in source.calls)
    }

    @Test
    fun cleanupAndOffersRunWhenALaterStepFails() = runTest {
        val source = FakePasskeySource(
            records = mutableMapOf(passkeyId(2) to storedRecord(passkeyId(2))),
            rules = listOf(rule(3u, ContextRuleType.Default, listOf(passkeySigner(2))))
        )
        val (result, steps) = runPasskeyEdit(
            source, removed = listOf(passkeySigner(2)), added = listOf(passkeySigner(4)), failingAdds = setOf(passkeySigner(4))
        )
        assertFalse(result.success)
        assertEquals(listOf("remove 0", "add ${passkeyId(4)}"), steps)
        assertEquals(emptySet(), source.records.keys)
        assertEquals(listOf(stillSignerOffer(2, 3)), result.confirmationOffers)
    }

    @Test
    fun aThrownReselectionEndsTheEditAsAFailureAfterCleanupAndOffers() = runTest {
        val source = FakePasskeySource(
            records = mutableMapOf(passkeyId(2) to storedRecord(passkeyId(2))),
            rules = listOf(rule(3u, ContextRuleType.Default, listOf(passkeySigner(2))))
        )
        val changed = SignerRequirement(0u, "Default", listOf(delegatedSigner(9)))
        val (result, steps) = runPasskeyEdit(
            source, removed = listOf(passkeySigner(2)), added = listOf(passkeySigner(4)),
            refresh = EditSignerRefresh(
                selectedFor = null,
                load = { SignerChoice(emptyList(), changed, emptySet()) },
                reselect = { throw IllegalStateException("secret registration failed") }
            )
        )
        assertFalse(result.success)
        assertEquals(1, result.completedOperations)
        assertEquals("Adding signer 1 of 1", result.failedStep)
        assertEquals("secret registration failed", result.error)
        assertEquals(listOf("r".repeat(64)), result.transactionHashes)
        assertEquals(listOf("remove 0"), steps)
        assertEquals(emptySet(), source.records.keys)
        assertEquals(listOf(stillSignerOffer(2, 3)), result.confirmationOffers)
    }

    /** Runs the edit in a child coroutine that the edit's fakes cancel; returns its progress. */
    private suspend fun TestScope.cancelledEdit(edit: suspend (ContextRuleEditProgress) -> Unit): ContextRuleEditProgress {
        val progress = ContextRuleEditProgress()
        val job = launch { edit(progress) }
        job.join()
        assertTrue(job.isCancelled)
        return progress
    }

    private fun label(seed: Int) = "Passkey ${passkeyId(seed).take(16)}..."

    /** The activity log line of an edit of rule 1 cancelled after [completed] of [total] operations. */
    private fun summary(completed: Int, total: Int, hashes: List<String>, check: List<Int>) =
        "Edit of context rule #1 cancelled after $completed of $total operation(s). Transactions: ${hashes.joinToString()}. " +
            "Check ${check.joinToString { label(it) }} in Account Signers to let them connect on this device."

    @Test
    fun aCancellationAfterAnAdditionLogsTheCompletedOperation() = runTest {
        cancelledEdit {
            runPasskeyEdit(FakePasskeySource(), added = listOf(passkeySigner(2)), cancelAfterAdd = passkeySigner(2), progress = it)
        }
        assertEquals(summary(1, 1, listOf("a".repeat(64)), check = listOf(2)), infoLines().last())
    }

    @Test
    fun aCancellationDuringTheCheckOfOtherRulesKeepsTheDeletedRecordUnchecked() = runTest {
        val source = FakePasskeySource(records = mutableMapOf(passkeyId(2) to storedRecord(passkeyId(2))))
            .apply { cancelOn = "rules" }
        val progress = cancelledEdit { runPasskeyEdit(source, removed = listOf(passkeySigner(2)), progress = it) }
        assertEquals(listOf<SmartAccountSigner>(passkeySigner(2)), progress.uncheckedDeletions)
        assertEquals(summary(1, 1, listOf("r".repeat(64)), check = listOf(2)), infoLines().last())
        assertEquals(emptySet(), source.records.keys)
    }

    @Test
    fun aCancellationOnTheSecondDeletionKeepsTheFirstDeletion() = runTest {
        val source = FakePasskeySource(
            records = mutableMapOf(passkeyId(2) to storedRecord(passkeyId(2)), passkeyId(3) to storedRecord(passkeyId(3)))
        ).apply { cancelOn = "delete ${passkeyId(3)}" }
        cancelledEdit { runPasskeyEdit(source, removed = listOf(passkeySigner(2), passkeySigner(3)), progress = it) }
        assertEquals(summary(2, 2, listOf("r".repeat(64), "r".repeat(64)), check = listOf(2)), infoLines().last())
        assertEquals(setOf(passkeyId(3)), source.records.keys)
        assertFalse("rules" in source.calls)
    }

    @Test
    fun aCancellationAfterTheCheckOfOtherRulesKeepsItsOffers() = runTest {
        val source = FakePasskeySource(
            records = mutableMapOf(passkeyId(2) to storedRecord(passkeyId(2))),
            rules = listOf(rule(3u, ContextRuleType.Default, listOf(passkeySigner(2))))
        ).apply { cancelOn = "record ${passkeyId(4)}" }
        val progress = cancelledEdit {
            runPasskeyEdit(source, removed = listOf(passkeySigner(2)), added = listOf(passkeySigner(4)), progress = it)
        }
        assertEquals(listOf(stillSignerOffer(2, 3)), progress.offers)
        assertEquals(emptyList(), progress.uncheckedDeletions)
        assertEquals(summary(2, 2, listOf("r".repeat(64), "a".repeat(64)), check = listOf(2, 4)), infoLines().last())
    }

    @Test
    fun aCancellationOnTheSecondLookupKeepsTheFirstOfferAndTheUncheckedPasskey() = runTest {
        val source = FakePasskeySource().apply { cancelOn = "record ${passkeyId(3)}" }
        val progress = cancelledEdit {
            runPasskeyEdit(source, added = listOf(passkeySigner(2), passkeySigner(3)), progress = it)
        }
        assertEquals(listOf(newPasskeyOffer(2)), progress.offers)
        assertEquals(listOf<SmartAccountSigner>(passkeySigner(3)), progress.registeredAdded)
        assertEquals(summary(2, 2, listOf("a".repeat(64), "a".repeat(64)), check = listOf(2, 3)), infoLines().last())
    }

    private fun hex(value: String) = ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
