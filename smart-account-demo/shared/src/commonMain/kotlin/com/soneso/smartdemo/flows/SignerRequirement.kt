package com.soneso.smartdemo.flows

import com.soneso.smartdemo.config.DemoConfig
import com.soneso.smartdemo.state.DemoState
import com.soneso.smartdemo.util.formatSignerForDisplay
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.smartaccount.core.DelegatedSigner
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountBuilders
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountSigner
import com.soneso.stellar.sdk.smartaccount.oz.ContextRuleType
import com.soneso.stellar.sdk.smartaccount.oz.ParsedContextRule
import kotlinx.coroutines.CancellationException

/**
 * The signers an operation must carry because the context rule that authorizes it has no
 * policies: such a rule authorizes a call only when every one of its signers signs.
 *
 * @property ruleId Id of the authorizing rule.
 * @property ruleName Name of the authorizing rule.
 * @property signers Every signer of the authorizing rule.
 */
data class SignerRequirement(
    val ruleId: UInt,
    val ruleName: String,
    val signers: List<SmartAccountSigner>
)

/**
 * The signers of the connected account and the requirement of the rule that authorizes an
 * operation, from one read of the context rules.
 *
 * @property signers The signers of every rule, each once.
 * @property requirement The signers the operation must carry, or null when none are known
 *   before the signers are chosen.
 * @property storedCredentialIds Credential ids of the required passkeys this device stores.
 */
data class SignerChoice(
    val signers: List<SmartAccountSigner>,
    val requirement: SignerRequirement?,
    val storedCredentialIds: Set<String>
)

/**
 * Returns the requirement of the rule that authorizes an operation in [context], or null when
 * that rule is not known before the signers are chosen or has policies.
 *
 * The SDK resolves the rule the same way (`OZContextRuleManager.resolveContextRuleIdsForEntry`):
 * rules whose `validUntil` lies before [latestLedger] do not match, a Default rule matches every
 * context, and a single matching rule authorizes whatever signers are selected. With several
 * matching rules the SDK chooses by the selected signers, so no requirement holds beforehand.
 * Without [latestLedger] no rule counts as expired.
 */
fun signerRequirementFor(
    rules: List<ParsedContextRule>,
    context: ContextRuleType,
    latestLedger: Long?
): SignerRequirement? {
    val candidates = rules.filter { rule ->
        val validUntil = rule.validUntil
        val expired = latestLedger != null && validUntil != null && validUntil.toLong() < latestLedger
        !expired && (rule.contextType is ContextRuleType.Default || rule.contextType == context)
    }
    val rule = candidates.singleOrNull() ?: return null
    if (rule.policies.isNotEmpty() || rule.signers.isEmpty()) return null
    return SignerRequirement(ruleId = rule.id, ruleName = rule.name, signers = rule.signers)
}

/**
 * True when a passkey is connected and [signers] is empty or holds only that passkey, which then
 * signs without the signer dialog. Any other signer goes through the dialog, where the user enters
 * its secret or connects its wallet. Without a connected passkey every signer goes through the
 * dialog: the SDK refuses the single-passkey path then.
 */
fun isConnectedPasskeyOnly(signers: List<SmartAccountSigner>, connectedCredentialId: String?): Boolean {
    if (connectedCredentialId == null) return false
    if (signers.isEmpty()) return true
    val only = signers.singleOrNull() ?: return false
    return SmartAccountBuilders.signerMatchesCredentialId(only, connectedCredentialId)
}

/**
 * True when no passkey is connected and [signers] is empty: the dialog has nothing to offer and
 * the SDK refuses the single-passkey path, so the action ends without a submission.
 */
fun needsPasskeyConnection(signers: List<SmartAccountSigner>, connectedCredentialId: String?): Boolean =
    connectedCredentialId == null && signers.isEmpty()

/** The line shown in place of [action], or when it ends, because it needs a connected passkey. */
fun passkeyConnectionRequiredMessage(action: String): String = "$action needs a connection with a passkey."

/** A short label for [signer] in messages, such as "Passkey AbCdEfGhIjKlMnOp..." or "G-Address GABCDE...VWXYZ1". */
fun signerLabel(signer: SmartAccountSigner): String {
    val info = formatSignerForDisplay(signer)
    val isPasskey = SmartAccountBuilders.getCredentialIdStringFromSigner(signer) != null
    val display = if (isPasskey && info.display.length > 16) "${info.display.take(16)}..." else info.display
    return "${info.type} $display"
}

