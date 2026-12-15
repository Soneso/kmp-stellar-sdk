//
//  OZContextRuleManager.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.smartaccount.oz
import com.soneso.stellar.sdk.SecretSeedRedaction
import com.soneso.stellar.sdk.smartaccount.core.*

import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.xdr.HostFunctionXdr
import com.soneso.stellar.sdk.xdr.InvokeContractArgsXdr
import com.soneso.stellar.sdk.xdr.SCSymbolXdr
import com.soneso.stellar.sdk.xdr.SCValXdr
import com.soneso.stellar.sdk.xdr.ContractExecutableXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizationEntryXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizedFunctionXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizedInvocationXdr
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Type of context rule that determines which operations it applies to.
 *
 * Context rules use pattern matching to determine when signers and policies should be enforced.
 * Four types of context matching are supported:
 * - Default: Matches any operation (fallback rule)
 * - CallContract: Matches invocations to a specific contract address
 * - CreateContract: Matches contract deployments using a specific WASM hash
 * - CreateContractExternalRef: Matches contract deployments from the executable reference that
 *   an owner contract stores under a tag (CAP-0085)
 *
 * Example usage:
 * ```kotlin
 * // Default rule applies to all operations
 * val defaultRule = ContextRuleType.Default
 *
 * // Rule for calling a specific token contract
 * val tokenRule = ContextRuleType.CallContract("CBCD1234...")
 *
 * // Rule for deploying contracts with a specific WASM hash
 * val deployRule = ContextRuleType.CreateContract(wasmHashData)
 *
 * // Rule for deploying contracts from an executable reference
 * val refRule = ContextRuleType.CreateContractExternalRef(owner = "CDEF5678...", tag = "account-v1")
 * ```
 *
 * `toString` returns a short key that error messages use to name a context: `Default`,
 * `CallContract:<contract address>`, `CreateContract:<WASM hash in lowercase hex>` and
 * `CreateContractExternalRef:<owner>:<tag>`. A deployment whose reference tag is not valid
 * UTF-8 is named `CreateContractExternalRef:<owner>:invalid UTF-8 tag <tag bytes in lowercase hex>`.
 */
sealed class ContextRuleType {
    /**
     * Matches any operation (fallback/default rule).
     */
    object Default : ContextRuleType() {
        override fun toString(): String = "Default"
    }

    /**
     * Matches invocations to a specific contract address.
     * @property contractAddress Contract address (C-address, 56 characters)
     */
    data class CallContract(val contractAddress: String) : ContextRuleType() {
        override fun toString(): String = "CallContract:$contractAddress"
    }

    /**
     * Matches contract deployments using a specific WASM hash.
     * @property wasmHash WASM hash (32 bytes)
     */
    data class CreateContract(val wasmHash: ByteArray) : ContextRuleType() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other == null || this::class != other::class) return false

            other as CreateContract

            return Util.constantTimeEquals(wasmHash, other.wasmHash)
        }

        override fun hashCode(): Int {
            return wasmHash.contentHashCode()
        }

        override fun toString(): String = "CreateContract:${Util.bytesToHex(wasmHash)}"
    }

    /**
     * Matches contract deployments from a CAP-0085 executable reference: the WASM hash that the
     * contract [owner] stores under [tag].
     *
     * The hash is resolved when the contract is deployed, so the rule trusts the owner contract
     * to keep the reference pointing at acceptable code. An account build without this rule
     * kind, such as stellar-accounts 0.7, rejects it during simulation.
     *
     * A deployment matches when its reference tag is the UTF-8 encoding of [tag]. A reference
     * tag that is not valid UTF-8 matches no rule of this kind, only a [ContextRuleType.Default] rule.
     *
     * @property owner Contract address (C-address) that stores the executable reference
     * @property tag The tag the reference is stored under
     */
    data class CreateContractExternalRef(val owner: String, val tag: String) : ContextRuleType() {
        override fun toString(): String = "CreateContractExternalRef:$owner:$tag"
    }

    /**
     * Converts the context rule type to its on-chain ScVal representation.
     *
     * The on-chain representation is:
     * - Default: `ScVal::Vec([Symbol("Default")])`
     * - CallContract: `ScVal::Vec([Symbol("CallContract"), Address(contractAddress)])`
     * - CreateContract: `ScVal::Vec([Symbol("CreateContract"), Bytes(wasmHash)])`
     * - CreateContractExternalRef:
     *   `ScVal::Vec([Symbol("CreateContractExternalRef"), Address(owner), String(tag)])`
     *
     * @return The SCVal representation of this context rule type
     * @throws ValidationException if address conversion fails
     *
     * Example:
     * ```kotlin
     * val ruleType = ContextRuleType.CallContract("CBCD1234...")
     * val scVal = ruleType.toScVal()
     * // ScVal::Vec([Symbol("CallContract"), Address("CBCD1234...")])
     * ```
     */
    fun toScVal(): SCValXdr {
        return when (this) {
            is Default -> Scv.toVec(listOf(Scv.toSymbol("Default")))

            is CallContract -> {
                try {
                    val scAddress = Address(contractAddress).toSCAddress()
                    Scv.toVec(listOf(
                        Scv.toSymbol("CallContract"),
                        Scv.toAddress(scAddress)
                    ))
                } catch (e: Exception) {
                    throw ValidationException.invalidAddress(SecretSeedRedaction.keyPositionText(contractAddress), e)
                }
            }

            is CreateContract -> {
                Scv.toVec(listOf(
                    Scv.toSymbol("CreateContract"),
                    Scv.toBytes(wasmHash)
                ))
            }

            is CreateContractExternalRef -> {
                val scAddress = try {
                    Address(owner).toSCAddress()
                } catch (e: Exception) {
                    throw ValidationException.invalidAddress(SecretSeedRedaction.keyPositionText(owner), e)
                }
                Scv.toVec(listOf(
                    Scv.toSymbol("CreateContractExternalRef"),
                    Scv.toAddress(scAddress),
                    Scv.toString(tag)
                ))
            }
        }
    }
}

/**
 * Parsed representation of a context rule from on-chain data.
 *
 * Contains all the information about a context rule including its ID, type,
 * associated signers, policies, and optional expiration.
 *
 * @property id The unique identifier of this context rule
 * @property contextType The type of operations this rule applies to
 * @property name Human-readable name for the rule
 * @property signers List of signers who can authorize operations matching this context
 * @property signerIds Positionally-aligned signer IDs corresponding to [signers]
 * @property policies List of policy contract addresses that constrain operations
 * @property policyIds Positionally-aligned policy IDs corresponding to [policies]
 * @property validUntil The last ledger at which the rule applies (null = no expiration)
 */
data class ParsedContextRule(
    val id: UInt,
    val contextType: ContextRuleType,
    val name: String,
    val signers: List<SmartAccountSigner>,
    val signerIds: List<UInt>,
    val policies: List<String>,
    val policyIds: List<UInt>,
    val validUntil: UInt?
)

/**
 * Whether this rule has expired at [latestLedger]. A rule valid until ledger N still authorizes
 * in ledger N.
 */
