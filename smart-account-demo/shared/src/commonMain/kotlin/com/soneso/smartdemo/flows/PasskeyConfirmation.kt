package com.soneso.smartdemo.flows

/**
 * Lets a passkey signer of the connected wallet connect to it on this device.
 *
 * A passkey connects only when it created the wallet or when this device holds a record that
 * approves it for the wallet. The demo registers the passkeys it adds without such a record, so the
 * screens offer [confirmPasskeyOnThisDevice], which saves one through
 * `signerManager.confirmPasskeySigner`. A connect checks only the context rule stored in the
 * record, so after a signer removal [deleteRemovedPasskeyRecords] deletes the records that no
 * longer let their passkey control the wallet.
 */

import com.soneso.smartdemo.config.DemoConfig
import com.soneso.smartdemo.state.ActivityLogState
import com.soneso.smartdemo.state.DemoState
import com.soneso.smartdemo.util.isUserCancellation
import com.soneso.stellar.sdk.smartaccount.core.ExternalSigner
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountBuilders
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountSigner
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountUtils
import com.soneso.stellar.sdk.smartaccount.oz.CredentialDeploymentStatus
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountKit
import com.soneso.stellar.sdk.smartaccount.oz.ParsedContextRule
import com.soneso.stellar.sdk.smartaccount.oz.StoredCredential
import kotlinx.coroutines.CancellationException

/** What the passkey confirmation reads and changes on this device and on the network. */
interface PasskeyConfirmationSource {
    /** This device's record of the passkey [credentialId], or null. */
    suspend fun record(credentialId: String): StoredCredential?

    /** The wallet address the passkey with [credentialId] creates with the kit's deployer. */
    suspend fun createdWallet(credentialId: ByteArray): String

    /** Confirms the passkey [credentialId] for the connected wallet and returns the saved record. */
    suspend fun confirm(credentialId: String): StoredCredential

    /** Deletes this device's record of [credentialId]; throws while the passkey controls its wallet. */
    suspend fun deleteRecord(credentialId: String)

    /** Every context rule of the connected wallet; throws when they cannot be read. */
    suspend fun contextRules(): List<ParsedContextRule>

    /** The latest ledger, which rule expiry is judged against. */
    suspend fun latestLedger(): Long
}

/** The [PasskeyConfirmationSource] of the demo's kit; rules and latest ledger come from [kitSignerSource]. */
internal fun kitPasskeyConfirmationSource(): PasskeyConfirmationSource = object : PasskeyConfirmationSource {
    private fun kit(): OZSmartAccountKit = DemoState.kit ?: throw IllegalStateException("Smart Account Kit not initialized")

    override suspend fun record(credentialId: String): StoredCredential? =
        kit().credentialManager.getCredential(credentialId)

    override suspend fun createdWallet(credentialId: ByteArray): String {
        val kit = kit()
        return SmartAccountUtils.deriveContractAddress(
            credentialId, kit.getDeployer().getAccountId(), kit.config.networkPassphrase
        )
    }

    override suspend fun confirm(credentialId: String): StoredCredential =
        kit().signerManager.confirmPasskeySigner(credentialId)

    override suspend fun deleteRecord(credentialId: String) = kit().credentialManager.deleteCredential(credentialId)

    override suspend fun contextRules(): List<ParsedContextRule> = kitSignerSource().contextRules()

    override suspend fun latestLedger(): Long = kitSignerSource().latestLedger()
}

/**
 * A passkey a result card offers to let connect on this device.
 *
 * @property credentialId The passkey's credential ID.
 * @property label The passkey as messages name it, such as "Passkey AbCdEfGhIjKlMnOp...".
 * @property note The sentence the card shows with the offer.
 */
data class PasskeyConfirmationOffer(
    val credentialId: String,
    val label: String,
    val note: String
)

/**
 * The outcome of [confirmPasskeyOnThisDevice].
 *
 * @property confirmed True when the passkey now connects on this device.
 * @property message What happened, as the activity log shows it.
 */
data class PasskeyConfirmationResult(
    val confirmed: Boolean,
    val message: String
)

