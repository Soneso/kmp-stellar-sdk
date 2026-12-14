package com.soneso.smartdemo.flows

import com.soneso.smartdemo.config.DemoConfig
import com.soneso.stellar.sdk.StrKey
import com.soneso.stellar.sdk.smartaccount.core.DelegatedSigner
import com.soneso.stellar.sdk.smartaccount.core.ExternalSigner
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountSigner
import com.soneso.stellar.sdk.smartaccount.oz.ContextRuleType
import com.soneso.stellar.sdk.smartaccount.oz.ParsedContextRule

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