/** True when [a] and [b] require the same signers; no requirement counts as its own value. */
fun sameRequiredSigners(a: SignerRequirement?, b: SignerRequirement?): Boolean {
    if (a == null || b == null) return a == null && b == null
    return a.ruleId == b.ruleId && a.signers.map { it.uniqueKey }.toSet() == b.signers.map { it.uniqueKey }.toSet()
}

/**
 * The signers the dialog selects when it opens: the connected passkey, each required passkey in
 * [storedCredentialIds], and the required Stellar account whose wallet [connectedWalletAddress]
 * is connected. Returns their unique keys.
 */
fun initialSignerSelection(
    signers: List<SmartAccountSigner>,
    requirement: SignerRequirement?,
    storedCredentialIds: Set<String>,
    connectedCredentialId: String?,
    connectedWalletAddress: String?
): Set<String> {
    val required = requirement?.signers.orEmpty().map { it.uniqueKey }.toSet()
    return signers.filter { signer ->
        val credentialId = SmartAccountBuilders.getCredentialIdStringFromSigner(signer)
        when {
            credentialId != null -> credentialId == connectedCredentialId ||
                (signer.uniqueKey in required && credentialId in storedCredentialIds)
            signer is DelegatedSigner -> signer.uniqueKey in required && signer.address == connectedWalletAddress
            else -> false
        }
    }.map { it.uniqueKey }.toSet()
}

/** The required signers that [selectedKeys] does not hold, in the rule's order. */
fun missingRequiredSigners(requirement: SignerRequirement?, selectedKeys: Set<String>): List<SmartAccountSigner> =
    requirement?.signers.orEmpty().filter { it.uniqueKey !in selectedKeys }

/** True when the dialog may confirm: at least one signer and every required signer selected. */
fun canConfirmSignerSelection(requirement: SignerRequirement?, selectedKeys: Set<String>): Boolean =
    selectedKeys.isNotEmpty() && missingRequiredSigners(requirement, selectedKeys).isEmpty()

/** Reads what [loadSignerChoice] needs from the network and this device. */
interface SignerSource {
    /** Every context rule of the connected account. */
    suspend fun contextRules(): List<ParsedContextRule>

    /** The latest ledger, which rule expiry is judged against. */
    suspend fun latestLedger(): Long

    /** True when this device stores the passkey [credentialId]. */
    suspend fun isStored(credentialId: String): Boolean
}

/** The [SignerSource] of the connected wallet: the kit's rules, the RPC's latest ledger, the kit's storage. */
fun kitSignerSource(): SignerSource = object : SignerSource {
    override suspend fun contextRules(): List<ParsedContextRule> {
        val kit = DemoState.kit ?: throw IllegalStateException("Smart Account Kit not initialized")
        return kit.contextRuleManager.listContextRules()
    }

    override suspend fun latestLedger(): Long =
        SorobanServer(DemoConfig.RPC_URL).use { it.getLatestLedger().sequence.toLong() }

    override suspend fun isStored(credentialId: String): Boolean = DemoState.storage?.get(credentialId) != null
}

/**
 * Loads the signers and the requirement of the rule that authorizes an operation in [context],
 * from one read of the rules. A failure to read the rules or the latest ledger propagates: an
 * expired rule counted as a candidate would hide the requirement. A stored passkey entry that
 * cannot be read counts as not stored, so the user selects it.
 */
suspend fun loadSignerChoice(context: ContextRuleType, source: SignerSource = kitSignerSource()): SignerChoice {
    val rules = source.contextRules()
    val requirement = signerRequirementFor(rules, context, source.latestLedger())
    val stored = mutableSetOf<String>()
    for (signer in requirement?.signers.orEmpty()) {
        val credentialId = SmartAccountBuilders.getCredentialIdStringFromSigner(signer) ?: continue
        val isStored = try {
            source.isStored(credentialId)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            false
        }
        if (isStored) stored.add(credentialId)
    }
    return SignerChoice(
        signers = SmartAccountBuilders.collectUniqueSigners(rules.flatMap { it.signers }),
        requirement = requirement,
        storedCredentialIds = stored
    )
}