/** The note of an offer for a passkey the form registered and the edit added. */
internal const val NEW_PASSKEY_OFFER_NOTE = "This asks for the new passkey once."

/**
 * The activity log sentence that sends the user to Account Signers for the passkeys [labels] a
 * cancelled change may have left without a record on this device, or null when there are none.
 */
internal fun accountSignersNote(labels: List<String>): String? = labels.distinct().takeIf { it.isNotEmpty() }?.let {
    "Check ${it.joinToString()} in Account Signers to let them connect on this device."
}

/** The passkey with [credentialId] as messages name it. */
internal fun passkeyLabel(credentialId: String): String =
    "Passkey ${if (credentialId.length > 16) "${credentialId.take(16)}..." else credentialId}"

/** The credential ID of [signer] when it is a passkey signer: an External signer of the demo's WebAuthn verifier. */
internal fun passkeyCredentialId(signer: SmartAccountSigner): String? =
    if (signer is ExternalSigner && signer.verifierAddress == DemoConfig.WEBAUTHN_VERIFIER_ADDRESS) {
        SmartAccountBuilders.getCredentialIdStringFromSigner(signer)
    } else {
        null
    }

/**
 * True when [signer] is a passkey that connects to wallet [contractId] on this device only after a
 * confirmation: it is not the connected passkey [connectedCredentialId], it did not create the
 * wallet, and this device holds no record that approves it for the wallet. False while no passkey
 * is connected. A failed record read or address derivation propagates.
 */
internal suspend fun needsConfirmation(
    signer: SmartAccountSigner,
    contractId: String?,
    connectedCredentialId: String?,
    source: PasskeyConfirmationSource
): Boolean {
    if (contractId == null || connectedCredentialId == null) return false
    val credentialId = passkeyCredentialId(signer) ?: return false
    if (SmartAccountBuilders.signerMatchesCredentialId(signer, connectedCredentialId)) return false
    val credentialIdBytes = SmartAccountBuilders.getCredentialIdFromSigner(signer) ?: return false
    if (source.createdWallet(credentialIdBytes) == contractId) return false
    val record = source.record(credentialId)
    // The SDK's own approval check is internal; these are the public fields it reads.
    val approves = record != null && record.deploymentStatus == CredentialDeploymentStatus.DEPLOYED &&
        record.birthWasmHash != null && record.contractId == contractId
    return !approves
}

/**
 * [needsConfirmation] for a screen: a failed check offers nothing and writes its reason to the
 * activity log.
 */
internal suspend fun needsConfirmationOrLog(
    signer: SmartAccountSigner,
    contractId: String?,
    connectedCredentialId: String?,
    source: PasskeyConfirmationSource
): Boolean = try {
    needsConfirmation(signer, contractId, connectedCredentialId, source)
} catch (e: Exception) {
    if (e is CancellationException) throw e
    ActivityLogState.info(
        "Cannot tell whether ${signerLabel(signer)} connects on this device: ${e.message ?: e}"
    )
    false
}

/**
 * Confirms the passkey [credentialId] on this device for the connected wallet, so it connects to
 * the wallet. Prompts the passkey once and sends no transaction. Writes the outcome to the
 * activity log; a cancelled prompt ends it as info.
 */
internal suspend fun confirmPasskeyOnThisDevice(
    credentialId: String,
    source: PasskeyConfirmationSource = kitPasskeyConfirmationSource()
): PasskeyConfirmationResult {
    val label = passkeyLabel(credentialId)
    return try {
        val record = source.confirm(credentialId)
        val message = "$label connects to this wallet on this device" +
            (record.contextRuleId?.let { " through context rule #$it" } ?: "")
        ActivityLogState.success(message)
        PasskeyConfirmationResult(confirmed = true, message = message)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        val reason = e.message ?: e.toString()
        if (isUserCancellation(reason)) {
            val message = "Confirmation of $label cancelled"
            ActivityLogState.info(message)
            PasskeyConfirmationResult(confirmed = false, message = message)
        } else {
            val message = "Failed to confirm $label: $reason"
            ActivityLogState.error(message)
            PasskeyConfirmationResult(confirmed = false, message = message)
        }
    }
}