internal fun ParsedContextRule.isExpiredAt(latestLedger: Long): Boolean =
    validUntil.let { it != null && it.toLong() < latestLedger }

/** How many times this rule holds [signer]. */
internal fun ParsedContextRule.countOf(signer: SmartAccountSigner): Int =
    signers.count { SmartAccountBuilders.signersEqual(it, signer) }

/**
 * Manages context rules for OpenZeppelin Smart Accounts.
 *
 * A public suspend call whose coroutine is cancelled ends with
 * [kotlin.coroutines.cancellation.CancellationException].
 * Work already started may complete; cancellation does not undo a submitted transaction.
 * [SmartAccountEvent.TransactionSubmitted] carries its hash for
 * [addContextRule], [updateName], [updateValidUntil], and [removeContextRule].
 *
 * Context rules define authorization requirements for different types of operations.
 * Each rule specifies:
 * - Context type: What operations does this rule apply to (default, call contract, create contract)
 * - Name: A human-readable identifier for the rule
 * - Signers: Who can authorize operations matching this context
 * - Policies: What constraints apply (spending limits, time locks, multi-sig thresholds, etc.)
 * - Valid until: Optional last ledger at which the rule applies
 *
 * The smart account evaluates transactions against context rules to determine:
 * 1. Which signers are required to authorize the transaction
 * 2. Which policies must be satisfied for the transaction to execute
 *
 * All state-changing methods accept an optional [selectedSigners] parameter for multi-signer
 * authorization. When empty (default), the operation uses single-signer auth with the
 * connected passkey. When non-empty, signatures are collected from all listed signers
 * through the multi-signer admin signing pipeline.
 *
 * Contract limits:
 * - Maximum 15 signers per context rule
 * - Maximum 5 policies per context rule
 *
 * Example usage:
 * ```kotlin
 * val contextMgr = kit.contextRuleManager
 *
 * // Add a rule for token transfers requiring 2-of-3 multi-sig
 * val result = contextMgr.addContextRule(
 *     contextType = ContextRuleType.CallContract(tokenContractAddress),
 *     name = "TokenTransfers",
 *     validUntil = null,
 *     signers = listOf(signer1, signer2, signer3),
 *     policies = mapOf(
 *         thresholdPolicyAddress to thresholdScVal
 *     )
 * )
 *
 * // Get total count of context rules
 * val count = contextMgr.getContextRulesCount()
 *
 * // Remove a context rule
 * val removeResult = contextMgr.removeContextRule(id = ruleId)
 * ```
 */
