//
//  OZTransactionOperations.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.smartaccount.oz
import com.soneso.stellar.sdk.smartaccount.core.*

import com.soneso.stellar.sdk.crypto.getEd25519Crypto
import com.soneso.stellar.sdk.AbstractTransaction
import com.soneso.stellar.sdk.Account
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.addressCredentials
import com.soneso.stellar.sdk.isFatal
import com.soneso.stellar.sdk.withUpdatedAddressCredentials
import com.soneso.stellar.sdk.InvokeHostFunctionOperation
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.MemoNone
import com.soneso.stellar.sdk.FriendBot
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.Transaction
import com.soneso.stellar.sdk.TransactionBuilder
import com.soneso.stellar.sdk.TransactionBuilderAccount
import com.soneso.stellar.sdk.contract.SACClient
import com.soneso.stellar.sdk.rpc.exception.AccountNotFoundException
import com.soneso.stellar.sdk.rpc.responses.GetTransactionStatus
import com.soneso.stellar.sdk.rpc.responses.SendTransactionStatus
import com.soneso.stellar.sdk.rpc.responses.SimulateTransactionResponse
import com.soneso.stellar.sdk.xdr.HostFunctionXdr
import com.soneso.stellar.sdk.xdr.Int64Xdr
import com.soneso.stellar.sdk.xdr.InvokeContractArgsXdr
import com.soneso.stellar.sdk.xdr.SCSymbolXdr
import com.soneso.stellar.sdk.xdr.SCValXdr
import com.soneso.stellar.sdk.xdr.SorobanAddressCredentialsXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizationEntryXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizedFunctionXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizedInvocationXdr
import com.soneso.stellar.sdk.xdr.SorobanCredentialsXdr
import com.soneso.stellar.sdk.xdr.Uint32Xdr
import com.soneso.stellar.sdk.xdr.XdrWriter
import com.soneso.stellar.sdk.scval.Scv
import com.ionspin.kotlin.bignum.integer.BigInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.currentCoroutineContext

/**
 * Result of a transaction submission and polling operation.
 *
 * Contains the outcome of a transaction after it has been submitted to the network
 * and potentially confirmed on-chain. Use this to determine if a transaction succeeded
 * and retrieve its hash and ledger number.
 *
 * Example:
 * ```kotlin
 * val result = txOps.transfer(
 *     tokenContract = "CBCD...",
 *     recipient = "GA7Q...",
 *     amount = "10"
 * )
 *
 * if (result.success) {
 *     println("Transaction succeeded! Hash: ${result.hash ?: "unknown"}")
 *     println("Confirmed in ledger: ${result.ledger ?: 0}")
 * } else {
 *     println("Transaction failed: ${result.error ?: "unknown error"}")
 * }
 * ```
 *
 * A simulation failure before submission throws [TransactionException.SimulationFailed] and
 * returns no result; a simulation failure the relayer reports returns `success == false`.
 *
 * @property success `true` when the network reports the transaction successful. `false` when it
 *   failed on-chain, when the RPC or the relayer refused it, or when its outcome is unknown
 *   because confirmation timed out or the relayer accepted it without a hash.
 * @property hash The transaction hash when the SDK knows one: the hash of a transaction the
 *   network reports, the hash of a transaction the RPC refused, or the hash of a transaction whose
 *   outcome is unknown. Null when no hash is known, as after a relayer refusal.
 * @property ledger The ledger of a transaction the network reports, successful or failed;
 *   otherwise null.
 * @property error Null on success. For a transaction that failed on-chain, its result XDR or
 *   "Transaction failed on-chain"; otherwise the reason of the refusal or of the unknown outcome.
 */
data class TransactionResult(
    val success: Boolean,
    val hash: String? = null,
    val ledger: UInt? = null,
    val error: String? = null
)

/**
 * What the SDK knows about a transaction it submitted.
 */
internal sealed class SubmissionOutcome {
    /**
     * The transaction did not leave the device, or the receiver refused it, with [error]; [hash]
     * names a transaction the RPC refused.
     */
    class NotSent(val error: TransactionException, val hash: String? = null) : SubmissionOutcome()

    /** The transaction may have reached the network; its outcome is unknown, as [error] says. */
    class Uncertain(val hash: String?, val error: TransactionException) : SubmissionOutcome()

    /** The network reports the transaction [hash] in [ledger] as [success] or failed. */
    class Known(
        val hash: String,
        val ledger: Long,
        val success: Boolean,
        val envelopeXdr: String?,
        val resultXdr: String?
    ) : SubmissionOutcome()

    /** The result the public submission methods return for this outcome. */
    fun toTransactionResult(): TransactionResult = when (this) {
        is NotSent -> TransactionResult(success = false, hash = hash, error = error.message)
        is Uncertain -> TransactionResult(success = false, hash = hash, error = error.message)
        is Known -> TransactionResult(
            success = success,
            hash = hash,
            ledger = ledger.takeIf { it > 0 }?.toUInt(),
            error = if (success) null else resultXdr ?: "Transaction failed on-chain"
        )
    }
}

/**
 * The outcome of a relayer reply that accepted no transaction, with [error]: unknown when the
 * request got no answer, since the relayer may have acted on it, otherwise refused.
 */
internal fun RelayerReply.refusalOutcome(error: TransactionException): SubmissionOutcome =
    if (reach == RelayerReach.UNANSWERED) SubmissionOutcome.Uncertain(null, error) else SubmissionOutcome.NotSent(error)

/**
 * Observes a submission: [onSending] runs right before the transaction leaves the device, with
 * the hash of the envelope the device built, or null when the relayer builds it; and
 * [onSubmittedHash] receives the hash the relayer or the RPC reports for it.
 */
internal class SubmissionObserver(
    val onSending: suspend (String?) -> Unit = {},
    val onSubmittedHash: suspend (String?) -> Unit = {}
)

/**
 * Callback for resolving context rule IDs per auth entry.
 *
 * Called during the signing flow for each authorization entry that matches the connected
 * smart account. The callback receives the entry and its index in the auth entries list,
 * and returns the context rule IDs to use for that entry's invocation tree.
 *
 * When not provided, the SDK resolves rule IDs automatically from the connected signer
 * and available context rules. Provide a callback when automatic resolution cannot choose
 * one rule or to bypass auto-resolution.
 *
 * Example:
 * ```kotlin
 * // Simple case: same rule for all entries
 * val resolver: ResolveContextRuleIds = { _, _ -> listOf(ruleId) }
 *
 * // Advanced: inspect entry to decide
 * val resolver: ResolveContextRuleIds = { entry, index ->
 *     if (index == 0) listOf(rule1Id) else listOf(rule2Id)
 * }
 * ```
 */
typealias ResolveContextRuleIds = suspend (
    entry: SorobanAuthorizationEntryXdr,
    index: Int
) -> List<UInt>

/**
 * Transaction operations for OpenZeppelin Smart Accounts.
 *
 * A public suspend call whose coroutine is cancelled ends with
 * [kotlin.coroutines.cancellation.CancellationException].
 * Work already started may complete; cancellation does not undo a submitted transaction.
 * [SmartAccountEvent.TransactionSubmitted] carries its hash for
 * [transfer], [contractCall], [adminContractCall], [executeAndSubmit], and [submit].
 * [fundWallet] emits no such event, so a cancelled call may already have funded the wallet.
 *
 * Provides high-level transaction building, signing, and submission capabilities
 * for smart account operations. Handles:
 *
 * - Token transfers with automatic base-units conversion (configurable token decimals)
 * - Transaction simulation and fee estimation
 * - Authorization entry signing with WebAuthn
 * - Relayer submission for fee sponsoring
 * - Transaction polling and confirmation
 * - Testnet wallet funding via Friendbot
 *
 * ## Fee Sponsoring
 *
 * When a relayer URL is configured via `config.relayerUrl`, transactions can be fee-sponsored by the relayer.
 * Two modes are used depending on authorization entry types:
 *
 * - **Mode 1 (Host Function + Auth)**: Used when no source_account auth exists.
 *   Sends host function and signed auth entries. Transaction is not signed by source account.
 *
 * - **Mode 2 (Signed Transaction XDR)**: Used when source_account auth exists.
 *   Sends fully signed transaction XDR. Required for operations that need source account signature.
 *
 * The mode is automatically selected based on the presence of source_account (Void) credentials
 * in the authorization entries.
 *
 * This class works in tandem with OZSmartAccountKit and should be accessed via
 * the kit instance rather than instantiated directly.
 *
 * Example usage:
 * ```kotlin
 * val kit = OZSmartAccountKit.create(config)
 * val txOps = OZTransactionOperations(kit)
 *
 * // Transfer tokens
 * val result = txOps.transfer(
 *     tokenContract = nativeTokenAddress,
 *     recipient = "GA7Q...",
 *     amount = "100"
 * )
 * println("Transfer ${if (result.success) "succeeded" else "failed"}")
 *
 * // Fund testnet wallet
 * val fundedAmount = txOps.fundWallet(nativeTokenContract = nativeTokenAddress)
 * println("Funded with $fundedAmount XLM")
 * ```
 *
 * @see submit for fee sponsoring mode selection logic
 * @see fundWallet for testnet funding with relayer support
 */
