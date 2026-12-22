package com.soneso.smartdemo.flows

/**
 * Edit orchestrator for context rule modifications.
 *
 * [submitContextRuleEdits] executes a sequence of on-chain transactions to apply all
 * changes described in a [ContextRuleEditDiff]. The execution order is:
 *
 * 1. Update name (if changed)
 * 2. Remove deleted signers
 * 3. Add new signers
 * 4. Auth context guard (if new signers were added, skip policy/expiry changes)
 * 5. Remove policies marked for deletion
 * 6. Update modified policies (remove + re-add)
 * 7. Add new policies
 * 8. Update expiration (if changed)
 *
 * All operations pass the selected signers through to the SDK manager methods. When
 * they are empty, the SDK uses single-signer auth with the connected passkey. When
 * non-empty, the SDK routes through the multi-signer pipeline. An applied step can change
 * the rule that authorizes the next one; [EditSignerRefresh] then asks for a fresh selection.
 *
 * On any step failure, execution stops immediately and the result describes which step
 * failed and how many operations completed. The UI should reload the rule from chain
 * to refresh form state after a partial failure.
 */

import com.soneso.smartdemo.config.DemoConfig
import com.soneso.smartdemo.state.ActivityLogState
import com.soneso.smartdemo.state.DemoState
import com.soneso.smartdemo.util.withReadableRuleErrors
import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.smartaccount.core.DelegatedSigner
import com.soneso.stellar.sdk.smartaccount.core.ExternalSigner
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountConstants
import com.soneso.stellar.sdk.smartaccount.oz.SelectedSigner
import com.soneso.stellar.sdk.xdr.SCValXdr
import kotlinx.coroutines.CancellationException

/**
 * Keeps the signers of a multi-step edit current. An applied step can change the rule that
 * authorizes the next one, for example a removed last policy or a signer added to it, so
 * before each later step [load] reads the requirement again. When it differs from the one the
 * signers were chosen for, [reselect] supplies a fresh selection, or null to stop the edit there.
 * Without a connected passkey and with no signer left to pick, the edit stops before the next step.
 *
 * @property selectedFor The requirement the initial signers were chosen for.
 * @property load Loads the signers and the requirement of the rule that authorizes the edit.
 * @property reselect Asks for signers for the changed requirement.
 * @property connectedCredentialId The credential id of the connected passkey.
 */
class EditSignerRefresh(
    val selectedFor: SignerRequirement?,
    val load: suspend () -> SignerChoice,
    val reselect: suspend (SignerChoice) -> List<SelectedSigner>?,
    val connectedCredentialId: () -> String? = { DemoState.credentialId }
)

/**
 * Executes the full edit-mode submission flow for a context rule.
 *
 * Each step that modifies on-chain state is a separate Stellar transaction. The
 * selected signers are passed through to every SDK manager call, allowing the
 * SDK to transparently handle single-signer or multi-signer authorization; [refresh]
 * replaces them when an applied step changed the signers the next step needs.
 *
 * @param diff The computed diff from UI form state describing all changes to apply.
 * @param selectedSigners Signers chosen by the user for multi-signer auth.
 *   Empty list = single-signer mode (connected passkey signs directly).
 * @param refresh Reloads the requirement before each later step, or null to keep [selectedSigners].
 * @param onProgress Callback for per-operation progress messages (UI updates).
 * @return [ContextRuleEditResult] with completion details, partial success info, or error.
 */
suspend fun submitContextRuleEdits(
    diff: ContextRuleEditDiff,
    selectedSigners: List<SelectedSigner>,
    refresh: EditSignerRefresh? = null,
    onProgress: (String) -> Unit
): ContextRuleEditResult = submitContextRuleEdits(diff, selectedSigners, onProgress, refresh, addSigner = ::addSignerByType)

/**
 * Runs [submitContextRuleEdits] with [addSigner] submitting each new signer and [removeSigner]
 * each removal. A failure thrown by a step ends the edit like a failed step. Every return deletes
 * this device's records of the removed passkeys that no longer control the wallet and carries
 * the passkeys the result card offers to let connect on this device. Cancellation propagates
 * after the activity log received what [progress] kept until then.
 */
