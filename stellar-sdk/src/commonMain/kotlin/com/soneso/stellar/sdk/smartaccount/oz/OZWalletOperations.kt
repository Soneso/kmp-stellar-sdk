//
//  OZWalletOperations.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.smartaccount.oz
import com.soneso.stellar.sdk.smartaccount.core.*

import com.soneso.stellar.sdk.AbstractTransaction
import com.soneso.stellar.sdk.Auth
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.currentTimeMillis
import com.soneso.stellar.sdk.InvokeHostFunctionOperation
import com.soneso.stellar.sdk.MemoNone
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.Transaction
import com.soneso.stellar.sdk.TransactionBuilder
import com.soneso.stellar.sdk.secureRandomBytes
import com.soneso.stellar.sdk.rpc.assembleTransaction
import com.soneso.stellar.sdk.rpc.responses.GetLedgerEntriesResponse
import com.soneso.stellar.sdk.rpc.responses.GetTransactionStatus
import com.soneso.stellar.sdk.rpc.responses.SendTransactionStatus
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.xdr.SorobanAuthorizationEntryXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizedFunctionXdr
import com.soneso.stellar.sdk.xdr.SorobanAddressCredentialsXdr
import com.soneso.stellar.sdk.xdr.SorobanCredentialsXdr
import com.soneso.stellar.sdk.xdr.Int64Xdr
import com.soneso.stellar.sdk.xdr.Uint32Xdr
import com.soneso.stellar.sdk.xdr.HashXdr
import com.soneso.stellar.sdk.xdr.ContractExecutableXdr
import com.soneso.stellar.sdk.xdr.ContractIDPreimageFromAddressXdr
import com.soneso.stellar.sdk.xdr.ContractIDPreimageXdr
import com.soneso.stellar.sdk.xdr.CreateContractArgsV2Xdr
import com.soneso.stellar.sdk.xdr.LedgerEntryDataXdr
import com.soneso.stellar.sdk.xdr.SCValXdr
import com.soneso.stellar.sdk.xdr.HostFunctionXdr
import com.soneso.stellar.sdk.xdr.Uint256Xdr
import com.soneso.stellar.sdk.xdr.OperationBodyXdr
import com.soneso.stellar.sdk.xdr.TransactionEnvelopeXdr
import com.soneso.stellar.sdk.xdr.XdrWriter
import com.soneso.stellar.sdk.xdr.toXdrBase64
import com.soneso.stellar.sdk.xdr.fromXdrBase64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

// MARK: - Result Types

/**
 * Signed deployment authorization for a relayer to source and submit.
 *
 * @property func The base64-encoded host function XDR
 * @property auth The base64-encoded signed authorization entry XDRs
 */
data class RelayerDeploymentPayload(val func: String, val auth: List<String>)

/**
 * Funding outcome, separate from a confirmed wallet deployment.
 *
 * @property success Whether funding succeeded
 * @property amount The funded XLM amount, present only on success
 * @property transactionHash The non-empty funding hash when returned by submission
 * @property error The funding error, present only on failure; equality compares code and message
 */
data class FundWalletResult(
    val success: Boolean,
    val amount: String? = null,
    val transactionHash: String? = null,
    val error: SmartAccountException? = null
) {
    override fun equals(other: Any?): Boolean = other is FundWalletResult &&
        success == other.success && amount == other.amount && transactionHash == other.transactionHash &&
        error?.code == other.error?.code && error?.message == other.error?.message

    override fun hashCode(): Int {
        var result = success.hashCode()
        result = 31 * result + (amount?.hashCode() ?: 0)
        result = 31 * result + (transactionHash?.hashCode() ?: 0)
        result = 31 * result + (error?.code?.hashCode() ?: 0)
        return 31 * result + (error?.message?.hashCode() ?: 0)
    }
}

/**
 * Result of a wallet creation operation.
 *
 * Exactly one of [signedTransactionXdr] and [relayerPayload] is populated, including
 * build-only calls. A deployer with a secret returns an envelope; the shared default deployer or a
 * deployerSigner returns an authorization payload for a relayer to source and submit.
 *
 * @property credentialId The credential ID (Base64URL-encoded, no padding)
 * @property contractId The smart account contract address (C-address)
 * @property publicKey The uncompressed secp256r1 public key (65 bytes)
 * @property signedTransactionXdr The signed envelope for a deployer with a secret, otherwise null
 * @property relayerPayload The payload for the shared default deployer or a deployerSigner, else null
 * @property fundResult The funding outcome after confirmed deployment, null when funding is not attempted
 * @property transactionHash The transaction hash if auto-submitted, null otherwise
 * @property nickname The user display name provided during wallet creation
 * @property sessionSaveError The [StorageException.WriteFailed] the session save threw after the
 *   confirmed creation; null when the save returned or autoSubmit is false. A cancelled call throws
 *   instead, and any other error of the save propagates. When it is non-null, the confirmed wallet
 *   is connected and usable in this process, but the session was not confirmed as saved, so the
 *   next app start may not restore this wallet by itself. Equality compares code and message.
 */
data class CreateWalletResult(
    val credentialId: String,
    val contractId: String,
    val publicKey: ByteArray,
    val signedTransactionXdr: String? = null,
    val transactionHash: String? = null,
    val nickname: String? = null,
    val relayerPayload: RelayerDeploymentPayload? = null,
    val fundResult: FundWalletResult? = null,
    val sessionSaveError: StorageException? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other == null || this::class != other::class) return false

        other as CreateWalletResult

        if (credentialId != other.credentialId) return false
        if (contractId != other.contractId) return false
        if (!Util.constantTimeEquals(publicKey, other.publicKey)) return false
        if (signedTransactionXdr != other.signedTransactionXdr) return false
        if (transactionHash != other.transactionHash) return false
        if (nickname != other.nickname) return false
        if (relayerPayload != other.relayerPayload) return false
        if (fundResult != other.fundResult) return false
        if (!sameError(sessionSaveError, other.sessionSaveError)) return false

        return true
    }

    override fun hashCode(): Int {
        var result = credentialId.hashCode()
        result = 31 * result + contractId.hashCode()
        result = 31 * result + publicKey.contentHashCode()
        result = 31 * result + signedTransactionXdr.hashCode()
        result = 31 * result + (transactionHash?.hashCode() ?: 0)
        result = 31 * result + (nickname?.hashCode() ?: 0)
        result = 31 * result + (relayerPayload?.hashCode() ?: 0)
        result = 31 * result + (fundResult?.hashCode() ?: 0)
        result = 31 * result + errorHashCode(sessionSaveError)
        return result
    }
}

/** Compares two errors by code and message, as [FundWalletResult] compares its error. */
private fun sameError(a: SmartAccountException?, b: SmartAccountException?): Boolean =
    a?.code == b?.code && a?.message == b?.message

private fun errorHashCode(error: SmartAccountException?): Int =
    31 * (error?.code?.hashCode() ?: 0) + (error?.message?.hashCode() ?: 0)

/**
 * Result of deploying a pending credential.
 *
 * Returned by [OZWalletOperations.deployPendingCredential] when retrying a failed or
 * deferred wallet deployment.
 *
 * @property contractId The smart account contract address (C-address)
 * @property signedTransactionXdr The signed envelope for a deployer with a secret, otherwise null
 * @property relayerPayload The payload for the shared default deployer or a deployerSigner, else null
 * @property fundResult The funding outcome after confirmed deployment, null when funding is not attempted
 * @property transactionHash The transaction hash if auto-submitted, null when autoSubmit is false
 * @property sessionSaveError The [StorageException.WriteFailed] the session save threw after the
 *   confirmed creation; null when the save returned or autoSubmit is false. A cancelled call throws
 *   instead, and any other error of the save propagates. When it is non-null, the confirmed wallet
 *   is connected and usable in this process, but the session was not confirmed as saved, so the
 *   next app start may not restore this wallet by itself. Equality compares code and message.
 */
data class DeployPendingResult(
    val contractId: String,
    val signedTransactionXdr: String? = null,
    val transactionHash: String? = null,
    val relayerPayload: RelayerDeploymentPayload? = null,
    val fundResult: FundWalletResult? = null,
    val sessionSaveError: StorageException? = null
) {
    override fun equals(other: Any?): Boolean = other is DeployPendingResult &&
        contractId == other.contractId && signedTransactionXdr == other.signedTransactionXdr &&
        transactionHash == other.transactionHash && relayerPayload == other.relayerPayload &&
        fundResult == other.fundResult && sameError(sessionSaveError, other.sessionSaveError)

    override fun hashCode(): Int {
        var result = contractId.hashCode()
        result = 31 * result + (signedTransactionXdr?.hashCode() ?: 0)
        result = 31 * result + (transactionHash?.hashCode() ?: 0)
        result = 31 * result + (relayerPayload?.hashCode() ?: 0)
        result = 31 * result + (fundResult?.hashCode() ?: 0)
        return 31 * result + errorHashCode(sessionSaveError)
    }
}

/**
 * Result of a wallet connection operation.
 *
 * `connectWallet` returns one of two arms:
 *
 * - [Connected]: a single contract was resolved and verified for the credential.
 *   The connection state has been set on the kit and a session has been saved, unless
 *   the passkey's approved record belongs to another wallet.
 * - [Ambiguous]: several derived addresses of the passkey (one per accepted
 *   deployer) hold a contract. The connection state has NOT been set; the caller
 *   must let the user pick a contract and re-call `connectWallet` with the chosen
 *   contractId, which verifies it.
 *
 * `Ambiguous` is unreachable when a `contractId` is supplied or the credential's
 * record names a contract.
 */
sealed class ConnectWalletResult {

    /**
     * The credential ID (Base64URL-encoded, no padding).
     */
    abstract val credentialId: String

    /**
     * A single contract was resolved for the credential.
     *
     * The kit's connection state is set and a session has been saved, unless the passkey's
     * approved record belongs to another wallet.
     *
     * @property credentialId The credential ID (Base64URL-encoded, no padding)
     * @property contractId The smart account contract address (C-address)
     * @property restoredFromSession Whether the connection was restored from a saved session
     */
    data class Connected(
        override val credentialId: String,
        val contractId: String,
        val restoredFromSession: Boolean
    ) : ConnectWalletResult()

    /**
     * More than one derived address of the credential holds a contract.
     *
     * The kit's connection state is NOT set. The caller is expected to let
     * the user select a contract from [candidates] and re-connect with the
     * chosen `contractId`.
     *
     * @property credentialId The credential ID (Base64URL-encoded, no padding)
     * @property candidates The derived addresses (C-addresses) that hold a contract; unverified
     *   until the connect with the chosen one
     */
    data class Ambiguous(
        override val credentialId: String,
        val candidates: List<String>
    ) : ConnectWalletResult()
}

/**
 * Result of standalone passkey authentication.
 *
 * Contains the credential ID, normalized signature, and public key from a WebAuthn
 * authentication ceremony without connecting to a specific wallet contract.
 *
 * Use this result for multi-signer operations that need pre-authenticated signatures. It is not
 * a proof for [OZWalletOperations.connectWallet], which verifies its own assertion.
 *
 * @property credentialId The credential ID (Base64URL-encoded, no padding)
 * @property signature The WebAuthn signature with normalized compact format
 * @property publicKey The uncompressed secp256r1 public key (65 bytes) if found in local storage,
 *   or an empty ByteArray if the credential is not stored locally.
 */
data class AuthenticatePasskeyResult(
    val credentialId: String,
    val signature: WebAuthnSignature,
    val publicKey: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AuthenticatePasskeyResult) return false
        val keyMatch = Util.constantTimeEquals(publicKey, other.publicKey)
        return credentialId == other.credentialId
            && signature == other.signature
            && keyMatch
    }
    override fun hashCode(): Int {
        var result = credentialId.hashCode()
        result = 31 * result + signature.hashCode()
        result = 31 * result + publicKey.contentHashCode()
        return result
    }
}

// MARK: - Wallet Operations