class OZTransactionOperations internal constructor(
    private val kit: OZSmartAccountKit
) {
    // MARK: - Token Transfer

    /**
     * Transfers tokens from the smart account to a recipient.
     *
     * Works with any SEP-41 compatible token (XLM via SAC, custom Soroban tokens).
     * The amount is a decimal string converted to the token's base units before
     * submission: [decimals] is used when supplied, otherwise the token's on-chain
     * `decimals()` is fetched via [fetchTokenDecimals].
     *
     * Flow:
     * 1. Validates recipient address and prevents self-transfer
     * 2. Resolves the token decimals and converts amount to base units
     * 3. Delegates to [contractCall] which builds the host function, simulates,
     *    signs auth entries via WebAuthn, re-simulates, and submits
     *
     * IMPORTANT: This method requires WebAuthn interaction to sign auth entries.
     * The user will be prompted for biometric authentication.
     *
     * Refuses an authorization entry of the smart account that calls a wallet mutation function
     * on it; use `adminContractCall` or `multiSignerAdminContractCall` for such a call.
     *
     * @param tokenContract The token contract address (C-address). Use the SAC address
     *   for XLM or the token's contract address for custom tokens.
     * @param recipient The recipient address (G-address for accounts, C-address for contracts)
     * @param amount Decimal amount string (e.g., "10", "100.5")
     * @param decimals The token's decimal scale used to convert [amount] to base units.
     *   When null (default), the token's on-chain `decimals()` is fetched via
     *   [fetchTokenDecimals]. Supply it to skip the extra simulation round-trip
     *   (XLM and SAC-wrapped classic assets use 7).
     * @param forceMethod Optional override to force relayer or RPC submission (default: auto-detect)
     * @param resolveContextRuleIds Optional callback to resolve context rule IDs per auth entry.
     * @return TransactionResult indicating success or failure
     * @throws TransactionException.SubmissionFailed before any prompt if the shared default or a keyless
     *   deployer would source the envelope (RPC submission, or a source-account entry on the
     *   relayer route); after signing if a custom deployer that signs the envelope has no account
     * @throws WalletException.NotConnected if no wallet is connected
     * @throws ValidationException.InvalidAddress if recipient address is invalid
     * @throws ValidationException.InvalidInput if the recipient is the smart account itself, or
     *   if an authorization entry is for another address than the connected smart account
     * @throws ValidationException.InvalidAmount if the amount is not a valid positive decimal,
     *   has more fractional digits than the token's decimals allow, or is outside the i128 range
     * @throws TransactionException if simulation, signing, or submission fails
     * @throws WebAuthnException if biometric authentication fails
     *
     * Example:
     * ```kotlin
     * val result = txOps.transfer(
     *     tokenContract = "CBCD1234...",
     *     recipient = "GA7QYNF7...",
     *     amount = "10.5"
     * )
     *
     * if (result.success) {
     *     println("Transferred. Hash: ${result.hash ?: ""}")
     * } else {
     *     println("Transfer failed: ${result.error ?: ""}")
     * }
     * ```
     */
    suspend fun transfer(
        tokenContract: String,
        recipient: String,
        amount: String,
        decimals: Int? = null,
        forceMethod: SubmissionMethod? = null,
        resolveContextRuleIds: ResolveContextRuleIds? = null
    ): TransactionResult {
        currentCoroutineContext().ensureActive()
        val (_, contractId) = kit.requireConnected()

        requireStellarAddress(recipient, "recipient")

        if (recipient == contractId) {
            throw ValidationException.invalidInput(
                "recipient",
                "Cannot transfer to self"
            )
        }

        // The decimals lookup is a request; a refused submission must not reach it.
        if (decimals == null) {
            requireContractAddress(tokenContract, "tokenContract")
            requirePositiveAmount(amount)
            requirePasskeyConnection()
            requireDeployerCanSourceEnvelope(forceMethod)
        }
        val resolvedDecimals = decimals ?: fetchTokenDecimals(tokenContract)
        val baseUnits = amountToBaseUnits(amount, resolvedDecimals)

        val targetArgs = listOf(
            Scv.toAddress(Address(contractId).toSCAddress()),
            Scv.toAddress(Address(recipient).toSCAddress()),
            baseUnitsToI128ScVal(baseUnits, amount)
        )

        return contractCall(
            target = tokenContract,
            targetFn = "transfer",
            targetArgs = targetArgs,
            forceMethod = forceMethod,
            resolveContextRuleIds = resolveContextRuleIds
        )
    }

    /**
     * Reads the `decimals()` value from a SEP-41 token contract.
     *
     * Simulates the token contract's `decimals` function and returns the reported
     * `u32` scale.
     *
     * @param tokenContract The SEP-41 token contract address (C-address)
     * @return The token's decimal scale
     * @throws ValidationException.InvalidAddress if [tokenContract] is not a valid contract address
     * @throws TransactionException.SimulationFailed if the simulation fails or the contract
     *   does not return a valid u32 value
     */
    suspend fun fetchTokenDecimals(tokenContract: String): Int {
        currentCoroutineContext().ensureActive()
        requireContractAddress(tokenContract, "tokenContract")

        val invokeArgs = InvokeContractArgsXdr(
            contractAddress = Address(tokenContract).toSCAddress(),
            functionName = SCSymbolXdr("decimals"),
            args = emptyList()
        )
        val result = simulateAndExtractResult(HostFunctionXdr.InvokeContract(invokeArgs))

        val decimals = scValToUInt32(result)
            ?: throw TransactionException.simulationFailed(
                "Token contract $tokenContract did not return a valid u32 decimals value"
            )
        return decimals.toInt()
    }

    // MARK: - Direct Contract Call

    /**
     * Calls an arbitrary function on an external contract directly from the smart account.
     *
     * Builds a host function that invokes `target.targetFn(targetArgs)` directly (not through
     * the smart account's `execute()` entry point). The smart account authorizes the call via
     * `require_auth` triggered by the target contract. Context rules of type
     * `CallContract(target)` and Default rules are matched for authorization.
     *
     * Use this for any external contract interaction (e.g., token approve, token transfer,
     * DeFi protocol calls) where the smart account is the authorized party.
     *
     * Refuses an authorization entry of the smart account that calls a wallet mutation function
     * on it; use `adminContractCall` or `multiSignerAdminContractCall` for such a call.
     *
     * For the multi-signer equivalent, see [OZMultiSignerManager.multiSignerContractCall].
     *
     * @param target The contract address (C-address) to call.
     * @param targetFn The function name to invoke on the target contract.
     * @param targetArgs Pre-encoded SCVal arguments for the function.
     * @param forceMethod Optional override to force relayer or RPC submission.
     * @param resolveContextRuleIds Optional callback to resolve context rule IDs per auth entry.
     * @return TransactionResult indicating success or failure.
     * @throws TransactionException.SubmissionFailed before any prompt if the shared default or a keyless
     *   deployer would source the envelope (RPC submission, or a source-account entry on the
     *   relayer route); after signing if a custom deployer that signs the envelope has no account
     * @throws ValidationException.InvalidInput if [targetFn] is blank or longer than 32 UTF-8 bytes.
     * @throws SmartAccountException if validation fails, simulation fails, or submission fails.
     */
    suspend fun contractCall(
        target: String,
        targetFn: String,
        targetArgs: List<SCValXdr> = emptyList(),
        forceMethod: SubmissionMethod? = null,
        resolveContextRuleIds: ResolveContextRuleIds? = null
    ): TransactionResult = invokeContractCall(
        target = target,
        targetFn = targetFn,
        targetArgs = targetArgs,
        forceMethod = forceMethod,
        resolveContextRuleIds = resolveContextRuleIds,
        mutationIntent = OZMutationIntent.GENERIC
    )

    /**
     * Calls [targetFn] on [target] on the admin signing path. Each authorization entry of the
     * smart account may carry one call that changes the wallet (`execute`, `upgrade`,
     * `add_policy`, `remove_policy`, `add_signer`, `remove_signer`, `add_context_rule`,
     * `remove_context_rule`, `batch_add_signer`, `update_context_rule_name`,
     * `update_context_rule_valid_until`), as its root and equal to this call in target,
     * function and arguments. The generic call methods refuse such a call on the smart account.
     * An `upgrade` call needs a target hash from [OZSmartAccountConfig.resolvedAcceptedWasmHashes]
     * and the smart account as operator. A call that changes nothing on the wallet is signed as
     * the generic methods sign it.
     *
     * @param target The contract address (C-address) to call.
     * @param targetFn The function name to invoke on the target contract.
     * @param targetArgs Pre-encoded SCVal arguments for the function.
     * @param forceMethod Optional override to force relayer or RPC submission.
     * @param resolveContextRuleIds Optional callback to resolve context rule IDs per auth entry.
     * @return TransactionResult indicating success or failure.
     * @throws TransactionException.SubmissionFailed before any prompt if the shared default or a keyless
     *   deployer would source the envelope (RPC submission, or a source-account entry on the
     *   relayer route); after signing if a custom deployer that signs the envelope has no account
     * @throws ValidationException.InvalidInput if an authorization entry of the smart account nests
     *   or repeats a call that changes the wallet, its root differs from this call, or an `upgrade`
     *   call has a refused hash or operator, or if an authorization entry is for another address.
     * @throws ValidationException.InvalidInput if [targetFn] is blank or longer than 32 UTF-8 bytes.
     * @throws SmartAccountException if validation fails, simulation fails, or submission fails.
     */
    suspend fun adminContractCall(
        target: String,
        targetFn: String,
        targetArgs: List<SCValXdr> = emptyList(),
        forceMethod: SubmissionMethod? = null,
        resolveContextRuleIds: ResolveContextRuleIds? = null
    ): TransactionResult = invokeContractCall(
        target = target,
        targetFn = targetFn,
        targetArgs = targetArgs,
        forceMethod = forceMethod,
        resolveContextRuleIds = resolveContextRuleIds,
        mutationIntent = OZMutationIntent.ADMIN
    )

    private suspend fun invokeContractCall(
        target: String,
        targetFn: String,
        targetArgs: List<SCValXdr>,
        forceMethod: SubmissionMethod?,
        resolveContextRuleIds: ResolveContextRuleIds?,
        mutationIntent: OZMutationIntent
    ): TransactionResult {
        currentCoroutineContext().ensureActive()
        kit.requireConnected()

        requireContractAddress(target, "target")

        requireValidFunctionName(targetFn)

        val invokeArgs = InvokeContractArgsXdr(
            contractAddress = Address(target).toSCAddress(),
            functionName = SCSymbolXdr(targetFn),
            args = targetArgs
        )

        val hostFunction = HostFunctionXdr.InvokeContract(invokeArgs)

        return submitWithIntent(
            hostFunction = hostFunction,
            auth = emptyList(),
            forceMethod = forceMethod,
            resolveContextRuleIds = resolveContextRuleIds,
            mutationIntent = mutationIntent
        )
    }

    // MARK: - Execute (Smart-Account Mediated Call)

    /**
     * Executes an arbitrary contract function call through the smart account's execute entry point.
     *
     * Builds an invocation of the smart account contract's `execute(target, target_fn, target_args)`
     * function, which calls the target contract on behalf of the smart account. The smart account's
     * authorization rules (context rules, signers, policies) apply to this call.
     *
     * This is the single-signer equivalent of arbitrary contract execution. For multi-signer
     * operations, use [OZMultiSignerManager].
     *
     * @param target The target contract address (C-address) to call
     * @param targetFn The function name to invoke on the target contract
     * @param targetArgs The arguments to pass to the target function as SCVal list
     * @param forceMethod Optional override to force relayer or RPC submission
     * @param resolveContextRuleIds Optional callback to resolve context rule IDs per auth entry.
     *   When null, rule IDs are resolved automatically from the connected signer and available
     *   context rules. Provide a callback when automatic resolution cannot choose one rule or to
     *   bypass auto-resolution.
     * @return TransactionResult indicating success or failure
     * @throws TransactionException.SubmissionFailed before any prompt if the shared default or a keyless
     *   deployer would source the envelope (RPC submission, or a source-account entry on the
     *   relayer route); after signing if a custom deployer that signs the envelope has no account
     * @throws ValidationException.InvalidInput if [targetFn] is blank or longer than 32 UTF-8 bytes.
     * @throws SmartAccountException if submission fails
     */
    suspend fun executeAndSubmit(
        target: String,
        targetFn: String,
        targetArgs: List<SCValXdr> = emptyList(),
        forceMethod: SubmissionMethod? = null,
        resolveContextRuleIds: ResolveContextRuleIds? = null
    ): TransactionResult {
        currentCoroutineContext().ensureActive()
        val (_, contractId) = kit.requireConnected()

        // Validate target address (must be C-address)
        requireContractAddress(target, "target")

        requireValidFunctionName(targetFn)

        // Build the execute invocation on the smart account contract
        val functionArgs = listOf(
            Scv.toAddress(Address(target).toSCAddress()),
            Scv.toSymbol(targetFn),
            Scv.toVec(targetArgs)
        )

        val invokeArgs = InvokeContractArgsXdr(
            contractAddress = Address(contractId).toSCAddress(),
            functionName = SCSymbolXdr("execute"),
            args = functionArgs
        )

        val hostFunction = HostFunctionXdr.InvokeContract(invokeArgs)

        return submitWithIntent(
            hostFunction = hostFunction,
            auth = emptyList(),
            forceMethod = forceMethod,
            resolveContextRuleIds = resolveContextRuleIds,
            mutationIntent = OZMutationIntent.ADMIN
        )
    }

    // MARK: - Transaction Submission

    /**
     * Submits a host function with full Soroban authorization flow.
     *
     * Performs the complete transaction lifecycle: simulation, auth entry extraction,
     * WebAuthn signing, re-simulation with signed auth, and submission. This method
     * handles the critical authorization step that allows state-changing operations
     * to succeed on-chain.
     *
     * Flow:
     * 1. Require connected wallet (credential ID + contract ID)
     * 2. Build and simulate the transaction to discover required auth entries
     * 3. Before any prompt: refuse a credential address that is neither an account nor a
     *    contract address, refuse a smart account entry that calls a function changing the
     *    wallet or whose invocation tree targets such an address, and read the wallet's WASM
     *    hash once to select its [AuthDigestScheme] ([OZSmartAccountConfig.authDigestSchemes]);
     *    the same response sets the expiration
     * 4. For each auth entry matching the smart account contract:
     *    - Build the auth payload hash from the entry's nonce and invocation
     *    - Resolve context rule IDs (automatic or via callback)
     *    - Compute the auth digest of the scheme ([SmartAccountAuth.computeEntryAuthDigest])
     *    - Authenticate with WebAuthn using the auth digest as challenge
     *    - Normalize signature and attach to the auth entry
     * 5. Rebuild transaction with signed auth entries and re-simulate
     * 6. Assemble, optionally sign with deployer, and submit via relayer or RPC
     * 7. Poll for on-chain confirmation
     *
     * ## Fee Sponsoring and Deployer Signing
     *
     * The transaction is signed by the deployer keypair in these cases:
     * - When no relayer is configured (always sign for direct RPC submission)
     * - When using relayer Mode 2 (has source_account auth entries)
     *
     * The transaction is NOT signed when using relayer Mode 1 (no source_account auth).
     * This allows the relayer to build the transaction with its own channel account
     * for fee sponsoring.
     *
     * The simulation of step 2 runs from a placeholder source and needs no deployer account;
     * Mode 1 needs none either. The shared default and a keyless deployer never sign an envelope,
     * so the call is refused before any prompt on the RPC route and in Mode 2.
     *
     * ## Relayer Mode Selection
     *
     * - **Mode 1**: Used when auth entries contain only address-bearing credentials.
     *   Submits host function + signed auth entries via `relayerClient.send()`.
     *
     * - **Mode 2**: Used when any auth entry has source_account (Void) credentials.
     *   Submits fully signed transaction XDR via `relayerClient.sendXdr()`.
     *
     * IMPORTANT: This method requires WebAuthn interaction to sign auth entries.
     * The user will be prompted for biometric authentication for each auth entry
     * that matches the connected smart account contract.
     *
     * Refuses an authorization entry of the smart account that calls a wallet mutation function
     * on it; use `adminContractCall` or `multiSignerAdminContractCall` for such a call.
     *
     * @param hostFunction The host function to execute
     * @param auth Authorization entries for the transaction (typically empty; simulation provides them)
     * @param forceMethod Optional override to force relayer or RPC submission (default: auto-detect)
     * @param resolveContextRuleIds Optional callback to resolve context rule IDs per auth entry.
     *   When null (default), rule IDs are resolved automatically from the connected signer and
     *   available context rules. Provide a callback when automatic resolution cannot choose one
     *   rule or to bypass auto-resolution entirely.
     * @return TransactionResult indicating success or failure
     * @throws TransactionException.SubmissionFailed before any prompt if the shared default or a keyless
     *   deployer would source the envelope (RPC submission, or a source-account entry on the
     *   relayer route); after signing if a custom deployer that signs the envelope has no account
     * @throws WalletException.NotConnected if no wallet is connected
     * @throws WalletException.HeadlessConnection if the kit is connected headlessly (no passkey
     *   credential); use the multi-signer / external-signer pipeline instead
     * @throws ValidationException if configuration is invalid, if a credential address or an
     *   invocation target of a smart account entry is neither an account nor a contract address,
     *   if a smart account entry calls a function that changes the wallet (submit such a call
     *   with [adminContractCall]), or if an authorization entry is for another address
     * @throws TransactionException if simulation, signing, or submission fails
     * @throws WebAuthnException if biometric authentication fails
     * @throws CredentialException if credential lookup fails during signing
     *
     * @see shouldUseRelayerMode2 for mode selection logic
     */
    suspend fun submit(
        hostFunction: HostFunctionXdr,
        auth: List<SorobanAuthorizationEntryXdr>,
        forceMethod: SubmissionMethod? = null,
        resolveContextRuleIds: ResolveContextRuleIds? = null
    ): TransactionResult = submitWithIntent(
        hostFunction = hostFunction,
        auth = auth,
        forceMethod = forceMethod,
        resolveContextRuleIds = resolveContextRuleIds,
        mutationIntent = OZMutationIntent.GENERIC
    )

    internal suspend fun submitWithIntent(
        hostFunction: HostFunctionXdr,
        auth: List<SorobanAuthorizationEntryXdr>,
        forceMethod: SubmissionMethod? = null,
        resolveContextRuleIds: ResolveContextRuleIds? = null,
        mutationIntent: OZMutationIntent
    ): TransactionResult = preserveCallerCancellation {
        submitWithIntentInternal(hostFunction, auth, forceMethod, resolveContextRuleIds, mutationIntent, SubmissionObserver())
            .toTransactionResult()
    }

    /**
     * Submits a wallet-changing [hostFunction] on the admin signing path as [submitWithIntent]
     * does, reports the submission to [observer], and returns what is known about the transaction.
     */
    internal suspend fun submitForOutcome(
        hostFunction: HostFunctionXdr,
        forceMethod: SubmissionMethod?,
        resolveContextRuleIds: ResolveContextRuleIds?,
        observer: SubmissionObserver
    ): SubmissionOutcome = preserveCallerCancellation {
        submitWithIntentInternal(hostFunction, emptyList(), forceMethod, resolveContextRuleIds, OZMutationIntent.ADMIN, observer)
    }

    private suspend fun submitWithIntentInternal(
        hostFunction: HostFunctionXdr,
        auth: List<SorobanAuthorizationEntryXdr>,
        forceMethod: SubmissionMethod?,
        resolveContextRuleIds: ResolveContextRuleIds?,
        mutationIntent: OZMutationIntent,
        observer: SubmissionObserver
    ): SubmissionOutcome {
        // Freeze the host function before any suspension point so caller mutations cannot
        // alter the call between guard validation and submission.
        val frozenHostFunction = cloneHostFunction(hostFunction)

        // STEP 1: Require a connected wallet with a passkey credential
        val (credentialId, contractId) = requirePasskeyConnection()

        // STEP 2: Refuse a deployer that cannot source the envelope before any request or prompt
        requireDeployerCanSourceEnvelope(forceMethod)

        // STEP 3: Build the transaction from the placeholder source, which needs no account request
        val operation = InvokeHostFunctionOperation(frozenHostFunction, auth)

        val transaction = TransactionBuilder(placeholderSourceAccount(), Network(kit.config.networkPassphrase))
            .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
            .addOperation(operation)
            .addMemo(MemoNone)
            .setTimeout(kit.config.timeoutInSeconds.toLong())
            .build()

        // STEP 4: Simulate transaction
        val simulation = kit.sorobanServer.simulateTransaction(
            transaction,
            useUpgradedAuth = kit.config.useUpgradedAuth
        )

        // STEP 5: Check for simulation errors
        if (simulation.error != null) {
            throw TransactionException.simulationFailed(
                "Simulation error: ${simulation.error}",
                simulation.events.orEmpty(),
                simulation.reportedContractError()
            )
        }

        // STEP 6: Extract auth entries from simulation
        val simulatedAuthEntries = simulation.results?.firstOrNull()?.parseAuth() ?: emptyList()
        requireDeployerCanSourceEnvelope(forceMethod, simulatedAuthEntries)

        // Tracks whether this kit produced a signature. Source-account entries are passed through
        // unchanged and still land in the list below, so its size does not report signing activity.
        var signedAny = false

        // STEP 7-8: Sign auth entries matching our contract
        val signedAuthEntries = if (simulatedAuthEntries.isNotEmpty()) {
            // Validate credential addresses, wallet mutations and added signers, select the
            // digest scheme and set the expiration ONCE, before the signing loop asks for any passkey
            val adminHostFunction = if (mutationIntent == OZMutationIntent.ADMIN) frozenHostFunction else null
            val signingState = kit.prepareSigningOperation(contractId, simulatedAuthEntries, adminHostFunction)
            val expiration = signingState.expirationLedger

            // This path signs only with the connected passkey; another address needs the
            // multi-signer pipeline, so its entry fails before any prompt.
            val foreignEntry = simulatedAuthEntries.any { entry ->
                val credentials = entry.credentials.addressCredentials()
                credentials != null && Address.fromSCAddress(credentials.address).toString() != contractId
            }
            if (foreignEntry) {
                throw ValidationException.InvalidInput("The authorization entry is not for the connected smart account")
            }

            // Pre-fetch context rules ONCE for all auth entries (avoids N+1 RPC calls per entry)
            val contextRules = kit.contextRuleManager.listContextRules()

            val signed = mutableListOf<SorobanAuthorizationEntryXdr>()

            for ((entryIndex, entry) in simulatedAuthEntries.withIndex()) {
                // Source-account (Void) credentials pass through unchanged. Every address entry,
                // in any address arm, is the connected smart account's: sign it.
                if (entry.credentials.addressCredentials() == null) {
                    signed.add(entry)
                    continue
                }

                // (a) Require WebAuthn provider
                val webauthnProvider = kit.config.webauthnProvider
                    ?: throw ValidationException.invalidInput(
                        "webauthnProvider",
                        "WebAuthn provider is required for signing auth entries but is not configured"
                    )

                // (b) Decode credential ID bytes for allowCredentials constraint
                val credIdBytes = try {
                    Util.base64urlDecode(credentialId)
                } catch (e: IllegalArgumentException) {
                    throw CredentialException.invalid(
                        "Failed to decode credentialId from Base64URL: $credentialId"
                    )
                }

                // (c) Resolve key data from storage or on-chain context rules.
                // Storage lookup is an optimization; fall through to on-chain lookup on any failure.
                val keyData: ByteArray
                val stored = try {
                    kit.getStorage().get(credentialId)
                } catch (_: Exception) {
                    null
                }
                if (stored != null) {
                    keyData = stored.publicKey + credIdBytes
                } else {
                    keyData = findKeyDataFromContextRules(credIdBytes)
                }

                // (d) Build the connected signer, which context rule resolution needs
                val signer = ExternalSigner(
                    verifierAddress = kit.config.webauthnVerifierAddress,
                    keyData = keyData
                )

                // (e) Resolve context rule IDs for this auth entry (using pre-fetched rules)
                val resolvedContextRuleIds = if (resolveContextRuleIds != null) {
                    // Pass an isolated copy so the callback cannot mutate the checked entry.
                    resolveContextRuleIds(cloneAuthEntry(entry), entryIndex)
                } else {
                    kit.contextRuleManager.resolveContextRuleIdsForEntry(
                        entry, listOf(signer), contextRules, signingState.latestLedger
                    )
                }

                // (f) Compute the auth digest of the wallet's scheme, binding the rule IDs to the
                // signature payload (prepareSigningOperation sets the scheme for wallet entries)
                val authDigest = SmartAccountAuth.computeEntryAuthDigest(
                    entry = entry,
                    expirationLedger = expiration,
                    networkPassphrase = kit.config.networkPassphrase,
                    contextRuleIds = resolvedContextRuleIds,
                    scheme = signingState.schemeForWalletEntry(contractId)
                ).authDigest

                // (g) Authenticate with passkey using auth digest as challenge (triggers biometric prompt).
                // Transport hints from storage allow the OS/browser to route to the correct authenticator
                // without an extra discovery step. null transports is the correct fallback when the
                // credential is not in local storage (e.g. cross-device credential).
                val authResult = promptPasskey(
                    webauthnProvider,
                    authDigest,
                    listOf(AllowCredential(id = credIdBytes, transports = stored?.transports))
                )

                // (h) Normalize the DER signature to compact low-S form and build the WebAuthn signature
                val webAuthnSig = authResult.toWebAuthnSignature()

                // (i) Attach the signature and context rule IDs to the auth entry
                val signedEntry = SmartAccountAuth.signAuthEntry(
                    entry = entry,
                    signer = signer,
                    signature = webAuthnSig,
                    expirationLedger = expiration,
                    contextRuleIds = resolvedContextRuleIds
                )

                signed.add(signedEntry)
                signedAny = true
            }

            signed
        } else {
            emptyList()
        }

        // Update lastUsedAt timestamp after successful signing (once per transaction)
        if (signedAny) {
            currentCoroutineContext().ensureActive()
            try {
                kit.credentialManager.updateLastUsed(credentialId)
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                // Non-critical — credential tracking is best-effort
            }
        }

        // Emit transaction signed event
        kit.events.emit(
            SmartAccountEvent.TransactionSigned(
                contractId = contractId,
                credentialId = if (signedAny) credentialId else null
            )
        )

        // STEP 9: Rebuild transaction with signed auth entries
        val signedOperation = InvokeHostFunctionOperation(frozenHostFunction, signedAuthEntries)
        val signedTransaction = TransactionBuilder(
            resimulationSourceAccount(forceMethod, signedAuthEntries),
            Network(kit.config.networkPassphrase)
        )
            .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
            .addOperation(signedOperation)
            .addMemo(MemoNone)
            .setTimeout(kit.config.timeoutInSeconds.toLong())
            .build()

        // STEP 10: Re-simulate with signed auth entries to get correct resource fees
        val reSimulation = kit.sorobanServer.simulateTransaction(
            signedTransaction,
            useUpgradedAuth = kit.config.useUpgradedAuth
        )

        if (reSimulation.error != null) {
            throw TransactionException.simulationFailed(
                "Re-simulation error: ${reSimulation.error}",
                reSimulation.events.orEmpty(),
                reSimulation.reportedContractError()
            )
        }

        // STEP 11: Determine submission method
        val submissionMethod = getSubmissionMethod(forceMethod)
        val useRelayer = submissionMethod == SubmissionMethod.RELAYER

        // STEP 12: Assemble from the re-simulation with exactly the signed auth entries and submit
        return submitOrRelay(
            signedTransaction = signedTransaction,
            simulation = reSimulation,
            hostFunction = frozenHostFunction,
            signedAuthEntries = signedAuthEntries,
            signer = kit.getDeployer(),
            useRelayer = useRelayer,
            observer = observer
        )
    }

    // MARK: - Multi-Signer Transaction Submission

    /**
     * Assembles a multi-signer transaction with exactly [signedAuthEntries] and submits it
     * using the same Mode 1 / Mode 2 routing as single-signer [submit].
     *
     * Mode 1 sends the host function and the signed auth entries to the relayer, which builds
     * the envelope. Mode 2 (signed XDR) is used only when source_account auth entries are present.
     *
     * Called by the multi-signer pipeline of [OZMultiSignerManager] after collecting all
     * signatures and re-simulating.
     *
     * @param hostFunction The host function, passed to the relayer for Mode 1 submission
     * @param signedAuthEntries The checked auth entries with all collected signatures, the only ones submitted
     * @param signedTransaction The transaction containing signed authorization entries, prior to assembly and envelope signing
     * @param simulation The re-simulation response for transaction assembly
     * @param forceMethod Override the submission method. Null uses the default (relayer if configured, otherwise RPC).
     * @param observer Observes the submission
     * @return What is known about the transaction
     * @throws SmartAccountException if submission fails
     */
    internal suspend fun submitMultiSignerTransaction(
        hostFunction: HostFunctionXdr,
        signedAuthEntries: List<SorobanAuthorizationEntryXdr>,
        signedTransaction: Transaction,
        simulation: SimulateTransactionResponse,
        forceMethod: SubmissionMethod?,
        observer: SubmissionObserver
    ): SubmissionOutcome {
        val deployer = kit.getDeployer()

        val useRelayer = getSubmissionMethod(forceMethod) == SubmissionMethod.RELAYER

        return submitOrRelay(
            signedTransaction = signedTransaction,
            simulation = simulation,
            hostFunction = hostFunction,
            signedAuthEntries = signedAuthEntries,
            signer = deployer,
            useRelayer = useRelayer,
            observer = observer
        )
    }

    // MARK: - Testnet Wallet Funding

    /**
     * Funds the smart account wallet using Friendbot (testnet only).
     *
     * Creates a temporary keypair, funds it via Friendbot, then transfers the balance to the
     * smart account contract, less [OZConstants.FRIENDBOT_RESERVE_XLM] (5 XLM) and the estimated
     * fee of the transfer. Both are kept back also when a relayer pays the fee. Supports relayer
     * fee sponsoring by converting source_account auth entries to address-bearing credentials.
     *
     * Flow:
     * 1. Generate random temporary keypair
     * 2. Fund temp account via Friendbot HTTP GET
     * 3. Poll the Soroban RPC until the funded temp account is visible to simulation
     * 4. Query temp account balance via native token contract simulation
     * 5. Build transfer of the balance less the reserve from temp to smart account
     * 6. Simulate to get the fee and the auth entries
     * 7. Lower the amount by the fee, in the transfer and in its auth entries
     * 8. Convert source_account auth entries to address-bearing credentials (for relayer)
     * 9. Sign auth entries with temp keypair
     * 10. Re-simulate with signed auth entries
     * 11. Submit through the RPC, or through the relayer when forced
     * 12. Return funded amount in XLM
     *
     * ## Submission
     *
     * The transfer goes through the RPC, with the temporary account as source and fee payer,
     * also when a relayer is configured, unless [forceMethod] is [SubmissionMethod.RELAYER]:
     * a relayer sponsors only calls of wallet contracts and refuses this transfer.
     *
     * ## Latency
     *
     * After Friendbot funding, the call waits for the temporary account to become visible to
     * the Soroban RPC before simulating the balance read. That wait is a single poll bounded by
     * [OZConstants.RPC_VISIBILITY_TIMEOUT_SECONDS] (45s); when testnet propagation is slow the
     * worst-case added latency approaches that budget before the call either proceeds or raises
     * [TransactionException.Timeout]. Invoked from `createWallet(autoFund = true)` this poll runs
     * after the deploy contract-visibility poll, so the two budgets add up to roughly 90s in the
     * worst case. The common case returns within a few seconds.
     *
     * ## Source Account Auth Conversion
     *
     * The funding flow converts source_account (Void) credentials to address-bearing
     * credentials carrying the temp account address and a generated nonce. This allows the
     * relayer to substitute its own channel accounts for fee sponsoring, enabling
     * zero-balance smart accounts to receive their first funds. The credential arm follows
     * [OZSmartAccountConfig.useUpgradedAuth]: ADDRESS_V2 by default, or the legacy ADDRESS
     * arm for relayer services that cannot parse Protocol-27 auth XDR.
     *
     * Works only on testnet: on any other network passphrase, futurenet included, the call fails
     * with [TransactionException.SubmissionFailed] before it makes a request.
     *
     * @param nativeTokenContract The native token (XLM) contract address (C-address)
     * @param forceMethod Optional override to force relayer or RPC submission (default: RPC)
     * @return The amount funded in XLM
     * @throws WalletException.NotConnected if no wallet is connected
     * @throws ValidationException if the contract address is invalid
     * @throws TransactionException if any step of the funding flow fails
     *
     * Example:
     * ```kotlin
     * val fundedAmount = txOps.fundWallet(
     *     nativeTokenContract = "CBCD1234..."
     * )
     * println("Funded $fundedAmount XLM")
     * ```
     *
     * @see convertAndSignAuthEntries for the source_account credential conversion
     */
    suspend fun fundWallet(
        nativeTokenContract: String,
        forceMethod: SubmissionMethod? = null
    ): String = preserveCallerCancellation {
        fundWalletInternal(nativeTokenContract, forceMethod)
    }

    internal suspend fun fundWalletWithResult(
        nativeTokenContract: String,
        forceMethod: SubmissionMethod?
    ): FundWalletResult = preserveCallerCancellation {
        var hash: String? = null
        try {
            val amount = fundWalletInternal(nativeTokenContract, forceMethod) { submittedHash ->
                hash = submittedHash?.takeIf { it.isNotEmpty() }
            }
            FundWalletResult(true, amount = amount, transactionHash = hash)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            FundWalletResult(false, transactionHash = hash, error = (e as? SmartAccountException)
                ?: TransactionException.submissionFailed("Wallet funding failed: ${e.message}", e))
        }
    }

    private suspend fun fundWalletInternal(
        nativeTokenContract: String,
        forceMethod: SubmissionMethod?,
        onSubmittedHash: suspend (String?) -> Unit = {}
    ): String {
        val (_, contractId) = kit.requireConnected()

        // Friendbot creates the temporary account on testnet, where the RPC of another network never sees it.
        if (kit.config.networkPassphrase != Network.TESTNET.networkPassphrase) {
            throw TransactionException.submissionFailed("fundWallet only works on testnet")
        }

        // Validate native token contract address
        requireContractAddress(nativeTokenContract, "nativeTokenContract")

        // STEP 1: Create temporary keypair
        val tempKeypair = KeyPair.random()

        // STEP 2: Fund via Friendbot
        val funded = FriendBot.fundTestnetAccount(tempKeypair.getAccountId())
        if (!funded) {
            throw TransactionException.submissionFailed("Friendbot funding failed")
        }

        // STEP 3: Wait for Friendbot funding to propagate to Soroban RPC state.
        // Friendbot's HTTP response confirms the Horizon transaction, but the Soroban
        // RPC simulation endpoint may not reflect the new account entry until a later
        // ledger close. Poll the RPC until the temp account is visible rather than
        // assuming a fixed propagation delay; the subsequent balance simulation reads a
        // classic account entry and fails with "account entry is missing" if the entry
        // is not yet applied to the RPC state.
        waitForAccountVisibleToRpc(tempKeypair.getAccountId())

        // STEP 4: Get temp account
        val tempAccount = kit.sorobanServer.getAccount(tempKeypair.getAccountId())

        // STEP 5: Read the balance to transfer
        val reserveStroops = BigInteger.fromLong(OZConstants.FRIENDBOT_RESERVE_XLM.toLong() * Util.STROOPS_PER_XLM)

        // Query temp account balance via contract simulation
        val balanceArgs = listOf(
            Scv.toAddress(Address(tempKeypair.getAccountId()).toSCAddress())
        )
        val balanceInvokeArgs = InvokeContractArgsXdr(
            contractAddress = Address(nativeTokenContract).toSCAddress(),
            functionName = SCSymbolXdr("balance"),
            args = balanceArgs
        )
        val balanceHostFunction = HostFunctionXdr.InvokeContract(balanceInvokeArgs)
        val balanceResult = simulateAndExtractResult(
            hostFunction = balanceHostFunction
        )

        // Parse I128 result to BigInteger stroops (handles full 128-bit range)
        val balanceStroops = try {
            Scv.fromInt128(balanceResult)
        } catch (_: Exception) {
            throw TransactionException.submissionFailed("Failed to query temp account balance")
        }

        if (balanceStroops <= reserveStroops) {
            throw TransactionException.submissionFailed("Insufficient balance after Friendbot funding")
        }

        // STEP 6: Build transfer from temp account to smart account. Its fee is known only after
        // the simulation, so the simulated amount still contains it.
        val fromAddress = Address(tempKeypair.getAccountId()).toSCAddress()
        val toAddress = Address(contractId).toSCAddress()
        fun transferCall(stroops: BigInteger) = InvokeContractArgsXdr(
            contractAddress = Address(nativeTokenContract).toSCAddress(),
            functionName = SCSymbolXdr("transfer"),
            args = listOf(
                Scv.toAddress(fromAddress),
                Scv.toAddress(toAddress),
                Util.stroopsToI128ScVal(stroops)
            )
        )

        val provisionalCall = transferCall(balanceStroops - reserveStroops)
        val operation = InvokeHostFunctionOperation(HostFunctionXdr.InvokeContract(provisionalCall), emptyList())

        // STEP 7: Simulate to get the fee and the auth entries
        val transaction = TransactionBuilder(tempAccount, Network(kit.config.networkPassphrase))
            .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
            .addOperation(operation)
            .addMemo(MemoNone)
            .setTimeout(kit.config.timeoutInSeconds.toLong())
            .build()

        val simulation = kit.sorobanServer.simulateTransaction(
            transaction,
            useUpgradedAuth = kit.config.useUpgradedAuth
        )

        if (simulation.error != null) {
            throw TransactionException.simulationFailed(
                "Failed to simulate funding transfer: ${simulation.error}",
                simulation.events.orEmpty(),
                simulation.reportedContractError()
            )
        }

        // The network charges the fee before the transfer runs, so the amount must leave it in the account.
        val feeStroops = BigInteger.fromLong(transaction.fee + (simulation.minResourceFee ?: 0L))
        val transferStroops = balanceStroops - reserveStroops - feeStroops
        if (transferStroops <= BigInteger.ZERO) {
            throw TransactionException.submissionFailed("Insufficient balance after Friendbot funding")
        }
        val finalCall = transferCall(transferStroops)
        val hostFunction = HostFunctionXdr.InvokeContract(finalCall)

        // Extract auth entries from simulation
        val simulatedAuthEntries = replaceRootCall(
            authEntries = simulation.results?.firstOrNull()?.parseAuth() ?: emptyList(),
            from = provisionalCall,
            to = finalCall
        )

        // STEP 8: Convert source_account auth entries to address-bearing credentials.
        // This allows the Relayer to use its own channel accounts for fee sponsoring.
        val latestLedger = kit.sorobanServer.getLatestLedger()
        val expirationLedger = latestLedger.sequence.toUInt() + Util.LEDGERS_PER_HOUR.toUInt()

        // Funding signs every address entry with the temporary key, so a wallet mutation must not reach it.
        requireValidAuthEntries(
            authEntries = simulatedAuthEntries,
            walletContractId = contractId,
            adminHostFunction = null,
            acceptedWasmHashes = kit.config.acceptedCodeSchemes.keys
        )

        val signedAuthEntries = convertAndSignAuthEntries(
            authEntries = simulatedAuthEntries,
            tempKeypair = tempKeypair,
            expirationLedger = expirationLedger,
            useUpgradedAuth = kit.config.useUpgradedAuth
        )

        // STEP 9: Rebuild transaction with signed auth entries and re-simulate.
        // Use a fresh account fetch to avoid sequence number issues.
        val tempAccountRefresh = kit.sorobanServer.getAccount(tempKeypair.getAccountId())

        val signedOperation = InvokeHostFunctionOperation(hostFunction, signedAuthEntries)
        val signedTransaction = TransactionBuilder(tempAccountRefresh, Network(kit.config.networkPassphrase))
            .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
            .addOperation(signedOperation)
            .addMemo(MemoNone)
            .setTimeout(kit.config.timeoutInSeconds.toLong())
            .build()

        val reSimulation = kit.sorobanServer.simulateTransaction(
            signedTransaction,
            useUpgradedAuth = kit.config.useUpgradedAuth
        )

        if (reSimulation.error != null) {
            throw TransactionException.simulationFailed(
                "Re-simulation error: ${reSimulation.error}",
                reSimulation.events.orEmpty(),
                reSimulation.reportedContractError()
            )
        }

        // STEP 10: The temporary account pays its own fee. A relayer sponsors only calls of
        // wallet contracts and refuses this transfer, so only a forced relayer gets it.
        val useRelayer = forceMethod == SubmissionMethod.RELAYER

        // STEP 11: Assemble from the re-simulation with exactly the signed auth entries and submit
        val result = submitOrRelay(
            signedTransaction = signedTransaction,
            simulation = reSimulation,
            hostFunction = hostFunction,
            signedAuthEntries = signedAuthEntries,
            signer = tempKeypair,
            useRelayer = useRelayer,
            emitEvents = false,
            observer = SubmissionObserver(onSubmittedHash = onSubmittedHash)
        ).toTransactionResult()

        if (!result.success) {
            throw TransactionException.submissionFailed(
                "Funding transaction failed: ${result.error ?: "unknown error"}"
            )
        }

        // STEP 12: Return funded amount as XLM string
        val xlmWhole = transferStroops / BigInteger.fromLong(Util.STROOPS_PER_XLM)
        val xlmFraction = transferStroops % BigInteger.fromLong(Util.STROOPS_PER_XLM)
        return if (xlmFraction == BigInteger.ZERO) {
            xlmWhole.toString()
        } else {
            val fractionStr = xlmFraction.toString().padStart(7, '0').trimEnd('0')
            "$xlmWhole.$fractionStr"
        }
    }

    /**
     * Waits until the Friendbot-funded temporary account is visible to the Soroban RPC.
     *
     * Polls [SorobanServer.getAccount] for [accountId] on the
     * [OZConstants.RPC_VISIBILITY_POLL_INTERVAL_MS] interval, up to an overall
     * [OZConstants.RPC_VISIBILITY_TIMEOUT_SECONDS] budget, and returns once the
     * account entry is observed. The lookup throws [AccountNotFoundException] while the
     * account is not yet visible (the expected pre-propagation state); transient RPC or
     * transport errors are retried until the deadline.
     *
     * @param accountId The temporary funding account ID (G-address) to wait for
     * @throws TransactionException.Timeout if the account is not visible within the budget
     */
    private suspend fun waitForAccountVisibleToRpc(accountId: String) {
        pollUntilVisibleToRpc(
            timeoutMessage = fundingAccountNotVisibleMessage(accountId)
        ) {
            // The funding account's not-yet-visible signal is an AccountNotFoundException from
            // getAccount; map it to "not visible" so the poll keeps waiting. Any other error
            // propagates as a transient failure for the helper to retry.
            try {
                kit.sorobanServer.getAccount(accountId)
                true
            } catch (_: AccountNotFoundException) {
                false
            }
        }
    }

    // MARK: - Simulation

    /**
     * Simulates a host function and extracts the return value.
     *
     * Builds a transaction with the given host function, simulates it via
     * Soroban RPC, and returns the result SCVal. Used for query operations
     * that don't require transaction submission.
     *
     * @param hostFunction The host function to simulate
     * @return The SCVal return value from the simulation
     * @throws TransactionException if simulation fails or result extraction fails
     */
    internal suspend fun simulateAndExtractResult(
        hostFunction: HostFunctionXdr
    ): SCValXdr = preserveCallerCancellation {
        simulateAndExtractResultInternal(hostFunction)
    }

    private suspend fun simulateAndExtractResultInternal(
        hostFunction: HostFunctionXdr
    ): SCValXdr {
        val simulation = simulate(hostFunction)

        if (simulation.error != null) {
            throw TransactionException.simulationFailed(
                "Simulation error: ${simulation.error}",
                simulation.events.orEmpty(),
                simulation.reportedContractError()
            )
        }

        val results = simulation.results
        if (results.isNullOrEmpty()) {
            throw TransactionException.simulationFailed("No results returned from simulation")
        }

        return results[0].parseXdr()
            ?: throw TransactionException.simulationFailed("No return value in simulation result")
    }

    /**
     * Simulates [hostFunction] from the placeholder source account, without a connected wallet,
     * and returns the raw simulation response, its error and latest ledger included.
     */
    internal suspend fun simulate(hostFunction: HostFunctionXdr): SimulateTransactionResponse {
        val transaction = TransactionBuilder(placeholderSourceAccount(), Network(kit.config.networkPassphrase))
            .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
            .addOperation(InvokeHostFunctionOperation(hostFunction, emptyList()))
            .addMemo(MemoNone)
            .setTimeout(kit.config.timeoutInSeconds.toLong())
            .build()
        return kit.sorobanServer.simulateTransaction(transaction, useUpgradedAuth = kit.config.useUpgradedAuth)
    }

    // MARK: - Private Helpers

    /**
     * Returns [authEntries] with [to] as the root invocation of every entry whose root invocation
     * is exactly [from], without sub-invocations. Other entries stay unchanged.
     */
    private fun replaceRootCall(
        authEntries: List<SorobanAuthorizationEntryXdr>,
        from: InvokeContractArgsXdr,
        to: InvokeContractArgsXdr
    ): List<SorobanAuthorizationEntryXdr> {
        fun rootOf(call: InvokeContractArgsXdr) =
            SorobanAuthorizedInvocationXdr(SorobanAuthorizedFunctionXdr.ContractFn(call), emptyList())

        // Compared as XDR, because equality of the XDR types compares their byte arrays by reference.
        fun encode(invocation: SorobanAuthorizedInvocationXdr) =
            XdrWriter().also { invocation.encode(it) }.toByteArray()

        val fromBytes = encode(rootOf(from))
        return authEntries.map { entry ->
            if (encode(entry.rootInvocation).contentEquals(fromBytes)) entry.copy(rootInvocation = rootOf(to)) else entry
        }
    }

    /**
     * Converts source_account auth entries to address-bearing credentials and signs them.
     *
     * For source_account credentials (Void type), this creates new credentials carrying the
     * temp account address, a nonce, and a signature over the preimage the chosen arm
     * defines. This allows the Relayer to use its own channel accounts for fee sponsoring.
     * For address-bearing credentials, signs them with the provided keypair, preserving the
     * credential arm.
     *
     * @param authEntries The authorization entries to convert and sign
     * @param tempKeypair The keypair to use for signing
     * @param expirationLedger The ledger number at which signatures expire
     * @param useUpgradedAuth True converts source_account credentials to the ADDRESS_V2 arm
     *   signed over the address-bound WITH_ADDRESS preimage; false converts them to the legacy
     *   ADDRESS arm signed over the ENVELOPE_TYPE_SOROBAN_AUTHORIZATION preimage. Entries that
     *   already carry address credentials keep their own arm either way.
     * @return List of signed authorization entries with address-bearing credentials
     */
    private suspend fun convertAndSignAuthEntries(
        authEntries: List<SorobanAuthorizationEntryXdr>,
        tempKeypair: KeyPair,
        expirationLedger: UInt,
        useUpgradedAuth: Boolean
    ): List<SorobanAuthorizationEntryXdr> {
        return authEntries.map { entry ->
            val credType = entry.credentials

            // For source_account credentials, convert to address-bearing credentials
            if (credType is SorobanCredentialsXdr.Void) {
                // Generate a nonce for the new credential
                val nonce = Int64Xdr(generateNonce())
                val tempAddress = Address(tempKeypair.getAccountId()).toSCAddress()

                // Build the auth payload hash for the arm the credential below carries;
                // the host reconstructs the preimage from that submitted arm.
                val payloadHash = SmartAccountAuth.buildSourceAccountAuthPayloadHash(
                    entry = entry,
                    address = tempAddress,
                    nonce = nonce,
                    expirationLedger = expirationLedger,
                    networkPassphrase = kit.config.networkPassphrase,
                    useUpgradedAuth = useUpgradedAuth
                )

                // Sign with temp keypair
                val signature = signingCall("Failed to sign funding authorization entry") {
                    tempKeypair.sign(payloadHash)
                }

                // Standard Ed25519 format: Vec([Map({public_key, signature})]).
                // This is for a classical Stellar account (temp keypair), NOT the smart
                // account's AuthPayload format. Do not merge with the AuthPayload path.
                val signatureMapScVal = Scv.toMap(linkedMapOf(
                    Scv.toSymbol("public_key") to Scv.toBytes(tempKeypair.getPublicKey()),
                    Scv.toSymbol("signature") to Scv.toBytes(signature)
                ))
                val signatureVecScVal = Scv.toVec(listOf(signatureMapScVal))

                // Create the new address-bearing credentials to replace source_account
                val addressCredentials = SorobanAddressCredentialsXdr(
                    address = tempAddress,
                    nonce = nonce,
                    signatureExpirationLedger = Uint32Xdr(expirationLedger),
                    signature = signatureVecScVal
                )

                SorobanAuthorizationEntryXdr(
                    credentials = if (useUpgradedAuth) {
                        SorobanCredentialsXdr.AddressV2(addressCredentials)
                    } else {
                        SorobanCredentialsXdr.Address(addressCredentials)
                    },
                    rootInvocation = entry.rootInvocation
                )
            } else {
                // Address-bearing credentials (Address, AddressV2, AddressWithDelegates):
                // sign them, preserving the credential arm. A Void here is impossible —
                // that arm is handled above — and any other non-address-bearing arm
                // must fail fast rather than silently pass through unsigned.
                // Clone the entry to avoid mutating the original
                val entryCopy = cloneAuthEntry(entry)

                val credentials = entryCopy.credentials.addressCredentials()
                    ?: throw TransactionException.signingFailed(
                        "Unexpected non-address-bearing credentials in funding auth entry; " +
                            "expected Address, AddressV2, or AddressWithDelegates"
                    )

                // Build auth payload hash (arm-aware preimage selection)
                val payloadHash = SmartAccountAuth.buildAuthPayloadHash(
                    entry = entryCopy,
                    expirationLedger = expirationLedger,
                    networkPassphrase = kit.config.networkPassphrase
                )

                // Sign with temp keypair
                val signature = signingCall("Failed to sign funding authorization entry") {
                    tempKeypair.sign(payloadHash)
                }

                // Create signature map and vec
                val signatureMapScVal = Scv.toMap(linkedMapOf(
                    Scv.toSymbol("public_key") to Scv.toBytes(tempKeypair.getPublicKey()),
                    Scv.toSymbol("signature") to Scv.toBytes(signature)
                ))
                val signatureVecScVal = Scv.toVec(listOf(signatureMapScVal))

                // Create new credentials with updated signature
                val updatedCredentials = SorobanAddressCredentialsXdr(
                    address = credentials.address,
                    nonce = credentials.nonce,
                    signatureExpirationLedger = Uint32Xdr(expirationLedger),
                    signature = signatureVecScVal
                )

                SorobanAuthorizationEntryXdr(
                    credentials = entryCopy.credentials.withUpdatedAddressCredentials(updatedCredentials),
                    rootInvocation = entryCopy.rootInvocation
                )
            }
        }
    }

    /**
     * Determines the submission method based on configuration and optional override.
     *
     * Priority:
     * 1. If `forceMethod` is specified, use it directly
     * 2. If a relayer is configured, use relayer
     * 3. Otherwise, use RPC
     *
     * @param forceMethod Optional override to force a specific submission method
     * @return The submission method to use
     */
    private fun getSubmissionMethod(forceMethod: SubmissionMethod?): SubmissionMethod {
        if (forceMethod != null) {
            return forceMethod
        }
        return if (kit.relayerClient != null) {
            SubmissionMethod.RELAYER
        } else {
            SubmissionMethod.RPC
        }
    }

    /**
     * Returns the credential id and the contract id of a connection that can take the
     * single-passkey path. A headless kit holds no passkey credential, so it cannot produce a
     * WebAuthn signature and must use the multi-signer pipeline with non-empty selectedSigners.
     *
     * @throws WalletException.NotConnected if no wallet is connected
     * @throws WalletException.HeadlessConnection if the connection is headless
     */
    internal suspend fun requirePasskeyConnection(): Pair<String, String> {
        val (credentialId, contractId) = kit.requireConnected()
        if (credentialId == null) {
            throw WalletException.headlessConnection()
        }
        return credentialId to contractId
    }

    /**
     * Refuses a sign-only or keyless deployer as envelope source: on the RPC route, without a relayer,
     * or in Mode 2 for [authEntries], with [TransactionException.SubmissionFailed].
     */
    internal suspend fun requireDeployerCanSourceEnvelope(
        forceMethod: SubmissionMethod?,
        authEntries: List<SorobanAuthorizationEntryXdr> = emptyList()
    ) {
        val sourceAccountAuth = shouldUseRelayerMode2(authEntries)
        val envelopeRoute = forceMethod == SubmissionMethod.RPC || kit.relayerClient == null || sourceAccountAuth
        if (!envelopeRoute) return
        val deployer = kit.getDeployer()
        kit.config.signOnlyDeployer(deployer)?.let {
            throw envelopeSourceRefused(it, deployer.getAccountId(), sourceAccountAuth)
        }
        if (!deployer.canSign()) throw keylessEnvelopeSourceRefused(deployer.getAccountId(), sourceAccountAuth)
    }

    /**
     * Returns the source of the re-simulation. On the relayer route without source-account
     * entries the relayer builds the envelope, so the deployer at sequence 0 stands in without an
     * account request; so it does on a forced relayer route without a configured relayer. The
     * envelope route fetches the deployer account for its sequence.
     *
     * @throws TransactionException.SubmissionFailed if the envelope route finds no deployer account
     */
    internal suspend fun resimulationSourceAccount(
        forceMethod: SubmissionMethod?,
        signedAuthEntries: List<SorobanAuthorizationEntryXdr>
    ): TransactionBuilderAccount {
        val deployer = kit.getDeployer()
        val relayerRoute = getSubmissionMethod(forceMethod) == SubmissionMethod.RELAYER
        // Without a configured relayer the submission fails with the routing error, so no source is fetched.
        if (relayerRoute && (kit.relayerClient == null || !shouldUseRelayerMode2(signedAuthEntries))) {
            return Account(deployer.getAccountId(), 0L)
        }
        return try {
            kit.sorobanServer.getAccount(deployer.getAccountId())
        } catch (e: AccountNotFoundException) {
            throw TransactionException.submissionFailed(
                "The transaction's source account ${deployer.getAccountId()} must exist on-chain. Fund this " +
                    "account. A call that does not need this account's authorization can go through a relayer instead.",
                e
            )
        }
    }

    /**
     * Determines if relayer Mode 2 should be used based on auth entries.
     *
     * Mode 2 (signed transaction XDR) is required when any auth entry has
     * source_account credentials rather than address credentials.
     *
     * @param authEntries The authorization entries to check
     * @return True if Mode 2 should be used, false for Mode 1
     */
    private fun shouldUseRelayerMode2(authEntries: List<SorobanAuthorizationEntryXdr>): Boolean {
        return authEntries.any { entry ->
            // Check if credentials is SourceAccount type (Void in KMP SDK)
            entry.credentials is SorobanCredentialsXdr.Void
        }
    }

    /**
     * Looks up key data for a credential ID from on-chain context rules.
     *
     * Uses [OZContextRuleManager.getAllContextRules] to search the scanned rules, expired ones included,
     * for a WebAuthn signer whose key data suffix matches the given credential ID.
     *
     * @param credentialIdBytes Raw credential ID bytes to search for
     * @return Full key data (publicKey + credentialId) for the matching signer
     * @throws CredentialException.NotFound if no matching signer is found
     */
    private suspend fun findKeyDataFromContextRules(credentialIdBytes: ByteArray): ByteArray {
        val allRules = kit.contextRuleManager.getAllContextRules()

        for (ruleScVal in allRules) {
            val fields = (ruleScVal as? SCValXdr.Map)?.value?.value ?: continue
            for (field in fields) {
                val key = (field.key as? SCValXdr.Sym)?.let { Util.utf8OrNull(it.value.bytes) } ?: continue
                if (key != "signers") continue
                val signerVec = (field.`val` as? SCValXdr.Vec)?.value?.value ?: break
                for (signerScVal in signerVec) {
                    val parts = (signerScVal as? SCValXdr.Vec)?.value?.value
                    if (parts.isNullOrEmpty()) continue
                    val tag = (parts[0] as? SCValXdr.Sym)?.let { Util.utf8OrNull(it.value.bytes) } ?: continue
                    if (tag != "External" || parts.size < 3) continue
                    val keyDataBytes = (parts[2] as? SCValXdr.Bytes)?.value?.value ?: continue
                    if (keyDataBytes.size > SmartAccountConstants.SECP256R1_PUBLIC_KEY_SIZE) {
                        val suffix = keyDataBytes.copyOfRange(
                            SmartAccountConstants.SECP256R1_PUBLIC_KEY_SIZE,
                            keyDataBytes.size
                        )
                        if (suffix.contentEquals(credentialIdBytes)) {
                            return keyDataBytes
                        }
                    }
                }
                break
            }
        }

        throw CredentialException.notFound(
            "No signer found on-chain for credential ID: " +
                Util.base64urlEncode(credentialIdBytes)
        )
    }

    /**
     * Applies the resource fees and data of [simulation] to [signedTransaction] while its
     * operation keeps exactly [signedAuthEntries]. [SorobanServer.prepareTransaction] fills an
     * empty auth list from the simulation; a smart account submission carries only the entries
     * the pipeline checked and signed, also when that list is empty.
     */
    private suspend fun assembleWithSignedAuth(
        signedTransaction: Transaction,
        simulation: SimulateTransactionResponse,
        signedAuthEntries: List<SorobanAuthorizationEntryXdr>
    ): Transaction {
        val prepared = kit.sorobanServer.prepareTransaction(signedTransaction, simulation)
        val operation = prepared.operations.single() as InvokeHostFunctionOperation
        return Transaction(
            sourceAccount = prepared.sourceAccount,
            fee = prepared.fee,
            sequenceNumber = prepared.sequenceNumber,
            operations = listOf(
                InvokeHostFunctionOperation(operation.hostFunction, signedAuthEntries).apply {
                    sourceAccount = operation.sourceAccount
                }
            ),
            memo = prepared.memo,
            preconditions = prepared.preconditions,
            sorobanData = prepared.sorobanData,
            network = prepared.network
        )
    }

    /**
     * Assembles, signs (when required), submits, and polls a transaction via relayer or RPC.
     *
     * Handles Mode 1 (host function + auth entries) and Mode 2 (signed XDR) relayer paths,
     * and direct RPC submission. Signing is performed only when not using the relayer, or
     * when source_account auth entries are present (Mode 2).
     *
     * @param signedTransaction The transaction carrying [signedAuthEntries], before assembly.
     * @param simulation The re-simulation of [signedTransaction], for resource fees and data.
     * @param hostFunction The host function, passed to the relayer for Mode 1 submission.
     * @param signedAuthEntries The checked and signed auth entries, the only ones submitted.
     * @param signer The keypair to sign with when signing is required.
     * @param useRelayer Whether to submit via relayer or RPC.
     * @param emitEvents Whether to emit [SmartAccountEvent.TransactionSubmitted] events (default true).
     * @param observer Observes the submission.
     * @return What is known about the transaction after polling for its confirmation. A failed
     *   send or poll request is thrown.
     */
    private suspend fun submitOrRelay(
        signedTransaction: Transaction,
        simulation: SimulateTransactionResponse,
        hostFunction: HostFunctionXdr,
        signedAuthEntries: List<SorobanAuthorizationEntryXdr>,
        signer: KeyPair,
        useRelayer: Boolean,
        emitEvents: Boolean = true,
        observer: SubmissionObserver
    ): SubmissionOutcome {
        val transaction = assembleWithSignedAuth(signedTransaction, simulation, signedAuthEntries)
        val hasSourceAuth = shouldUseRelayerMode2(signedAuthEntries)

        // Sign when not using the relayer (RPC always requires a signature), or when
        // using Mode 2 (source_account auth present — relayer needs a signed envelope).
        if (!useRelayer || hasSourceAuth) {
            // The signer becomes the source and fee payer; anyone holds the shared deployer's key.
            if (OZSmartAccountConfig.isSharedDeployer(signer)) {
                throw envelopeSourceRefused(SignOnlyDeployer.SHARED, signer.getAccountId(), hasSourceAuth)
            }
            if (!signer.canSign()) throw keylessEnvelopeSourceRefused(signer.getAccountId(), hasSourceAuth)
            signingCall("Failed to sign transaction") { transaction.sign(signer) }
        }

        if (useRelayer) {
            val relayer = kit.relayerClient
                ?: throw TransactionException.submissionFailed("Relayer is not configured")

            // Mode 2: source_account auth — submit signed transaction XDR
            // Mode 1: no source_account auth — relayer builds the envelope
            observer.onSending(if (hasSourceAuth) transaction.hashHex() else null)
            val reply = if (hasSourceAuth) {
                relayer.sendXdrInternal(transaction.toEnvelopeXdr(), null)
            } else {
                relayer.sendInternal(hostFunction, signedAuthEntries, null)
            }
            val response = reply.response

            // Emit the submitted hash before the public operation observes cancellation.
            observer.onSubmittedHash(response.hash)
            if (emitEvents && !response.hash.isNullOrEmpty()) {
                kit.events.emit(SmartAccountEvent.TransactionSubmitted(hash = response.hash, success = response.success))
            }
            val hash = response.hash?.takeIf { response.success && it.isNotEmpty() }
            if (hash == null) {
                val error = TransactionException.SubmissionFailed(response.error ?: "Relayer submission failed")
                // A relayer that reports success without a usable hash may have sent the transaction.
                return if (response.success) SubmissionOutcome.Uncertain(null, error) else reply.refusalOutcome(error)
            }
            return pollForConfirmation(hash)
        }

        val builtHash = transaction.hashHex()
        observer.onSending(builtHash)
        val sendResult = kit.sorobanServer.sendTransaction(transaction)
        observer.onSubmittedHash(sendResult.hash)
        // A refusal without a hash still names the transaction this device built and sent.
        val refusedHash = sendResult.hash?.takeIf { it.isNotEmpty() } ?: builtHash
        when (sendResult.status) {
            SendTransactionStatus.ERROR -> return SubmissionOutcome.NotSent(
                TransactionException.SubmissionFailed(sendResult.errorResultXdr ?: "Transaction rejected by network"),
                refusedHash
            )
            SendTransactionStatus.TRY_AGAIN_LATER -> return SubmissionOutcome.NotSent(
                TransactionException.SubmissionFailed("Network is congested. Try again later."), refusedHash
            )
            // A PENDING or DUPLICATE transaction is queued; polling finds its outcome.
            else -> Unit
        }
        val hash = sendResult.hash?.takeIf { it.isNotEmpty() }
            ?: throw TransactionException.submissionFailed("No transaction hash returned from send result")
        if (emitEvents) {
            kit.events.emit(SmartAccountEvent.TransactionSubmitted(hash = hash, success = true))
        }
        return pollForConfirmation(hash)
    }

    /**
     * Polls the RPC for transaction [hash], 30 attempts 3 seconds apart, to account for ledger
     * close times and potential congestion. A failed request is retried with the next attempt.
     *
     * @return The transaction's outcome, unknown when no attempt found it
     * @throws Exception the last failure when every attempt failed
     */
    private suspend fun pollForConfirmation(hash: String): SubmissionOutcome {
        var lastFailure: Throwable? = null
        var answered = false
        for (attempt in 1..CONFIRMATION_POLL_ATTEMPTS) {
            if (attempt > 1) delay(CONFIRMATION_POLL_INTERVAL_MS)
            val response = try {
                kit.sorobanServer.getTransaction(hash)
            } catch (e: Throwable) {
                // Throwable: the Kotlin/JS HTTP engine reports connectivity failures as kotlin.Error.
                if (e is CancellationException || isFatal(e)) throw e
                lastFailure = e
                continue
            }
            answered = true
            if (response.status != GetTransactionStatus.NOT_FOUND) return SubmissionOutcome.Known(
                hash, response.ledger ?: 0, response.status == GetTransactionStatus.SUCCESS, response.envelopeXdr, response.resultXdr
            )
        }
        if (!answered) throw checkNotNull(lastFailure)
        return SubmissionOutcome.Uncertain(
            hash, TransactionException.Timeout("Transaction not confirmed after $CONFIRMATION_POLL_ATTEMPTS polling attempts")
        )
    }

    /**
     * Generates a cryptographically random nonce for authorization credentials.
     * Uses 8 bytes from the platform CSPRNG, interpreted as a signed 64-bit integer.
     */
    internal suspend fun generateNonce(): Long {
        val randomBytes = getEd25519Crypto().generatePrivateKey()
        var nonce = 0L
        for (i in 0..7) {
            nonce = (nonce shl 8) or (randomBytes[i].toLong() and 0xFF)
        }
        return nonce
    }

    companion object {
        private const val CONFIRMATION_POLL_ATTEMPTS = 30
        private const val CONFIRMATION_POLL_INTERVAL_MS = 3000L

        /**
         * Maximum number of decimal places accepted by [amountToBaseUnits].
         *
         * `10^38` already exceeds the i128 range used for token amounts, so a larger
         * scale could never produce a representable base-units value.
         */
        const val MAX_TOKEN_DECIMALS: Int = 38

        /**
         * Converts a positive decimal [amount] string to its base-units value scaled
         * by [decimals] decimal places.
         *
         * Rejects scientific notation, empty or non-numeric strings, values less than
         * or equal to zero, and values carrying more fractional digits than [decimals]
         * allows.
         *
         * @param amount Positive decimal amount string (e.g., "10", "100.5")
         * @param decimals The token's decimal scale; must be in `0..MAX_TOKEN_DECIMALS`.
         *   A value of `0` accepts only integer amounts.
         * @return The base-units value as a [BigInteger]
         * @throws ValidationException.InvalidAmount if [amount] is invalid or [decimals]
         *   is out of range
         */
        fun amountToBaseUnits(amount: String, decimals: Int): BigInteger {
            if (decimals < 0) {
                throw ValidationException.invalidAmount(
                    amount,
                    "Token decimals must not be negative"
                )
            }
            if (decimals > MAX_TOKEN_DECIMALS) {
                throw ValidationException.invalidAmount(
                    amount,
                    "Token decimals must not exceed $MAX_TOKEN_DECIMALS"
                )
            }

            val parts = requireAmountFormat(amount).split('.')
            val wholePart = parts[0]
            val fractionPart = if (parts.size > 1) parts[1] else ""

            if (fractionPart.length > decimals) {
                throw ValidationException.invalidAmount(
                    amount,
                    "Amount has more than $decimals fractional digits"
                )
            }

            val paddedFraction = fractionPart.padEnd(decimals, '0')
            val baseUnits = BigInteger.parseString(wholePart + paddedFraction)

            if (baseUnits <= BigInteger.ZERO) {
                throw ValidationException.invalidAmount(
                    amount,
                    AMOUNT_NOT_POSITIVE
                )
            }
            return baseUnits
        }

        /**
         * Checks the format and the sign of [amount] as [amountToBaseUnits] does, for a call that
         * resolves the token decimals later.
         *
         * @throws ValidationException.InvalidAmount if [amount] is no decimal number greater than zero
         */
        internal fun requirePositiveAmount(amount: String) {
            if (requireAmountFormat(amount).all { it == '0' || it == '.' }) {
                throw ValidationException.invalidAmount(amount, AMOUNT_NOT_POSITIVE)
            }
        }

        /** Returns the trimmed [amount] if it is a non-empty decimal number without sign or exponent. */
        private fun requireAmountFormat(amount: String): String {
            val trimmed = amount.trim()
            if (trimmed.isEmpty()) {
                throw ValidationException.invalidAmount(
                    amount,
                    "Amount must not be empty"
                )
            }

            if (!AMOUNT_REGEX.matches(trimmed)) {
                throw ValidationException.invalidAmount(
                    amount,
                    "Amount must be a positive decimal number"
                )
            }
            return trimmed
        }

        private const val AMOUNT_NOT_POSITIVE = "Amount must be greater than zero"

        /**
         * Encodes a [baseUnits] value as an i128 [SCValXdr], surfacing an out-of-range
         * value as a tagged validation error.
         *
         * @param baseUnits The base-units value to encode
         * @param amount The original caller-supplied amount, used for the error message
         * @throws ValidationException.InvalidAmount if [baseUnits] is outside the i128 range
         */
        internal fun baseUnitsToI128ScVal(baseUnits: BigInteger, amount: String): SCValXdr {
            return try {
                Scv.toInt128(baseUnits)
            } catch (e: Exception) {
                throw ValidationException.invalidAmount(
                    amount,
                    "Amount is outside the supported i128 range",
                    e
                )
            }
        }

        /**
         * Extracts a `u32` from [value], used to parse a token contract's `decimals()`
         * return value. Returns null when [value] is not a `u32`.
         */
        private fun scValToUInt32(value: SCValXdr): UInt? {
            return (value as? SCValXdr.U32)?.value?.value
        }

        /** Accepted decimal-amount shape: digits with an optional fractional part. */
        private val AMOUNT_REGEX = Regex("^[0-9]+(\\.[0-9]+)?$")
    }
}