internal suspend fun submitContextRuleEdits(
    diff: ContextRuleEditDiff,
    selectedSigners: List<SelectedSigner>,
    onProgress: (String) -> Unit,
    refresh: EditSignerRefresh? = null,
    removeSigner: suspend (ruleId: UInt, signerId: UInt, selectedSigners: List<SelectedSigner>) -> ContextRuleResult =
        ::removeSignerFromRule,
    passkeys: PasskeyConfirmationSource = kitPasskeyConfirmationSource(),
    progress: ContextRuleEditProgress = ContextRuleEditProgress(),
    addSigner: suspend (ruleId: UInt, entry: EditSignerEntry, selectedSigners: List<SelectedSigner>) -> ContextRuleResult
): ContextRuleEditResult = try {
    val result = try {
        applyContextRuleEdits(diff, selectedSigners, onProgress, refresh, addSigner, removeSigner, progress)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        failureResult(
            progress.completedOperations, diff.totalOperations, progress.currentStep ?: "Starting the edit",
            e.message ?: e.toString(), progress.transactionHashes
        )
    }
    deleteRemovedPasskeyRecords(progress.removed, passkeys) { progress.uncheckedDeletions += it }
    progress.offers += offersForDeletedRecords(progress.uncheckedDeletions.toList(), diff.ruleId, passkeys)
    progress.uncheckedDeletions.clear()
    collectConfirmationOffers(progress.registeredAdded, NEW_PASSKEY_OFFER_NOTE, passkeys, progress.offers)
    result.copy(
        transactionHashes = progress.transactionHashes.toList(),
        confirmationOffers = progress.offers.distinctBy { it.credentialId }
    )
} catch (e: CancellationException) {
    ActivityLogState.info(progress.cancelledSummary(diff.ruleId, diff.totalOperations))
    throw e
}

/**
 * Applies the steps of [diff] in order and returns at the first failure, recording the completed
 * operations, the signers whose removal succeeded and the registered passkeys whose addition
 * succeeded in [progress].
 */