/**
 * Operations for creating and connecting smart account wallets.
 *
 * A public suspend call whose coroutine is cancelled ends with
 * [kotlin.coroutines.cancellation.CancellationException].
 *
 * OZWalletOperations provides high-level wallet lifecycle management:
 *
 * - Wallet creation with WebAuthn passkey generation
 * - Contract deployment with deterministic address derivation
 * - Wallet connection via session restoration or a passkey prompt
 * - Wallet creation verification against the indexer and transaction history
 *
 * This class requires a WebAuthnProvider to be set on the kit before use.
 * The provider handles platform-specific WebAuthn operations.
 *
 * Example usage:
 * ```kotlin
 * val kit = OZSmartAccountKit.create(config)
 * val walletOps = kit.walletOperations
 *
 * // Create a new wallet
 * val wallet = walletOps.createWallet(userName = "Alice", autoSubmit = true)
 * println("Created wallet: ${wallet.contractId}")
 *
 * // Connect to existing wallet (returns null if no session and prompt = false)
 * val connected = walletOps.connectWallet()
 * if (connected is ConnectWalletResult.Connected) {
 *     println("Connected: ${connected.contractId}")
 * } else {
 *     println("No active session found")
 * }
 *
 * // Connect with WebAuthn prompt fallback if no session
 * val prompted = walletOps.connectWallet(OZWalletOperations.ConnectWalletOptions(prompt = true))
 * if (prompted is ConnectWalletResult.Connected) println("Connected: ${prompted.contractId}")
 * ```
 *
 * @property kit Reference to the parent OZSmartAccountKit instance
 */