/**
 * The source of reads and first simulations: [SACClient.READ_ONLY_SOURCE_ACCOUNT_ID] at sequence 0.
 * A simulation needs no account entry for it, so these calls make no account request.
 */
internal fun placeholderSourceAccount(): Account = Account(SACClient.READ_ONLY_SOURCE_ACCOUNT_ID, 0L)

private fun envelopeSourceRefused(deployer: SignOnlyDeployer, accountId: String, sourceAccountAuth: Boolean): TransactionException =
    TransactionException.submissionFailed(
        "${deployer.description.replaceFirstChar { it.uppercase() }} $accountId must never be a transaction " +
            "source or fee payer because ${deployer.reason}. ${envelopeSourceRemedy(sourceAccountAuth)}"
    )

private fun keylessEnvelopeSourceRefused(accountId: String, sourceAccountAuth: Boolean): TransactionException =
    TransactionException.submissionFailed(
        "The deployer $accountId holds no secret key, so it cannot sign a transaction envelope. " +
            envelopeSourceRemedy(sourceAccountAuth)
    )

/** The advice of an envelope source refusal; [sourceAccountAuth] when an entry holds source-account credentials. */
private fun envelopeSourceRemedy(sourceAccountAuth: Boolean): String =
    if (sourceAccountAuth) {
        "This call needs the deployer's source-account authorization, which a relayer cannot replace: " +
            "set a `deployerKeypair` with its secret key."
    } else {
        "Configure a `relayerUrl` and submit through the relayer."
    }

