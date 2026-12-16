package com.soneso.smartdemo.flows

import com.soneso.smartdemo.config.DemoConfig
import com.soneso.stellar.sdk.StrKey
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.smartaccount.core.DelegatedSigner
import com.soneso.stellar.sdk.smartaccount.core.ExternalSigner
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountSigner
import com.soneso.stellar.sdk.smartaccount.oz.ContextRuleType
import com.soneso.stellar.sdk.smartaccount.oz.CredentialDeploymentStatus
import com.soneso.stellar.sdk.smartaccount.oz.ParsedContextRule
import com.soneso.stellar.sdk.smartaccount.oz.StoredCredential
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.yield

/** A WebAuthn signer: a 65-byte public key followed by a 16-byte credential id made of [seed]. */
internal fun passkeySigner(seed: Int): ExternalSigner = ExternalSigner(
    verifierAddress = DemoConfig.WEBAUTHN_VERIFIER_ADDRESS,
    keyData = ByteArray(65) { 4 } + ByteArray(16) { seed.toByte() }
)

/** A Stellar account signer whose public key is made of [seed]. */
internal fun delegatedSigner(seed: Int): DelegatedSigner =
    DelegatedSigner(StrKey.encodeEd25519PublicKey(ByteArray(32) { seed.toByte() }))

/** A parsed context rule with the given fields. */
internal fun rule(
    id: UInt,
    context: ContextRuleType,
    signers: List<SmartAccountSigner>,
    policies: List<String> = emptyList(),
    validUntil: UInt? = null,
    name: String = "Rule $id"
): ParsedContextRule = ParsedContextRule(
    id = id,
    contextType = context,
    name = name,
    signers = signers,
    signerIds = signers.indices.map { it.toUInt() },
    policies = policies,
    policyIds = policies.indices.map { it.toUInt() },
    validUntil = validUntil
)

/** The credential id of [passkeySigner] with [seed]. */
internal fun passkeyId(seed: Int): String = Util.base64urlEncode(ByteArray(16) { seed.toByte() })

/** The connected wallet of the passkey tests. */
internal const val WALLET = "CWALLET"

/** A record of [credentialId] for [contractId] that approves the passkey when [approved]. */
internal fun storedRecord(credentialId: String, contractId: String = WALLET, approved: Boolean = true, ruleId: UInt? = 1u) =
    StoredCredential(
        credentialId = credentialId,
        publicKey = ByteArray(65) { 4 },
        contractId = contractId,
        deploymentStatus = if (approved) CredentialDeploymentStatus.DEPLOYED else CredentialDeploymentStatus.PENDING,
        contextRuleId = ruleId,
        birthWasmHash = if (approved) "ab".repeat(32) else null
    )

/**
 * A [PasskeyConfirmationSource] over in-memory records, the wallets in [creators] (credential id to
 * the wallet it created) and [rules]. Records every call in [calls]; a set failure is thrown by its call.
 * Every recorded call suspends; the call named [cancelOn] cancels the calling coroutine first.
 */
internal class FakePasskeySource(
    val records: MutableMap<String, StoredCredential> = mutableMapOf(),
    private val creators: Map<String, String> = emptyMap(),
    var rules: List<ParsedContextRule> = emptyList(),
    private val latestLedger: Long = 1_000
) : PasskeyConfirmationSource {
    val calls = mutableListOf<String>()
    var recordFailure: Exception? = null
    var confirmFailure: Exception? = null
    var deleteFailure: Exception? = null
    var rulesFailure: Exception? = null
    var cancelOn: String? = null

    private suspend fun step(call: String) {
        calls += call
        if (call == cancelOn) currentCoroutineContext().cancel()
        yield()
    }

    override suspend fun record(credentialId: String): StoredCredential? {
        step("record $credentialId")
        recordFailure?.let { throw it }
        return records[credentialId]
    }

    override suspend fun createdWallet(credentialId: ByteArray): String =
        creators[Util.base64urlEncode(credentialId)] ?: "COTHER"

    override suspend fun confirm(credentialId: String): StoredCredential {
        step("confirm $credentialId")
        confirmFailure?.let { throw it }
        return storedRecord(credentialId, ruleId = 3u).also { records[credentialId] = it }
    }

    override suspend fun deleteRecord(credentialId: String) {
        step("delete $credentialId")
        deleteFailure?.let { throw it }
        records.remove(credentialId)
    }

    override suspend fun contextRules(): List<ParsedContextRule> {
        step("rules")
        rulesFailure?.let { throw it }
        return rules
    }

    override suspend fun latestLedger(): Long = latestLedger
}