/**
 * Checks the passkeys in [pending] one at a time, adds an offer with [note] to [offers] for each
 * that needs a confirmation to connect to the connected wallet, and takes each from [pending] once
 * checked, so a cancellation leaves the unchecked ones there.
 */
internal suspend fun collectConfirmationOffers(
    pending: MutableList<SmartAccountSigner>,
    note: String,
    source: PasskeyConfirmationSource,
    offers: MutableList<PasskeyConfirmationOffer>
) {
    while (pending.isNotEmpty()) {
        val signer = pending.first()
        val credentialId = passkeyCredentialId(signer)
        if (credentialId != null && offers.none { it.credentialId == credentialId } &&
            needsConfirmationOrLog(signer, DemoState.contractId, DemoState.credentialId, source)
        ) {
            offers += PasskeyConfirmationOffer(credentialId = credentialId, label = passkeyLabel(credentialId), note = note)
        }
        pending.removeAt(0)
    }
}

/**
 * Deletes this device's record for the connected wallet of each passkey in [removed], the
 * signers a successful removal took off the wallet, and reports each deletion to [onDeleted] as it
 * completes. The SDK deletes a record only when its passkey no longer controls the wallet; when
 * it refuses, the record stays and its message goes to the activity log as info.
 */
internal suspend fun deleteRemovedPasskeyRecords(
    removed: List<SmartAccountSigner>,
    source: PasskeyConfirmationSource,
    onDeleted: (SmartAccountSigner) -> Unit = {}
) {
    val contractId = DemoState.contractId ?: return
    for (signer in removed.distinctBy { it.uniqueKey }) {
        val credentialId = passkeyCredentialId(signer) ?: continue
        val label = passkeyLabel(credentialId)
        try {
            if (source.record(credentialId)?.contractId != contractId) continue
            source.deleteRecord(credentialId)
            ActivityLogState.info("Deleted this device's record of $label")
            onDeleted(signer)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            ActivityLogState.info(e.message ?: "The record of $label stays on this device")
        }
    }
}

/**
 * The offers for the passkeys whose record [deleteRemovedPasskeyRecords] deleted after a signer
 * removal from rule [editedRuleId]: each one that needs a confirmation and that another unexpired
 * context rule holds exactly once. Reads the rules again; without such a rule, or when the rules
 * cannot be read, the passkey gets no offer and one info line.
 */
internal suspend fun offersForDeletedRecords(
    deleted: List<SmartAccountSigner>,
    editedRuleId: UInt,
    source: PasskeyConfirmationSource
): List<PasskeyConfirmationOffer> {
    val candidates = deleted.filter { needsConfirmationOrLog(it, DemoState.contractId, DemoState.credentialId, source) }
    if (candidates.isEmpty()) return emptyList()
    val (rules, latestLedger) = try {
        source.contextRules() to source.latestLedger()
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        for (signer in candidates) {
            ActivityLogState.info(
                "No new confirmation offered for ${signerLabel(signer)}: the context rules could not be read: ${e.message ?: e}"
            )
        }
        return emptyList()
    }
    return candidates.mapNotNull { signer ->
        val holder = rules.filter { rule ->
            val expired = rule.validUntil.let { it != null && it.toLong() < latestLedger }
            rule.id != editedRuleId && !expired &&
                rule.signers.count { SmartAccountBuilders.signersEqual(it, signer) } == 1
        }.minByOrNull { it.id }
        if (holder == null) {
            ActivityLogState.info(
                "No new confirmation offered for ${signerLabel(signer)}: no other unexpired context rule holds it once"
            )
            return@mapNotNull null
        }
        val credentialId = passkeyCredentialId(signer) ?: return@mapNotNull null
        PasskeyConfirmationOffer(
            credentialId = credentialId,
            label = passkeyLabel(credentialId),
            note = "This passkey is still a signer of rule #${holder.id}. Let it connect on this device."
        )
    }
}
