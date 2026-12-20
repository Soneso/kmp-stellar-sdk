//
//  OZValidation.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.smartaccount.oz

import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.SecretSeedRedaction
import com.soneso.stellar.sdk.StrKey
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.addressCredentials
import com.soneso.stellar.sdk.requireContractStrKey
import com.soneso.stellar.sdk.smartaccount.core.ConfigurationException
import com.soneso.stellar.sdk.smartaccount.core.DelegatedSigner
import com.soneso.stellar.sdk.smartaccount.core.ExternalSigner
import com.soneso.stellar.sdk.smartaccount.core.SignerScValFields
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountAuthPayloadCodec
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountSigner
import com.soneso.stellar.sdk.smartaccount.core.ValidationException
import com.soneso.stellar.sdk.xdr.HostFunctionXdr
import com.soneso.stellar.sdk.xdr.InvokeContractArgsXdr
import com.soneso.stellar.sdk.xdr.SCAddressTypeXdr
import com.soneso.stellar.sdk.xdr.SCAddressXdr
import com.soneso.stellar.sdk.xdr.SCSYMBOL_LIMIT
import com.soneso.stellar.sdk.xdr.SCSymbolXdr
import com.soneso.stellar.sdk.xdr.SCValXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizationEntryXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizedFunctionXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizedInvocationXdr
import com.soneso.stellar.sdk.xdr.XdrReader
import com.soneso.stellar.sdk.xdr.XdrWriter
import io.ktor.http.parseUrl

/**
 * Validates that the given string is a valid Stellar contract address (C...).
 * Uses [requireContractStrKey] for full StrKey validation and diagnostics that redact secret seeds.
 *
 * @param address The address string to validate.
 * @param fieldName The field name used in the error message.
 * @throws ValidationException.InvalidAddress if the address is not a valid contract address.
 */
internal fun requireContractAddress(address: String, fieldName: String) {
    try {
        SecretSeedRedaction.seedKind(address)?.let { kind ->
            throw IllegalArgumentException("$fieldName must be a contract (C...) address, got $kind instead of an address")
        }
        requireContractStrKey(address, fieldName)
    } catch (e: IllegalArgumentException) {
        throw ValidationException.invalidAddress(e.message!!)
    }
}

/**
 * Checks if a URL is a valid localhost URL for development.
 *
 * Matches `http://localhost` exactly, or followed by `:` (port) or `/` (path).
 * Rejects URLs like `http://localhost.evil.com`.
 */
internal fun isLocalhostUrl(url: String): Boolean {
    if (!url.startsWith("http://localhost")) return false
    val suffix = url.removePrefix("http://localhost")
    return suffix.isEmpty() || suffix[0] == ':' || suffix[0] == '/'
}

/**
 * Checks the URL of a service the kit talks to: not blank, HTTPS or http://localhost for
 * development, and with a host once the trailing slashes are stripped.
 *
 * @param url The configured URL
 * @param name The service name the error message starts with, such as "Indexer"
 * @return The URL without trailing slashes
 * @throws ConfigurationException.InvalidConfig if the URL is blank, uses another scheme, has no
 *   host, or cannot be parsed
 */
internal fun requireSecureEndpointUrl(url: String, name: String): String {
    if (url.isBlank()) throw ConfigurationException.invalidConfig("$name URL is required")
    if (!url.startsWith("https://") && !isLocalhostUrl(url)) throw ConfigurationException.invalidConfig(
        "$name URL must use HTTPS (or http://localhost for development): $url"
    )
    val stripped = url.trimEnd('/')
    // `https://` alone passes the scheme check but would fail only at the first request. The
    // authority is checked first because ktor reads `https:///path` with the host "path".
    val authority = stripped.substringAfter("://").takeWhile { it !in "/?#" }
    if (authority.isEmpty() || parseUrl(stripped)?.host.isNullOrEmpty()) throw ConfigurationException.invalidConfig(
        "$name URL must include a host: $url"
    )
    return stripped
}

/**
 * Validates that the given string is a valid Stellar address (G... account or C... contract).
 * Uses full StrKey validation including CRC16 checksum.
 *
 * @param address The address string to validate.
 * @param fieldName The field name used in the error message.
 * @throws ValidationException.InvalidAddress if the address is not a valid Stellar address.
 */
internal fun requireStellarAddress(address: String, fieldName: String) {
    if (!StrKey.isValidEd25519PublicKey(address) && !StrKey.isValidContract(address)) {
        throw ValidationException.invalidAddress(
            "$fieldName must be a valid Stellar address (G... or C...), got: ${SecretSeedRedaction.keyPositionText(address)}"
        )
    }
}