class OZWalletOperations internal constructor(
    private val kit: OZSmartAccountKit
) {
    /**
     * Credential manager for storage operations.
     */
    private val credentialManager: OZCredentialManager
        get() = kit.credentialManager

    // MARK: - Create Wallet

    /**
     * Creates a new smart account wallet with WebAuthn passkey authentication.
     *
     * Creates a new wallet by generating a WebAuthn credential, deriving the contract
     * address, and optionally deploying the smart account contract to the network.
     *
     * Flow:
     * 1. Validate WebAuthn provider and autoFund requirements
     * 2. Call WebAuthn registration (user authenticates with biometric/security key)
     * 3. Extract and normalize secp256r1 public key from attestation
     * 4. Derive deterministic contract address from credential ID
     * 5. Save credential as pending and primary in storage
     * 6. Build the signed envelope or relayer authorization payload, regardless of autoSubmit;
     *    the record stores the hash of a signed envelope
     * 7. If autoSubmit: submit the transaction, store its hash, confirm that the network holds
     *    exactly this wallet creation, approve the credential record, set the connected state,
     *    emit [SmartAccountEvent.WalletConnected], save the session, fund the wallet if autoFund
     * 8. Return result
     *
     * When the session save in step 7 throws [StorageException.WriteFailed], the call goes on and
     * returns the error in [CreateWalletResult.sessionSaveError], unless the call is cancelled; any
     * other error of the save propagates. The wallet is connected and usable in this process, but
     * the session was not confirmed as saved, so the next app start may not restore this wallet by
     * itself.
     *
     * The credential record stays in storage: an approved record lets later connects on this
     * device skip the creation history. A deployment that did not reach the network, or failed on
     * chain, marks the record FAILED while no contract exists at its address; a deployment with an
     * unknown outcome leaves it PENDING with the transaction hash.
     *
     * ## Auto-Fund Feature
     *
     * When `autoFund = true`, the wallet is automatically funded after deployment using
     * Friendbot (testnet only). This is useful for onboarding flows where users need
     * immediate access to a funded wallet.
     *
     * Requirements for autoFund:
     * - `autoSubmit` must be true (wallet must be deployed first)
     * - `nativeTokenContract` must be provided (the native token contract address)
     * - Must be on testnet (Friendbot is testnet-only)
     * - The funding transfer goes through the RPC unless `forceMethod` selects the relayer
     *
     * Latency: with `autoFund = true` the call performs two sequential RPC-visibility polls
     * after deployment, each bounded by [OZConstants.RPC_VISIBILITY_TIMEOUT_SECONDS] (45s): one
     * waits for the deployed contract instance to become visible to the Soroban RPC, then
     * [OZTransactionOperations.fundWallet] waits for the Friendbot-funded temporary account to
     * become visible. When testnet propagation is slow, the worst-case added latency is the sum
     * of both budgets, up to roughly 90s. Funding errors, including visibility failures,
     * are returned in [CreateWalletResult.fundResult] after confirmed deployment.
     * The connection remains available; a non-null [CreateWalletResult.sessionSaveError] means the
     * session was not confirmed as saved.
     *
     * IMPORTANT: Requires a WebAuthnProvider to be configured in the kit config.
     * Throws WEBAUTHN_NOT_SUPPORTED if no provider is configured.
     *
     * @param userName Display name for the user (default: "Smart Account User")
     * @param autoSubmit Whether to automatically submit the deploy transaction (default: false)
     * @param autoFund Whether to automatically fund the wallet after deployment (default: false)
     * @param nativeTokenContract Contract address for the native token (required if autoFund is true)
     * @param forceMethod Optional override to force relayer or RPC submission (default: auto-detect)
     * @param policies Policies to install on the new wallet's Default context rule at deploy time,
     *   keyed by policy contract address with the install-param ScVal as the value. Null (default)
     *   uses [OZSmartAccountConfig.defaultPolicies]; a non-null map overrides it and must equal
     *   `defaultPolicies` or one of [OZSmartAccountConfig.acceptedPolicySets], since every device
     *   verifies a wallet's creation against them. Validated before the passkey ceremony. Maximum 5.
     * @return CreateWalletResult containing credential ID, contract address, a signed transaction XDR
     *   or relayer payload, and optional transaction hash
     * @throws WebAuthnException if WebAuthn registration fails or no provider configured; a provider's own
     *   [WebAuthnException], such as [WebAuthnException.Cancelled] for a dismissed prompt, arrives unchanged
     * @throws CancellationException if the calling coroutine is cancelled, in place of any other exception
     * @throws ValidationException if public key extraction fails, nativeTokenContract is missing when autoFund
     *   is true, the policies lie outside the accepted policy sets, or the passkey's signer key data exceeds
     *   [OZConstants.MAX_EXTERNAL_KEY_SIZE] bytes
     * @throws TransactionException if deployment fails
     * @throws CredentialException if credential storage fails
     * @throws StorageException if storing the credential or its approval fails
     * @throws WalletException.CodeNotAccepted if the deployed account runs code that is not in
     *   [OZSmartAccountConfig.acceptedWasmHashes]; checked when funding waits for the deployed
     *   instance.
     * @throws TransactionException.SubmissionFailed if the confirmed transaction does not hold
     *   exactly the wallet creation this call built, autoSubmit uses a sign-only deployer without a
     *   relayer, or a keyless deployer has no deployerSigner.
     * @throws TransactionException.SigningFailed if the deployerSigner throws or does not return a valid entry.
     *
     * Example:
     * ```kotlin
     * // Build the signed envelope or relayer payload without submitting
     * val wallet = walletOps.createWallet(userName = "Alice", autoSubmit = false)
     * println("Wallet address: ${wallet.contractId}")
     * if (wallet.signedTransactionXdr != null) {
     *     println("Signed XDR: ${wallet.signedTransactionXdr}")
     * } else {
     *     println("Relayer payload: ${wallet.relayerPayload}")
     * }
     *
     * // Create and deploy immediately
     * val deployedWallet = walletOps.createWallet(userName = "Bob", autoSubmit = true)
     * println("Deployed at: ${deployedWallet.transactionHash ?: "unknown"}")
     *
     * // Create, deploy, and fund with native token (testnet)
     * val fundedWallet = walletOps.createWallet(
     *     userName = "Charlie",
     *     autoSubmit = true,
     *     autoFund = true,
     *     nativeTokenContract = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC"
     * )
     * println("Funded wallet at: ${fundedWallet.contractId}")
     * ```
     *
     * @see OZTransactionOperations.fundWallet for manual funding after deployment
     * @see deployPendingCredential for retrying a failed or deferred deployment
     */
    suspend fun createWallet(
        userName: String = "Smart Account User",
        autoSubmit: Boolean = false,
        autoFund: Boolean = false,
        nativeTokenContract: String? = null,
        forceMethod: SubmissionMethod? = null,
        policies: Map<String, SCValXdr>? = null
    ): CreateWalletResult = preserveCallerCancellation {
        createWalletInternal(userName, autoSubmit, autoFund, nativeTokenContract, forceMethod, policies)
    }

    private suspend fun createWalletInternal(
        userName: String,
        autoSubmit: Boolean,
        autoFund: Boolean,
        nativeTokenContract: String?,
        forceMethod: SubmissionMethod?,
        policies: Map<String, SCValXdr>?
    ): CreateWalletResult {
        // STEP 1: Check for WebAuthn provider
        val webauthnProvider = requireWebAuthnProvider("createWallet")

        // STEP 1b: Validate autoFund requirements early (before WebAuthn/network)
        if (autoFund && nativeTokenContract == null) {
            throw ValidationException.InvalidInput(
                "nativeTokenContract is required when autoFund is true"
            )
        }

        // STEP 1c: Resolve and validate constructor policies before the passkey ceremony,
        // so an invalid policy config never orphans a freshly created credential.
        val effectivePolicies = policies ?: kit.config.defaultPolicies
        requireBirthProfilePolicies(effectivePolicies)
        requireDeployerCanSign()
        if (autoSubmit) requireDeploySubmissionRoute(forceMethod)

        // STEP 2: Generate random challenge (32 bytes) and user ID (32 bytes)
        val challengeData = secureRandomBytes(32)
        val userIdData = secureRandomBytes(32)

        // STEP 3: Call WebAuthn registration
        currentCoroutineContext().ensureActive()
        val registrationResult = try {
            webauthnProvider.register(
                challenge = challengeData,
                userId = userIdData,
                userName = userName
            )
        } catch (e: WebAuthnException) {
            throw e
        } catch (e: Exception) {
            throw WebAuthnException.registrationFailed(
                "WebAuthn registration failed: ${e.message}",
                e
            )
        }

        // STEP 4: Normalize and validate the public key from registration.
        // Built-in providers return correct 65-byte uncompressed keys, but custom
        // providers (e.g., YubiKey) might return SPKI-wrapped or COSE-encoded keys.
        val publicKey = SmartAccountUtils.extractPublicKeyFromRegistration(
            publicKey = registrationResult.publicKey,
            attestationObject = registrationResult.attestationObject
        )
        requireCreatableKeyData(registrationResult.credentialId)

        // Save the completed ceremony even when the caller cancelled during the prompt.
        val (contractId, credentialIdBase64url, credential) = withContext(NonCancellable) {
            // STEP 5: Derive contract address
            val contractId = deriveDeploymentAddress(registrationResult.credentialId)

            // STEP 6: Base64URL-encode credential ID
            val credentialIdBase64url = Util.base64urlEncode(registrationResult.credentialId)

            // STEP 7: Save credential as pending and primary (with metadata from registration)
            val credential = try {
                credentialManager.createPendingCredentialInternal(
                    credentialId = credentialIdBase64url,
                    publicKey = publicKey,
                    contractId = contractId,
                    nickname = userName,
                    transports = registrationResult.transports,
                    deviceType = registrationResult.deviceType,
                    backedUp = registrationResult.backedUp,
                    isPrimary = true
                )
            } catch (e: CredentialException) {
                throw e
            } catch (e: StorageException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw StorageException.writeFailed(
                    key = credentialIdBase64url,
                    cause = e
                )
            }
            Triple(contractId, credentialIdBase64url, credential)
        }

        // Emit credential created event
        kit.events.emit(SmartAccountEvent.CredentialCreated(credential = credential))

        // STEP 8: Always build the deploy transaction
        val deployTransaction = buildDeployment(
            credentialIdBase64url, contractId, publicKey, registrationResult.credentialId, effectivePolicies, forceMethod
        )
        val signedTxXdr = deployTransaction.transaction?.toEnvelopeXdrBase64()

        // STEP 9: Optionally submit
        var transactionHash: String? = null
        var fundResult: FundWalletResult? = null
        var sessionSaveError: StorageException? = null

        if (autoSubmit) {
            transactionHash = submitDeployTransaction(deployTransaction, credentialIdBase64url, contractId, forceMethod)
            sessionSaveError = connectAndSaveSession(credentialIdBase64url, contractId)

            if (autoFund) {
                fundResult = fundConfirmedWallet(contractId, nativeTokenContract!!, forceMethod)
            }
        } else {
            deployTransaction.transaction?.let { recordAttempt(credentialIdBase64url, contractId, it.hashHex()) }
        }

        // STEP 10: Return result
        return CreateWalletResult(
            credentialId = credentialIdBase64url,
            contractId = contractId,
            publicKey = publicKey,
            signedTransactionXdr = signedTxXdr,
            relayerPayload = deployTransaction.toRelayerPayload(),
            fundResult = fundResult,
            transactionHash = transactionHash,
            nickname = userName,
            sessionSaveError = sessionSaveError
        )
    }

    // MARK: - Connect Wallet

    /**
     * Options for connecting to a wallet.
     *
     * These options control how wallet connection is performed, allowing for different
     * connection flows based on your application's needs.
     *
     * ## Decision Matrix
     *
     * | Options | Behavior |
     * |---------|----------|
     * | (default) | Session restore, return null if no session |
     * | credentialId and/or contractId | Direct connect, skip session check; WebAuthn unless the record is approved |
     * | fresh = true | Skip session, always WebAuthn |
     * | prompt = true | Session restore, WebAuthn if no session |
     * | fresh = true, prompt = true | fresh takes priority, always WebAuthn |
     *
     * ## Option Patterns
     *
     * **Silent Session Check (default)**
     * ```kotlin
     * // Returns saved session if valid, null if no session
     * val result = connectWallet()
     * if (result == null) {
     *     // Show login UI
     * }
     * ```
     *
     * **Session Check with WebAuthn Fallback**
     * ```kotlin
     * // Uses saved session if valid, prompts WebAuthn if no session
     * connectWallet(ConnectWalletOptions(prompt = true))
     * ```
     *
     * **Direct Connection with Known Credentials**
     * ```kotlin
     * // Connect to specific contract using known credential ID
     * connectWallet(ConnectWalletOptions(
     *     credentialId = "abc123...",
     *     contractId = "CABC..."
     * ))
     * ```
     *
     * **Force Fresh Authentication**
     * ```kotlin
     * // Require WebAuthn authentication even if session exists
     * connectWallet(ConnectWalletOptions(fresh = true))
     * ```
     *
     * **Credential-Only Connection**
     * ```kotlin
     * // Provide credential ID; the contract comes from the stored record or the passkey's derived addresses
     * connectWallet(ConnectWalletOptions(credentialId = "abc123..."))
     * ```
     *
     * @property credentialId Connect directly using this credential ID (Base64URL or standard
     *                        Base64, padded or unpadded).
     *                        When provided alone, the contract is the one the stored record
     *                        names, or the contract at the passkey's derived addresses. Prompts
     *                        for the passkey unless the record is approved or marks an added
     *                        passkey that the wallet's context rule holds.
     *
     * @property contractId Connect directly to this contract address (C-address).
     *                      Must be used with credentialId. Cannot be used alone. Must be a
     *                      derived address of the passkey or the contract its record names.
     *
     * @property fresh Force fresh WebAuthn authentication, skipping session restore.
     *                 Use this to require re-authentication even if a valid session exists,
     *                 also with [credentialId]. Useful for sensitive operations or after
     *                 session timeout warnings.
     *
     * @property prompt When true, triggers WebAuthn authentication if no valid session exists.
     *                  When false (default), returns null if no session is found.
     *                  Has no effect when [fresh] is true (WebAuthn is always triggered).
     *                  Has no effect when [credentialId] is provided (direct connect path).
     */
    data class ConnectWalletOptions(
        val credentialId: String? = null,
        val contractId: String? = null,
        val fresh: Boolean = false,
        val prompt: Boolean = false
    )

    /**
     * Connects to an existing smart account wallet.
     *
     * Returns a [ConnectWalletResult] on successful connection, or null if no valid
     * session exists and neither [ConnectWalletOptions.prompt] nor
     * [ConnectWalletOptions.fresh] is set.
     *
     * The non-null result is one of two sealed arms:
     * - [ConnectWalletResult.Connected]: a single contract was resolved and verified, the
     *   kit's connected state has been set, and a session has been saved unless the passkey's
     *   approved record belongs to another wallet.
     * - [ConnectWalletResult.Ambiguous]: several derived addresses of the passkey hold a
     *   contract. These are unverified candidates. The connected state has NOT been set; the
     *   caller must let the user pick a contract and re-call
     *   `connectWallet(ConnectWalletOptions(credentialId, contractId = chosen))` to finalize.
     *
     * Connection flow:
     * 1. If credentialId/contractId provided: validate both, then connect with that passkey.
     * 2. If fresh = true: skip session, trigger WebAuthn authentication.
     * 3. Otherwise, read the stored session. A valid session reconnects without a prompt when the
     *    passkey's record is approved or marks an added passkey. A session without such a record
     *    stays stored, expired or not, and the restore makes no network read: a connection with
     *    its credential and contract ends, then [SmartAccountEvent.WalletDisconnected] is
     *    emitted. An expired session with such a record and a reconnect refused with
     *    [WalletException.ProvenanceUnverified], [WalletException.OwnershipUnverified],
     *    [WalletException.CodeNotAccepted] or [WalletException.NotFound] end the session: it is
     *    cleared, a connection with its credential and contract ends, then
     *    [SmartAccountEvent.SessionExpired] is emitted for an expired session and
     *    [SmartAccountEvent.WalletDisconnected] when the connection ended. A connection that
     *    replaced the restored one while the restore ran stays, as does a stored session replaced
     *    before the restore reads it a second time; a session saved after that read can be
     *    cleared. Other errors propagate without this cleanup. A failed storage call leaves the
     *    stored session as the adapter left it.
     * 4. If no session was restored and prompt = false: return null.
     * 5. If no session was restored and prompt = true: trigger WebAuthn authentication.
     *
     * Every passkey connect then verifies the wallet:
     * 1. The target is the named contract, the contract the passkey's record names, or the
     *    single contract at the passkey's derived addresses (one per accepted deployer). A named
     *    contract that is neither a derived address nor the record's contract is refused before
     *    any network read, as is a record that names a contract off the derived addresses
     *    without a context rule ID.
     * 2. The target's current code must be in [OZSmartAccountConfig.acceptedWasmHashes].
     * 3. An approved record, or the record of a passkey added on this device, needs its
     *    `birthWasmHash` in [OZSmartAccountConfig.acceptedBirthWasmHashes]. Without one, the
     *    wallet's creation transaction is read (by the record's transaction hash or the indexer's
     *    claim, from the RPC, then from Horizon) and must fit the birth profile, with this passkey
     *    as its single constructor signer.
     * 4. The passkey's context rule (rule 0 for the wallet's creating passkey) must be unexpired
     *    and hold the passkey's signer exactly once.
     * 5. Without an approved record or an added passkey's record, or with fresh = true, a passkey
     *    assertion over a fresh challenge must pass the configured WebAuthn verifier. Every
     *    assertion obtained during the connect is verified.
     * 6. The record is saved as approved. When the connect saves a session, it saves it before it
     *    connects the kit and emits [SmartAccountEvent.WalletConnected]; a cancellation that
     *    arrives after the session write ends the call once the kit is connected and the event
     *    emitted.
     *
     * An explicit or prompted connect that ends with [WalletException.ProvenanceUnverified],
     * [WalletException.OwnershipUnverified] or [WalletException.CodeNotAccepted] ends the
     * connection to that contract; a restore ends it as step 3 describes.
     *
     * ## Connection Options
     *
     * **Silent Session Check (default)**
     * ```kotlin
     * val result = walletOps.connectWallet()
     * when (result) {
     *     null -> println("No active session - show login UI")
     *     is ConnectWalletResult.Connected -> println("Connected: ${result.contractId}")
     *     is ConnectWalletResult.Ambiguous -> { /* unreachable for the silent path */ }
     * }
     * ```
     *
     * **Session Check with WebAuthn Fallback**
     * ```kotlin
     * val result = walletOps.connectWallet(
     *     ConnectWalletOptions(prompt = true)
     * )
     * when (result) {
     *     null -> { /* unreachable when prompt = true */ }
     *     is ConnectWalletResult.Connected -> println("Connected: ${result.contractId}")
     *     is ConnectWalletResult.Ambiguous -> showPicker(result.candidates)
     * }
     * ```
     *
     * **Direct Connection**
     * ```kotlin
     * val result = walletOps.connectWallet(
     *     ConnectWalletOptions(
     *         credentialId = "abc123...",
     *         contractId = "CABC..."
     *     )
     * )
     * // Prompts for the passkey unless its record is approved.
     * ```
     *
     * **Force Fresh Authentication**
     * ```kotlin
     * val result = walletOps.connectWallet(
     *     ConnectWalletOptions(fresh = true)
     * )
     * // Always prompts WebAuthn, ignoring any saved session.
     * ```
     *
     * IMPORTANT: Requires a WebAuthnProvider to be configured in the kit config
     * when WebAuthn authentication is needed.
     *
     * @param options Connection options controlling the flow behavior.
     * @return [ConnectWalletResult] on success, or null if no session and
     *   prompt is false.
     * @throws WebAuthnException if WebAuthn authentication fails or no
     *   provider is configured.
     * @throws WalletException.NotFound if no contract exists at the target or at any derived
     *   address of the passkey.
     * @throws WalletException.ProvenanceUnverified if the wallet's creation cannot be verified.
     * @throws WalletException.OwnershipUnverified if the passkey is not the wallet's creating
     *   passkey or an approved added passkey, its context rule does not hold it, or the WebAuthn
     *   verifier refuses its assertion.
     * @throws WalletException.IndexerBehind if the indexer has not yet indexed the wallet.
     * @throws ValidationException if options are invalid (e.g. contractId
     *   without credentialId, a malformed contractId or credentialId), or the passkey ceremony
     *   returned another credential than the requested one.
     * @throws StorageException.ReadFailed if the session or the credential record cannot be read.
     * @throws StorageException if the session cannot be saved or a restore cannot clear it; the
     *   kit keeps its previous connection and emits no event.
     * @throws com.soneso.stellar.sdk.rpc.exception.SorobanRpcException if a Soroban
     *   RPC call fails for transport / server reasons. RPC errors propagate as their
     *   original type rather than being laundered to NotFound, so callers
     *   can distinguish "contract is not on-chain" from "lookup was
     *   inconclusive."
     * @throws com.soneso.stellar.sdk.smartaccount.core.IndexerException
     *   if the indexer call fails for transport / server reasons.
     * @throws WalletException.CodeNotAccepted if the smart account runs
     *   code that is not in [OZSmartAccountConfig.acceptedWasmHashes], or
     *   no WASM code.
     * @throws TransactionException.SimulationFailed if the context rule read or the assertion
     *   check fails for another reason than a refusal.
     * @throws TransactionException.SubmissionFailed if the contract
     *   instance entry cannot be decoded.
     *
     * @see ConnectWalletOptions for detailed option descriptions and the decision matrix.
     */
    suspend fun connectWallet(
        options: ConnectWalletOptions = ConnectWalletOptions()
    ): ConnectWalletResult? = preserveCallerCancellation {
        connectWalletInternal(options)
    }

    private suspend fun connectWalletInternal(options: ConnectWalletOptions): ConnectWalletResult? {
        val explicitCredentialId = options.credentialId
        val namedContract = options.contractId
        if (explicitCredentialId != null || namedContract != null) {
            if (explicitCredentialId == null) {
                throw ValidationException.invalidInput("contractId", "contractId option requires credentialId to be provided")
            }
            namedContract?.let { requireContractAddress(it, "contractId") }
            return connectPasskey(
                SmartAccountUtils.canonicalCredentialId(explicitCredentialId), namedContract, options.fresh, assertion = null
            )
        }

        if (!options.fresh) {
            restoreSession()?.let { return it }
            if (!options.prompt) return null
        }

        val provider = requireWebAuthnProvider("connectWallet")
        val challenge = secureRandomBytes(ASSERTION_CHALLENGE_SIZE)
        val result = promptPasskey(provider, challenge, allowCredentials = null)
        return connectPasskey(
            Util.base64urlEncode(result.credentialId), namedContract = null, fresh = false, ObtainedAssertion(challenge, result)
        )
    }

    /**
     * Reconnects the stored session without a prompt, or returns null. A session whose credential
     * has neither an approved record nor an addition marker for its contract stays stored; a
     * connection with its credential and contract that has not changed since the restore began
     * ends with [SmartAccountEvent.WalletDisconnected]. An expired session with either, and one
     * whose wallet the connect refuses or does not find, is ended (see [endStaleSession]). Other
     * errors propagate and keep the session.
     */
    private suspend fun restoreSession(): ConnectWalletResult.Connected? {
        val generation = kit.connectionGeneration
        val session = kit.getStorage().getSession() ?: return null
        val credentialId = SmartAccountUtils.canonicalCredentialId(session.credentialId)
        val record = credentialManager.getCredential(credentialId)?.takeIf { it.contractId == session.contractId }
        if (record == null || !(record.isApproved || record.isAdditionMarker)) {
            // Without an approval the connect needs a passkey assertion, which a restore never prompts for. The
            // session stays: it may be the only stored copy of the wallet's address.
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                if (kit.endConnectionIf(generation, session.credentialId, session.contractId)) {
                    kit.events.emit(SmartAccountEvent.WalletDisconnected(contractId = session.contractId))
                }
            }
            return null
        }
        if (session.isExpired) {
            endStaleSession(session, generation, expired = true)
            return null
        }
        val result = try {
            connectPasskey(credentialId, session.contractId, fresh = false, assertion = null, restoring = true)
        } catch (e: WalletException) {
            when (e) {
                is WalletException.NotFound, is WalletException.ProvenanceUnverified,
                is WalletException.OwnershipUnverified, is WalletException.CodeNotAccepted ->
                    endStaleSession(session, generation, expired = false)
                else -> throw e
            }
            return null
        }
        // A named contract never yields the Ambiguous result.
        return (result as ConnectWalletResult.Connected).copy(restoredFromSession = true)
    }

    /**
     * Clears the restored [session] and ends a connection with its credential and contract. Does
     * nothing when the connection state changed since [generation] or the stored session, read a
     * second time, is no longer [session]; a session saved after that second read can be cleared
     * while its connection stays. Emits [SmartAccountEvent.SessionExpired] for an [expired]
     * session, then [SmartAccountEvent.WalletDisconnected] when the connection ended.
     *
     * @throws StorageException when the session cannot be read or cleared; the connection then
     *   stays, no event is emitted, and the stored session is as the adapter left it
     */
    private suspend fun endStaleSession(session: StoredSession, generation: Long, expired: Boolean) {
        currentCoroutineContext().ensureActive()
        // Once started, a cancellation must not separate the clear from the end of the connection.
        withContext(NonCancellable) {
            if (kit.connectionGeneration != generation) return@withContext
            val storage = kit.getStorage()
            val stored = storage.getSession()
            if (kit.connectionGeneration != generation || stored != session) return@withContext
            // No lock spans storage and state: a session saved after the read above is erased, its connection stays.
            storage.clearSession()
            val ended = kit.endConnectionIf(generation, session.credentialId, session.contractId)
            if (expired) {
                kit.events.emit(SmartAccountEvent.SessionExpired(contractId = session.contractId, credentialId = session.credentialId))
            }
            if (ended) kit.events.emit(SmartAccountEvent.WalletDisconnected(contractId = session.contractId))
        }
    }

    /** A passkey assertion with the challenge it signs. */
    internal class ObtainedAssertion(val challenge: ByteArray, val result: WebAuthnAuthenticationResult)

    /**
     * The connecting passkey's key and context rule, and the wallet's birth build.
     *
     * @property approved Whether a stored approval or addition marker lets the connect skip the
     *   assertion
     */
    private class ConnectingPasskey(
        val publicKey: ByteArray,
        val ruleId: UInt,
        val birthWasmHash: String,
        val approved: Boolean
    )

    /**
     * Connects the passkey [credentialId] (canonical) to [namedContract], or to the contract its
     * record names or its derived addresses hold, after verifying the wallet and, when needed, a
     * fresh assertion. A refusal for a contract ends the connection to it, except when [restoring],
     * where the session restore ends it.
     */
    private suspend fun connectPasskey(
        credentialId: String,
        namedContract: String?,
        fresh: Boolean,
        assertion: ObtainedAssertion?,
        restoring: Boolean = false
    ): ConnectWalletResult {
        val credentialIdBytes = Util.base64urlDecode(credentialId)
        val record = credentialManager.getCredential(credentialId)
        val derivedAddresses = credentialManager.derivedAddresses(credentialIdBytes)
        if (namedContract != null && namedContract !in derivedAddresses && namedContract != record?.contractId) {
            dropAndThrow(
                namedContract,
                WalletException.provenanceUnverified(
                    namedContract, WalletProvenanceReason.NOT_DERIVED_ADDRESS,
                    "it is not a derived address of passkey $credentialId. A passkey added to this wallet connects after " +
                        "confirmPasskeySigner(); a wallet of another deployer needs it in acceptedDeployers"
                ),
                restoring
            )
        }
        var discovered: InstanceRead? = null
        val target = namedContract ?: record?.contractId?.takeIf { it.isNotEmpty() } ?: run {
            val holding = discoverTarget(credentialId, derivedAddresses)
            val single = holding.entries.singleOrNull()
                ?: return ConnectWalletResult.Ambiguous(credentialId = credentialId, candidates = holding.keys.toList())
            discovered = single.value
            single.key
        }
        // A record counts only for its own contract; one without a contract stands for its derived addresses.
        val counted = record?.takeIf { it.contractId == target || (it.contractId.isNullOrEmpty() && target in derivedAddresses) }

        val passkey = try {
            if (counted?.kind(derivedAddresses) == RecordKind.NEITHER) throw WalletException.ownershipUnverified(
                target, credentialId,
                "the record names a contract off the passkey's derived addresses without a context rule ID. " +
                    "Confirm the passkey with confirmPasskeySigner(), or add the wallet's deployer to acceptedDeployers"
            )
            val instance = discovered ?: kit.readInstance(target)
            val entry = instance.entry ?: throw if (counted?.deploymentStatus == CredentialDeploymentStatus.FAILED) {
                failedDeploymentNotFound(credentialId)
            } else {
                contractNotFound(target)
            }
            kit.requireAcceptedCode(target, extractExecutable(target, entry))
            val passkey = connectingPasskey(target, credentialId, credentialIdBytes, counted, instance.latestLedger)
            kit.contextRuleManager.requireLiveSigner(target, passkey.ruleId, credentialId, passkey.publicKey, credentialIdBytes)
            if (assertion != null || fresh || !passkey.approved) {
                val obtained = assertion ?: acquireAssertion(credentialId, credentialIdBytes, record?.transports, "connectWallet")
                kit.walletProvenance.verifyAssertion(
                    target, credentialId, passkey.publicKey, credentialIdBytes, obtained.challenge, obtained.result
                )
            }
            passkey
        } catch (e: WalletException) {
            if (e is WalletException.ProvenanceUnverified || e is WalletException.OwnershipUnverified ||
                e is WalletException.CodeNotAccepted
            ) dropAndThrow(target, e, restoring)
            throw e
        }

        currentCoroutineContext().ensureActive()
        if (record != null && record.isApproved && counted == null) {
            // An approved record of another wallet stays; this wallet connects without a session.
            kit.getStorage().clearSession()
            connectAndSaveSession(credentialId, target, saveSession = false)
        } else {
            saveConnectedRecord(credentialId, target, counted, passkey)
            currentCoroutineContext().ensureActive()
            saveSession(credentialId = credentialId, contractId = target)
            // With the session saved, the state and the event follow even when the caller cancels.
            withContext(NonCancellable) { connect(credentialId, target) }
        }
        return ConnectWalletResult.Connected(credentialId = credentialId, contractId = target, restoredFromSession = false)
    }

    /**
     * The derived addresses of the passkey that hold a contract, in the order of
     * [derivedAddresses], with the instance read of each.
     *
     * @throws WalletException.NotFound when none does
     */
    private suspend fun discoverTarget(credentialId: String, derivedAddresses: List<String>): Map<String, InstanceRead> {
        val holding = derivedAddresses.associateWith { kit.readInstance(it) }.filterValues { it.entry != null }
        if (holding.isEmpty()) throw WalletException.notFound(
            "No wallet of passkey $credentialId exists at its derived addresses. A passkey added to a wallet " +
                "connects after confirmPasskeySigner() on this device; connectToContract() connects a wallet by its address."
        )
        return holding
    }

    /**
     * The connecting passkey from an approved record or addition marker, after the local birth
     * build check, or from the verified birth of [target], whose single constructor signer must be
     * this passkey.
     */
    private suspend fun connectingPasskey(
        target: String,
        credentialId: String,
        credentialIdBytes: ByteArray,
        counted: StoredCredential?,
        latestLedger: Long
    ): ConnectingPasskey {
        if (counted != null && (counted.isApproved || counted.isAdditionMarker)) {
            val birthWasmHash = kit.walletProvenance.requireAcceptedBirthBuild(target, counted.birthWasmHash)
            return ConnectingPasskey(counted.publicKey, counted.contextRuleId ?: BIRTH_RULE_ID, birthWasmHash, approved = true)
        }
        val birth = kit.walletProvenance.verifyBirth(target, credentialId, counted?.deploymentTransactionHash, latestLedger)
        if (!birth.signer.credentialIdBytes.contentEquals(credentialIdBytes) ||
            (counted != null && !counted.publicKey.contentEquals(birth.signer.publicKey))
        ) {
            throw WalletException.ownershipUnverified(target, credentialId, "the passkey is not the wallet's creating passkey")
        }
        return ConnectingPasskey(birth.signer.publicKey, BIRTH_RULE_ID, birth.birthWasmHash, approved = false)
    }

    /**
     * Saves the record of a verified connect before the session: the full approved record of the
     * wallet's creating passkey, the approval of an added passkey's marker, and nothing for an
     * approved added passkey.
     */
    private suspend fun saveConnectedRecord(
        credentialId: String,
        target: String,
        counted: StoredCredential?,
        passkey: ConnectingPasskey
    ) {
        when {
            counted?.contextRuleId == null ->
                credentialManager.saveApprovedRecord(credentialId, target, passkey.publicKey, passkey.birthWasmHash, contextRuleId = null)
            counted.isAdditionMarker -> credentialManager.markStatus(credentialId, CredentialDeploymentStatus.DEPLOYED)
        }
    }

    /**
     * Runs a passkey ceremony for [credentialId] over a fresh challenge, for [method].
     *
     * @throws WebAuthnException.NotSupported if no WebAuthn provider is configured
     * @throws ValidationException.InvalidInput if the ceremony returns another credential
     */
    internal suspend fun acquireAssertion(
        credentialId: String,
        credentialIdBytes: ByteArray,
        transports: List<String>?,
        method: String
    ): ObtainedAssertion {
        val provider = requireWebAuthnProvider(method)
        val challenge = secureRandomBytes(ASSERTION_CHALLENGE_SIZE)
        val result = promptPasskey(provider, challenge, listOf(AllowCredential(credentialIdBytes, transports)))
        if (!result.credentialId.contentEquals(credentialIdBytes)) throw ValidationException.invalidInput(
            "credentialId", "The passkey ceremony returned another credential than the requested $credentialId"
        )
        return ObtainedAssertion(challenge, result)
    }

    private fun requireWebAuthnProvider(method: String): WebAuthnProvider = kit.config.webauthnProvider
        ?: throw WebAuthnException.notSupported(
            "No WebAuthnProvider configured. Set webauthnProvider in config before calling $method()."
        )

    /** Ends the connection to [contractId] and throws [error]; inside a session restore ([restoring]) only throws. */
    private suspend fun dropAndThrow(contractId: String, error: WalletException, restoring: Boolean = false): Nothing {
        if (!restoring) {
            currentCoroutineContext().ensureActive()
            kit.dropRefusedWallet(contractId)
        }
        throw error
    }

    // MARK: - Authenticate Passkey

    /**
     * Authenticates with a passkey without connecting to a wallet.
     *
     * Use this for signing operations that do not require a connected wallet state, such as
     * multi-signer flows.
     *
     * This method performs a WebAuthn authentication ceremony and returns
     * the credential ID, signature, and public key without modifying the
     * kit's connection state.
     *
     * Flow:
     * 1. Check for WebAuthn provider
     * 2. Generate random challenge (32 bytes)
     * 3. Call WebAuthn authentication, with the stored transport hints of [credentialIds]
     * 4. Extract signature from authentication result
     * 5. Normalize signature (DER to compact, low-S)
     * 6. Build WebAuthnSignature from normalized signature
     * 7. Look up the stored credential for the public key; empty when none is stored
     * 8. Return result without modifying kit state
     *
     * The result is not a proof for a connect: [connectWallet] verifies its own assertion over a
     * challenge it generates.
     *
     * IMPORTANT: Requires a WebAuthnProvider to be configured in the kit config.
     * Throws WEBAUTHN_NOT_SUPPORTED if no provider is configured.
     *
     * @param challenge Optional challenge bytes to sign. If null, generates random 32 bytes.
     *                  Use this for specific transaction authorization flows.
     * @param credentialIds Optional list of allowed credential IDs, Base64URL or standard Base64,
     *                      padded or unpadded. If provided, only these credentials can be used
     *                      for authentication.
     * @return AuthenticatePasskeyResult with credential ID, signature, and public key
     * @throws WebAuthnException if authentication fails or no provider configured
     * @throws ValidationException.InvalidInput before the prompt if a credential ID is empty or not
     *   valid Base64URL or standard Base64 (wrong padding, nonzero pad bits)
     * @throws ValidationException if signature normalization fails
     * @throws StorageException.ReadFailed if a stored credential cannot be read
     *
     * Example:
     * ```kotlin
     * // Sign a challenge of your own with the user's passkey
     * val authResult = walletOps.authenticatePasskey(challenge = serverChallenge)
     * println("Authenticated with credential: ${authResult.credentialId}")
     *
     * // To connect a wallet, prompt once: connectWallet verifies the wallet and the passkey itself
     * val connected = walletOps.connectWallet(ConnectWalletOptions(prompt = true))
     * ```
     */
    suspend fun authenticatePasskey(
        challenge: ByteArray? = null,
        credentialIds: List<String>? = null
    ): AuthenticatePasskeyResult = preserveCallerCancellation {
        authenticatePasskeyInternal(challenge, credentialIds)
    }

    private suspend fun authenticatePasskeyInternal(
        challenge: ByteArray?,
        credentialIds: List<String>?
    ): AuthenticatePasskeyResult {
        // STEP 1: Check for WebAuthn provider
        val webauthnProvider = requireWebAuthnProvider("authenticatePasskey")

        // STEP 2: Generate or use provided challenge
        val challengeData = challenge ?: secureRandomBytes(ASSERTION_CHALLENGE_SIZE)

        // STEP 3: Call WebAuthn authentication
        // Decode the canonical credential IDs and enrich them with stored transport hints so the
        // OS/browser can route to the correct authenticator without an extra round-trip.
        // A credential without a record (a cross-device credential not yet in local storage)
        // gets null transports, so the browser uses its defaults.
        val allowCredentials = credentialIds?.map { credIdStr ->
            val canonicalId = SmartAccountUtils.canonicalCredentialId(credIdStr)
            AllowCredential(
                id = Util.base64urlDecode(canonicalId),
                transports = credentialManager.getCredential(canonicalId)?.transports
            )
        }
        val authenticationResult = promptPasskey(webauthnProvider, challengeData, allowCredentials)

        // STEP 4: Base64URL-encode credential ID
        val credentialIdBase64url = Util.base64urlEncode(authenticationResult.credentialId)

        // STEPS 5 and 6: Normalize the signature (DER to compact, low-S) and build the WebAuthnSignature
        val webAuthnSignature = authenticationResult.toWebAuthnSignature()

        // STEP 7: Look up the stored credential for the public key; empty when none is stored
        val publicKey = credentialManager.getCredential(credentialId = credentialIdBase64url)?.publicKey ?: ByteArray(0)

        // STEP 8: Return result without modifying kit state
        return AuthenticatePasskeyResult(
            credentialId = credentialIdBase64url,
            signature = webAuthnSignature,
            publicKey = publicKey
        )
    }


    private fun failedDeploymentNotFound(credentialId: String): WalletException.NotFound =
        WalletException.notFound(
            "Smart account deployment previously failed for credential $credentialId. " +
                "Call deployPendingCredential() to retry, or deleteCredential() to start over."
        )

    // MARK: - Headless Connect

    /**
     * Connects the kit to an existing smart account by contract address alone, with no passkey
     * credential and no WebAuthn ceremony.
     *
     * Intended for backends and autonomous signers (e.g. a reference agent holding an Ed25519
     * key) that operate via the multi-signer / external-signer pipeline. The connected state is
     * populated with the real [contractId] and a null credential, marking the connection as
     * headless. After this call, [OZSmartAccountKit.isConnected] is `true`,
     * [OZSmartAccountKit.isHeadless] is `true`, [OZSmartAccountKit.contractId] is [contractId],
     * and [OZSmartAccountKit.credentialId] is null.
     *
     * Behaviour:
     * 1. Validates [contractId] is a contract address (C...), before any network call.
     * 2. Verifies the contract exists on-chain (reuses the shared existence check).
     * 3. Reads the WASM hash the instance runs and refuses an account whose hash is not in
     *    [OZSmartAccountConfig.acceptedWasmHashes].
     * 4. Best-effort clears any previously saved session so a later silent [connectWallet]
     *    restore cannot resurrect a stale passkey session that contradicts this headless
     *    in-memory state. A persistent-storage write failure here is swallowed so it cannot
     *    leave the kit unconnected; a later [connectWallet] could then still restore a stale
     *    session.
     * 5. Sets the connected state with a null credential.
     * 6. Emits [SmartAccountEvent.HeadlessConnected] (never [SmartAccountEvent.WalletConnected],
     *    which carries a credential a headless connection does not have).
     *
     * This path writes no session and performs no WebAuthn or credential-storage work.
     *
     * ## No verification
     *
     * This connection verifies neither the wallet's creation nor that any passkey controls it:
     * do not show such a wallet as a verified deposit address. A passkey that signs through this
     * connection in `selectedSigners` passed no connect check. The connection carries no credential
     * and saves no session, which marks it as unverified. It is the only access to a wallet that
     * [connectWallet] refuses, for example a wallet created outside the birth profile or one whose
     * context rule no longer holds its creating passkey.
     *
     * ## Operating boundary
     *
     * The single-passkey signing paths ([OZTransactionOperations.submit],
     * [OZTransactionOperations.executeAndSubmit], [OZTransactionOperations.transfer],
     * [OZTransactionOperations.contractCall], and any
     * manager operation left at the default empty `selectedSigners`) throw
     * [WalletException.HeadlessConnection] after a headless connect: they need a passkey
     * credential to produce a WebAuthn signature, and a headless connection holds none. Use the
     * multi-signer / external-signer pipeline (calls made with a non-empty `selectedSigners`)
     * instead. [OZTransactionOperations.fundWallet] is the exception: it works headlessly on
     * testnet because it signs with a temporary Friendbot keypair and never routes through the
     * single-passkey submit path. [OZSignerManager.addNewPasskeySigner] (also with
     * `selectedSigners`) and [OZSignerManager.confirmPasskeySigner] throw
     * [WalletException.HeadlessConnection]; [OZSignerManager.addPasskey] adds a passkey whose key
     * is known.
     *
     * @param contractId The smart account contract address (C-address) to attach to.
     * @return The connected contract address (the validated [contractId]).
     * @throws ValidationException.InvalidAddress if [contractId] is not a valid C-address.
     * @throws WalletException.NotFound if no contract instance exists at [contractId].
     * @throws IllegalArgumentException if the wallet lookup response cannot be parsed.
     * @throws com.soneso.stellar.sdk.rpc.exception.SorobanRpcException if the wallet lookup
     *   fails for transport / server reasons.
     * @throws WalletException.CodeNotAccepted if the smart account runs code that is not in
     *   [OZSmartAccountConfig.acceptedWasmHashes], or no WASM code.
     * @throws TransactionException.SubmissionFailed if the contract instance entry cannot be
     *   decoded.
     */
    suspend fun connectToContract(contractId: String): String = preserveCallerCancellation {
        connectToContractInternal(contractId)
    }

    private suspend fun connectToContractInternal(contractId: String): String {
        // Validate the address is a contract address (C...), before any network call.
        requireContractAddress(contractId, "contractId")

        // Verify the contract exists on-chain. Reuses the shared existence check: a missing
        // instance entry becomes WalletException.NotFound; RPC/transport errors propagate as-is.
        val instanceEntry = verifyContractExists(contractId)
        requireAcceptedWalletCode(contractId, instanceEntry)

        // Clear any previously saved session so a later silent connectWallet() restore cannot
        // resurrect a stale passkey session over this headless in-memory state. Best-effort: a
        // persistent-storage write failure must not leave the kit unconnected, so it is swallowed
        // here (a later connectWallet() could then still restore a stale session).
        currentCoroutineContext().ensureActive()
        try {
            kit.getStorage().clearSession()
        } catch (_: Exception) {
            // Non-critical, see above.
        }

        // Set connected state with the real contractId and a null credential, marking the
        // connection headless.
        currentCoroutineContext().ensureActive()
        kit.setConnectedState(
            credentialId = null,
            contractId = contractId
        )

        // Emit the dedicated headless event (carries only the contract id).
        kit.events.emit(
            SmartAccountEvent.HeadlessConnected(contractId = contractId)
        )

        return contractId
    }

    // MARK: - Shared Helpers

    /**
     * Reads the instance entry of the contract [contractId]. The RPC returns archived entries like
     * live ones, so a state-archived contract passes; the next operation against it restores the
     * entry. RPC errors propagate as their original type.
     *
     * @throws WalletException.NotFound if the contract does not exist on-chain
     */
    private suspend fun verifyContractExists(contractId: String): GetLedgerEntriesResponse.LedgerEntryResult =
        kit.readInstance(contractId).entry ?: throw contractNotFound(contractId)

    private fun contractNotFound(contractId: String) = WalletException.notFound("Contract not found at address: $contractId")

    /**
     * Returns the executable of the instance entry, or null when the entry holds no contract
     * instance. A decode failure throws [TransactionException.SubmissionFailed]: it says nothing
     * about the code.
     */
    private fun extractExecutable(
        contractId: String,
        entry: GetLedgerEntriesResponse.LedgerEntryResult
    ): ContractExecutableXdr? {
        val data = try {
            entry.parseXdr()
        } catch (e: Exception) {
            throw TransactionException.submissionFailed(
                "Contract lookup failed for $contractId: failed to decode the instance entry",
                e
            )
        }
        return when (data) {
            is LedgerEntryDataXdr.ContractData -> (data.value.`val` as? SCValXdr.Instance)?.value?.executable
            else -> null
        }
    }

    private suspend fun requireAcceptedWalletCode(
        contractId: String,
        instanceEntry: GetLedgerEntriesResponse.LedgerEntryResult
    ) {
        try {
            kit.requireAcceptedCode(contractId, extractExecutable(contractId, instanceEntry))
        } catch (e: WalletException.CodeNotAccepted) {
            dropAndThrow(contractId, e)
        }
    }

    /**
     * Waits until the freshly deployed smart-account contract instance is visible to the
     * Soroban RPC before funding.
     *
     * Polls the contract-instance ledger entry via [OZSmartAccountKit.readInstance] for
     * [contractId] on the [OZConstants.RPC_VISIBILITY_POLL_INTERVAL_MS] interval, up to an
     * overall [OZConstants.RPC_VISIBILITY_TIMEOUT_SECONDS] budget, and returns once the
     * instance entry is observed. A null result means the contract is not yet visible (the
     * expected pre-propagation state); transient RPC or transport errors are retried until
     * the deadline.
     *
     * The lookup mirrors [verifyContractExists]: it queries the persistent contract-instance
     * ledger key, so it observes the same structural signal the funding simulation depends on.
     *
     * @param contractId The deployed smart-account contract address (C-address) to wait for
     * @return The instance entry that ended the wait
     * @throws TransactionException.Timeout if the contract is not visible within the budget
     */
    private suspend fun waitForContractVisibleToRpc(contractId: String): GetLedgerEntriesResponse.LedgerEntryResult {
        var observed: GetLedgerEntriesResponse.LedgerEntryResult? = null
        pollUntilVisibleToRpc(
            timeoutMessage = deployedContractNotVisibleMessage(contractId)
        ) {
            // A null contract-instance entry is the not-yet-visible signal; map it to "not
            // visible" so the poll keeps waiting. This observes the same structural signal the
            // funding simulation depends on.
            val entry = kit.readInstance(contractId).entry
            observed = entry
            entry != null
        }
        return checkNotNull(observed)
    }

    /**
     * Saves a session to storage for reconnection.
     *
     * @param credentialId The Base64URL-encoded credential ID
     * @param contractId The smart account contract address
     */
    private suspend fun saveSession(credentialId: String, contractId: String) {
        val now = currentTimeMillis()
        val session = StoredSession(
            credentialId = credentialId,
            contractId = contractId,
            connectedAt = now,
            expiresAt = now + kit.config.sessionExpiryMs
        )
        kit.getStorage().saveSession(session = session)
    }

    // MARK: - Deploy Pending Credential

    /**
     * Deploys a wallet from a previously created pending credential.
     *
     * Use this method to retry a failed deployment or to submit a wallet that was
     * created with [createWallet] using `autoSubmit = false`. The credential must
     * exist in local storage with a valid `publicKey`.
     *
     * Only an unapproved record without a context rule ID deploys, and its contractId must be
     * empty or equal the address derived from the credential ID and the configured deployer: the
     * record of an added passkey would create a second wallet. The kit connects only after the
     * network confirms the wallet creation; with autoSubmit = false it does not connect.
     *
     * Flow:
     * 1. Look up credential from storage (throws [CredentialException] if not found or invalid)
     * 2. Check the record and its contractId against the derived address
     * 3. Build the signed envelope or relayer authorization payload
     * 4. If autoSubmit is false: store the hash of a signed envelope, return the envelope or
     *    relayer payload
     * 5. Otherwise submit via relayer or RPC, store the hash, confirm that the network holds
     *    exactly this wallet creation, approve the credential record, set the connected state,
     *    emit [SmartAccountEvent.WalletConnected], save the session, fund the wallet if autoFund
     * 6. Return [DeployPendingResult] with deployment artifacts, hash, and optional funding outcome
     *
     * Funding failures are returned in [DeployPendingResult.fundResult]; the record stays
     * approved and the connection remains available; a non-null [DeployPendingResult.sessionSaveError]
     * means the session was not confirmed as saved. Cancellation propagates.
     *
     * When the session save in step 5 throws [StorageException.WriteFailed], the call goes on and
     * returns the error in [DeployPendingResult.sessionSaveError], unless the call is cancelled; any
     * other error of the save propagates. The wallet is connected and usable in this process, but
     * the session was not confirmed as saved, so the next app start may not restore this wallet by
     * itself.
     *
     * @param credentialId The credential ID (Base64URL or standard Base64, padded or unpadded) to deploy
     * @param autoSubmit Whether to automatically submit the deploy transaction (default: true)
     * @param autoFund Whether to automatically fund the wallet after deployment (default: false)
     * @param nativeTokenContract Contract address for the native token (required if autoFund is true)
     * @param forceMethod Optional override to force relayer or RPC submission (default: auto-detect)
     * @param policies Policies to install on the Default context rule at deploy time, keyed by
     *   policy contract address with the install-param ScVal as the value. Null (default) uses
     *   [OZSmartAccountConfig.defaultPolicies]; a non-null map overrides it and must equal
     *   `defaultPolicies` or one of [OZSmartAccountConfig.acceptedPolicySets]. Maximum 5.
     * @return DeployPendingResult with deployment artifacts, transaction hash, and funding outcome
     * @throws CredentialException if the credential is not found, holds an invalid publicKey, or
     *   is not a record this method deploys
     * @throws ValidationException if autoFund is true but nativeTokenContract is null, the policies
     *   lie outside the accepted policy sets, or the signer key data exceeds
     *   [OZConstants.MAX_EXTERNAL_KEY_SIZE] bytes
     * @throws TransactionException if building, simulating, or submitting the deploy transaction fails
     * @throws CancellationException if the calling coroutine is cancelled, in place of any other exception
     * @throws WalletException.CodeNotAccepted if the deployed account runs code that is not in
     *   [OZSmartAccountConfig.acceptedWasmHashes]; checked when funding waits for the deployed
     *   instance.
     * @throws TransactionException.SubmissionFailed if the confirmed transaction does not hold
     *   exactly the wallet creation this call built, autoSubmit uses a sign-only deployer without a
     *   relayer, or a keyless deployer has no deployerSigner.
     * @throws TransactionException.SigningFailed if the deployerSigner throws or does not return a valid entry.
     *
     * Example (retry a failed deployment with auto-submit):
     * ```kotlin
     * val result = walletOps.deployPendingCredential(
     *     credentialId = "abc123...",
     *     autoSubmit = true
     * )
     * println("Deployed at tx: ${result.transactionHash}")
     * ```
     *
     * Example (build the envelope or relayer payload without submitting):
     * ```kotlin
     * val result = walletOps.deployPendingCredential(
     *     credentialId = "abc123...",
     *     autoSubmit = false
     * )
     * if (result.signedTransactionXdr != null) {
     *     println("Signed XDR: ${result.signedTransactionXdr}")
     * } else {
     *     println("Relayer payload: ${result.relayerPayload}")
     * }
     * // Submit externally or store for later
     * ```
     *
     * @see createWallet for initial wallet creation with deferred deployment
     */
    suspend fun deployPendingCredential(
        credentialId: String,
        autoSubmit: Boolean = true,
        autoFund: Boolean = false,
        nativeTokenContract: String? = null,
        forceMethod: SubmissionMethod? = null,
        policies: Map<String, SCValXdr>? = null
    ): DeployPendingResult = preserveCallerCancellation {
        deployPendingCredentialInternal(credentialId, autoSubmit, autoFund, nativeTokenContract, forceMethod, policies)
    }

    private suspend fun deployPendingCredentialInternal(
        credentialId: String,
        autoSubmit: Boolean,
        autoFund: Boolean,
        nativeTokenContract: String?,
        forceMethod: SubmissionMethod?,
        policies: Map<String, SCValXdr>?
    ): DeployPendingResult {
        // Validate autoFund requirements early (before any network calls)
        if (autoFund && nativeTokenContract == null) {
            throw ValidationException.InvalidInput(
                "nativeTokenContract is required when autoFund is true"
            )
        }

        // Resolve and validate constructor policies early (before any network calls).
        val effectivePolicies = policies ?: kit.config.defaultPolicies
        requireBirthProfilePolicies(effectivePolicies)

        // Look up credential from storage
        currentCoroutineContext().ensureActive()
        val credential = credentialManager.getCredential(credentialId = credentialId)
            ?: throw CredentialException.notFound(credentialId)
        val canonicalId = SmartAccountUtils.canonicalCredentialId(credentialId)
        val credentialIdBytes = Util.base64urlDecode(canonicalId)
        val contractId = deriveDeploymentAddress(credentialIdBytes)

        // The rebuilt creation uses the configured deployer, so a record of another wallet, an
        // added passkey's record or an approved one would create a second wallet.
        val storedContract = credential.contractId
        if (credential.isApproved || credential.contextRuleId != null ||
            !(storedContract.isNullOrEmpty() || storedContract == contractId)
        ) {
            throw CredentialException.invalid(
                "Credential '$credentialId' is not deployable: deployPendingCredential deploys only an unapproved " +
                    "record without context rule ID whose contractId is empty or the derived address $contractId"
            )
        }
        val publicKey = credential.publicKey
        try {
            SmartAccountUtils.requireValidPublicKey(publicKey)
        } catch (e: ValidationException) {
            throw CredentialException.invalid("Credential '$credentialId' holds an invalid publicKey: ${e.message}")
        }
        requireCreatableKeyData(credentialIdBytes)

        requireDeployerCanSign()
        if (autoSubmit) requireDeploySubmissionRoute(forceMethod)

        val deployTransaction = buildDeployment(
            canonicalId, contractId, publicKey, credentialIdBytes, effectivePolicies, forceMethod
        )
        val signedTxXdr = deployTransaction.transaction?.toEnvelopeXdrBase64()

        if (!autoSubmit) {
            deployTransaction.transaction?.let { recordAttempt(canonicalId, contractId, it.hashHex()) }
            return DeployPendingResult(
                contractId = contractId,
                signedTransactionXdr = signedTxXdr,
                relayerPayload = deployTransaction.toRelayerPayload()
            )
        }

        val hash = submitDeployTransaction(deployTransaction, canonicalId, contractId, forceMethod)
        val sessionSaveError = connectAndSaveSession(canonicalId, contractId)

        val fundResult = if (autoFund) {
            fundConfirmedWallet(contractId, nativeTokenContract!!, forceMethod)
        } else null

        return DeployPendingResult(
            contractId = contractId,
            signedTransactionXdr = signedTxXdr,
            relayerPayload = deployTransaction.toRelayerPayload(),
            fundResult = fundResult,
            transactionHash = hash,
            sessionSaveError = sessionSaveError
        )
    }

    // MARK: - Private Helpers

    private suspend fun fundConfirmedWallet(
        contractId: String,
        tokenContract: String,
        forceMethod: SubmissionMethod?
    ): FundWalletResult = try {
        // Confirmation can precede RPC visibility. Funding simulates against the deployed
        // instance, so wait until it reaches RPC state instead of assuming a propagation delay.
        val instanceEntry = waitForContractVisibleToRpc(contractId)
        // A cancelled caller must keep its connection and session even if the code is refused.
        currentCoroutineContext().ensureActive()
        requireAcceptedWalletCode(contractId, instanceEntry)
        kit.transactionOperations.fundWalletWithResult(tokenContract, forceMethod)
    } catch (e: CancellationException) {
        throw e
    } catch (e: WalletException.CodeNotAccepted) {
        throw e
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        FundWalletResult(false, error = (e as? SmartAccountException)
            ?: TransactionException.submissionFailed("Wallet funding failed: ${e.message}", e))
    }

    private suspend fun deriveDeploymentAddress(credentialId: ByteArray): String {
        val deployer = kit.getDeployer()
        return try {
            SmartAccountUtils.deriveContractAddress(
                credentialId = credentialId,
                deployerPublicKey = deployer.getAccountId(),
                networkPassphrase = kit.config.networkPassphrase
            )
        } catch (e: ValidationException) {
            throw e
        } catch (e: TransactionException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw TransactionException.signingFailed(
                "Failed to derive contract address: ${e.message}",
                e
            )
        }
    }

    /**
     * Connects and saves the session. Returns the [StorageException.WriteFailed] the save threw, since
     * the connected wallet stays usable without its session; null when the save returned or
     * [saveSession] is false. A cancellation and any other error of the save propagate.
     */
    private suspend fun connectAndSaveSession(
        credentialId: String,
        contractId: String,
        saveSession: Boolean = true
    ): StorageException? {
        // A cancelled call keeps the previous connection and session.
        currentCoroutineContext().ensureActive()
        connect(credentialId, contractId)
        if (!saveSession) return null
        // Event listeners may cancel the caller without throwing to the emitter.
        currentCoroutineContext().ensureActive()
        return try {
            saveSession(credentialId = credentialId, contractId = contractId)
            null
        } catch (e: StorageException.WriteFailed) {
            // Storage adapters wrap a cancellation of their write into a write failure.
            if (e.cause is CancellationException) throw e
            e
        }
    }

    /** Sets the connected state and emits [SmartAccountEvent.WalletConnected]. */
    private suspend fun connect(credentialId: String, contractId: String) {
        kit.setConnectedState(credentialId = credentialId, contractId = contractId)
        kit.events.emit(SmartAccountEvent.WalletConnected(contractId = contractId, credentialId = credentialId))
    }

    /**
     * Refuses constructor [policies] outside the birth profile, since every device verifies a
     * wallet's creation against `defaultPolicies` and `acceptedPolicySets`.
     */
    private fun requireBirthProfilePolicies(policies: Map<String, SCValXdr>) {
        requireValidPolicies(policies)
        if (!kit.walletProvenance.isAcceptedBirthPolicyMap(OZPolicyManager.policiesToScVal(policies))) {
            throw ValidationException.invalidInput(
                "policies",
                "The constructor policies are neither defaultPolicies nor one of acceptedPolicySets, so the wallet " +
                    "would fail verification. Add them to acceptedPolicySets, or install them after creation."
            )
        }
    }

    /** Refuses a passkey whose signer key data, key and credential ID, exceeds the contract's limit. */
    private fun requireCreatableKeyData(credentialId: ByteArray) {
        val size = SmartAccountConstants.SECP256R1_PUBLIC_KEY_SIZE + credentialId.size
        if (size > OZConstants.MAX_EXTERNAL_KEY_SIZE) throw ValidationException.invalidInput(
            "credentialId",
            "The signer key data of $size bytes exceeds the limit of ${OZConstants.MAX_EXTERNAL_KEY_SIZE} bytes"
        )
    }

    /** Builds the deployment of [contractId]; a build failure is recorded as [recordFailure] does. */
    private suspend fun buildDeployment(
        credentialId: String,
        contractId: String,
        publicKey: ByteArray,
        credentialIdBytes: ByteArray,
        policies: Map<String, SCValXdr>,
        forceMethod: SubmissionMethod?
    ): BuiltDeployment = try {
        buildDeployTransaction(publicKey, credentialIdBytes, policies, forceMethod)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        recordFailure(credentialId, contractId, e.message ?: "Build failed")
        // Decoding the authorization entries of a simulation fails with a non-SDK exception.
        throw (e as? SmartAccountException) ?: TransactionException.submissionFailed(
            "Failed to build deploy transaction: ${e.message}",
            e
        )
    }

    /** Stores the hash of a creation attempt as soon as it is known; a retry overwrites it. */
    private suspend fun recordAttempt(credentialId: String, contractId: String, transactionHash: String) {
        currentCoroutineContext().ensureActive()
        credentialManager.rewriteRecord(credentialId) {
            it.copy(contractId = contractId, deploymentTransactionHash = transactionHash)
        }
    }

    /**
     * Marks the credential PENDING after a sent creation whose outcome is unknown, since the
     * network may still create the wallet. Storage errors are dropped so the deployment error
     * reaches the caller.
     */
    private suspend fun recordPending(credentialId: String) {
        currentCoroutineContext().ensureActive()
        try {
            credentialManager.markStatus(credentialId, CredentialDeploymentStatus.PENDING)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    /**
     * Marks the credential FAILED with [reason] unless a contract exists at [contractId]: that
     * contract may be this wallet from an earlier attempt, so the record then stays for sync or a
     * connect to verify. Storage errors are dropped so the deployment error reaches the caller.
     */
    private suspend fun recordFailure(credentialId: String, contractId: String, reason: String) {
        // Cancellation must not replace the credential's last deployment outcome.
        currentCoroutineContext().ensureActive()
        if (addressHoldsContract(contractId)) return
        try {
            credentialManager.rewriteRecord(credentialId) {
                it.copy(
                    contractId = contractId,
                    deploymentStatus = CredentialDeploymentStatus.FAILED,
                    deploymentError = reason
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    /** Whether a contract exists at [contractId]; an address that cannot be read counts as empty. */
    private suspend fun addressHoldsContract(contractId: String): Boolean = try {
        kit.readInstance(contractId).entry != null
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }
    private class BuiltDeployment(
        val transaction: Transaction?,
        val hostFunction: HostFunctionXdr.CreateContractV2,
        val signedAuthEntry: SorobanAuthorizationEntryXdr? = null
    ) {
        fun toRelayerPayload(): RelayerDeploymentPayload? = signedAuthEntry?.let {
            RelayerDeploymentPayload(hostFunction.toXdrBase64(), listOf(it.toXdrBase64()))
        }
    }

    /**
     * Builds and simulates a deployment. A sign-only deployer signs only its checked authorization;
     * a custom deployer assembles and signs an envelope.
     *
     * This method is side-effect-free — it does not write to storage or mark
     * credentials as failed. Callers are responsible for failure marking.
     *
     * A relayed custom-deployer envelope uses only the resource fee; the relayer
     * wraps it in a fee bump with the outer fee.
     *
     * @param publicKey The uncompressed secp256r1 public key (65 bytes)
     * @param credentialId The WebAuthn credential ID (raw bytes)
     * @param forceMethod Optional override to force relayer or RPC submission. When null, auto-detects based on relayer configuration.
     * @return The signed deployment artifacts and creation arguments ready for confirmation
     * @throws TransactionException if building or simulation fails; cancellation propagates unchanged
     */
    private suspend fun buildDeployTransaction(
        publicKey: ByteArray,
        credentialId: ByteArray,
        policies: Map<String, SCValXdr>,
        forceMethod: SubmissionMethod? = null
    ): BuiltDeployment {
        // Build key_data = publicKey (65 bytes) + credentialId
        val keyData = publicKey + credentialId

        // Build signer = External(webauthnVerifier, keyData)
        val webauthnSigner = try {
            ExternalSigner(
                verifierAddress = kit.config.webauthnVerifierAddress,
                keyData = keyData
            )
        } catch (e: Exception) {
            throw TransactionException.signingFailed(
                "Failed to create WebAuthn signer: ${e.message}",
                e
            )
        }

        // Build constructor arguments:
        // - signers: Vec([External signer])
        val signersScVal = try {
            Scv.toVec(listOf(webauthnSigner.toScVal()))
        } catch (e: Exception) {
            throw TransactionException.signingFailed(
                "Failed to convert signer to ScVal: ${e.message}",
                e
            )
        }

        // Policies installed on the default context rule, keyed by policy contract address
        // and sorted into the host's ScMap key order.
        val policiesScVal = try {
            OZPolicyManager.policiesToScVal(policies)
        } catch (e: Exception) {
            throw TransactionException.signingFailed(
                "Failed to encode constructor policies: ${e.message}",
                e
            )
        }

        val constructorArgs = listOf(signersScVal, policiesScVal)

        val deployer = kit.getDeployer()
        val salt = SmartAccountUtils.getContractSalt(credentialId = credentialId)

        // Build contract ID preimage
        val deployerSCAddress = Address(deployer.getAccountId()).toSCAddress()
        val contractIdPreimage = ContractIDPreimageXdr.FromAddress(
            ContractIDPreimageFromAddressXdr(
                address = deployerSCAddress,
                salt = Uint256Xdr(salt)
            )
        )

        // Build contract executable from WASM hash
        // Note: WASM hash needs to be converted from hex string to ByteArray
        val wasmHashBytes = kit.config.accountWasmHash.chunked(2)
            .map { it.toInt(16).toByte() }
            .toByteArray()
        val contractExecutable = ContractExecutableXdr.WasmHash(HashXdr(wasmHashBytes))

        // Build CreateContractArgsV2Xdr
        val createContractArgs = CreateContractArgsV2Xdr(
            contractIdPreimage = contractIdPreimage,
            executable = contractExecutable,
            constructorArgs = constructorArgs
        )

        // Build host function
        val hostFunction = HostFunctionXdr.CreateContractV2(createContractArgs)

        // Create operation
        val operation = InvokeHostFunctionOperation(
            hostFunction = hostFunction,
            auth = emptyList()
        )
        val signOnly = kit.config.signOnlyDeployer(deployer) != null
        if (!signOnly) operation.sourceAccount = deployer.getAccountId()

        // The sign-only deployment simulates from the null account without fetching a funded account.
        val deployerAccount = if (signOnly) {
            placeholderSourceAccount()
        } else try {
            kit.sorobanServer.getAccount(address = deployer.getAccountId())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw TransactionException.submissionFailed(
                "Failed to fetch deployer account: ${e.message}",
                e
            )
        }

        // Build transaction
        val transaction = try {
            TransactionBuilder(
                sourceAccount = deployerAccount,
                network = Network(networkPassphrase = kit.config.networkPassphrase)
            )
                .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
                .addOperation(operation)
                .addMemo(MemoNone)
                .setTimeout(kit.config.timeoutInSeconds.toLong())
                .build()
        } catch (e: Exception) {
            throw TransactionException.signingFailed(
                "Failed to build transaction: ${e.message}",
                e
            )
        }

        // Simulate transaction
        val simulation = try {
            kit.sorobanServer.simulateTransaction(
                transaction = transaction,
                useUpgradedAuth = kit.config.useUpgradedAuth
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw TransactionException.simulationFailed(
                "Failed to simulate deployment transaction: ${e.message}",
                e
            )
        }

        if (simulation.error != null) {
            throw TransactionException.simulationFailed(
                "Simulation error: ${simulation.error}",
                simulation.events.orEmpty(),
                simulation.reportedContractError()
            )
        }

        if (signOnly) {
            val entries = simulation.results?.singleOrNull()?.parseAuth().orEmpty()
            val latestLedger = simulation.latestLedger
            if (transaction.operations.singleOrNull() !is InvokeHostFunctionOperation ||
                entries.size != 1 || latestLedger == null) {
                throw TransactionException.submissionFailed(
                    "Shared deploy simulation did not return one create-contract authorization entry"
                )
            }
            val root = entries.single().rootInvocation
            val authorized = (root.function as? SorobanAuthorizedFunctionXdr.CreateContractV2HostFn)?.value
            if (authorized == null ||
                !XdrWriter().also { authorized.encode(it) }.toByteArray().contentEquals(
                    XdrWriter().also { createContractArgs.encode(it) }.toByteArray()) ||
                root.subInvocations.isNotEmpty()
            ) {
                throw TransactionException.submissionFailed(
                    "Shared deploy simulation returned authorization for the wrong deployer"
                )
            }
            val nonce = kit.transactionOperations.generateNonce()
            val expiration = latestLedger + Util.LEDGERS_PER_HOUR
            val entry = SorobanAuthorizationEntryXdr(
                credentials = SorobanCredentialsXdr.Address(SorobanAddressCredentialsXdr(
                    address = deployerSCAddress,
                    nonce = Int64Xdr(nonce),
                    signatureExpirationLedger = Uint32Xdr(expiration.toUInt()),
                    signature = Scv.toVoid()
                )),
                rootInvocation = root
            )
            return BuiltDeployment(null, hostFunction, signDeployerEntry(entry, deployer, expiration))
        }

        // Assemble transaction from simulation. assembleTransaction handles:
        // - Updating auth entries from simulation results
        // - Setting soroban data (footprint, resource limits)
        // - Calculating fee as classicFee + minResourceFee
        val assembled = try {
            assembleTransaction(transaction, simulation)
        } catch (e: Exception) {
            throw TransactionException.signingFailed(
                "Failed to assemble transaction: ${e.message}",
                e
            )
        }

        // When using a relayer, the fee must equal exactly the resource fee
        // (relayer wraps it in a fee-bump with the outer fee).
        // assembleTransaction sets fee = classicFee + resourceFee, so reconstruct
        // with fee = resourceFee only for the relayer path.
        val useRelayer = resolveDeploySubmissionMethod(forceMethod) == SubmissionMethod.RELAYER
        val updatedTransaction = if (useRelayer) {
            val minResourceFee = simulation.minResourceFee
                ?: throw TransactionException.submissionFailed(
                    "Failed to get min resource fee from simulation"
                )
            Transaction(
                sourceAccount = assembled.sourceAccount,
                fee = minResourceFee,
                sequenceNumber = assembled.sequenceNumber,
                operations = assembled.operations,
                memo = assembled.memo,
                preconditions = assembled.preconditions,
                sorobanData = assembled.sorobanData,
                network = assembled.network
            )
        } else {
            assembled
        }

        // Sign with deployer
        try {
            updatedTransaction.sign(signer = deployer)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw TransactionException.signingFailed(
                "Failed to sign transaction: ${e.message}",
                e
            )
        }

        return BuiltDeployment(updatedTransaction, hostFunction)
    }

    /**
     * Submits a built deployment via relayer or direct RPC and records each outcome on the
     * credential: the hash as soon as it is known, [recordFailure] for a deployment that did not
     * reach the network or failed on chain, PENDING for an unknown or unconfirmed outcome with a
     * hash, and the approval once the network holds exactly the built wallet creation in a ledger.
     *
     * Respects [forceMethod]: when null, auto-detects (relayer if configured, otherwise RPC).
     *
     * @return The confirmed transaction hash
     * @throws TransactionException if submission or confirmation fails
     */
    private suspend fun submitDeployTransaction(
        deployment: BuiltDeployment,
        credentialId: String,
        contractId: String,
        forceMethod: SubmissionMethod?
    ): String {
        requireDeploySubmissionRoute(forceMethod)
        return when (val outcome = sendDeployment(deployment, credentialId, contractId, forceMethod)) {
            is SubmissionOutcome.NotSent -> {
                recordFailure(credentialId, contractId, outcome.error.message ?: "Deployment not sent")
                throw outcome.error
            }
            is SubmissionOutcome.Uncertain -> {
                // Without a hash nothing finds the attempt again, so it counts as not sent.
                if (outcome.hash == null) recordFailure(credentialId, contractId, outcome.error.message ?: "Deployment not sent")
                else recordPending(credentialId)
                throw outcome.error
            }
            is SubmissionOutcome.Known -> {
                if (!outcome.success) {
                    val reason = "Deployment failed: ${outcome.resultXdr ?: "unknown"} (transaction ${outcome.hash})"
                    recordFailure(credentialId, contractId, reason)
                    throw TransactionException.submissionFailed(reason)
                }
                val birthWasmHash = try {
                    confirmDeployment(outcome, deployment.hostFunction.value)
                } catch (e: TransactionException) {
                    recordPending(credentialId)
                    throw e
                }
                currentCoroutineContext().ensureActive()
                credentialManager.rewriteRecord(credentialId) {
                    it.copy(
                        contractId = contractId,
                        deploymentStatus = CredentialDeploymentStatus.DEPLOYED,
                        deploymentError = null,
                        birthWasmHash = birthWasmHash
                    )
                }
                outcome.hash
            }
        }
    }

    /** Sends [deployment] and polls the RPC for its outcome, storing the hash before polling. */
    private suspend fun sendDeployment(
        deployment: BuiltDeployment,
        credentialId: String,
        contractId: String,
        forceMethod: SubmissionMethod?
    ): SubmissionOutcome {
        val transactionHash: String
        if (resolveDeploySubmissionMethod(forceMethod) == SubmissionMethod.RELAYER) {
            val relayer = kit.relayerClient ?: return SubmissionOutcome.NotSent(
                TransactionException.submissionFailed("Relayer was selected but no relayer is configured")
            )
            val signedAuthEntry = deployment.signedAuthEntry
            val reply = if (signedAuthEntry != null) {
                relayer.sendInternal(deployment.hostFunction, listOf(signedAuthEntry), null)
            } else {
                relayer.sendXdrInternal(deployment.transaction!!.toEnvelopeXdr(), null)
            }
            if (!reply.response.success) return reply.refusalOutcome(
                TransactionException.submissionFailed("Deployment relayer error: ${reply.response.error ?: "Relayer submission failed"}")
            )
            transactionHash = reply.response.hash?.takeIf { it.isNotEmpty() } ?: return SubmissionOutcome.Uncertain(
                null, TransactionException.submissionFailed("No transaction hash returned from relayer")
            )
            recordAttempt(credentialId, contractId, transactionHash)
        } else {
            // No relayer configured (or forced RPC): submit directly to Soroban RPC.
            // The custom deployer account must be funded with XLM to pay fees.
            val transaction = deployment.transaction!!
            transactionHash = transaction.hashHex()
            recordAttempt(credentialId, contractId, transactionHash)
            val sendResult = try {
                kit.sorobanServer.sendTransaction(transaction = transaction)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return SubmissionOutcome.Uncertain(
                    transactionHash, TransactionException.submissionFailed("Failed to send deployment transaction: ${e.message}", e)
                )
            }

            // A PENDING submission was accepted into the network's transaction queue and a
            // DUPLICATE one names a transaction already in that queue, so both poll to the true
            // outcome below. Any other status reports a submission the network did not queue,
            // so polling its hash cannot find a result.
            if (sendResult.status != SendTransactionStatus.PENDING &&
                sendResult.status != SendTransactionStatus.DUPLICATE
            ) {
                return SubmissionOutcome.NotSent(
                    TransactionException.submissionFailed(
                        "Deployment transaction failed with status: ${sendResult.status}" +
                            (sendResult.errorResultXdr?.let { ", error transaction result xdr: $it" } ?: "")
                    )
                )
            }
        }
        return pollDeployment(transactionHash)
    }

    private suspend fun pollDeployment(transactionHash: String): SubmissionOutcome {
        repeat(DEPLOY_POLL_ATTEMPTS) {
            delay(DEPLOY_POLL_INTERVAL_MS)
            val response = try {
                kit.sorobanServer.getTransaction(hash = transactionHash)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A failed poll says nothing about the transaction; the next attempt asks again.
                return@repeat
            }
            if (response.status == GetTransactionStatus.SUCCESS || response.status == GetTransactionStatus.FAILED) {
                return SubmissionOutcome.Known(
                    transactionHash, response.ledger ?: 0, response.status == GetTransactionStatus.SUCCESS,
                    response.envelopeXdr, response.resultXdr
                )
            }
        }
        return SubmissionOutcome.Uncertain(
            transactionHash, TransactionException.timeout("Deployment confirmation timed out (transaction $transactionHash)")
        )
    }

    private suspend fun requireDeploySubmissionRoute(forceMethod: SubmissionMethod?) {
        if (forceMethod != SubmissionMethod.RPC && kit.relayerClient != null) return
        val deployer = kit.getDeployer()
        val signOnly = kit.config.signOnlyDeployer(deployer) ?: return
        throw TransactionException.submissionFailed(
            "Refusing to source a smart-account deployment from ${signOnly.description} " +
                "${deployer.getAccountId()}. It is sign-only: it may sign the deploy authorization entry, " +
                "but must never provide the transaction sequence or fees. Configure a `relayerUrl` and submit " +
                "through the relayer."
        )
    }

    /** Refuses a deployer that can sign neither the deployment envelope nor its authorization entry. */
    private suspend fun requireDeployerCanSign() {
        val deployer = kit.getDeployer()
        if (deployer.canSign() || kit.config.deployerSigner != null) return
        throw TransactionException.submissionFailed(
            "The deployer ${deployer.getAccountId()} holds no secret key, so it cannot sign its deployment " +
                "authorization entry. Set a `deployerSigner` for this account instead of the `deployerKeypair`."
        )
    }

    /** The network, not the SDK, checks the signatures of the entry a deployerSigner returns. */
    private suspend fun signDeployerEntry(
        entry: SorobanAuthorizationEntryXdr,
        deployer: KeyPair,
        expiration: Long
    ): SorobanAuthorizationEntryXdr {
        val deployerSigner = kit.config.deployerSigner
            ?: return Auth.authorizeEntry(entry, deployer, expiration, Network(kit.config.networkPassphrase))
        val signedXdr = try {
            deployerSigner.signAuthEntry(entry.toXdrBase64())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw TransactionException.signingFailed(
                "deployerSigner failed to sign the deployment authorization entry of ${deployerSigner.address}: ${e.message}",
                e
            )
        }
        return try {
            SorobanAuthorizationEntryXdr.fromXdrBase64(signedXdr)
        } catch (e: Exception) {
            throw TransactionException.signingFailed(
                "deployerSigner returned a value that is not a base64 SorobanAuthorizationEntry XDR for the deployer " +
                    deployerSigner.address,
                e
            )
        }
    }

    /**
     * Checks that the successful transaction [outcome] is in a ledger of at least 1, carries its
     * hash (for a fee bump, its own or its inner hash), and holds exactly the [expectedCreation].
     *
     * @return The WASM hash the creation installed, in lowercase hex
     * @throws TransactionException.SubmissionFailed if a check fails
     */
    private suspend fun confirmDeployment(
        outcome: SubmissionOutcome.Known,
        expectedCreation: CreateContractArgsV2Xdr
    ): String {
        val transactionHash = outcome.hash
        fun unconfirmed(reason: String): Nothing =
            throw TransactionException.submissionFailed("$reason (transaction $transactionHash)")

        if (outcome.ledger < 1) unconfirmed("The confirmed deployment names no ledger")
        val envelope = try {
            outcome.envelopeXdr?.let { TransactionEnvelopeXdr.fromXdrBase64(it) }
        } catch (_: Exception) {
            null
        } ?: unconfirmed("The confirmed deployment transaction is unavailable")

        val unexpectedDeploymentReason = "The confirmed transaction does not contain the expected wallet deployment"
        // V0 has no Soroban data and cannot contain a wallet creation.
        if (envelope is TransactionEnvelopeXdr.V0) unconfirmed(unexpectedDeploymentReason)
        // A relayer may report a fee bump by its own or by its inner transaction's hash.
        val identity = transactionIdentity(envelope, Network(kit.config.networkPassphrase))
        if (transactionHash.lowercase() !in identity.hashes) {
            unconfirmed("The confirmed deployment envelope has the wrong transaction hash")
        }
        val operations = identity.operations

        val expectedBytes = XdrWriter().also { expectedCreation.encode(it) }.toByteArray()
        val matchingCreations = operations.count { operation ->
            val invoke = operation.body as? OperationBodyXdr.InvokeHostFunctionOp
            val creation = invoke?.value?.hostFunction as? HostFunctionXdr.CreateContractV2
            creation != null &&
                XdrWriter().also { creation.value.encode(it) }.toByteArray().contentEquals(expectedBytes)
        }
        if (matchingCreations != 1) unconfirmed(unexpectedDeploymentReason)
        return Util.bytesToHex((expectedCreation.executable as ContractExecutableXdr.WasmHash).value.value)
    }

    /**
     * Determines the submission method for deploy transactions.
     *
     * Priority:
     * 1. If [forceMethod] is specified, use it directly
     * 2. If a relayer is configured, use relayer
     * 3. Otherwise, use RPC
     *
     * @param forceMethod Optional override to force a specific submission method
     * @return The submission method to use
     */
    private fun resolveDeploySubmissionMethod(forceMethod: SubmissionMethod?): SubmissionMethod {
        if (forceMethod != null) {
            return forceMethod
        }
        return if (kit.relayerClient != null) {
            SubmissionMethod.RELAYER
        } else {
            SubmissionMethod.RPC
        }
    }
}

/**
 * Builds the timeout detail message for the post-deploy contract-instance visibility poll.
 *
 * Shared by [OZWalletOperations.waitForContractVisibleToRpc] and the poll unit tests so the
 * production wording (which names the contract, explains the visibility failure, and advises
 * retrying) has a single ASCII-only source.
 *
 * @param contractId The deployed contract address (C-address) the poll waited on.
 */
internal fun deployedContractNotVisibleMessage(contractId: String): String =
    "Deployed contract $contractId not visible to the Soroban RPC within " +
        "${OZConstants.RPC_VISIBILITY_TIMEOUT_SECONDS}s after deployment; " +
        "testnet propagation may be delayed. Retry shortly"

/** Size in bytes of the random challenge a passkey assertion signs. */
private const val ASSERTION_CHALLENGE_SIZE = 32

/** The context rule that holds a wallet's creating passkey. */
internal const val BIRTH_RULE_ID = 0u

/** Polls of the RPC for a deployment's outcome, and the wait before each. */
private const val DEPLOY_POLL_ATTEMPTS = 10
private const val DEPLOY_POLL_INTERVAL_MS = 2000L
