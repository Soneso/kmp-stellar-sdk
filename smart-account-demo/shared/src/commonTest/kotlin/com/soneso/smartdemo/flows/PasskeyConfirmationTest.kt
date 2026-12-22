package com.soneso.smartdemo.flows

import com.soneso.smartdemo.config.DemoConfig
import com.soneso.smartdemo.state.ActivityLogState
import com.soneso.smartdemo.state.DemoState
import com.soneso.smartdemo.state.LogLevel
import com.soneso.stellar.sdk.smartaccount.core.ExternalSigner
import com.soneso.stellar.sdk.smartaccount.oz.ContextRuleType
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountSigner
import com.soneso.stellar.sdk.smartaccount.core.WebAuthnException
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountKit
import com.soneso.stellar.sdk.smartaccount.oz.TransactionResult
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PasskeyConfirmationTest {
    @BeforeTest
    fun before() {
        DemoState.reset()
        ActivityLogState.clear()
        DemoState.applyConnection(WALLET, passkeyId(1))
    }

    @AfterTest
    fun after() {
        DemoState.reset()
        ActivityLogState.clear()
    }

    private fun log() = ActivityLogState.entries.map { it.level to it.message }.reversed()

    private suspend fun needs(seed: Int, source: FakePasskeySource, connected: String? = passkeyId(1)) =
        needsConfirmation(passkeySigner(seed), WALLET, connected, source)

    @Test
    fun anAddedPasskeyWithoutARecordNeedsConfirmation() = runTest {
        assertTrue(needs(2, FakePasskeySource()))
    }

    @Test
    fun aRecordForAnotherWalletOrNotApprovedStillNeedsConfirmation() = runTest {
        assertTrue(needs(2, FakePasskeySource(mutableMapOf(passkeyId(2) to storedRecord(passkeyId(2), contractId = "COTHER")))))
        assertTrue(needs(2, FakePasskeySource(mutableMapOf(passkeyId(2) to storedRecord(passkeyId(2), approved = false)))))
    }

    @Test
    fun aRecordApprovingTheWalletNeedsNoConfirmation() = runTest {
        assertFalse(needs(2, FakePasskeySource(mutableMapOf(passkeyId(2) to storedRecord(passkeyId(2))))))
    }

    @Test
    fun theConnectedPasskeyNeedsNoConfirmation() = runTest {
        val source = FakePasskeySource()
        assertFalse(needs(1, source))
        assertEquals(emptyList(), source.calls)
    }

    @Test
    fun thePasskeyThatCreatedTheWalletNeedsNoConfirmation() = runTest {
        assertFalse(needs(2, FakePasskeySource(creators = mapOf(passkeyId(2) to WALLET))))
    }

    @Test
    fun noPasskeyNeedsConfirmationWithoutAPasskeyConnection() = runTest {
        val source = FakePasskeySource()
        assertFalse(needs(2, source, connected = null))
        assertEquals(emptyList(), source.calls)
    }

    @Test
    fun onlyPasskeySignersOfTheWebAuthnVerifierCanNeedConfirmation() = runTest {
        val source = FakePasskeySource()
        assertFalse(needsConfirmation(delegatedSigner(2), WALLET, passkeyId(1), source))
        val otherVerifier = ExternalSigner(verifierAddress = DemoConfig.ED25519_VERIFIER_ADDRESS, keyData = passkeySigner(2).keyData)
        assertFalse(needsConfirmation(otherVerifier, WALLET, passkeyId(1), source))
        assertEquals(emptyList(), source.calls)
    }

    @Test
    fun accountSignersMarkOnlyThePasskeysThatNeedConfirmation() = runTest {
        val rules = listOf(
            rule(0u, ContextRuleType.Default, listOf(passkeySigner(1), passkeySigner(2), delegatedSigner(7))),
            rule(1u, ContextRuleType.Default, listOf(passkeySigner(2), passkeySigner(3)))
        )
        val source = FakePasskeySource(mutableMapOf(passkeyId(3) to storedRecord(passkeyId(3))))
        val entries = loadAccountSigners(loadRules = { rules }, passkeys = source)
        assertEquals(
            listOf(passkeyId(1) to false, passkeyId(2) to true, null to false, passkeyId(3) to false),
            entries.map { passkeyCredentialId(it.signer) to it.needsConfirmation }
        )
        assertEquals(listOf(listOf(0u, 1u)), entries.filter { it.needsConfirmation }.map { e -> e.contextRules.map { it.id } })
    }

    @Test
    fun aFailedRecordReadOffersNoButtonAndIsLogged() = runTest {
        val source = FakePasskeySource().apply { recordFailure = IllegalStateException("storage unreadable") }
        val entries = loadAccountSigners(loadRules = { listOf(rule(0u, ContextRuleType.Default, listOf(passkeySigner(2)))) }, passkeys = source)
        assertEquals(listOf(false), entries.map { it.needsConfirmation })
        assertEquals(
            listOf(
                LogLevel.INFO to "Cannot tell whether Passkey ${passkeyId(2).take(16)}... connects on this device: storage unreadable",
                LogLevel.INFO to "Loaded 1 unique signer(s) from 1 context rule(s)"
            ),
            log()
        )
    }

    @Test
    fun aConfirmationSavesTheRecordAndLogsSuccess() = runTest {
        val source = FakePasskeySource()
        val result = confirmPasskeyOnThisDevice(passkeyId(2), source)
        val message = "Passkey ${passkeyId(2).take(16)}... connects to this wallet on this device through context rule #3"
        assertEquals(PasskeyConfirmationResult(confirmed = true, message = message), result)
        assertEquals(listOf("confirm ${passkeyId(2)}"), source.calls)
        assertEquals(listOf(LogLevel.SUCCESS to message), log())
    }

    @Test
    fun aDismissedPromptEndsTheConfirmationAsInfo() = runTest {
        val source = FakePasskeySource().apply { confirmFailure = WebAuthnException.cancelled() }
        val result = confirmPasskeyOnThisDevice(passkeyId(2), source)
        val message = "Confirmation of Passkey ${passkeyId(2).take(16)}... cancelled"
        assertEquals(PasskeyConfirmationResult(confirmed = false, message = message), result)
        assertEquals(listOf(LogLevel.INFO to message), log())
    }

    @Test
    fun aCancelledConfirmationPropagatesWithoutALogLine() = runTest {
        val source = FakePasskeySource().apply { cancelOn = "confirm ${passkeyId(2)}" }
        val job = launch { confirmPasskeyOnThisDevice(passkeyId(2), source) }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(emptyMap(), source.records)
        assertEquals(emptyList(), log())
    }

    @Test
    fun aRefusedConfirmationIsLoggedAsError() = runTest {
        val source = FakePasskeySource().apply { confirmFailure = IllegalArgumentException("no rule holds it") }
        val result = confirmPasskeyOnThisDevice(passkeyId(2), source)
        val message = "Failed to confirm Passkey ${passkeyId(2).take(16)}...: no rule holds it"
        assertEquals(PasskeyConfirmationResult(confirmed = false, message = message), result)
        assertEquals(listOf(LogLevel.ERROR to message), log())
    }

    @Test
    fun eachCheckedPasskeyLeavesThePendingListAndOnlyThoseThatNeedConfirmationAreOffered() = runTest {
        val source = FakePasskeySource(
            records = mutableMapOf(passkeyId(3) to storedRecord(passkeyId(3))),
            creators = mapOf(passkeyId(4) to WALLET)
        )
        val pending = mutableListOf<SmartAccountSigner>(passkeySigner(2), passkeySigner(3), passkeySigner(4), passkeySigner(2))
        val offers = mutableListOf<PasskeyConfirmationOffer>()
        collectConfirmationOffers(pending, NEW_PASSKEY_OFFER_NOTE, source, offers)
        assertEquals(
            listOf(PasskeyConfirmationOffer(passkeyId(2), "Passkey ${passkeyId(2).take(16)}...", "This asks for the new passkey once.")),
            offers
        )
        assertEquals(emptyList(), pending)
    }

    @Test
    fun aRemovedRulesPasskeyRecordsForTheWalletAreDeleted() = runTest {
        val source = FakePasskeySource(
            mutableMapOf(
                passkeyId(2) to storedRecord(passkeyId(2)),
                passkeyId(3) to storedRecord(passkeyId(3), contractId = "COTHER")
            )
        )
        val deleted = mutableListOf<SmartAccountSigner>()
        deleteRemovedPasskeyRecords(
            listOf(passkeySigner(2), passkeySigner(3), passkeySigner(4), delegatedSigner(7)), source
        ) { deleted += it }
        assertEquals(listOf<SmartAccountSigner>(passkeySigner(2)), deleted)
        assertEquals(
            listOf("record ${passkeyId(2)}", "delete ${passkeyId(2)}", "record ${passkeyId(3)}", "record ${passkeyId(4)}"),
            source.calls
        )
        assertEquals(setOf(passkeyId(3)), source.records.keys)
        assertEquals(listOf(LogLevel.INFO to "Deleted this device's record of Passkey ${passkeyId(2).take(16)}..."), log())
    }

    @Test
    fun aRefusedDeletionKeepsTheRecordAndLogsTheSdkMessageAsInfo() = runTest {
        val source = FakePasskeySource(mutableMapOf(passkeyId(2) to storedRecord(passkeyId(2)))).apply {
            deleteFailure = IllegalStateException("Cannot delete credential x: the passkey controls its wallet on chain")
        }
        val deleted = mutableListOf<SmartAccountSigner>()
        deleteRemovedPasskeyRecords(listOf(passkeySigner(2)), source) { deleted += it }
        assertEquals(emptyList(), deleted)
        assertEquals(setOf(passkeyId(2)), source.records.keys)
        assertEquals(listOf(LogLevel.INFO to "Cannot delete credential x: the passkey controls its wallet on chain"), log())
    }

    /** Runs [block] with the demo's kit set and closes the kit after it. */
    private suspend fun withKit(block: suspend () -> Unit) {
        val kit = OZSmartAccountKit.create(buildDemoKitConfig())
        try {
            DemoState.setKitInstance(kit)
            DemoState.applyConnection(WALLET, passkeyId(1))
            block()
        } finally {
            kit.close()
        }
    }

    private suspend fun createRule(source: FakePasskeySource, success: Boolean) = addContextRule(
        contextType = ContextRuleType.Default, name = "Recovery", validUntil = null,
        signers = listOf(passkeySigner(2), passkeySigner(3), delegatedSigner(7)), policies = emptyList(),
        registeredPasskeys = listOf(passkeySigner(2), passkeySigner(3)), passkeys = source,
        submit = { _, _ -> TransactionResult(success = success, hash = "c".repeat(64), error = if (success) null else "refused") }
    )

    @Test
    fun aCreatedRuleOffersItsRegisteredPasskeysThatNeedConfirmation() = runTest {
        withKit {
            val source = FakePasskeySource(mutableMapOf(passkeyId(3) to storedRecord(passkeyId(3))))
            val result = createRule(source, success = true)
            assertTrue(result.success)
            assertEquals(
                listOf(PasskeyConfirmationOffer(passkeyId(2), "Passkey ${passkeyId(2).take(16)}...", NEW_PASSKEY_OFFER_NOTE)),
                result.confirmationOffers
            )
        }
    }

    @Test
    fun aRefusedRuleCreationOffersNothing() = runTest {
        withKit {
            val source = FakePasskeySource()
            val result = createRule(source, success = false)
            assertFalse(result.success)
            assertEquals(emptyList(), result.confirmationOffers)
            assertEquals(emptyList(), source.calls)
        }
    }

    @Test
    fun aRemovedRuleDeletesTheRecordsOfItsPasskeysForTheWallet() = runTest {
        withKit {
            val source = FakePasskeySource(mutableMapOf(passkeyId(2) to storedRecord(passkeyId(2))))
            val result = removeContextRule(
                rule(4u, ContextRuleType.Default, listOf(passkeySigner(2), passkeySigner(3))), passkeys = source,
                submit = { TransactionResult(success = true, hash = "d".repeat(64)) }
            )
            assertTrue(result.success)
            assertEquals(listOf("record ${passkeyId(2)}", "delete ${passkeyId(2)}", "record ${passkeyId(3)}"), source.calls)
            assertEquals(emptyMap(), source.records)
        }
    }

    @Test
    fun aRefusedRuleRemovalKeepsTheRecords() = runTest {
        withKit {
            val source = FakePasskeySource(mutableMapOf(passkeyId(2) to storedRecord(passkeyId(2))))
            val result = removeContextRule(
                rule(4u, ContextRuleType.Default, listOf(passkeySigner(2))), passkeys = source,
                submit = { TransactionResult(success = false, error = "refused") }
            )
            assertFalse(result.success)
            assertEquals(emptyList(), source.calls)
            assertEquals(setOf(passkeyId(2)), source.records.keys)
        }
    }

    @Test
    fun aCancellationOnTheSecondLookupAfterACreationLogsThePasskeysToConfirm() = runTest {
        withKit {
            val source = FakePasskeySource().apply { cancelOn = "record ${passkeyId(3)}" }
            val job = launch { createRule(source, success = true) }
            job.join()
            assertTrue(job.isCancelled)
            assertEquals(
                listOf(
                    "Submitting new context rule...",
                    "Context rule created successfully. Hash: ${"c".repeat(64)}",
                    "Check Passkey ${passkeyId(2).take(16)}..., Passkey ${passkeyId(3).take(16)}... in Account Signers " +
                        "to let them connect on this device."
                ),
                log().map { it.second }
            )
        }
    }

    @Test
    fun aCancellationDuringTheCleanupOfARemovedRuleKeepsTheResultAndTheFirstDeletionLogged() = runTest {
        withKit {
            val source = FakePasskeySource(
                mutableMapOf(passkeyId(2) to storedRecord(passkeyId(2)), passkeyId(3) to storedRecord(passkeyId(3)))
            ).apply { cancelOn = "delete ${passkeyId(3)}" }
            val job = launch {
                removeContextRule(
                    rule(4u, ContextRuleType.Default, listOf(passkeySigner(2), passkeySigner(3))), passkeys = source,
                    submit = { TransactionResult(success = true, hash = "d".repeat(64)) }
                )
            }
            job.join()
            assertTrue(job.isCancelled)
            assertEquals(
                listOf(
                    "Removing context rule #4...",
                    "Context rule #4 removed. Hash: ${"d".repeat(64)}",
                    "Deleted this device's record of Passkey ${passkeyId(2).take(16)}..."
                ),
                log().map { it.second }
            )
            assertEquals(setOf(passkeyId(3)), source.records.keys)
        }
    }
}