/**
 * Validates a context rule name: non-empty and within the OZ contract's
 * [OZConstants.MAX_NAME_SIZE]-byte (UTF-8) limit. Rejecting oversized names client-side
 * turns an opaque on-chain failure into a clear error before submission.
 *
 * @param name The context rule name to validate.
 * @throws ValidationException.InvalidInput if the name is empty or exceeds the byte limit.
 */
internal fun requireValidContextRuleName(name: String) {
    if (name.isEmpty()) {
        throw ValidationException.invalidInput("name", "Context rule name cannot be empty")
    }
    val byteLength = name.encodeToByteArray().size
    if (byteLength > OZConstants.MAX_NAME_SIZE) {
        throw ValidationException.invalidInput(
            "name",
            "Context rule name cannot exceed ${OZConstants.MAX_NAME_SIZE} bytes, got: $byteLength"
        )
    }
}

/**
 * Validates a contract function name: not blank and within the [SCSYMBOL_LIMIT]-byte (UTF-8)
 * limit of the symbol it is encoded as.
 *
 * @param targetFn The function name to validate.
 * @throws ValidationException.InvalidInput if the name is blank or exceeds the byte limit.
 */
internal fun requireValidFunctionName(targetFn: String) {
    if (targetFn.isBlank()) {
        throw ValidationException.invalidInput("targetFn", "Function name cannot be empty")
    }
    val byteLength = targetFn.encodeToByteArray().size
    if (byteLength > SCSYMBOL_LIMIT) {
        throw ValidationException.invalidInput(
            "targetFn",
            "Function name cannot exceed $SCSYMBOL_LIMIT bytes, got: $byteLength"
        )
    }
}

/**
 * Validates signers that are about to be added to the smart account [walletContractId].
 *
 * A Delegated signer must be a Stellar account (G-address) other than the shared default
 * deployer ([OZSmartAccountConfig.createDefaultDeployer]). A contract delegate can let anyone
 * authorize the account without a key (GHSA-jpg9-m7w4-c7wc), the wallet itself included, and
 * the default deployer's secret derives from a public string. An External signer's key data
 * must not exceed the OZ contract's [OZConstants.MAX_EXTERNAL_KEY_SIZE]-byte limit.
 *
 * Signers already on a wallet are not checked here; reading them never fails on these rules.
 *
 * @param signers The signers to validate.
 * @param walletContractId The smart account (C-address) the signers are added to.
 * @throws ValidationException.InvalidInput if a Delegated signer is the default deployer or
 *   the wallet itself, or if an external signer's key data is too large.
 * @throws ValidationException.InvalidAddress if a Delegated signer is not a G-address.
 */
internal suspend fun requireValidSigners(signers: List<SmartAccountSigner>, walletContractId: String) {
    val fields = signers.map { signer ->
        when (signer) {
            is DelegatedSigner -> SignerScValFields.Delegated(signer.address)
            is ExternalSigner -> SignerScValFields.External(signer.verifierAddress, signer.keyData)
        }
    }
    requireValidSignerFields(fields, walletContractId)
}

/**
 * The rules of [requireValidSigners] on signer fields, which carry no check of the typed
 * signers, plus the refusal of a muxed contract address (W...) as a Delegated address or an
 * External verifier, which only a raw signer value can carry.
 */
private suspend fun requireValidSignerFields(signers: List<SignerScValFields>, walletContractId: String) {
    var defaultDeployerAddress: String? = null
    for (signer in signers) {
        when (signer) {
            is SignerScValFields.Delegated -> {
                requireConvertibleSignerAddress(signer.address, "Delegated signer address")
                val deployerAddress = defaultDeployerAddress
                    ?: OZSmartAccountConfig.createDefaultDeployer().getAccountId().also { defaultDeployerAddress = it }
                requireValidDelegatedSigner(signer.address, walletContractId, deployerAddress)
            }
            is SignerScValFields.External -> {
                requireConvertibleSignerAddress(signer.verifierAddress, "External signer verifier address")
                if (signer.keyData.size > OZConstants.MAX_EXTERNAL_KEY_SIZE) {
                    throw ValidationException.invalidInput(
                        "keyData",
                        "External signer key data cannot exceed ${OZConstants.MAX_EXTERNAL_KEY_SIZE} bytes, " +
                            "got: ${signer.keyData.size}"
                    )
                }
            }
        }
    }
}

/**
 * Refuses a signer [address] of the muxed contract type (W...); every other address type passes.
 */