/**
 * Builds the timeout detail message for the Friendbot funding-account visibility poll.
 *
 * Shared by [OZTransactionOperations.waitForAccountVisibleToRpc] and the poll unit tests so the
 * production wording (which names the account, explains the visibility failure, and advises
 * retrying) has a single ASCII-only source.
 *
 * @param accountId The funding account ID (G-address) the poll waited on.
 */
internal fun fundingAccountNotVisibleMessage(accountId: String): String =
    "Funding account $accountId not visible to the Soroban RPC within " +
        "${OZConstants.RPC_VISIBILITY_TIMEOUT_SECONDS}s after Friendbot funding; " +
        "testnet propagation may be delayed. Retry shortly"

/**
 * Polls [probe] until it reports the target is visible to the Soroban RPC, the timeout
 * elapses, or the coroutine is cancelled.
 *
 * Bridges the gap between an off-chain confirmation (Friendbot funding on Horizon, or a deploy
 * transaction included in a ledger) and the Soroban RPC reflecting the new ledger entry in its
 * simulation state. Polling avoids assuming a fixed propagation delay, which fails when testnet
 * propagation is slower than the assumed wait.
 *
 * [probe] performs a single visibility check. It must:
 * - return true once the target entry is visible to the RPC;
 * - return false while the entry is not yet visible (the expected pre-propagation state), which
 *   keeps polling without recording a cause;
 * - throw any exception for a transient RPC or transport error, which is retried until the
 *   deadline and surfaced as the timeout cause.
 *
 * Callers adapt their domain-specific not-yet-visible signal to `false` inside [probe]: an
 * account caller maps the [AccountNotFoundException] thrown by `getAccount`, and a contract
 * caller maps a null `getContractData` result.
 *
 * The total wait is bounded by [OZConstants.RPC_VISIBILITY_TIMEOUT_SECONDS] (covering both the
 * probes and the [OZConstants.RPC_VISIBILITY_POLL_INTERVAL_MS] interval sleeps) and is
 * cooperatively cancellable: [delay] and the enclosing timeout both observe cancellation, and
 * any [CancellationException] thrown by [probe] is rethrown rather than treated as a transient
 * error.
 *
 * @param timeoutMessage Detail message for the [TransactionException.Timeout] raised when the
 *   budget is exhausted.
 * @param probe Suspending visibility check with the visible / not-visible / transient-error
 *   contract above.
 * @throws TransactionException.Timeout if the target is not visible within the budget.
 */
internal suspend fun pollUntilVisibleToRpc(
    timeoutMessage: String,
    probe: suspend () -> Boolean
) {
    var lastTransientError: Throwable? = null

    val completed = withTimeoutOrNull(
        OZConstants.RPC_VISIBILITY_TIMEOUT_SECONDS.toLong() * 1000L
    ) {
        while (true) {
            ensureActive()
            try {
                if (probe()) {
                    return@withTimeoutOrNull
                }
                // Not yet visible to the RPC (the expected pre-propagation state). Keep
                // polling without recording a cause.
            } catch (e: CancellationException) {
                // Cooperative cancellation (including the enclosing timeout): never swallow
                // it as a transient error.
                throw e
            } catch (e: Exception) {
                // Transient RPC/transport error: retry until the deadline and surface the
                // last failure as the timeout cause.
                lastTransientError = e
            }
            delay(OZConstants.RPC_VISIBILITY_POLL_INTERVAL_MS)
        }
    }

    if (completed == null) {
        throw TransactionException.timeout(
            details = timeoutMessage,
            cause = lastTransientError
        )
    }
}
