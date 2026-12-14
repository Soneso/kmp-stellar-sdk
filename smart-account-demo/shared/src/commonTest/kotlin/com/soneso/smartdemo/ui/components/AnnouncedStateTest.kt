package com.soneso.smartdemo.ui.components

import com.soneso.smartdemo.config.DemoConfig
import com.soneso.smartdemo.flows.delegatedSigner
import com.soneso.smartdemo.flows.signerLabel
import com.soneso.stellar.sdk.smartaccount.core.ExternalSigner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class AnnouncedStateTest {

    @Test
    fun anOptionsNameCarriesWhetherItIsSelected() {
        assertEquals("XLM (Native), selected", selectionName("XLM (Native)", selected = true))
        assertEquals("Demo Token (DEMO), not selected", selectionName("Demo Token (DEMO)", selected = false))
    }

    @Test
    fun aCheckBoxsNameCarriesWhetherItIsChecked() {
        assertEquals("Auto-deploy after passkey registration, checked", checkName("Auto-deploy after passkey registration", true))
        assertEquals("Auto-deploy after passkey registration, not checked", checkName("Auto-deploy after passkey registration", false))
    }

    @Test
    fun eachCancelOfTheSignerPickerSaysWhatItCancels() {
        val entry = "secret key for GAIH3U...QJZNSR"
        assertEquals("Close secret key for GAIH3U...QJZNSR", secretEntryActionName("Close", entry))
        assertEquals("Cancel secret key for GAIH3U...QJZNSR", secretEntryActionName("Cancel", entry))
        assertEquals("Cancel signer selection", SIGNER_SELECTION_CANCEL_NAME)
    }

    @Test
    fun theControlsOfTwoOpenSecretEntriesDiffer() {
        val delegated = "secret key for GAIH3U...QJZNSR"
        val ed25519 = "Ed25519 secret for 1a2b3c4d..."
        for (action in listOf("Show", "Hide", "Verify")) {
            assertNotEquals(secretEntryActionName(action, delegated), secretEntryActionName(action, ed25519))
        }
        assertEquals("Verify secret key for GAIH3U...QJZNSR", secretEntryActionName("Verify", delegated))
        assertEquals("Show Ed25519 secret for 1a2b3c4d...", secretEntryActionName("Show", ed25519))
    }

    @Test
    fun twoEd25519SignersUnderOneVerifierOpenTheirOwnSecretEntries() {
        val first = ExternalSigner(DemoConfig.ED25519_VERIFIER_ADDRESS, ByteArray(32) { 1 })
        val second = ExternalSigner(DemoConfig.ED25519_VERIFIER_ADDRESS, ByteArray(32) { 2 })
        assertNotEquals(secretEntryKey(first), secretEntryKey(second))
    }

    @Test
    fun eachSignerRowsActionNamesItsSigner() {
        val first = signerActionName("Enter Key", delegatedSigner(1))
        val second = signerActionName("Enter Key", delegatedSigner(2))
        assertEquals("Enter Key for ${signerLabel(delegatedSigner(1))}", first)
        assertNotEquals(first, second)
    }
}