private fun requireConvertibleSignerAddress(address: String, field: String) {
    if (Address(address).addressType == Address.AddressType.MUXED_CONTRACT) {
        throw ValidationException.invalidInput(
            "signer",
            "$field has an unsupported address type: ${SCAddressTypeXdr.SC_ADDRESS_TYPE_MUXED_CONTRACT.name}, got: $address"
        )
    }
}

private fun requireValidDelegatedSigner(address: String, walletContractId: String, defaultDeployerAddress: String) {
    if (address == defaultDeployerAddress) {
        throw ValidationException.invalidInput(
            "signer",
            "The shared default deployer $address cannot be a delegated signer: its secret derives " +
                "from a public string, so anyone could authorize the account through it"
        )
    }
    if (address == walletContractId) {
        throw ValidationException.invalidInput(
            "signer",
            "The smart account $walletContractId cannot be its own delegated signer"
        )
    }
    if (!StrKey.isValidEd25519PublicKey(address)) {
        throw ValidationException.invalidAddress(
            "A delegated signer must be a Stellar account (G-address), got: $address. " +
                "Delegating to a contract can let anyone authorize the account."
        )
    }
}

/**
 * Whether a signing pipeline is submitting a generic operation or a dedicated wallet admin call.
 */
internal enum class OZMutationIntent {
    GENERIC,
    ADMIN
}

private val UPGRADE_FUNCTION: SCSymbolXdr = SCSymbolXdr("upgrade")

/**
 * Smart-account contract functions that change wallet state (signers, policies, context rules,
 * code, or mediated execution). Looked up by raw symbol bytes so non-UTF-8 symbols match none.
 */
private val WALLET_MUTATION_FUNCTIONS: Set<SCSymbolXdr> = setOf(
    SCSymbolXdr("execute"),
    UPGRADE_FUNCTION,
    SCSymbolXdr("add_policy"),
    SCSymbolXdr("remove_policy"),
    SCSymbolXdr("add_signer"),
    SCSymbolXdr("remove_signer"),
    SCSymbolXdr("add_context_rule"),
    SCSymbolXdr("remove_context_rule"),
    SCSymbolXdr("batch_add_signer"),
    SCSymbolXdr("update_context_rule_name"),
    SCSymbolXdr("update_context_rule_valid_until")
)

/**
 * Returns the strkey of an account or contract [SCAddressXdr], and refuses every other arm.
 *
 * Decides by union arm rather than [Address.fromSCAddress] because that conversion also accepts
 * muxed contracts, which are invalid here.
 */
internal fun requireAccountOrContractAddress(address: SCAddressXdr, field: String): String = when (address) {
    is SCAddressXdr.AccountId, is SCAddressXdr.ContractId -> Address.fromSCAddress(address).toString()
    is SCAddressXdr.MuxedAccount ->
        throw ValidationException.InvalidInput("$field has an unsupported address type: scAddressTypeMuxedAccount")
    is SCAddressXdr.ClaimableBalanceId ->
        throw ValidationException.InvalidInput("$field has an unsupported address type: scAddressTypeClaimableBalance")
    is SCAddressXdr.LiquidityPoolId ->
        throw ValidationException.InvalidInput("$field has an unsupported address type: scAddressTypeLiquidityPool")
    is SCAddressXdr.MuxedContract ->
        throw ValidationException.InvalidInput("$field has an unsupported address type: scAddressTypeMuxedContract")
}

private data class WalletMutationMatch(
    val depth: Int,
    val call: InvokeContractArgsXdr
)

/**
 * Validates that [entry] for [walletContractId] invokes wallet mutation functions only when
 * [adminHostFunction] is present, and then only as the sole mutation at the root matching the
 * submitted host function (with an accepted upgrade target and self operator for `upgrade`).
 * On both paths it refuses an invocation target anywhere in the tree that is neither an account
 * nor a contract address.
 *
 * @throws ValidationException.InvalidInput if an invocation target has an unsupported address
 *   type, a wallet mutation appears on a generic path, is nested or repeated, differs from
 *   [adminHostFunction], or is an `upgrade` with a refused hash or operator.
 */