class OZContextRuleManager internal constructor(
    private val kit: OZSmartAccountKit
) {
    // MARK: - Add Context Rule

    /**
     * Adds a new context rule to the smart account.
     *
     * Creates a context rule that defines authorization requirements for operations matching
     * the specified context type. The rule includes signers who can authorize matching operations
     * and policies that constrain how operations can be executed.
     *
     * Flow:
     * 1. Validates inputs (name, signers count, the signers, policies count, policy addresses)
     * 2. Builds contract invocation for add_context_rule
     * 3. Simulates to get auth entries
     * 4. Signs auth entries (requires user interaction)
     * 5. Submits transaction
     * 6. Polls for confirmation
     *
     * Contract limits enforced:
     * - Maximum 15 signers per context rule
     * - Maximum 5 policies per context rule
     *
     * A Delegated signer must be a Stellar account (G-address) other than the shared default
     * deployer. A contract address, the wallet included, is refused, because a contract
     * delegate can let anyone authorize the account (GHSA-jpg9-m7w4-c7wc).
     *
     * IMPORTANT: This is a state-changing operation requiring smart account authorization.
     * The user will be prompted for biometric authentication.
     *
     * @param contextType The type of context this rule applies to
     * @param name A human-readable name for the rule (e.g., "DefaultRule", "TokenTransfers")
     * @param validUntil The last ledger at which the rule applies (null = no expiration)
     * @param signers List of signers who can authorize operations matching this context.
     *   Delegated signers must be G-addresses other than the shared default deployer.
     * @param policies Map of policy contract addresses to their installation parameters
     * @param selectedSigners Optional list of signers for multi-signer authorization.
     *   When empty (default), uses single-signer auth with the connected passkey.
     *   When non-empty, coordinates signatures from all listed signers.
     * @param forceMethod Optional submission method override. When null (default), uses the
     *   configured submission method (relayer if available, RPC otherwise).
     * @param resolveContextRuleIds Optional callback to resolve context rule IDs per auth entry.
     * @return TransactionResult indicating success or failure
     * @throws TransactionException.SubmissionFailed before any prompt if the shared default or a keyless
     *   deployer would source the envelope (RPC submission, or a source-account entry on the
     *   relayer route); after signing if a custom deployer that signs the envelope has no account
     * @throws ValidationException if validation fails
     * @throws TransactionException if transaction submission fails
     *
     * Example:
     * ```kotlin
     * val result = contextMgr.addContextRule(
     *     contextType = ContextRuleType.CallContract("CBCD1234..."),
     *     name = "TokenOps",
     *     validUntil = 12345678u,
     *     signers = listOf(webAuthnSigner, delegatedSigner),
     *     policies = mapOf(
     *         thresholdPolicyAddress to PolicyInstallParams.SimpleThreshold(2u).toScVal(),
     *         spendingLimitPolicyAddress to limitScVal
     *     )
     * )
     * if (result.success) {
     *     println("Context rule added. Hash: ${result.hash ?: ""}")
     * }
     * ```
     */
    suspend fun addContextRule(
        contextType: ContextRuleType,
        name: String,
        validUntil: UInt? = null,
        signers: List<SmartAccountSigner>,
        policies: Map<String, SCValXdr> = emptyMap(),
        selectedSigners: List<SelectedSigner> = emptyList(),
        forceMethod: SubmissionMethod? = null,
        resolveContextRuleIds: ResolveContextRuleIds? = null
    ): TransactionResult {
        currentCoroutineContext().ensureActive()
        val (_, contractId) = kit.requireConnected()

        // Validate inputs
        requireValidContextRuleName(name)

        if (signers.isEmpty() && policies.isEmpty()) {
            throw ValidationException.invalidInput(
                "signers",
                "Context rule must have at least one signer or one policy"
            )
        }

        if (signers.size > OZConstants.MAX_SIGNERS) {
            throw ValidationException.invalidInput(
                "signers",
                "Context rule cannot have more than ${OZConstants.MAX_SIGNERS} signers, got: ${signers.size}"
            )
        }

        requireValidSigners(signers, contractId)

        requireValidPolicies(policies)

        // Build function arguments
        // arg 0: context_type (ScVal from contextType.toScVal())
        val contextTypeScVal = contextType.toScVal()

        // arg 1: name (String - Soroban String type, not Symbol)
        val nameScVal = Scv.toString(name)

        // arg 2: valid_until (Option<u32> - represented as void for None, u32 for Some)
        val validUntilScVal: SCValXdr = if (validUntil != null) {
            Scv.toUint32(validUntil)
        } else {
            Scv.toVoid()
        }

        // arg 3: signers (Vec<Signer>)
        val signersVec = signers.map { it.toScVal() }
        val signersScVal = Scv.toVec(signersVec)

        // arg 4: policies (Map<Address, ScVal> for policy address -> install param),
        // sorted into the host's ScMap key order
        val policiesScVal = OZPolicyManager.policiesToScVal(policies)

        // Build invocation
        val functionArgs: List<SCValXdr> = listOf(
            contextTypeScVal,
            nameScVal,
            validUntilScVal,
            signersScVal,
            policiesScVal
        )

        val invokeArgs = InvokeContractArgsXdr(
            contractAddress = Address(contractId).toSCAddress(),
            functionName = SCSymbolXdr("add_context_rule"),
            args = functionArgs
        )

        val hostFunction = HostFunctionXdr.InvokeContract(invokeArgs)

        // Route to single-signer or multi-signer submission
        return if (selectedSigners.isEmpty()) {
            kit.transactionOperations.submitWithIntent(hostFunction = hostFunction, auth = emptyList(), forceMethod = forceMethod, resolveContextRuleIds = resolveContextRuleIds, mutationIntent = OZMutationIntent.ADMIN)
        } else {
            kit.multiSignerManager.submitWithMultipleSignersWithIntent(hostFunction, selectedSigners, forceMethod = forceMethod, resolveContextRuleIds = resolveContextRuleIds, mutationIntent = OZMutationIntent.ADMIN)
        }
    }

    // MARK: - Get Context Rule

    /**
     * Retrieves a specific context rule by its ID.
     *
     * Queries the smart account contract for a context rule with the specified ID.
     * The raw SCVal response is returned, containing the rule details in encoded form.
     *
     * This is a query operation (read-only, no authorization required). It uses simulation
     * to extract the return value without submitting a transaction.
     *
     * For parsed context rules, use [listContextRules] which returns [ParsedContextRule] objects.
     *
     * @param id The context rule ID to retrieve
     * @return The raw SCVal response containing the context rule details
     * @throws TransactionException if simulation fails or the rule doesn't exist
     *
     * Example:
     * ```kotlin
     * val ruleScVal = contextMgr.getContextRule(id = 1u)
     * // Parse ruleScVal to extract rule details
     * ```
     */
    suspend fun getContextRule(id: UInt): SCValXdr {
        currentCoroutineContext().ensureActive()
        val (_, contractId) = kit.requireConnected()

        // Query operation - simulate to get return value
        return kit.transactionOperations.simulateAndExtractResult(hostFunction = getContextRuleCall(contractId, id))
    }

    private fun getContextRuleCall(contractId: String, id: UInt): HostFunctionXdr = HostFunctionXdr.InvokeContract(
        InvokeContractArgsXdr(
            contractAddress = Address(contractId).toSCAddress(),
            functionName = SCSymbolXdr("get_context_rule"),
            args = listOf(Scv.toUint32(id))
        )
    )

    /**
     * Reads context rule [ruleId] of [contractId] by simulation, without a connected wallet, and
     * checks the passkey's signer in it: the rule must be unexpired at the latest ledger of the
     * simulation and hold the External signer of the configured WebAuthn verifier with
     * [publicKey] followed by [credentialIdBytes] exactly once. Other signers do not matter.
     *
     * @param credentialId The passkey's credential ID, for the error
     * @throws WalletException.OwnershipUnverified if the rule does not exist (contract error
     *   #3000), does not decode, has expired, or does not hold that signer exactly once
     * @throws TransactionException.SimulationFailed for any other simulation failure
     */
    internal suspend fun requireLiveSigner(
        contractId: String,
        ruleId: UInt,
        credentialId: String,
        publicKey: ByteArray,
        credentialIdBytes: ByteArray
    ) {
        fun refuse(details: String): Nothing =
            throw WalletException.ownershipUnverified(contractId, credentialId, details)

        val read = readRule(contractId, ruleId) ?: refuse("context rule $ruleId does not exist")
        val rule = try {
            parseContextRule(read.rule ?: throw ValidationException.invalidInput("contextRule", "No return value"))
        } catch (e: ValidationException) {
            refuse("context rule $ruleId does not decode: ${e.message}")
        }
        if (rule.isExpiredAt(read.latestLedger)) {
            refuse("context rule $ruleId expired at ledger ${rule.validUntil}, before the latest ledger ${read.latestLedger}")
        }
        val signer = ExternalSigner(kit.config.webauthnVerifierAddress, publicKey + credentialIdBytes)
        val matches = rule.countOf(signer)
        if (matches != 1) refuse("context rule $ruleId holds the passkey's signer $matches times")
    }

    /**
     * Whether context rule [ruleId] of [contractId] passes [requireLiveSigner]; a missing,
     * undecodable or expired rule, or one without the passkey's signer exactly once, does not.
     *
     * @throws TransactionException.SimulationFailed for any other simulation failure
     */
    internal suspend fun holdsLiveSigner(
        contractId: String,
        ruleId: UInt,
        credentialId: String,
        publicKey: ByteArray,
        credentialIdBytes: ByteArray
    ): Boolean = try {
        requireLiveSigner(contractId, ruleId, credentialId, publicKey, credentialIdBytes)
        true
    } catch (_: WalletException.OwnershipUnverified) {
        false
    }

    /**
     * A context rule as read by simulation, null when the simulation returned no value, and the
     * latest ledger of that simulation.
     */
    internal class RuleRead(val rule: SCValXdr?, val latestLedger: Long) {
        /** The rule value; a simulation without one is a failed read. */
        fun requireRule(): SCValXdr = rule ?: throw TransactionException.simulationFailed("No return value in simulation result")
    }

    /**
     * Reads context rule [ruleId] of [contractId] by simulation, without a connected wallet.
     *
     * @return The rule, or null when the wallet holds no rule with this ID (contract error #3000)
     * @throws TransactionException.SimulationFailed for any other simulation failure, or a
     *   simulation without a latest ledger
     */
    internal suspend fun readRule(contractId: String, ruleId: UInt): RuleRead? {
        val simulation = kit.transactionOperations.simulate(getContextRuleCall(contractId, ruleId))
        if (simulation.error != null) {
            if (simulation.reportedContractError()?.code == ContractErrorCodes.CONTEXT_RULE_NOT_FOUND.toUInt()) return null
            throw TransactionException.simulationFailed(
                "Simulation error: ${simulation.error}", simulation.events.orEmpty(), simulation.reportedContractError()
            )
        }
        val latestLedger = simulation.latestLedger
            ?: throw TransactionException.simulationFailed("The rule simulation reported no latest ledger")
        return RuleRead(simulation.results?.firstOrNull()?.parseXdr(), latestLedger)
    }

    // MARK: - Get Context Rules Count

    /**
     * Retrieves the total number of context rules in the smart account.
     *
     * Queries the smart account contract to determine how many context rules are
     * currently configured.
     *
     * This is a query operation (read-only, no authorization required). It uses simulation
     * to extract the return value without submitting a transaction.
     *
     * @return The number of context rules currently configured
     * @throws TransactionException if simulation fails
     * @throws ValidationException if the result is not a U32 value
     *
     * Example:
     * ```kotlin
     * val count = contextMgr.getContextRulesCount()
     * println("Smart account has $count context rules")
     * ```
     */
    suspend fun getContextRulesCount(): UInt {
        currentCoroutineContext().ensureActive()
        val (_, contractId) = kit.requireConnected()
        return rulesCount(contractId)
    }

    private suspend fun rulesCount(contractId: String): UInt {
        // Build invocation (no arguments)
        val invokeArgs = InvokeContractArgsXdr(
            contractAddress = Address(contractId).toSCAddress(),
            functionName = SCSymbolXdr("get_context_rules_count"),
            args = emptyList()
        )

        val hostFunction = HostFunctionXdr.InvokeContract(invokeArgs)

        // Query operation - simulate to get return value
        val resultScVal = kit.transactionOperations.simulateAndExtractResult(hostFunction = hostFunction)

        // Parse U32 result
        return try {
            Scv.fromUint32(resultScVal)
        } catch (_: Exception) {
            throw ValidationException.invalidInput(
                "result",
                "Expected U32 result from get_context_rules_count, got: $resultScVal"
            )
        }
    }

    // MARK: - Get All Context Rules

    /**
     * Retrieves the context rules with an ID lower than [maxScanId], expired ones included, as raw ScVal objects.
     *
     * The contract uses monotonically increasing IDs. When a rule is removed, its
     * ID slot becomes empty but is never reused, creating gaps. This method iterates
     * IDs from 0 upward until all existing rules (per [getContextRulesCount]) have been
     * found, with [maxScanId] as a safety bound. An ID without a rule (contract error #3000) is
     * skipped; any other failed read throws.
     *
     * @param maxScanId Upper bound on rule IDs to scan. Defaults to
     *   [OZSmartAccountConfig.maxContextRuleScanId].
     * @return List of raw ScVal objects, one per context rule found.
     * @throws TransactionException if a simulation fails other than for a missing rule
     * @throws ValidationException if the count result cannot be parsed
     */
    suspend fun getAllContextRules(maxScanId: UInt = kit.config.maxContextRuleScanId): List<SCValXdr> {
        currentCoroutineContext().ensureActive()
        val (_, contractId) = kit.requireConnected()
        return scanRules(contractId, maxScanId).rules.map { it.requireRule() }
    }

    /**
     * The context rules of a wallet found below a scan bound, and the number of rules the wallet
     * reports, which exceeds the rules found when some lie at or above the bound.
     */
    internal class RuleScan(val count: UInt, val rules: List<RuleRead>)

    /**
     * Reads the context rules of [contractId] with an ID lower than [maxScanId] until all
     * [rulesCount] rules are found, skipping IDs without a rule.
     *
     * @throws TransactionException if a simulation fails other than for a missing rule
     * @throws ValidationException if the count result cannot be parsed
     */
    internal suspend fun scanRules(contractId: String, maxScanId: UInt): RuleScan {
        val count = rulesCount(contractId)
        val rules = mutableListOf<RuleRead>()
        var id = 0u
        // Removed rules leave gaps, since IDs are never reused.
        while (rules.size.toUInt() < count && id < maxScanId) {
            readRule(contractId, id)?.let { rules.add(it) }
            id++
        }
        return RuleScan(count, rules)
    }

    // MARK: - List Context Rules

    /**
     * Lists the context rules with an ID lower than [maxScanId] as parsed objects, expired ones included.
     *
     * Fetches all raw ScVal rules via [getAllContextRules] and parses each one.
     * This is the primary method for rule discovery.
     *
     * @param maxScanId Upper bound on rule IDs to scan
     * @return List of parsed context rules
     * @throws ValidationException if a rule ScVal cannot be parsed
     * @throws TransactionException if a simulation fails other than for a missing rule
     */
    suspend fun listContextRules(maxScanId: UInt = kit.config.maxContextRuleScanId): List<ParsedContextRule> {
        return getAllContextRules(maxScanId).map { scVal -> parseContextRule(scVal) }
    }

    /**
     * Parses a context rule from its on-chain ScVal representation.
     *
     * The Soroban named struct serializes as ScVal::Map with Symbol-keyed entries
     * sorted lexicographically. Fields are looked up by key name, not by position.
     * Expected keys (alphabetical): context_type, id, name, policies, policy_ids,
     * signer_ids, signers, valid_until. Every key must be one of these symbols, present once; every
     * field is required except signer_ids and policy_ids, which builds before stellar-contracts
     * 1e513890 lack and which then read as empty.
     *
     * @param scVal The raw ScVal containing the context rule data
     * @return The parsed context rule
     * @throws ValidationException if the ScVal structure is invalid or required fields are missing
     */
    internal fun parseContextRule(scVal: SCValXdr): ParsedContextRule {
        val mapEntries = (scVal as? SCValXdr.Map)?.value?.value
            ?: throw ValidationException.invalidInput("contextRule", "Expected Map ScVal for context rule")

        val fields = mutableMapOf<String, SCValXdr>()
        for (entry in mapEntries) {
            val key = (entry.key as? SCValXdr.Sym)?.let { Util.utf8OrNull(it.value.bytes) }
            if (key == null || key !in CONTEXT_RULE_FIELDS || fields.put(key, entry.`val`) != null) {
                throw ValidationException.invalidInput("contextRule", "Unexpected or repeated key in context rule: ${entry.key}")
            }
        }

        // Parse id (U32)
        val id = fields["id"]?.let {
            try { Scv.fromUint32(it) } catch (e: Exception) {
                throw ValidationException.invalidInput("id", "Expected U32 for id: ${e.message}")
            }
        } ?: throw ValidationException.invalidInput("contextRule", "Missing required field: id")

        // Parse name (String)
        val name = fields["name"]?.let {
            try { Scv.fromString(it) } catch (e: Exception) {
                throw ValidationException.invalidInput("name", "Expected String for name: ${e.message}")
            }
        } ?: throw ValidationException.invalidInput("contextRule", "Missing required field: name")

        // Parse context_type (Vec)
        val contextType = fields["context_type"]?.let { parseContextRuleType(it) }
            ?: throw ValidationException.invalidInput("contextRule", "Missing required field: context_type")

        // Parse signers (Vec of signer ScVals)
        val signers = fields["signers"]?.let { signerVecScVal ->
            val signerVec = try { Scv.fromVec(signerVecScVal) } catch (e: Exception) {
                throw ValidationException.invalidInput("signers", "Expected Vec for signers: ${e.message}")
            }
            signerVec.map { parseSigner(it) }
        } ?: throw ValidationException.invalidInput("contextRule", "Missing required field: signers")

        // Parse signer_ids (Vec of U32)
        val signerIds = fields["signer_ids"]?.let { signerIdsScVal ->
            val vec = try { Scv.fromVec(signerIdsScVal) } catch (e: Exception) {
                throw ValidationException.invalidInput("signer_ids", "Expected Vec for signer_ids: ${e.message}")
            }
            vec.map { entry ->
                try { Scv.fromUint32(entry) } catch (e: Exception) {
                    throw ValidationException.invalidInput("signer_ids", "Expected U32 entries in signer_ids: ${e.message}")
                }
            }
        } ?: emptyList()

        // Parse policies (Vec of Address)
        val policies = fields["policies"]?.let { policiesScVal ->
            val vec = try { Scv.fromVec(policiesScVal) } catch (e: Exception) {
                throw ValidationException.invalidInput("policies", "Expected Vec for policies: ${e.message}")
            }
            vec.map { entry ->
                try { Address.fromSCVal(entry).toString() } catch (e: Exception) {
                    throw ValidationException.invalidInput("policies", "Expected Address entries in policies: ${e.message}")
                }
            }
        } ?: throw ValidationException.invalidInput("contextRule", "Missing required field: policies")

        // Parse policy_ids (Vec of U32)
        val policyIds = fields["policy_ids"]?.let { policyIdsScVal ->
            val vec = try { Scv.fromVec(policyIdsScVal) } catch (e: Exception) {
                throw ValidationException.invalidInput("policy_ids", "Expected Vec for policy_ids: ${e.message}")
            }
            vec.map { entry ->
                try { Scv.fromUint32(entry) } catch (e: Exception) {
                    throw ValidationException.invalidInput("policy_ids", "Expected U32 entries in policy_ids: ${e.message}")
                }
            }
        } ?: emptyList()

        // Parse valid_until (Option<U32>: void = null, U32 = value)
        val validUntilScVal = fields["valid_until"]
            ?: throw ValidationException.invalidInput("contextRule", "Missing required field: valid_until")
        val validUntil = when (validUntilScVal) {
            is SCValXdr.Void -> null
            else -> try { Scv.fromUint32(validUntilScVal) } catch (e: Exception) {
                throw ValidationException.invalidInput("valid_until", "Expected U32 or Void for valid_until: ${e.message}")
            }
        }

        return ParsedContextRule(
            id = id,
            contextType = contextType,
            name = name,
            signers = signers,
            signerIds = signerIds,
            policies = policies,
            policyIds = policyIds,
            validUntil = validUntil
        )
    }

    /**
     * Parses the context_type field from its Vec ScVal representation.
     *
     * Format:
     * - Default: Vec([Symbol("Default")])
     * - CallContract: Vec([Symbol("CallContract"), Address(contractAddress)])
     * - CreateContract: Vec([Symbol("CreateContract"), Bytes(wasmHash)])
     * - CreateContractExternalRef: Vec([Symbol("CreateContractExternalRef"), Address(owner), String(tag)])
     */
    private fun parseContextRuleType(scVal: SCValXdr): ContextRuleType {
        val vec = try { Scv.fromVec(scVal) } catch (e: Exception) {
            throw ValidationException.invalidInput("context_type", "Expected Vec for context_type: ${e.message}")
        }
        if (vec.isEmpty()) {
            throw ValidationException.invalidInput("context_type", "context_type Vec is empty")
        }
        val discriminant = try { Scv.fromSymbol(vec[0]) } catch (e: Exception) {
            throw ValidationException.invalidInput("context_type", "Expected Symbol discriminant in context_type Vec: ${e.message}")
        }
        return when (discriminant) {
            "Default" -> ContextRuleType.Default
            "CallContract" -> {
                if (vec.size < 2) {
                    throw ValidationException.invalidInput("context_type", "CallContract context_type missing address element")
                }
                val address = try { Address.fromSCVal(vec[1]).toString() } catch (e: Exception) {
                    throw ValidationException.invalidInput("context_type", "Expected Address for CallContract context_type: ${e.message}")
                }
                ContextRuleType.CallContract(address)
            }
            "CreateContract" -> {
                if (vec.size < 2) {
                    throw ValidationException.invalidInput("context_type", "CreateContract context_type missing wasm hash element")
                }
                val wasmHash = try { Scv.fromBytes(vec[1]) } catch (e: Exception) {
                    throw ValidationException.invalidInput("context_type", "Expected Bytes for CreateContract context_type: ${e.message}")
                }
                ContextRuleType.CreateContract(wasmHash)
            }
            "CreateContractExternalRef" -> {
                if (vec.size < 3) {
                    throw ValidationException.invalidInput(
                        "context_type",
                        "CreateContractExternalRef context_type needs an owner and a tag element, got ${vec.size - 1} element(s)"
                    )
                }
                val owner = try { Address.fromSCVal(vec[1]).toString() } catch (e: Exception) {
                    throw ValidationException.invalidInput("context_type", "Expected Address for CreateContractExternalRef owner: ${e.message}")
                }
                val tag = try { Scv.fromString(vec[2]) } catch (e: Exception) {
                    throw ValidationException.invalidInput("context_type", "Expected String for CreateContractExternalRef tag: ${e.message}")
                }
                ContextRuleType.CreateContractExternalRef(owner, tag)
            }
            else -> throw ValidationException.invalidInput("context_type", "Unknown context_type discriminant: $discriminant")
        }
    }

    /**
     * Parses a signer from its Vec ScVal representation.
     *
     * Format:
     * - Delegated: Vec([Symbol("Delegated"), Address])
     * - External: Vec([Symbol("External"), Address, Bytes])
     *
     * @throws ValidationException for unknown signer types or malformed data
     */
    private fun parseSigner(scVal: SCValXdr): SmartAccountSigner {
        val vec = try { Scv.fromVec(scVal) } catch (e: Exception) {
            throw ValidationException.invalidInput("signer", "Expected Vec for signer: ${e.message}")
        }
        if (vec.isEmpty()) {
            throw ValidationException.invalidInput("signer", "Signer Vec is empty")
        }
        val discriminant = try { Scv.fromSymbol(vec[0]) } catch (e: Exception) {
            throw ValidationException.invalidInput("signer", "Expected Symbol discriminant in signer Vec: ${e.message}")
        }
        return when (discriminant) {
            "Delegated" -> {
                if (vec.size < 2) {
                    throw ValidationException.invalidInput("signer", "Delegated signer missing address element")
                }
                val address = try { Address.fromSCVal(vec[1]).toString() } catch (e: Exception) {
                    throw ValidationException.invalidInput("signer", "Expected Address for Delegated signer: ${e.message}")
                }
                DelegatedSigner(address)
            }
            "External" -> {
                if (vec.size < 3) {
                    throw ValidationException.invalidInput("signer", "External signer missing address or keyData element")
                }
                val verifierAddress = try { Address.fromSCVal(vec[1]).toString() } catch (e: Exception) {
                    throw ValidationException.invalidInput("signer", "Expected Address for External signer verifier: ${e.message}")
                }
                val keyData = try { Scv.fromBytes(vec[2]) } catch (e: Exception) {
                    throw ValidationException.invalidInput("signer", "Expected Bytes for External signer keyData: ${e.message}")
                }
                ExternalSigner(verifierAddress, keyData)
            }
            else -> throw ValidationException.invalidInput("signer", "Unknown signer discriminant: $discriminant")
        }
    }

    // MARK: - Resolve Context Rule IDs

    /**
     * Resolves context rule IDs for a given auth entry against a pre-fetched rules list.
     *
     * Analyzes the auth entry's invocations to determine which context types are needed,
     * then matches those against [rules]. Fetch the rules once via [listContextRules] and
     * pass them here for every auth entry of the transaction. The resolution algorithm:
     * 1. With [latestLedger], drop every rule whose `validUntil` lies before that ledger.
     *    A rule whose `validUntil` equals the latest ledger is still valid, as the contract
     *    judges it. Without [latestLedger] no rule is dropped.
     * 2. Filter rules by context type match
     * 3. If 1 candidate: use it, whatever its signers
     * 4. Tier 1, exact signer match: same signers and same count in both directions
     * 5. Tier 2, rule subset: all rule signers appear in selected signers, no policies
     * 6. In tiers 1 and 2, when the matches hold a rule whose context type is not
     *    [ContextRuleType.Default], the Default rules are dropped from that tier's matches.
     *    A rule for the exact context is preferred over a Default rule that matches
     *    equally, so the policies of the specific rule are checked.
     * 7. Tier 1 decides when exactly 1 match remains, tier 2 when tier 1 does not decide and
     *    exactly 1 match remains. The preference holds per tier: when the specific rules of
     *    tier 1 tie, tier 2 can still choose a Default rule. Two or more remaining tier 2
     *    matches throw the error of step 9.
     * 8. Tier 3, when tier 2 has no match and [selectedSigners] is not empty: the candidates
     *    that have at least one policy and whose signers include every selected signer.
     *    Exactly 1 such rule decides, whatever its context type; several, a specific and a
     *    Default rule included, throw the error of step 9. The chosen rule's policies decide
     *    on chain whether the selected signers suffice.
     * 9. Otherwise: throw an error. With several candidates it lists them and asks the
     *    caller to pass the rule IDs. Without a candidate it names the rules step 1 dropped
     *    for the context.
     *
     * @param entry The auth entry to resolve rules for
     * @param selectedSigners The signers that will sign this entry
     * @param rules Pre-fetched list of context rules
     * @param latestLedger The latest ledger of the signing operation, or null to keep expired rules
     * @return Ordered list of context rule IDs, one per invocation context
     * @throws ValidationException if no unique context rule can be resolved for any context
     */
    internal fun resolveContextRuleIdsForEntry(
        entry: SorobanAuthorizationEntryXdr,
        selectedSigners: List<SmartAccountSigner>,
        rules: List<ParsedContextRule>,
        latestLedger: UInt?
    ): List<UInt> {
        val contexts = buildInvocationContextTypes(entry)
        val (activeRules, expiredRules) = rules.partition { rule ->
            latestLedger == null || !rule.isExpiredAt(latestLedger.toLong())
        }

        return contexts.map { context ->
            val candidates = activeRules.filter { rule ->
                contextRuleTypeMatches(rule.contextType, context)
            }

            if (candidates.size == 1) {
                return@map candidates[0].id
            }

            // Tier 1: exact signer match, the same number of signers and all match in both directions
            val exactSignerMatches = preferSpecificRules(candidates.filter { rule ->
                if (rule.signers.size != selectedSigners.size) return@filter false

                everySelectedInRule(rule, selectedSigners) && rule.signers.all { ruleSigner ->
                    selectedSigners.any { selected ->
                        SmartAccountBuilders.signersEqual(ruleSigner, selected)
                    }
                }
            })
            if (exactSignerMatches.size == 1) {
                return@map exactSignerMatches[0].id
            }

            // Tier 2: Rule signers subset of selected (all rule signers in selectedSigners, no policies)
            val signerSubsetMatches = preferSpecificRules(candidates.filter { rule ->
                if (rule.policies.isNotEmpty()) return@filter false

                rule.signers.all { ruleSigner ->
                    selectedSigners.any { selected ->
                        SmartAccountBuilders.signersEqual(ruleSigner, selected)
                    }
                }
            })
            if (signerSubsetMatches.size == 1) {
                return@map signerSubsetMatches[0].id
            }

            // Tier 3: the rule has policies and its signers include every selected signer. A tie in
            // tier 2 skips it, and so does an empty selection, which every rule would include.
            if (signerSubsetMatches.isEmpty() && selectedSigners.isNotEmpty()) {
                val selectedSubsetMatches = candidates.filter { rule ->
                    rule.policies.isNotEmpty() && everySelectedInRule(rule, selectedSigners)
                }
                if (selectedSubsetMatches.size == 1) {
                    return@map selectedSubsetMatches[0].id
                }
            }

            if (candidates.isEmpty()) {
                val expiredIds = expiredRules
                    .filter { rule -> contextRuleTypeMatches(rule.contextType, context) }
                    .joinToString(", ") { it.id.toString() }
                // The public listing still returns expired rules, so the error says why they did not count.
                val expiredNote = if (expiredIds.isEmpty()) {
                    ""
                } else {
                    " Automatic resolution left out the rules that expired before ledger $latestLedger: $expiredIds."
                }
                throw ValidationException.invalidInput(
                    "contextRuleIds",
                    "No context rule matches $context. Add a rule for this context type or a Default rule.$expiredNote"
                )
            }

            val ids = candidates.joinToString(", ") { it.id.toString() }
            throw ValidationException.invalidInput(
                "contextRuleIds",
                "Unable to resolve a unique context rule for $context. " +
                    "Pass the rule IDs through resolveContextRuleIds. " +
                    "Matched ${candidates.size} rules: $ids."
            )
        }
    }

    // MARK: - Build Invocation Context Types

    /**
     * Extracts the contexts an auth entry's invocation tree requires.
     *
     * Walks the invocation tree recursively and extracts the context of each invocation:
     * - ContractFn invocations produce [ContextRuleType.CallContract] with the contract address
     * - Create contract invocations produce [ContextRuleType.CreateContract] with the WASM hash,
     *   or [ContextRuleType.CreateContractExternalRef] with the owner and tag of an executable
     *   reference; a tag that is not valid UTF-8 gives a context without a type
     *
     * @param entry The auth entry whose invocation tree to traverse
     * @return Ordered list of contexts, one per invocation node (depth-first)
     */
    private fun buildInvocationContextTypes(entry: SorobanAuthorizationEntryXdr): List<InvocationContext> {
        val result = mutableListOf<InvocationContext>()
        collectInvocationContextTypes(entry.rootInvocation.function, result)
        collectSubInvocationContextTypes(entry.rootInvocation.subInvocations, result)
        return result
    }

    private fun collectInvocationContextTypes(
        function: SorobanAuthorizedFunctionXdr,
        result: MutableList<InvocationContext>
    ) {
        when (function) {
            is SorobanAuthorizedFunctionXdr.ContractFn -> {
                val contractAddress = try {
                    Address.fromSCAddress(function.value.contractAddress).toString()
                } catch (e: Exception) {
                    throw ValidationException.invalidInput(
                        "contractAddress",
                        "Failed to parse contract address from ContractFn invocation: ${e.message}"
                    )
                }
                result.add(InvocationContext(ContextRuleType.CallContract(contractAddress)))
            }
            is SorobanAuthorizedFunctionXdr.CreateContractHostFn ->
                result.add(createContractContextType(function.value.executable))
            is SorobanAuthorizedFunctionXdr.CreateContractV2HostFn ->
                result.add(createContractContextType(function.value.executable))
        }
    }

    private fun collectSubInvocationContextTypes(
        subInvocations: List<SorobanAuthorizedInvocationXdr>,
        result: MutableList<InvocationContext>
    ) {
        for (subInvocation in subInvocations) {
            collectInvocationContextTypes(subInvocation.function, result)
            collectSubInvocationContextTypes(subInvocation.subInvocations, result)
        }
    }

    /**
     * Maps the executable of a create-contract invocation to the context the contract matches:
     * [ContextRuleType.CreateContract] for a WASM hash, [ContextRuleType.CreateContractExternalRef]
     * for an executable reference. The reference's tag is the text its bytes spell in strict
     * UTF-8, a leading byte order mark kept. A tag that is not valid UTF-8 gives a context
     * without a type, named with the owner and the tag bytes in hex.
     */
    private fun createContractContextType(executable: ContractExecutableXdr): InvocationContext {
        return when (executable) {
            is ContractExecutableXdr.WasmHash -> InvocationContext(ContextRuleType.CreateContract(executable.value.value))
            is ContractExecutableXdr.ExternalRef -> {
                val owner = try {
                    Address.fromSCAddress(executable.value.executableOwner).toString()
                } catch (e: Exception) {
                    throw ValidationException.invalidInput(
                        "executable",
                        "Failed to parse the executable reference owner of a CreateContract invocation: ${e.message}"
                    )
                }
                val tagBytes = executable.value.tag
                val tag = Util.utf8OrNull(tagBytes) ?: return InvocationContext(
                    null, "CreateContractExternalRef:$owner:invalid UTF-8 tag ${Util.bytesToHex(tagBytes)}"
                )
                InvocationContext(ContextRuleType.CreateContractExternalRef(owner, tag))
            }
            is ContractExecutableXdr.Void -> throw ValidationException.invalidInput(
                "executable",
                "CreateContract invocation references a Stellar Asset Contract, not a WASM contract"
            )
        }
    }

    // MARK: - Context Rule Type Matching

    /**
     * Checks if a rule's context type matches the context an invocation requires.
     *
     * [ContextRuleType.Default] matches any required context, acting as a fallback, also one
     * without a type. Other types require an exact equality match.
     *
     * @param ruleType The context type defined in the rule
     * @param required The context required by the invocation
     * @return true if the rule's context type matches the required context
     */
    private fun contextRuleTypeMatches(ruleType: ContextRuleType, required: InvocationContext): Boolean {
        if (ruleType is ContextRuleType.Default) return true
        return ruleType == required.type
    }

    /**
     * The context one invocation needs a rule for.
     *
     * @property type The context type the rules of this type match; null for a deployment from an
     *   executable reference whose tag bytes are not valid UTF-8. The contract compares tag
     *   bytes and a rule's tag is a string, so only a Default rule matches such a context.
     * @property label The printed form of the context in error messages
     */
    private class InvocationContext(val type: ContextRuleType?, private val label: String = type.toString()) {
        override fun toString(): String = label
    }

    /**
     * Drops the Default rules from [matches], the matches of tier 1 or tier 2, when they
     * hold a rule for the exact context.
     *
     * Within such a tier a rule for the exact context is preferred over a Default rule that
     * matches equally, so the policies of the specific rule are checked. A later tier can
     * still choose a Default rule. Tier 3 has no such preference.
     */
    private fun preferSpecificRules(matches: List<ParsedContextRule>): List<ParsedContextRule> {
        val specific = matches.filter { it.contextType !is ContextRuleType.Default }
        return specific.ifEmpty { matches }
    }

    /** Whether every signer in [selectedSigners] is one of the signers of [rule]; tiers 1 and 3 check it. */
    private fun everySelectedInRule(rule: ParsedContextRule, selectedSigners: List<SmartAccountSigner>): Boolean {
        return selectedSigners.all { selected ->
            rule.signers.any { ruleSigner ->
                SmartAccountBuilders.signersEqual(ruleSigner, selected)
            }
        }
    }

    // MARK: - Update Context Rule Name

    /**
     * Updates the name of an existing context rule.
     *
     * Changes the human-readable name of the context rule with the specified ID.
     * The name is used for identification and has no effect on rule matching or enforcement.
     *
     * Flow:
     * 1. Validates inputs (name not empty)
     * 2. Builds contract invocation for update_context_rule_name
     * 3. Simulates to get auth entries
     * 4. Signs auth entries (requires user interaction)
     * 5. Submits transaction
     * 6. Polls for confirmation
     *
     * IMPORTANT: This is a state-changing operation requiring smart account authorization.
     * The user will be prompted for biometric authentication.
     *
     * @param id The ID of the context rule to update
     * @param name The new name for the context rule
     * @param selectedSigners Optional list of signers for multi-signer authorization.
     *   When empty (default), uses single-signer auth with the connected passkey.
     *   When non-empty, coordinates signatures from all listed signers.
     * @param forceMethod Optional submission method override. When null (default), uses the
     *   configured submission method (relayer if available, RPC otherwise).
     * @param resolveContextRuleIds Optional callback to resolve context rule IDs per auth entry.
     * @return TransactionResult indicating success or failure
     * @throws TransactionException.SubmissionFailed before any prompt if the shared default or a keyless
     *   deployer would source the envelope (RPC submission, or a source-account entry on the
     *   relayer route); after signing if a custom deployer that signs the envelope has no account
     * @throws ValidationException if validation fails
     * @throws TransactionException if transaction submission fails
     *
     * Example:
     * ```kotlin
     * val result = contextMgr.updateName(
     *     id = 2u,
     *     name = "UpdatedTokenOps"
     * )
     * if (result.success) {
     *     println("Context rule name updated. Hash: ${result.hash ?: ""}")
     * }
     * ```
     */
    suspend fun updateName(
        id: UInt,
        name: String,
        selectedSigners: List<SelectedSigner> = emptyList(),
        forceMethod: SubmissionMethod? = null,
        resolveContextRuleIds: ResolveContextRuleIds? = null
    ): TransactionResult {
        currentCoroutineContext().ensureActive()
        val (_, contractId) = kit.requireConnected()

        // Validate input
        requireValidContextRuleName(name)

        // Build invocation (name is Soroban String type, not Symbol)
        val functionArgs: List<SCValXdr> = listOf(
            Scv.toUint32(id),
            Scv.toString(name)
        )

        val invokeArgs = InvokeContractArgsXdr(
            contractAddress = Address(contractId).toSCAddress(),
            functionName = SCSymbolXdr("update_context_rule_name"),
            args = functionArgs
        )

        val hostFunction = HostFunctionXdr.InvokeContract(invokeArgs)

        // Route to single-signer or multi-signer submission
        return if (selectedSigners.isEmpty()) {
            kit.transactionOperations.submitWithIntent(hostFunction = hostFunction, auth = emptyList(), forceMethod = forceMethod, resolveContextRuleIds = resolveContextRuleIds, mutationIntent = OZMutationIntent.ADMIN)
        } else {
            kit.multiSignerManager.submitWithMultipleSignersWithIntent(hostFunction, selectedSigners, forceMethod = forceMethod, resolveContextRuleIds = resolveContextRuleIds, mutationIntent = OZMutationIntent.ADMIN)
        }
    }

    // MARK: - Update Context Rule Valid Until

    /**
     * Updates the last ledger at which an existing context rule applies.
     *
     * After that ledger the rule no longer applies to transactions. Pass null to remove the
     * expiration.
     *
     * Flow:
     * 1. Builds contract invocation for update_context_rule_valid_until
     * 2. Simulates to get auth entries
     * 3. Signs auth entries (requires user interaction)
     * 4. Submits transaction
     * 5. Polls for confirmation
     *
     * IMPORTANT: This is a state-changing operation requiring smart account authorization.
     * The user will be prompted for biometric authentication.
     *
     * @param id The ID of the context rule to update
     * @param validUntil The last ledger at which the rule applies, or null for no expiration
     * @param selectedSigners Optional list of signers for multi-signer authorization.
     *   When empty (default), uses single-signer auth with the connected passkey.
     *   When non-empty, coordinates signatures from all listed signers.
     * @param forceMethod Optional submission method override. When null (default), uses the
     *   configured submission method (relayer if available, RPC otherwise).
     * @param resolveContextRuleIds Optional callback to resolve context rule IDs per auth entry.
     * @return TransactionResult indicating success or failure
     * @throws TransactionException.SubmissionFailed before any prompt if the shared default or a keyless
     *   deployer would source the envelope (RPC submission, or a source-account entry on the
     *   relayer route); after signing if a custom deployer that signs the envelope has no account
     * @throws ValidationException if the wallet is not connected
     * @throws TransactionException if transaction submission fails
     *
     * Example:
     * ```kotlin
     * // The rule applies through ledger 12345678
     * val result = contextMgr.updateValidUntil(
     *     id = 2u,
     *     validUntil = 12345678u
     * )
     *
     * // Remove expiration (rule never expires)
     * val result2 = contextMgr.updateValidUntil(
     *     id = 2u,
     *     validUntil = null
     * )
     * ```
     */
    suspend fun updateValidUntil(
        id: UInt,
        validUntil: UInt?,
        selectedSigners: List<SelectedSigner> = emptyList(),
        forceMethod: SubmissionMethod? = null,
        resolveContextRuleIds: ResolveContextRuleIds? = null
    ): TransactionResult {
        currentCoroutineContext().ensureActive()
        val (_, contractId) = kit.requireConnected()

        // Build valid_until ScVal (Option<u32>)
        val validUntilScVal: SCValXdr = if (validUntil != null) {
            Scv.toUint32(validUntil)
        } else {
            Scv.toVoid()
        }

        // Build invocation
        val functionArgs: List<SCValXdr> = listOf(
            Scv.toUint32(id),
            validUntilScVal
        )

        val invokeArgs = InvokeContractArgsXdr(
            contractAddress = Address(contractId).toSCAddress(),
            functionName = SCSymbolXdr("update_context_rule_valid_until"),
            args = functionArgs
        )

        val hostFunction = HostFunctionXdr.InvokeContract(invokeArgs)

        // Route to single-signer or multi-signer submission
        return if (selectedSigners.isEmpty()) {
            kit.transactionOperations.submitWithIntent(hostFunction = hostFunction, auth = emptyList(), forceMethod = forceMethod, resolveContextRuleIds = resolveContextRuleIds, mutationIntent = OZMutationIntent.ADMIN)
        } else {
            kit.multiSignerManager.submitWithMultipleSignersWithIntent(hostFunction, selectedSigners, forceMethod = forceMethod, resolveContextRuleIds = resolveContextRuleIds, mutationIntent = OZMutationIntent.ADMIN)
        }
    }

    // MARK: - Remove Context Rule

    /**
     * Removes a context rule from the smart account.
     *
     * Deletes the context rule with the specified ID from the smart account. Once removed,
     * the rule will no longer apply to future transactions.
     *
     * Flow:
     * 1. Validates that a wallet is connected
     * 2. Builds contract invocation for remove_context_rule
     * 3. Simulates to get auth entries
     * 4. Signs auth entries (requires user interaction)
     * 5. Submits transaction
     * 6. Polls for confirmation
     *
     * IMPORTANT: This is a state-changing operation requiring smart account authorization.
     * The user will be prompted for biometric authentication.
     *
     * @param id The ID of the context rule to remove
     * @param selectedSigners Optional list of signers for multi-signer authorization.
     *   When empty (default), uses single-signer auth with the connected passkey.
     *   When non-empty, coordinates signatures from all listed signers.
     * @param forceMethod Optional submission method override. When null (default), uses the
     *   configured submission method (relayer if available, RPC otherwise).
     * @param resolveContextRuleIds Optional callback to resolve context rule IDs per auth entry.
     * @return TransactionResult indicating success or failure
     * @throws TransactionException.SubmissionFailed before any prompt if the shared default or a keyless
     *   deployer would source the envelope (RPC submission, or a source-account entry on the
     *   relayer route); after signing if a custom deployer that signs the envelope has no account
     * @throws TransactionException if the rule doesn't exist or transaction submission fails
     *
     * Example:
     * ```kotlin
     * val result = contextMgr.removeContextRule(id = 3u)
     * if (result.success) {
     *     println("Context rule removed. Hash: ${result.hash ?: ""}")
     * }
     * ```
     */
    suspend fun removeContextRule(
        id: UInt,
        selectedSigners: List<SelectedSigner> = emptyList(),
        forceMethod: SubmissionMethod? = null,
        resolveContextRuleIds: ResolveContextRuleIds? = null
    ): TransactionResult {
        currentCoroutineContext().ensureActive()
        val (_, contractId) = kit.requireConnected()

        // Build invocation
        val functionArgs: List<SCValXdr> = listOf(Scv.toUint32(id))

        val invokeArgs = InvokeContractArgsXdr(
            contractAddress = Address(contractId).toSCAddress(),
            functionName = SCSymbolXdr("remove_context_rule"),
            args = functionArgs
        )

        val hostFunction = HostFunctionXdr.InvokeContract(invokeArgs)

        // Route to single-signer or multi-signer submission
        return if (selectedSigners.isEmpty()) {
            kit.transactionOperations.submitWithIntent(hostFunction = hostFunction, auth = emptyList(), forceMethod = forceMethod, resolveContextRuleIds = resolveContextRuleIds, mutationIntent = OZMutationIntent.ADMIN)
        } else {
            kit.multiSignerManager.submitWithMultipleSignersWithIntent(hostFunction, selectedSigners, forceMethod = forceMethod, resolveContextRuleIds = resolveContextRuleIds, mutationIntent = OZMutationIntent.ADMIN)
        }
    }
}

/** The fields of the context rule struct. */
private val CONTEXT_RULE_FIELDS = setOf(
    "context_type", "id", "name", "policies", "policy_ids", "signer_ids", "signers", "valid_until"
)
