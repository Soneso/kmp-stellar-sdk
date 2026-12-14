package com.soneso.smartdemo.flows

import com.soneso.stellar.sdk.smartaccount.core.SmartAccountBuilders
import com.soneso.stellar.sdk.smartaccount.oz.ContextRuleType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SignedSubmissionTest {

    private val context = ContextRuleType.CallContract("CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC")
    private val connected = passkeySigner(1)
    private val other = passkeySigner(2)
    private val connectedId = SmartAccountBuilders.getCredentialIdStringFromSigner(connected)!!

    private fun choice(vararg signers: com.soneso.stellar.sdk.smartaccount.core.SmartAccountSigner, requirement: SignerRequirement? = null) =
        SignerChoice(signers.toList(), requirement, emptySet())

    private fun picked(vararg signers: com.soneso.stellar.sdk.smartaccount.core.SmartAccountSigner) =
        PickedSigners(signers.toList(), emptyMap(), emptyMap())

    @Test
    fun theTapDisablesTheFormBeforeTheSignersLoadAndNothingIsSubmittedWhileTheyLoad() = runTest {
        val load = CompletableDeferred<SignerChoice>()
        val submitted = mutableListOf<SignerSelection>()
        val submission = SignedSubmission(this, load = { load.await() }, connectedCredentialId = { connectedId })

        assertTrue(submission.start(context) { submitted += it })
        // Busy in the tap, before the coroutine runs the load.
        assertTrue(submission.busy)
        runCurrent()
        assertTrue(submission.busy)
        assertEquals(emptyList(), submitted)
        // A second tap while the first runs starts nothing.
        assertFalse(submission.start(context) { submitted += it })

        load.complete(choice(connected))
        runCurrent()
        assertEquals(1, submitted.size)
        assertFalse(submission.busy)
    }

    @Test
    fun aFailedLoadSubmitsNothingAndRetryLoadsAgain() = runTest {
        var loads = 0
        val submitted = mutableListOf<SignerSelection>()
        val submission = SignedSubmission(this, load = {
            loads++
            if (loads == 1) throw IllegalStateException("rpc down")
            choice(connected)
        }, connectedCredentialId = { connectedId })

        submission.start(context) { submitted += it }
        runCurrent()
        assertEquals("The signers could not be loaded, so nothing was submitted: rpc down", submission.loadError)
        assertEquals(emptyList(), submitted)
        assertFalse(submission.busy)

        assertTrue(submission.retry())
        assertNull(submission.loadError)
        runCurrent()
        assertEquals(2, loads)
        assertEquals(1, submitted.size)
    }

    @Test
    fun theConnectedPasskeyAloneSignsWithoutTheDialog() = runTest {
        val requirement = SignerRequirement(0u, "Default", listOf(connected))
        val submitted = mutableListOf<SignerSelection>()
        val submission = SignedSubmission(this, load = { choice(connected, requirement = requirement) }, connectedCredentialId = { connectedId })

        submission.start(context) { submitted += it }
        runCurrent()
        assertNull(submission.pickerRequest)
        val selection = assertIs<SignerSelection.ConnectedPasskey>(submitted.single())
        assertSame(requirement, selection.requirement)
    }

    @Test
    fun anotherSignerOpensTheDialogAndItsAnswerIsSubmitted() = runTest {
        val requirement = SignerRequirement(0u, "Default", listOf(connected, other))
        val submitted = mutableListOf<SignerSelection>()
        val submission = SignedSubmission(this, load = { choice(connected, other, requirement = requirement) }, connectedCredentialId = { connectedId })

        submission.start(context) { submitted += it }
        runCurrent()
        val request = assertNotNull(submission.pickerRequest)
        assertEquals(listOf(connected, other), request.choice.signers)
        assertSame(requirement, request.choice.requirement)
        assertEquals(emptyList(), submitted)

        val answer = picked(connected, other)
        request.confirm(answer)
        runCurrent()
        val selection = assertIs<SignerSelection.Picked>(submitted.single())
        assertSame(answer, selection.picked)
        assertSame(requirement, selection.requirement)
        assertNull(submission.pickerRequest)
        assertFalse(submission.busy)
    }

    @Test
    fun aDismissedDialogSubmitsNothingAndTheFormRecovers() = runTest {
        val submitted = mutableListOf<SignerSelection>()
        val submission = SignedSubmission(this, load = { choice(connected, other) }, connectedCredentialId = { connectedId })

        submission.start(context) { submitted += it }
        runCurrent()
        assertNotNull(submission.pickerRequest).dismiss()
        runCurrent()
        assertEquals(emptyList(), submitted)
        assertFalse(submission.busy)
        assertNull(submission.pickerRequest)

        // The next tap starts a new submission.
        assertTrue(submission.start(context) { submitted += it })
        runCurrent()
        assertNotNull(submission.pickerRequest).confirm(picked(connected))
        runCurrent()
        assertEquals(1, submitted.size)
    }

    @Test
    fun eachTapLoadsTheSignersAndTheRequirementAgain() = runTest {
        var current = choice(connected)
        var loads = 0
        val submitted = mutableListOf<SignerSelection>()
        val submission = SignedSubmission(this, load = { loads++; current }, connectedCredentialId = { connectedId })

        submission.start(context) { submitted += it }
        runCurrent()
        assertIs<SignerSelection.ConnectedPasskey>(submitted.single())

        // A signer added since the first tap is offered on the next one.
        val requirement = SignerRequirement(0u, "Default", listOf(connected, other))
        current = choice(connected, other, requirement = requirement)
        submission.start(context) { submitted += it }
        runCurrent()
        val request = assertNotNull(submission.pickerRequest)
        assertEquals(listOf(connected, other), request.choice.signers)
        assertSame(requirement, request.choice.requirement)
        assertEquals(2, loads)
        request.dismiss()
        runCurrent()
    }
}