internal fun requireWalletMutationIntent(
    entry: SorobanAuthorizationEntryXdr,
    walletContractId: String,
    adminHostFunction: HostFunctionXdr?,
    acceptedWasmHashes: Set<String>
) {
    val matches = mutableListOf<WalletMutationMatch>()
    val stack = ArrayDeque<Pair<SorobanAuthorizedInvocationXdr, Int>>()
    stack.addLast(entry.rootInvocation to 0)
    while (stack.isNotEmpty()) {
        val (invocation, depth) = stack.removeLast()
        if (invocation.function is SorobanAuthorizedFunctionXdr.ContractFn) {
            val call = invocation.function.value
            val target = requireAccountOrContractAddress(call.contractAddress, "Authorized invocation target")
            if (target == walletContractId && call.functionName in WALLET_MUTATION_FUNCTIONS) {
                matches.add(WalletMutationMatch(depth, call))
            }
        }
        // Push sub-invocations in reverse so the stack visits each child subtree in list order.
        for (i in invocation.subInvocations.lastIndex downTo 0) {
            stack.addLast(invocation.subInvocations[i] to (depth + 1))
        }
    }

    if (matches.isEmpty()) return

    if (adminHostFunction == null) {
        throw ValidationException.InvalidInput(
            "Refusing a smart-account mutation on a generic signing path. Use the dedicated admin signing method."
        )
    }

    val mutation = matches.singleOrNull()?.takeIf { it.depth == 0 }
        ?: throw ValidationException.InvalidInput(
            "Refusing nested or multiple smart-account mutations in one authorization tree."
        )

    val hostCall = (adminHostFunction as? HostFunctionXdr.InvokeContract)?.value
        ?: throw ValidationException.InvalidInput(
            "The admin authorization root does not match an invokeContract transaction."
        )

    val rootBytes = XdrWriter().also { mutation.call.encode(it) }.toByteArray()
    val hostBytes = XdrWriter().also { hostCall.encode(it) }.toByteArray()
    if (!rootBytes.contentEquals(hostBytes)) {
        throw ValidationException.InvalidInput(
            "The admin authorization root does not match the transaction host function."
        )
    }

    if (mutation.call.functionName == UPGRADE_FUNCTION) {
        requireValidUpgradeTarget(mutation.call, walletContractId, acceptedWasmHashes)
    }
}

private fun requireValidUpgradeTarget(
    call: InvokeContractArgsXdr,
    walletContractId: String,
    acceptedWasmHashes: Set<String>
) {
    val wasmHashArg = call.args.getOrNull(0) as? SCValXdr.Bytes
        ?: throw ValidationException.InvalidInput("The upgrade target must be a 32-byte WASM hash.")
    val wasmHashBytes = wasmHashArg.value.value
    if (wasmHashBytes.size != 32) {
        throw ValidationException.InvalidInput(
            "newWasmHash must be a 32-byte hash (got ${wasmHashBytes.size} bytes)"
        )
    }
    val wasmHashHex = Util.bytesToHex(wasmHashBytes)
    // Every accepted hash has a digest scheme; the config requires it.
    if (wasmHashHex !in acceptedWasmHashes) {
        throw ValidationException.InvalidInput(
            "newWasmHash $wasmHashHex is not in `acceptedWasmHashes`, so the SDK would refuse to connect to the wallet after the upgrade"
        )
    }
    val operatorArg = call.args.getOrNull(1) as? SCValXdr.Address
        ?: throw ValidationException.InvalidInput("The upgrade operator must be the wallet itself.")
    val operator = requireAccountOrContractAddress(operatorArg.value, "Upgrade operator")
    if (operator != walletContractId) {
        throw ValidationException.InvalidInput("The upgrade operator must be the wallet itself.")
    }
}

/**
 * Checks every address-bearing credential address in [authEntries], then runs
 * [requireWalletMutationIntent] and [requireValidAddedSigners] in list order on every entry
 * whose credential address is [walletContractId].
 *
 * @return The entries whose credential address is [walletContractId], in list order
 */
internal suspend fun requireValidAuthEntries(
    authEntries: List<SorobanAuthorizationEntryXdr>,
    walletContractId: String,
    adminHostFunction: HostFunctionXdr?,
    acceptedWasmHashes: Set<String>
): List<SorobanAuthorizationEntryXdr> {
    val walletEntries = authEntries.filter { entry ->
        val credentials = entry.credentials.addressCredentials() ?: return@filter false
        requireAccountOrContractAddress(credentials.address, "Auth entry credential address") == walletContractId
    }
    for (entry in walletEntries) {
        requireWalletMutationIntent(entry, walletContractId, adminHostFunction, acceptedWasmHashes)
        requireValidAddedSigners(entry, walletContractId)
    }
    return walletEntries
}

/** Returns an independent copy of [hostFunction] via XDR round-trip so caller mutations cannot affect it. */
internal fun cloneHostFunction(hostFunction: HostFunctionXdr): HostFunctionXdr {
    val writer = XdrWriter()
    hostFunction.encode(writer)
    return HostFunctionXdr.decode(XdrReader(writer.toByteArray()))
}