private suspend fun applyContextRuleEdits(
    diff: ContextRuleEditDiff,
    selectedSigners: List<SelectedSigner>,
    onProgress: (String) -> Unit,
    refresh: EditSignerRefresh?,
    addSigner: suspend (ruleId: UInt, entry: EditSignerEntry, selectedSigners: List<SelectedSigner>) -> ContextRuleResult,
    removeSigner: suspend (ruleId: UInt, signerId: UInt, selectedSigners: List<SelectedSigner>) -> ContextRuleResult,
    progress: ContextRuleEditProgress
): ContextRuleEditResult {
    if (diff.isEmpty) {
        return ContextRuleEditResult(
            success = true,
            completedOperations = 0,
            totalOperations = 0,
            partialDueToAuthGuard = false,
            authGuardMessage = null,
            error = null,
            failedStep = null
        )
    }

    val kit = DemoState.kit
        ?: return ContextRuleEditResult(
            success = false,
            completedOperations = 0,
            totalOperations = diff.totalOperations,
            partialDueToAuthGuard = false,
            authGuardMessage = null,
            error = "Smart Account Kit not initialized",
            failedStep = "Initialization"
        )

    val ruleId = diff.ruleId
    val txHashes = progress.transactionHashes
    var selected = selectedSigners
    var requirement = refresh?.selectedFor

    // Before a step that follows an applied one, the signers are checked against the
    // requirement as it is now. Returns the result that stops the edit, or null to go on.
    suspend fun refreshBefore(stepName: String): ContextRuleEditResult? {
        progress.currentStep = stepName
        if (refresh == null || progress.completedOperations == 0) return null
        val choice = try {
            refresh.load()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return failureResult(
                progress.completedOperations, diff.totalOperations, stepName,
                "The signers could not be loaded: ${e.message ?: e}. Edit the rule again to apply the remaining changes.",
                txHashes
            )
        }
        // Checked before the requirements: a rule with policies has none before and after an
        // applied step, which would keep a selection that names removed signers.
        if (needsPasskeyConnection(choice.signers, refresh.connectedCredentialId())) {
            return failureResult(
                progress.completedOperations, diff.totalOperations, stepName,
                passkeyConnectionRequiredMessage("Editing a context rule"), txHashes
            )
        }
        if (sameRequiredSigners(choice.requirement, requirement)) return null
        val fresh = refresh.reselect(choice) ?: return failureResult(
            progress.completedOperations, diff.totalOperations, stepName,
            "The earlier changes changed the signers this edit needs. Edit the rule again to apply the remaining changes.",
            txHashes
        )
        selected = fresh
        requirement = choice.requirement
        return null
    }

    // Step 1: Update name (if changed)
    if (diff.nameChanged) {
        val stepName = "Updating rule name"
        refreshBefore(stepName)?.let { return it }
        onProgress("$stepName...")
        try {
            val newName = diff.newName ?: ""
            val result = updateContextRuleName(ruleId, newName, selected)
            if (!result.success) {
                return failureResult(progress.completedOperations, diff.totalOperations, stepName, result.error, txHashes)
            }
            progress.completedOperations++
            result.hash?.let { txHashes.add(it) }
            ActivityLogState.info("Rule name updated successfully")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return failureResult(progress.completedOperations, diff.totalOperations, stepName, e.message, txHashes)
        }
    }

    // Step 2: Remove deleted signers (each is a separate transaction).
    // Removals run before additions so that removing a signer and re-adding an equal
    // signer in the same edit does not hit the contract's duplicate-signer check (3007).
    for ((index, signerEntry) in diff.removedSigners.withIndex()) {
        val stepName = "Removing signer ${index + 1} of ${diff.removedSigners.size}"
        refreshBefore(stepName)?.let { return it }
        onProgress("$stepName...")
        try {
            val signerId = signerEntry.onChainId
                ?: throw IllegalStateException("Cannot remove signer without on-chain ID")

            val result = removeSigner(ruleId, signerId, selected)
            if (!result.success) {
                return failureResult(progress.completedOperations, diff.totalOperations, stepName, result.error, txHashes)
            }
            progress.completedOperations++
            result.hash?.let { txHashes.add(it) }
            progress.removed += signerEntry.signer
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return failureResult(progress.completedOperations, diff.totalOperations, stepName, e.message, txHashes)
        }
    }

    // Step 3: Add new signers (each is a separate transaction)
    for ((index, signerEntry) in diff.newSigners.withIndex()) {
        val stepName = "Adding signer ${index + 1} of ${diff.newSigners.size}"
        refreshBefore(stepName)?.let { return it }
        onProgress("$stepName...")
        try {
            val result = addSigner(ruleId, signerEntry, selected)
            if (!result.success) {
                return failureResult(progress.completedOperations, diff.totalOperations, stepName, result.error, txHashes)
            }
            progress.completedOperations++
            result.hash?.let { txHashes.add(it) }
            if (signerEntry.registeredHere) progress.registeredAdded += signerEntry.signer
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return failureResult(progress.completedOperations, diff.totalOperations, stepName, e.message, txHashes)
        }
    }

    // Step 4: Auth context guard
    // If new signers were ADDED (not just removed), skip policy and expiration changes.
    // Adding signers changes the rule's authorization requirements, making subsequent
    // policy operations fail because the auth context no longer matches.
    val hasPendingPolicyOrExpiryChanges = diff.removedPolicies.isNotEmpty() ||
        diff.newPolicies.isNotEmpty() ||
        diff.modifiedPolicies.isNotEmpty() ||
        diff.expiryChanged

    if (diff.newSigners.isNotEmpty() && hasPendingPolicyOrExpiryChanges) {
        val authGuardMsg = "Signer changes were applied successfully. Policy and expiration " +
            "updates were skipped because adding signers changes the rule's authorization " +
            "requirements. Please edit the rule again to apply the remaining changes."
        ActivityLogState.info(authGuardMsg)
        return ContextRuleEditResult(
            success = true,
            completedOperations = progress.completedOperations,
            totalOperations = diff.totalOperations,
            partialDueToAuthGuard = true,
            authGuardMessage = authGuardMsg,
            error = null,
            failedStep = null,
            transactionHashes = txHashes
        )
    }

    // Step 5: Remove policies marked for deletion
    for ((index, policyEntry) in diff.removedPolicies.withIndex()) {
        val stepName = "Removing policy ${index + 1} of ${diff.removedPolicies.size}"
        refreshBefore(stepName)?.let { return it }
        onProgress("$stepName...")
        try {
            val policyId = policyEntry.onChainId
                ?: throw IllegalStateException("Cannot remove policy without on-chain ID")

            val result = removePolicyFromRule(ruleId, policyId, selected)
            if (!result.success) {
                return failureResult(progress.completedOperations, diff.totalOperations, stepName, result.error, txHashes)
            }
            progress.completedOperations++
            result.hash?.let { txHashes.add(it) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return failureResult(progress.completedOperations, diff.totalOperations, stepName, e.message, txHashes)
        }
    }

    // Step 6: Update modified policies.
    // Simple threshold policies use executeAndSubmit to call set_threshold() directly
    // on the policy contract via the smart account's execute() entry point (1 transaction).
    // All other policy types use the remove + re-add path (2 transactions).
    for ((index, policyEntry) in diff.modifiedPolicies.withIndex()) {
        val stepName = "Updating policy ${index + 1} of ${diff.modifiedPolicies.size}"
        refreshBefore(stepName)?.let { return it }
        try {
            val isSimpleThreshold = policyEntry.info?.type == "threshold"

            if (isSimpleThreshold) {
                // Use execute() to call set_threshold() on the policy contract directly.
                // This is a single transaction instead of remove + re-add.
                onProgress("$stepName (set_threshold)...")

                // Extract the new threshold value from the encoded install params map.
                // The scVal is a Map { Symbol("threshold") -> U32(value) }.
                val scVal = policyEntry.scVal
                    ?: throw IllegalStateException("Cannot update threshold without parameter value")
                val paramsMap = Scv.fromMap(scVal)
                val thresholdScVal = paramsMap.entries.firstOrNull { (k, _) ->
                    try { Scv.fromSymbol(k) == "threshold" } catch (_: Exception) { false }
                }?.value ?: throw IllegalStateException("Threshold value not found in policy params")
                val newThreshold = Scv.fromUint32(thresholdScVal)

                // Get the full ContextRule SCVal from the contract (required by set_threshold)
                val contextRuleScVal = kit.contextRuleManager.getContextRule(ruleId)
                val smartAccountAddress = DemoState.contractId
                    ?: throw IllegalStateException("Smart account contract ID not set")

                val targetArgs = listOf(
                    Scv.toUint32(newThreshold),
                    contextRuleScVal,
                    Address(smartAccountAddress).toSCVal()
                )

                val result = if (selected.isEmpty()) {
                    withReadableRuleErrors {
                        kit.transactionOperations.executeAndSubmit(
                            target = policyEntry.address,
                            targetFn = "set_threshold",
                            targetArgs = targetArgs
                        )
                    }
                } else {
                    withReadableRuleErrors {
                        kit.multiSignerManager.multiSignerExecuteAndSubmit(
                            target = policyEntry.address,
                            targetFn = "set_threshold",
                            targetArgs = targetArgs,
                            selectedSigners = selected
                        )
                    }
                }

                if (!result.success) {
                    return failureResult(progress.completedOperations, diff.totalOperations, stepName, result.error, txHashes)
                }
                progress.completedOperations++
                result.hash?.let { txHashes.add(it) }
            } else {
                // All other policy types: remove + re-add (2 transactions)
                onProgress("$stepName (removing old)...")

                val policyId = policyEntry.onChainId
                    ?: throw IllegalStateException("Cannot update policy without on-chain ID")
                val installParams = policyEntry.scVal
                    ?: throw IllegalStateException("Cannot re-add policy without install parameters")

                val removeResult = removePolicyFromRule(ruleId, policyId, selected)
                if (!removeResult.success) {
                    return failureResult(progress.completedOperations, diff.totalOperations, "$stepName (remove)", removeResult.error, txHashes)
                }
                progress.completedOperations++
                removeResult.hash?.let { txHashes.add(it) }

                refreshBefore("$stepName (re-add)")?.let { return it }
                onProgress("$stepName (adding new)...")
                val addResult = addPolicyToRule(ruleId, policyEntry.address, installParams, selected)
                if (!addResult.success) {
                    return failureResult(progress.completedOperations, diff.totalOperations, "$stepName (re-add)", addResult.error, txHashes)
                }
                progress.completedOperations++
                addResult.hash?.let { txHashes.add(it) }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return failureResult(progress.completedOperations, diff.totalOperations, stepName, e.message, txHashes)
        }
    }

    // Step 7: Add new policies (each is a separate transaction)
    for ((index, policyEntry) in diff.newPolicies.withIndex()) {
        val stepName = "Adding policy ${index + 1} of ${diff.newPolicies.size}"
        refreshBefore(stepName)?.let { return it }
        onProgress("$stepName...")
        try {
            val installParams = policyEntry.scVal
                ?: throw IllegalStateException("Cannot add policy without install parameters")

            val result = addPolicyToRule(ruleId, policyEntry.address, installParams, selected)
            if (!result.success) {
                return failureResult(progress.completedOperations, diff.totalOperations, stepName, result.error, txHashes)
            }
            progress.completedOperations++
            result.hash?.let { txHashes.add(it) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return failureResult(progress.completedOperations, diff.totalOperations, stepName, e.message, txHashes)
        }
    }

    // Step 8: Update expiration (if changed)
    if (diff.expiryChanged) {
        val stepName = "Updating expiration"
        refreshBefore(stepName)?.let { return it }
        onProgress("$stepName...")
        try {
            val result = updateContextRuleValidUntil(ruleId, diff.newExpiry, selected)
            if (!result.success) {
                return failureResult(progress.completedOperations, diff.totalOperations, stepName, result.error, txHashes)
            }
            progress.completedOperations++
            result.hash?.let { txHashes.add(it) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return failureResult(progress.completedOperations, diff.totalOperations, stepName, e.message, txHashes)
        }
    }

    ActivityLogState.success("All ${progress.completedOperations} edit operations completed successfully")

    return ContextRuleEditResult(
        success = true,
        completedOperations = progress.completedOperations,
        totalOperations = diff.totalOperations,
        partialDueToAuthGuard = false,
        authGuardMessage = null,
        error = null,
        failedStep = null,
        transactionHashes = txHashes
    )
}

/**
 * Dispatches a signer add operation to the appropriate type-specific flow function.
 *
 * For passkey signers, the public key (first 65 bytes of keyData) and credential ID
 * (remaining bytes after the public key) are extracted from the [ExternalSigner.keyData].
 * For Ed25519 signers, keyData is the 32-byte public key directly.
 *
 * @param ruleId The context rule ID to add the signer to.
 * @param signerEntry The signer entry containing the signer object.
 * @param selectedSigners Signers for multi-signer authorization (empty for single-signer).
 * @return [ContextRuleResult] from the type-specific add operation.
 */
private suspend fun addSignerByType(
    ruleId: UInt,
    signerEntry: EditSignerEntry,
    selectedSigners: List<SelectedSigner>
): ContextRuleResult {
    return when (val signer = signerEntry.signer) {
        is DelegatedSigner -> {
            addDelegatedSignerToRule(ruleId, signer.address, selectedSigners)
        }
        is ExternalSigner -> {
            // Determine if this is a passkey or Ed25519 signer by checking the verifier address
            if (signer.verifierAddress == DemoConfig.WEBAUTHN_VERIFIER_ADDRESS) {
                // Passkey signer: keyData = publicKey (65 bytes) + credentialId (remaining bytes)
                if (signer.keyData.size <= SmartAccountConstants.SECP256R1_PUBLIC_KEY_SIZE) {
                    return ContextRuleResult(
                        success = false,
                        hash = null,
                        error = "Passkey signer keyData too short to contain public key and credential ID"
                    )
                }
                val publicKey = signer.keyData.copyOfRange(0, SmartAccountConstants.SECP256R1_PUBLIC_KEY_SIZE)
                val credentialId = signer.keyData.copyOfRange(
                    SmartAccountConstants.SECP256R1_PUBLIC_KEY_SIZE,
                    signer.keyData.size
                )
                addPasskeySignerToRule(ruleId, publicKey, credentialId, selectedSigners)
            } else if (signer.verifierAddress == DemoConfig.ED25519_VERIFIER_ADDRESS) {
                // Ed25519 signer: keyData IS the 32-byte public key
                addEd25519SignerToRule(ruleId, signer.keyData, selectedSigners)
            } else {
                ContextRuleResult(
                    success = false,
                    hash = null,
                    error = "Unknown verifier address: ${signer.verifierAddress}"
                )
            }
        }
    }
}

/**
 * Creates a failure result with the given step information.
 */
private fun failureResult(
    completedOps: Int,
    totalOps: Int,
    failedStep: String,
    error: String?,
    txHashes: List<String> = emptyList()
): ContextRuleEditResult {
    val msg = error ?: "Unknown error"
    ActivityLogState.error("Edit failed at step '$failedStep': $msg")
    return ContextRuleEditResult(
        success = false,
        completedOperations = completedOps,
        totalOperations = totalOps,
        partialDueToAuthGuard = false,
        authGuardMessage = null,
        error = msg,
        failedStep = failedStep,
        transactionHashes = txHashes
    )
}