/** Returns an independent copy of [entry] via XDR round-trip so callback mutations cannot affect it. */
internal fun cloneAuthEntry(entry: SorobanAuthorizationEntryXdr): SorobanAuthorizationEntryXdr {
    val writer = XdrWriter()
    entry.encode(writer)
    return SorobanAuthorizationEntryXdr.decode(XdrReader(writer.toByteArray()))
}

/**
 * Wallet functions that add signers, with the index of the argument that holds them and
 * whether that argument is a `Vec` of signers (stellar-accounts 0.8.0 signatures:
 * `add_signer(context_rule_id, signer)`, `batch_add_signer(context_rule_id, signers)`,
 * `add_context_rule(context_type, name, valid_until, signers, policies)`). The function name
 * of a call is looked up by its bytes, so a name that is not valid UTF-8 matches none.
 */
private val SIGNER_ADDING_FUNCTIONS: Map<SCSymbolXdr, Pair<Int, Boolean>> = mapOf(
    SCSymbolXdr("add_signer") to (1 to false),
    SCSymbolXdr("batch_add_signer") to (1 to true),
    SCSymbolXdr("add_context_rule") to (3 to true)
)

/**
 * Validates, with the rules of [requireValidSigners], every signer that an `add_signer`,
 * `batch_add_signer` or `add_context_rule` call on the smart account [walletContractId] adds,
 * as the root call of [entry]. The mutation guard runs first, so a signer-adding call on the
 * smart account is the root.
 *
 * The signing pipelines run this over each smart account entry before they ask any signer,
 * so a transaction built from raw contract calls cannot add a Delegated signer that
 * `OZSignerManager.addDelegated` or `OZContextRuleManager.addContextRule` refuses. The rules
 * apply to the fields of each signer value, without the checks of [DelegatedSigner] and
 * [ExternalSigner]: an External signer with empty key data or with a verifier that is no
 * contract passes, as the contract accepts it, while a muxed contract address (W...) fails.
 * A call without the signer argument is left to the contract, which rejects it.
 *
 * @param entry The smart account authorization entry about to be signed.
 * @param walletContractId The smart account (C-address) whose entries are signed.
 * @throws ValidationException if an added signer fails [requireValidSigners], or if the
 *   signer list argument of `batch_add_signer` or `add_context_rule` is not a `Vec`.
 * @throws com.soneso.stellar.sdk.smartaccount.core.TransactionException.SigningFailed if an
 *   added signer is not a valid signer ScVal.
 */
internal suspend fun requireValidAddedSigners(entry: SorobanAuthorizationEntryXdr, walletContractId: String) {
    val contractFn = entry.rootInvocation.function as? SorobanAuthorizedFunctionXdr.ContractFn ?: return
    val call = contractFn.value
    val (argumentIndex, isList) = SIGNER_ADDING_FUNCTIONS[call.functionName] ?: return
    val functionName = call.functionName.value
    if (Address.fromSCAddress(call.contractAddress).toString() != walletContractId) return
    val argument = call.args.getOrNull(argumentIndex) ?: return
    val signerValues = if (isList) {
        val vector = argument as? SCValXdr.Vec
            ?: throw ValidationException.invalidInput(
                "signers",
                "$functionName on $walletContractId carries ${argument.discriminant} at argument " +
                    "$argumentIndex, where a Vec of signers is expected"
            )
        vector.value?.value.orEmpty()
    } else {
        listOf(argument)
    }
    requireValidSignerFields(signerValues.map { SmartAccountAuthPayloadCodec.signerFieldsFromScVal(it) }, walletContractId)
}

/**
 * Validates constructor / context-rule policies: at most [OZConstants.MAX_POLICIES] entries,
 * each keyed by a valid contract address (C...). The values are pre-encoded install-param
 * ScVals and are not inspected here.
 *
 * @param policies Policy install params keyed by policy contract address.
 * @throws ValidationException.InvalidInput if too many policies are supplied.
 * @throws ValidationException.InvalidAddress if a policy key is not a valid contract address.
 */
internal fun requireValidPolicies(policies: Map<String, SCValXdr>) {
    if (policies.size > OZConstants.MAX_POLICIES) {
        throw ValidationException.invalidInput(
            "policies",
            "Cannot install more than ${OZConstants.MAX_POLICIES} policies, got: ${policies.size}"
        )
    }
    for ((address, _) in policies) {
        requireContractAddress(address, "policyAddress")
    }
}
