//
//  OZWalletOperations.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.smartaccount.oz
import com.soneso.stellar.sdk.SecretSeedRedaction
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
import com.soneso.stellar.sdk.requireContractStrKey
import com.soneso.stellar.sdk.secureRandomBytes
import com.soneso.stellar.sdk.rpc.SorobanServer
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
import com.soneso.stellar.sdk.xdr.FeeBumpTransactionInnerTxXdr
import com.soneso.stellar.sdk.xdr.OperationBodyXdr
import com.soneso.stellar.sdk.xdr.TransactionEnvelopeXdr
import com.soneso.stellar.sdk.xdr.TransactionSignaturePayloadTaggedTransactionXdr
import com.soneso.stellar.sdk.xdr.XdrWriter
import com.soneso.stellar.sdk.xdr.toXdrBase64
import com.soneso.stellar.sdk.xdr.fromXdrBase64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.io.encoding.Base64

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
 */
data class CreateWalletResult(
    val credentialId: String,
    val contractId: String,
    val publicKey: ByteArray,
    val signedTransactionXdr: String? = null,
    val transactionHash: String? = null,
    val nickname: String? = null,
    val relayerPayload: RelayerDeploymentPayload? = null,
    val fundResult: FundWalletResult? = null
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
        return result
    }
}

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
 */
data class DeployPendingResult(
    val contractId: String,
    val signedTransactionXdr: String? = null,
    val transactionHash: String? = null,
    val relayerPayload: RelayerDeploymentPayload? = null,
    val fundResult: FundWalletResult? = null
)

/**
 * Result of a wallet connection operation.
 *
 * `connectWallet` and `connectWithCredentials` return one of two arms:
 *
 * - [Connected]: a single contract was resolved for the credential. The
 *   connection state has been set on the kit and the session has been saved.
 * - [Ambiguous]: the indexer reported multiple contracts for the credential
 *   (the passkey is registered as a signer on more than one contract). The
 *   connection state has NOT been set; the caller must let the user pick a
 *   contract and re-call `connectWallet` (or `connectWithAddress` in the demo)
 *   with the chosen contractId.
 *
 * `Ambiguous` is by-construction unreachable when an explicit `contractId` is
 * supplied (the cascade is bypassed). The session-restore path inside
 * `connectWallet` therefore always sees `Connected`.
 */
sealed class ConnectWalletResult {

    /**
     * The credential ID (Base64URL-encoded, no padding).
     */
    abstract val credentialId: String

    /**
     * A single contract was resolved for the credential.
     *
     * The kit's connection state is set and the session has been saved.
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
     * The indexer returned more than one contract for the credential.
     *
     * The kit's connection state is NOT set. The caller is expected to let
     * the user select a contract from [candidates] and re-connect with the
     * chosen `contractId`.
     *
     * @property credentialId The credential ID (Base64URL-encoded, no padding)
     * @property candidates Contract addresses (C-addresses) returned by the indexer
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
 * Use this result with:
 * - Indexer lookups to discover contracts for the credential
 * - Manual contract connection via connectWallet({ contractId, credentialId })
 * - Multi-signer operations that need pre-authenticated signatures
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
 * - Wallet connection via session restoration or credential lookup
 * - Integration with indexer for credential-to-contract discovery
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
 * if (connected != null) {
 *     println("Connected: ${connected.contractId}")
 * } else {
 *     println("No active session found")
 * }
 *
 * // Connect with WebAuthn prompt fallback if no session
 * val prompted = walletOps.connectWallet(ConnectWalletOptions(prompt = true))
 * println("Connected: ${prompted?.contractId}")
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
     * 5. Save credential as pending in storage
     * 6. Build the signed envelope or relayer authorization payload, regardless of autoSubmit
     * 7. If autoSubmit: submit the transaction, confirm that the network holds exactly this
     *    wallet creation, set the connected state, emit [SmartAccountEvent.WalletConnected],
     *    save the session, fund the wallet if autoFund, attempt to delete the credential
     * 8. Return result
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
     * The connection and session remain available, and the credential is deleted.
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
     *   uses [OZSmartAccountConfig.defaultPolicies]; a non-null map overrides it. Validated before
     *   the passkey ceremony. Maximum 5.
     * @return CreateWalletResult containing credential ID, contract address, a signed transaction XDR
     *   or relayer payload, and optional transaction hash
     * @throws WebAuthnException if WebAuthn registration fails or no provider configured; a provider's own
     *   [WebAuthnException], such as [WebAuthnException.Cancelled] for a dismissed prompt, arrives unchanged
     * @throws CancellationException if the calling coroutine is cancelled, in place of any other exception
     * @throws ValidationException if public key extraction fails or nativeTokenContract is missing when autoFund is true
     * @throws TransactionException if deployment fails
     * @throws CredentialException if credential storage fails
     * @throws StorageException if storage write fails
     * @throws WalletException.CodeNotAccepted if the deployed account runs code that is not in
     *   [OZSmartAccountConfig.acceptedWasmHashes]; checked when funding waits for the deployed
     *   instance.
     * @throws TransactionException.SubmissionFailed if the confirmed transaction does not hold
     *   exactly the wallet creation this call built, autoSubmit uses a sign-only deployer without a
     *   relayer, or a keyless deployer has no deployerSigner.
     * @throws TransactionException.SigningFailed if the deployerSigner fails or its signature fails a check.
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
        val webauthnProvider = kit.config.webauthnProvider
            ?: throw WebAuthnException.notSupported(
                "No WebAuthnProvider configured. Set webauthnProvider in config before calling createWallet()."
            )

        // STEP 1b: Validate autoFund requirements early (before WebAuthn/network)
        if (autoFund && nativeTokenContract == null) {
            throw ValidationException.InvalidInput(
                "nativeTokenContract is required when autoFund is true"
            )
        }

        // STEP 1c: Resolve and validate constructor policies before the passkey ceremony,
        // so an invalid policy config never orphans a freshly created credential.
        val effectivePolicies = policies ?: kit.config.defaultPolicies
        requireValidPolicies(effectivePolicies)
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

        // Save the completed ceremony even when the caller cancelled during the prompt.
        val (contractId, credentialIdBase64url, credential) = withContext(NonCancellable) {
            // STEP 5: Derive contract address
            val contractId = deriveDeploymentAddress(registrationResult.credentialId)

            // STEP 6: Base64URL-encode credential ID
            val credentialIdBase64url = Util.base64urlEncode(registrationResult.credentialId)

            // STEP 7: Save credential as pending (with metadata from registration)
            val credential = try {
                credentialManager.createPendingCredential(
                    credentialId = credentialIdBase64url,
                    publicKey = publicKey,
                    contractId = contractId,
                    nickname = userName,
                    transports = registrationResult.transports,
                    deviceType = registrationResult.deviceType,
                    backedUp = registrationResult.backedUp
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

        // Mark as primary — this is the wallet creation passkey
        try {
            credentialManager.setPrimary(credentialIdBase64url)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Non-critical — isPrimary is metadata only
        }

        // Emit credential created event
        kit.events.emit(SmartAccountEvent.CredentialCreated(credential = credential))

        // STEP 8: Always build the deploy transaction (side-effect-free)
        val deployTransaction = try {
            buildDeployTransaction(
                publicKey = publicKey,
                credentialId = registrationResult.credentialId,
                policies = effectivePolicies,
                forceMethod = forceMethod
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            recordDeploymentOutcome(
                credentialId = credentialIdBase64url,
                error = e.message ?: "Build failed"
            )
            throw (e as? SmartAccountException) ?: TransactionException.submissionFailed(
                "Failed to build deploy transaction: ${e.message}",
                e
            )
        }
        val signedTxXdr = deployTransaction.transaction?.toEnvelopeXdrBase64()

        // STEP 9: Optionally submit
        var transactionHash: String? = null
        var fundResult: FundWalletResult? = null

        if (autoSubmit) {
            transactionHash = submitDeployTransaction(
                deployment = deployTransaction,
                credentialIdBase64url = credentialIdBase64url,
                forceMethod = forceMethod
            )
            connectAndSaveSession(credentialIdBase64url, contractId)

            if (autoFund) {
                fundResult = fundConfirmedWallet(contractId, nativeTokenContract!!, forceMethod)
            }

            // Delete credential on successful deployment
            // Cancellation keeps the transitional credential available for recovery.
            currentCoroutineContext().ensureActive()
            try {
                credentialManager.deleteCredential(credentialId = credentialIdBase64url)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Non-critical - credential is transitional
            }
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
            nickname = userName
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
     * | credentialId and/or contractId | Direct connect, skip session check |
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
     * // Provide credential ID, look up contract from storage/indexer
     * connectWallet(ConnectWalletOptions(credentialId = "abc123..."))
     * ```
     *
     * @property credentialId Connect directly using this credential ID (Base64URL-encoded).
     *                        When provided alone, contract address is looked up from storage,
     *                        indexer, or derived from deployer. Skips WebAuthn authentication.
     *
     * @property contractId Connect directly to this contract address (C-address).
     *                      Must be used with credentialId. Cannot be used alone.
     *                      Useful when you already know both the credential and contract.
     *
     * @property fresh Force fresh WebAuthn authentication, skipping session restore.
     *                 Use this to require re-authentication even if a valid session exists.
     *                 Useful for sensitive operations or after session timeout warnings.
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
     * - [ConnectWalletResult.Connected]: a single contract was resolved, the
     *   kit's connected state has been set, and a session has been saved.
     * - [ConnectWalletResult.Ambiguous]: the indexer reported multiple
     *   contracts where the passkey is registered as a signer. The connected
     *   state has NOT been set; the caller must let the user pick a contract
     *   and re-call `connectWallet(ConnectWalletOptions(credentialId,
     *   contractId = chosen))` to finalize.
     *
     * Connection flow:
     * 1. If credentialId/contractId provided: direct connect via [connectWithCredentials].
     * 2. If fresh = true: skip session, trigger WebAuthn authentication.
     * 3. Otherwise, check storage for a valid (non-expired) session. If a
     *    valid session is found, verify the contract on-chain and reconnect.
     *    If verification returns NotFound (contract is not on-chain) or CodeNotAccepted
     *    (its code is not in [OZSmartAccountConfig.acceptedWasmHashes]), clear the stale
     *    session and continue. Other exceptions during session verification propagate (the
     *    saved session is preserved so the user can retry once their network is healthy).
     * 4. If no valid session and prompt = false: return null.
     * 5. If no valid session and prompt = true: trigger WebAuthn authentication.
     * 6. Resolve the contract via the cascade: storage → derivation → indexer.
     *    A stored credential with FAILED deployment status connects like a PENDING one when its
     *    contract is on chain; otherwise the call throws [WalletException.NotFound] with a recovery hint.
     *    Derivation under the configured deployer is checked on-chain; if
     *    the address has no contract, falls through to the indexer. Indexer
     *    returns 0 / 1 / N>1 contracts mapping to NotFound / Connected /
     *    Ambiguous respectively.
     * 7. On Connected: save session, set kit connected state, return.
     *    On Ambiguous: return early without saving a session.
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
     * // Explicit contractId bypasses the cascade. The non-null result is
     * // always Connected; Ambiguous is by-construction unreachable.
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
     * when WebAuthn authentication is needed (prompt = true or fresh = true).
     *
     * @param options Connection options controlling the flow behavior.
     * @return [ConnectWalletResult] on success, or null if no session and
     *   prompt is false.
     * @throws WebAuthnException if WebAuthn authentication fails or no
     *   provider is configured.
     * @throws WalletException.NotFound if no contract can be resolved for
     *   the credential (e.g. a FAILED storage entry whose contract is not on chain, no on-chain
     *   contract at the derived address, or the indexer reports zero contracts).
     * @throws ValidationException if options are invalid (e.g. contractId
     *   without credentialId), or if the configured deployer's public key
     *   is malformed.
     * @throws TransactionException if XDR encoding of the contract-id
     *   preimage fails (an internal SDK bug).
     * @throws com.soneso.stellar.sdk.rpc.exception.SorobanRpcException if a Soroban
     *   RPC call (e.g. the on-chain `verifyContractExists` check) fails
     *   for transport / server reasons. RPC errors propagate as their
     *   original type rather than being laundered to NotFound, so callers
     *   can distinguish "contract is not on-chain" from "lookup was
     *   inconclusive."
     * @throws IllegalArgumentException if the wallet lookup response cannot be parsed.
     *   The lookup has failed and a session restore preserves the stored session.
     * @throws com.soneso.stellar.sdk.smartaccount.core.IndexerException
     *   if the indexer call fails for transport / server reasons.
     * @throws WalletException.CodeNotAccepted if the smart account runs
     *   code that is not in [OZSmartAccountConfig.acceptedWasmHashes], or
     *   no WASM code.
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
        // STEP 1: If credentialId or contractId provided, connect directly
        if (options.credentialId != null || options.contractId != null) {
            return connectWithCredentials(
                credentialId = options.credentialId,
                contractId = options.contractId
            )
        }

        // STEP 2: If fresh = false, check for valid session
        if (!options.fresh) {
            val session = try {
                kit.getStorage().getSession()
            } catch (_: Exception) {
                null
            }

            if (session != null && !session.isExpired) {
                // Valid session exists - verify contract still exists on-chain
                try {
                    val result = connectWithCredentials(
                        credentialId = session.credentialId,
                        contractId = session.contractId
                    )
                    // The session-restore path supplies an explicit contractId,
                    // which bypasses the cascade in connectWithCredentials. The
                    // result is therefore always Connected; Ambiguous is by
                    // construction unreachable here.
                    return when (result) {
                        is ConnectWalletResult.Connected -> result.copy(restoredFromSession = true)
                        is ConnectWalletResult.Ambiguous -> error(
                            "Unreachable: connectWithCredentials with explicit contractId never returns Ambiguous"
                        )
                    }
                } catch (e: WalletException) {
                    if (e !is WalletException.NotFound && e !is WalletException.CodeNotAccepted) {
                        throw e
                    }
                    // The stored contract is not on-chain (it was never
                    // deployed, or the saved contractId is malformed). Clear
                    // the stale session and fall through. Archived contracts
                    // do not trigger this branch -- the RPC's
                    // getLedgerEntries returns archived entries as real
                    // entries, so verifyContractExists passes for them.
                    //
                    // A wallet whose code is not accepted is treated like a
                    // missing one. The session is cleared and the caller sees
                    // the error on the next explicit connect.
                    //
                    // Other exceptions (network/RPC errors) propagate to the
                    // caller; the saved session is preserved so the user can
                    // retry once their network is healthy.
                    currentCoroutineContext().ensureActive()
                    try {
                        kit.removeSessionIfFor(session.contractId, checkActive = true)
                    } catch (_: Exception) {
                        // Non-critical
                    }
                    // Fall through to prompt or return null
                }
            }

            // If expired session, delete silently
            if (session != null && session.isExpired) {
                // Emit session expired event
                kit.events.emit(
                    SmartAccountEvent.SessionExpired(
                        contractId = session.contractId,
                        credentialId = session.credentialId
                    )
                )

                currentCoroutineContext().ensureActive()
                try {
                    kit.getStorage().clearSession()
                } catch (_: Exception) {
                    // Non-critical - continue
                }
            }

            // No valid session found - check if we should prompt for WebAuthn
            if (!options.prompt) {
                return null
            }
        }

        // STEP 3: No valid session with prompt = true, or fresh = true - require WebAuthn authentication
        val webauthnProvider = kit.config.webauthnProvider
            ?: throw WebAuthnException.notSupported(
                "No WebAuthnProvider configured. Set webauthnProvider in config before calling connectWallet()."
            )

        // Generate random challenge (32 bytes)
        val challengeData = secureRandomBytes(32)

        // STEP 4: Call WebAuthn authentication (no credential filter - allow all)
        // A cancelled lookup must not open a passkey prompt.
        currentCoroutineContext().ensureActive()
        val authenticationResult = try {
            webauthnProvider.authenticate(
                challenge = challengeData
            )
        } catch (e: WebAuthnException) {
            throw e
        } catch (e: Exception) {
            throw WebAuthnException.authenticationFailed(
                "WebAuthn authentication failed: ${e.message}",
                e
            )
        }

        // STEP 5: Base64URL-encode credential ID
        val credentialIdBase64url = Util.base64urlEncode(authenticationResult.credentialId)

        // STEP 6: Look up contract ID via cascade: storage -> derivation -> indexer.
        //
        // Storage hit means deployment is PENDING or FAILED (successful deploys
        // delete the credential). Both are trusted here and checked on chain by the
        // end-of-cascade verify. A FAILED entry without a contract ID, or whose contract
        // is not on chain, throws with a recovery hint.
        //
        // Derivation finds "the contract this passkey deployed under our
        // configured deployer." Exceptions from deriveContractAddress
        // (ValidationException.InvalidAddress for a malformed deployer
        // config, TransactionException.SigningFailed for an internal
        // encoding bug) propagate as their original types so the developer
        // sees the actual cause rather than a misleading "not found."
        //
        // If derivation succeeds and the address has no on-chain contract,
        // the WalletException.NotFound thrown by verifyContractExists is
        // caught and we fall through to the indexer. Other RPC / network
        // errors during verification propagate as their original types so
        // the caller knows the lookup was inconclusive.
        //
        // Indexer fallback: returns contracts where the passkey is registered
        // as a signer, sourced from on-chain signer_registered events
        // (emitted both at deploy time and on add_signer). It is reached
        // when derivation produces no on-chain contract -- typically because
        // the passkey was added as a signer to an existing wallet, or the
        // wallet was originally deployed under a different deployer than the
        // one configured here. N=0 means not found; N=1 is verified on-chain
        // for symmetry with the derivation arm; N>1 returns
        // ConnectWalletResult.Ambiguous so the caller can let the user pick.
        var contractId: String? = null

        // 6a. Storage
        val storedCredential = try {
            credentialManager.getCredential(credentialId = credentialIdBase64url)
        } catch (_: Exception) {
            null
        }
        val storedDeploymentFailed = storedCredential?.deploymentStatus == CredentialDeploymentStatus.FAILED
        if (storedCredential != null) {
            // A failed deployment needs its recorded address; it cannot fall through to discovery.
            if (storedDeploymentFailed && storedCredential.contractId.isNullOrEmpty()) {
                throw failedDeploymentNotFound(credentialIdBase64url)
            }
            contractId = storedCredential.contractId
        }

        // 6b. Derivation: derive the deterministic address and check it on-chain.
        if (contractId == null) {
            val deployer = kit.getDeployer()
            val derivedContractId = SmartAccountUtils.deriveContractAddress(
                credentialId = authenticationResult.credentialId,
                deployerPublicKey = deployer.getAccountId(),
                networkPassphrase = kit.config.networkPassphrase
            )

            try {
                verifyContractExists(derivedContractId)
                contractId = derivedContractId
            } catch (_: WalletException.NotFound) {
                // Address is well-formed but no contract is deployed there.
                // Typically this means the passkey was added as a signer to
                // an existing wallet (rather than deploying its own under our
                // configured deployer). Fall through to the indexer for
                // discovery.
            }
            // Any other exception from verifyContractExists (network/RPC) propagates.
        }

        // 6c. Indexer fallback: discover contracts where the passkey is registered.
        if (contractId == null) {
            val indexer = kit.indexerClient
                ?: throw WalletException.notFound(
                    "Could not resolve contract for credential $credentialIdBase64url. " +
                    "No contract was found at the derived address and no indexer is configured."
                )

            val candidates = indexer.lookupByCredentialId(credentialIdBase64url).contracts
            when (candidates.size) {
                0 -> throw WalletException.notFound(
                    "No contract found for credential $credentialIdBase64url."
                )
                1 -> {
                    val candidate = candidates.first().contractId
                    verifyContractExists(candidate)
                    contractId = candidate
                }
                else -> {
                    // Multiple contracts list this passkey as a signer. We do
                    // not pick one for the user -- return Ambiguous and let
                    // the caller render a picker. Connection state is NOT set.
                    return ConnectWalletResult.Ambiguous(
                        credentialId = credentialIdBase64url,
                        candidates = candidates.map { it.contractId }
                    )
                }
            }
        }

        // The cascade above either set contractId to a non-null value or
        // exited via throw / early return; the compiler smart-casts contractId
        // to String here.
        val finalContractId: String = contractId

        // End-of-cascade on-chain verify. For the Stage B derivation arm and
        // the Stage C N=1 arm this is a redundant repeat of the per-stage
        // verify. For the Stage A storage-hit arm (PENDING credential, or FAILED with a
        // stored contract ID) it is the only verification, and catches the "credential is in storage
        // but the deploy never landed on-chain" case (otherwise the user
        // would silently connect to a non-existent contract and the next
        // operation would fail confusingly). Mirrors connectWithCredentials.
        // The address alone does not identify the code. An upgrade or a
        // deployment by another party can put other code at it.
        val instanceEntry = try {
            verifyContractExists(finalContractId)
        } catch (e: WalletException.NotFound) {
            // Only not-found carries the deployment recovery hint; lookup errors propagate.
            throw if (storedDeploymentFailed) failedDeploymentNotFound(credentialIdBase64url) else e
        }
        requireAcceptedWalletCode(finalContractId, instanceEntry)

        // Delete transitional credential from storage after on-chain
        // verification. No-ops cleanly when storage didn't have an entry
        // (Stage B / Stage C paths).
        try {
            credentialManager.deleteCredential(credentialId = credentialIdBase64url)
        } catch (_: Exception) {
            // Non-critical - credential is transitional
        }

        connectAndSaveSession(credentialId = credentialIdBase64url, contractId = finalContractId)

        return ConnectWalletResult.Connected(
            credentialId = credentialIdBase64url,
            contractId = finalContractId,
            restoredFromSession = false
        )
    }

    // MARK: - Authenticate Passkey

    /**
     * Authenticates with a passkey without connecting to a wallet.
     *
     * Use this when you need to authenticate the user before deciding
     * which contract to connect to, or for signing operations that
     * don't require a connected wallet state.
     *
     * This method performs a WebAuthn authentication ceremony and returns
     * the credential ID, signature, and public key without modifying the
     * kit's connection state.
     *
     * Typical usage patterns:
     * 1. Authenticate first, then discover contracts via indexer
     * 2. Authenticate for multi-signer operations
     * 3. Pre-authenticate before contract selection
     *
     * Flow:
     * 1. Check for WebAuthn provider
     * 2. Generate random challenge (32 bytes)
     * 3. Call WebAuthn authentication (no credential filter - allow all)
     * 4. Extract signature from authentication result
     * 5. Normalize signature (DER to compact, low-S)
     * 6. Build WebAuthnSignature from normalized signature
     * 7. Look up stored credential for public key (best effort)
     * 8. Return result without modifying kit state
     *
     * IMPORTANT: Requires a WebAuthnProvider to be configured in the kit config.
     * Throws WEBAUTHN_NOT_SUPPORTED if no provider is configured.
     *
     * @param challenge Optional challenge bytes to sign. If null, generates random 32 bytes.
     *                  Use this for specific transaction authorization flows.
     * @param credentialIds Optional list of allowed credential IDs (Base64URL-encoded).
     *                      If provided, only these credentials can be used for authentication.
     * @return AuthenticatePasskeyResult with credential ID, signature, and public key
     * @throws WebAuthnException if authentication fails or no provider configured
     * @throws ValidationException if signature normalization fails
     *
     * Example:
     * ```kotlin
     * // Step 1: Authenticate to get credential ID
     * val authResult = walletOps.authenticatePasskey()
     * println("Authenticated with credential: ${authResult.credentialId}")
     *
     * // Step 2: Discover contracts via indexer
     * val response = kit.indexerClient?.lookupByCredentialId(authResult.credentialId)
     *
     * // Step 3: Connect to the first contract found
     * val firstContract = response?.contracts?.firstOrNull()
     * if (firstContract != null) {
     *     val connected = walletOps.connectWallet(
     *         ConnectWalletOptions(
     *             credentialId = authResult.credentialId,
     *             contractId = firstContract.contractId
     *         )
     *     )
     * }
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
        val webauthnProvider = kit.config.webauthnProvider
            ?: throw WebAuthnException.notSupported(
                "No WebAuthnProvider configured. Set webauthnProvider in config before calling authenticatePasskey()."
            )

        // STEP 2: Generate or use provided challenge
        val challengeData = challenge ?: secureRandomBytes(32)

        // STEP 3: Call WebAuthn authentication
        // Decode base64url credential IDs and enrich with stored transport hints so the
        // OS/browser can route to the correct authenticator without an extra round-trip.
        // `stored` may be null for cross-device credentials not yet in local storage — in
        // that case null transports is the correct fallback (browser uses its defaults).
        val allowCredentials = credentialIds?.map { credIdStr ->
            val idBytes = Util.base64urlDecode(credIdStr)
            val stored = try { kit.getStorage().get(credIdStr) } catch (_: Exception) { null }
            AllowCredential(id = idBytes, transports = stored?.transports)
        }

        // A cancelled lookup must not open a passkey prompt.
        currentCoroutineContext().ensureActive()
        val authenticationResult = try {
            webauthnProvider.authenticate(
                challenge = challengeData,
                allowCredentials = allowCredentials
            )
        } catch (e: WebAuthnException) {
            throw e
        } catch (e: Exception) {
            throw WebAuthnException.authenticationFailed(
                "WebAuthn authentication failed: ${e.message}",
                e
            )
        }

        // STEP 4: Base64URL-encode credential ID
        val credentialIdBase64url = Util.base64urlEncode(authenticationResult.credentialId)

        // STEP 5: Normalize signature (DER to compact, low-S)
        val normalizedSignature = try {
            SmartAccountUtils.normalizeSignature(authenticationResult.signature)
        } catch (e: ValidationException) {
            throw e
        } catch (e: Exception) {
            throw ValidationException.invalidInput(
                "signature",
                "Failed to normalize WebAuthn signature: ${e.message}"
            )
        }

        // STEP 6: Build WebAuthnSignature
        val webAuthnSignature = try {
            WebAuthnSignature(
                authenticatorData = authenticationResult.authenticatorData,
                clientData = authenticationResult.clientDataJSON,
                signature = normalizedSignature
            )
        } catch (e: ValidationException) {
            throw e
        } catch (e: Exception) {
            throw ValidationException.invalidInput(
                "signature",
                "Failed to build WebAuthn signature: ${e.message}"
            )
        }

        // STEP 7: Look up stored credential for public key (best effort)
        // If not found, we'll return an empty byte array - the caller can look it up
        // from the indexer or on-chain contract state if needed
        var publicKey = ByteArray(0)
        try {
            val storedCredential = credentialManager.getCredential(credentialId = credentialIdBase64url)
            if (storedCredential != null) {
                publicKey = storedCredential.publicKey
            }
        } catch (_: Exception) {
            // Storage lookup failed - continue with empty public key
            // Caller can retrieve it from other sources if needed
        }

        // STEP 8: Return result without modifying kit state
        return AuthenticatePasskeyResult(
            credentialId = credentialIdBase64url,
            signature = webAuthnSignature,
            publicKey = publicKey
        )
    }


    /**
     * Connects to a wallet using an explicit credential ID and / or contract ID.
     *
     * Helper used by [connectWallet] when [ConnectWalletOptions.credentialId]
     * or [ConnectWalletOptions.contractId] is provided, and by the
     * session-restore path inside [connectWallet] STEP 2. Skips WebAuthn
     * authentication and session restore (those are the caller's
     * responsibility).
     *
     * Behavior depends on which arguments are non-null:
     * - **Both provided** (`credentialId` and `contractId`): the cascade is
     *   bypassed entirely. The supplied `contractId` is used directly. The
     *   on-chain verification at the end of the function catches the case
     *   where the explicit contract address does not exist on-chain. The
     *   result is always [ConnectWalletResult.Connected];
     *   [ConnectWalletResult.Ambiguous] is by construction unreachable.
     * - **`credentialId` only** (no `contractId`): runs the
     *   storage → derivation → indexer cascade.
     *   - Stage A (storage): a PENDING credential, or a FAILED one with a stored contract ID,
     *     is trusted here and checked on chain at the end. A FAILED credential without a contract
     *     ID, or whose contract is not on chain, throws with a recovery hint pointing at
     *     [deployPendingCredential] or [OZCredentialManager.deleteCredential].
     *   - Stage B (derivation): derives the deterministic address under the
     *     configured deployer and verifies it on-chain. NotFound from
     *     verification falls through to the indexer; other RPC errors
     *     propagate.
     *   - Stage C (indexer): looks up contracts where the passkey is
     *     registered. Returns [ConnectWalletResult.Connected] for N=1 (with
     *     on-chain verify) and [ConnectWalletResult.Ambiguous] for N>1.
     *
     * After a successful resolution, the function:
     * 1. Verifies the contract on-chain (catches the explicit-contractId case
     *    where the caller passed an address that does not exist on-chain).
     * 2. Deletes any transitional credential from storage (PENDING and FAILED entries
     *    are removed once the contract is confirmed live).
     * 3. Sets the kit's connected state and saves a session.
     *
     * @param credentialId The credential ID (Base64URL-encoded), optional.
     * @param contractId The contract ID (C-address), optional. Must be
     *   accompanied by `credentialId` if provided.
     * @return [ConnectWalletResult.Connected] when a single contract is
     *   resolved, or [ConnectWalletResult.Ambiguous] when the indexer
     *   reports multiple contracts (cascade path only).
     * @throws ValidationException if `contractId` is provided without
     *   `credentialId`, or if the configured deployer's public key is
     *   malformed (the latter is from `deriveContractAddress`).
     * @throws WalletException.NotFound if the contract can't be resolved
     *   (FAILED storage entry whose contract is not on chain, no on-chain contract at the
     *   derived address, indexer returns zero results, or the explicit `contractId` is not on-chain).
     * @throws TransactionException if XDR encoding of the contract-id
     *   preimage fails (an internal SDK bug).
     * @throws com.soneso.stellar.sdk.rpc.exception.SorobanRpcException if a Soroban
     *   RPC call (e.g. the on-chain `verifyContractExists` check) fails
     *   for transport / server reasons. RPC errors propagate as their
     *   original type rather than being laundered to NotFound, so callers
     *   can distinguish "contract is not on-chain" from "lookup was
     *   inconclusive."
     * @throws IllegalArgumentException if the wallet lookup response cannot be parsed.
     * @throws com.soneso.stellar.sdk.smartaccount.core.IndexerException
     *   if the indexer call fails for transport / server reasons.
     * @throws WalletException.CodeNotAccepted if the smart account runs
     *   code that is not in [OZSmartAccountConfig.acceptedWasmHashes], or
     *   no WASM code.
     * @throws TransactionException.SubmissionFailed if the contract
     *   instance entry cannot be decoded.
     */
    private suspend fun connectWithCredentials(
        credentialId: String?,
        contractId: String?
    ): ConnectWalletResult {
        // Validate: contractId requires credentialId
        if (contractId != null && credentialId == null) {
            throw ValidationException.invalidInput(
                "contractId",
                "contractId option requires credentialId to be provided"
            )
        }

        // contractId is reassigned during the cascade so it needs a local var;
        // credentialId is read-only and used as the function parameter directly.
        var finalContractId = contractId
        var storedDeploymentFailed = false

        // When credentialId is provided without contractId, run the cascade:
        // storage -> derivation -> indexer. When contractId is provided, the
        // cascade is bypassed entirely (caller-supplied contractId wins) and
        // Ambiguous is by-construction unreachable.
        if (credentialId != null && finalContractId == null) {

            // Stage A: Storage. A storage hit means deployment is PENDING or
            // FAILED (successful deploy deletes the credential). Both are trusted here
            // and checked on chain by the end-of-cascade verify. A FAILED entry without
            // a contract ID, or whose contract is not on chain, throws with a recovery hint.
            val storedCredential = try {
                credentialManager.getCredential(credentialId = credentialId)
            } catch (_: Exception) {
                null
            }
            storedDeploymentFailed = storedCredential?.deploymentStatus == CredentialDeploymentStatus.FAILED
            if (storedCredential != null) {
                // A failed deployment needs its recorded address; it cannot fall through to discovery.
                if (storedDeploymentFailed && storedCredential.contractId.isNullOrEmpty()) {
                    throw failedDeploymentNotFound(credentialId)
                }
                finalContractId = storedCredential.contractId
            }

            // Stage B: Derivation. Derive the deterministic address and check
            // it on-chain. Exceptions from deriveContractAddress
            // (ValidationException.InvalidAddress for a malformed deployer
            // config, TransactionException.SigningFailed for an internal
            // encoding bug) propagate as their original types.
            //
            // NotFound from verifyContractExists falls through to the indexer
            // (the passkey was added as a signer to an existing wallet rather
            // than deploying its own under our configured deployer). Other
            // RPC errors during verification propagate as their original types
            // so the caller knows the lookup was inconclusive.
            if (finalContractId == null) {
                val deployer = kit.getDeployer()

                // Decode Base64URL credential ID to raw bytes
                val credentialIdBytes = try {
                    Util.base64urlDecode(credentialId)
                } catch (_: IllegalArgumentException) {
                    throw ValidationException.invalidInput(
                        "credentialId",
                        "Invalid Base64URL-encoded credential ID"
                    )
                }

                val derivedContractId = SmartAccountUtils.deriveContractAddress(
                    credentialId = credentialIdBytes,
                    deployerPublicKey = deployer.getAccountId(),
                    networkPassphrase = kit.config.networkPassphrase
                )

                try {
                    verifyContractExists(derivedContractId)
                    finalContractId = derivedContractId
                } catch (_: WalletException.NotFound) {
                    // Address is well-formed but no contract is deployed there.
                    // Typically the passkey was added as a signer to an
                    // existing wallet rather than deploying its own under our
                    // configured deployer. Fall through to the indexer.
                }
                // Any other exception from verifyContractExists propagates.
            }

            // Stage C: Indexer fallback.
            if (finalContractId == null) {
                val indexer = kit.indexerClient
                    ?: throw WalletException.notFound(
                        "Could not resolve contract for credential $credentialId. " +
                        "No contract was found at the derived address and no indexer is configured."
                    )

                val candidates = indexer.lookupByCredentialId(credentialId).contracts
                when (candidates.size) {
                    0 -> throw WalletException.notFound(
                        "No contract found for credential $credentialId."
                    )
                    1 -> {
                        val candidate = candidates.first().contractId
                        verifyContractExists(candidate)
                        finalContractId = candidate
                    }
                    else -> {
                        // Multiple contracts list this passkey as a signer.
                        // Return Ambiguous; do NOT set connected state, do
                        // NOT delete the transitional credential.
                        return ConnectWalletResult.Ambiguous(
                            credentialId = credentialId,
                            candidates = candidates.map { it.contractId }
                        )
                    }
                }
            }
        }

        // At this point, we must have both credentialId and contractId
        if (credentialId == null || finalContractId == null) {
            throw WalletException.notFound(
                "Could not determine credential ID or contract ID"
            )
        }

        // Verify contract exists on-chain by checking for its instance ledger entry.
        // For the storage-hit and explicit-contractId paths this is the only
        // verification; for the derivation and indexer-N=1 paths it is a no-op
        // repeat (already verified during the cascade) but kept for symmetry
        // and to catch the explicit-contractId case where the caller passes a
        // contract address that does not exist on-chain.
        val instanceEntry = try {
            verifyContractExists(finalContractId)
        } catch (e: WalletException.NotFound) {
            // Only not-found carries the deployment recovery hint; lookup errors propagate.
            throw if (storedDeploymentFailed) failedDeploymentNotFound(credentialId) else e
        }
        requireAcceptedWalletCode(finalContractId, instanceEntry)

        // Delete transitional credential from storage after on-chain verification
        try {
            credentialManager.deleteCredential(credentialId = credentialId)
        } catch (_: Exception) {
            // Non-critical - credential is transitional
        }

        connectAndSaveSession(credentialId = credentialId, contractId = finalContractId)

        return ConnectWalletResult.Connected(
            credentialId = credentialId,
            contractId = finalContractId,
            restoredFromSession = false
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
     * single-passkey submit path.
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
     * Verifies a smart account contract exists on-chain by checking its instance ledger entry.
     *
     * Distinguishes three outcomes so callers can react correctly:
     * - **Entry returned (live or archived)**: The Soroban RPC's `getLedgerEntries`
     *   returns archived entries as real entries (with a TTL marker indicating
     *   archived state); a state-archived contract therefore passes this check.
     *   The next operation against the contract auto-restores the entry on
     *   Protocol 23+.
     * - **Malformed address** ([IllegalArgumentException] from [requireContractStrKey])
     *   or **no entry on-chain** (`getContractData` returns `null` because
     *   the RPC reports the key as `NotFound`): throws [WalletException.NotFound].
     *   Both mean "no contract exists at this address" -- a malformed
     *   address by definition cannot have one.
     * - **Lookup failed** (network failure, [com.soneso.stellar.sdk.rpc.exception.SorobanRpcException],
     *   or [IllegalArgumentException] for a response [SorobanServer.getContractData] cannot parse):
     *   the original exception propagates as its original type. The caller
     *   knows the lookup was inconclusive rather than authoritatively "not found."
     *
     * @param contractId The contract address to verify
     * @return The instance entry
     * @throws WalletException.NotFound if the contract does not exist on-chain
     */
    private suspend fun verifyContractExists(contractId: String): GetLedgerEntriesResponse.LedgerEntryResult {
        try {
            SecretSeedRedaction.seedKind(contractId)?.let { kind ->
                throw IllegalArgumentException("The contract data owner must be a contract (C...) address, got $kind instead of an address")
            }
            requireContractStrKey(contractId, "The contract data owner")
        } catch (e: IllegalArgumentException) {
            // Malformed C-address. By definition no contract exists at it.
            throw WalletException.notFound(
                "Invalid contract address: ${e.message}"
            )
        }

        val instanceEntry = getContractInstanceEntry(contractId)
        if (instanceEntry == null) {
            throw WalletException.notFound(
                "Contract not found at address: $contractId"
            )
        }

        return instanceEntry
    }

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
            currentCoroutineContext().ensureActive()
            kit.dropRefusedWallet(contractId)
            throw e
        }
    }

    /**
     * Reads the persistent contract-instance ledger entry for [contractId] from the Soroban RPC.
     *
     * The single point that issues the contract-instance `getContractData` lookup shared by
     * [verifyContractExists] (existence check) and [waitForContractVisibleToRpc] (post-deploy
     * visibility poll), so both observe the exact same structural signal: a non-null result means
     * the instance entry is present (live or archived); null means the RPC reports the key as
     * NotFound.
     *
     * @param contractId The smart-account contract address (C-address) to look up.
     * @return The contract-instance ledger entry, or null when no entry exists on-chain.
     */
    private suspend fun getContractInstanceEntry(contractId: String) =
        kit.sorobanServer.getContractData(
            contractId = contractId,
            key = Scv.toLedgerKeyContractInstance(),
            durability = SorobanServer.Durability.PERSISTENT
        )

    /**
     * Waits until the freshly deployed smart-account contract instance is visible to the
     * Soroban RPC before funding.
     *
     * Polls the contract-instance ledger entry via [SorobanServer.getContractData] for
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
            val entry = getContractInstanceEntry(contractId)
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
     * exist in local storage with a valid `publicKey` and `contractId`.
     *
     * The stored contractId must equal the address derived from the credential ID and the
     * configured deployer. The kit connects only after the network confirms the wallet creation;
     * with autoSubmit = false it does not connect.
     *
     * Flow:
     * 1. Look up credential from storage (throws [CredentialException] if not found or invalid)
     * 2. Check the stored contractId against the derived address
     * 3. Build the signed envelope or relayer authorization payload
     * 4. If autoSubmit is false: return the envelope or relayer payload
     * 5. Otherwise submit via relayer or RPC, confirm that the network holds exactly this
     *    wallet creation, set the connected state, emit [SmartAccountEvent.WalletConnected],
     *    save the session, fund the wallet if autoFund, attempt to delete the credential
     * 6. Return [DeployPendingResult] with deployment artifacts, hash, and optional funding outcome
     *
     * Funding failures are returned in [DeployPendingResult.fundResult]; the credential is
     * deleted and the connection and session remain available. Cancellation propagates.
     *
     * @param credentialId The credential ID (Base64URL-encoded, no padding) to deploy
     * @param autoSubmit Whether to automatically submit the deploy transaction (default: true)
     * @param autoFund Whether to automatically fund the wallet after deployment (default: false)
     * @param nativeTokenContract Contract address for the native token (required if autoFund is true)
     * @param forceMethod Optional override to force relayer or RPC submission (default: auto-detect)
     * @param policies Policies to install on the Default context rule at deploy time, keyed by
     *   policy contract address with the install-param ScVal as the value. Null (default) uses
     *   [OZSmartAccountConfig.defaultPolicies]; a non-null map overrides it. Maximum 5.
     * @return DeployPendingResult with deployment artifacts, transaction hash, and funding outcome
     * @throws CredentialException if the credential is not found or missing required fields
     * @throws ValidationException if autoFund is true but nativeTokenContract is null
     * @throws TransactionException if building, simulating, or submitting the deploy transaction fails
     * @throws CancellationException if the calling coroutine is cancelled, in place of any other exception
     * @throws WalletException.CodeNotAccepted if the deployed account runs code that is not in
     *   [OZSmartAccountConfig.acceptedWasmHashes]; checked when funding waits for the deployed
     *   instance.
     * @throws TransactionException.SubmissionFailed if the confirmed transaction does not hold
     *   exactly the wallet creation this call built, autoSubmit uses a sign-only deployer without a
     *   relayer, or a keyless deployer has no deployerSigner.
     * @throws TransactionException.SigningFailed if the deployerSigner fails or its signature fails a check.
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
        requireValidPolicies(effectivePolicies)

        // Look up credential from storage
        currentCoroutineContext().ensureActive()
        val credential = credentialManager.getCredential(credentialId = credentialId)
            ?: throw CredentialException.notFound(credentialId)

        // Validate credential has required fields
        val publicKey = credential.publicKey
        if (publicKey.isEmpty()) {
            throw CredentialException.invalid(
                "Credential '$credentialId' is missing publicKey"
            )
        }

        val contractId = credential.contractId
        if (contractId.isNullOrEmpty()) {
            throw CredentialException.invalid(
                "Credential '$credentialId' is missing contractId"
            )
        }

        // Decode credentialId bytes from base64url
        val credentialIdBytes = try {
            Util.base64urlDecode(credentialId)
        } catch (_: IllegalArgumentException) {
            throw CredentialException.invalid(
                "Invalid Base64URL-encoded credential ID: $credentialId"
            )
        }

        val derivedContractId = deriveDeploymentAddress(credentialIdBytes)
        // The rebuilt creation uses the configured deployer;
        // a stored address from another deployer names another contract.
        if (contractId != derivedContractId) {
            throw CredentialException.invalid(
                "Stored credential '$credentialId' contractId (${SecretSeedRedaction.keyPositionText(contractId)}) does not match deterministically " +
                    "derived contractId ($derivedContractId); refusing to deploy against a divergent address."
            )
        }

        requireDeployerCanSign()
        if (autoSubmit) requireDeploySubmissionRoute(forceMethod)

        // Build the deploy transaction (side-effect-free)
        val deployTransaction = try {
            buildDeployTransaction(
                publicKey = publicKey,
                credentialId = credentialIdBytes,
                policies = effectivePolicies,
                forceMethod = forceMethod
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            recordDeploymentOutcome(
                credentialId = credentialId,
                error = e.message ?: "Build failed"
            )
            throw (e as? SmartAccountException) ?: TransactionException.submissionFailed(
                "Failed to build deploy transaction: ${e.message}",
                e
            )
        }
        val signedTxXdr = deployTransaction.transaction?.toEnvelopeXdrBase64()

        if (!autoSubmit) {
            return DeployPendingResult(
                contractId = contractId,
                signedTransactionXdr = signedTxXdr,
                relayerPayload = deployTransaction.toRelayerPayload()
            )
        }

        // Submit the transaction
        val hash = submitDeployTransaction(
            deployment = deployTransaction,
            credentialIdBase64url = credentialId,
            forceMethod = forceMethod
        )
        connectAndSaveSession(credentialId, contractId)

        val fundResult = if (autoFund) {
            fundConfirmedWallet(contractId, nativeTokenContract!!, forceMethod)
        } else null

        // Delete credential on successful deployment
        // Cancellation keeps the transitional credential available for recovery.
        currentCoroutineContext().ensureActive()
        try {
            credentialManager.deleteCredential(credentialId = credentialId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Non-critical - credential is transitional
        }

        return DeployPendingResult(
            contractId = contractId,
            signedTransactionXdr = signedTxXdr,
            relayerPayload = deployTransaction.toRelayerPayload(),
            fundResult = fundResult,
            transactionHash = hash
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

    private suspend fun connectAndSaveSession(credentialId: String, contractId: String) {
        // A cancelled call keeps the previous connection and session.
        currentCoroutineContext().ensureActive()
        kit.setConnectedState(credentialId = credentialId, contractId = contractId)
        kit.events.emit(
            SmartAccountEvent.WalletConnected(contractId = contractId, credentialId = credentialId)
        )
        // Event listeners may cancel the caller without throwing to the emitter.
        currentCoroutineContext().ensureActive()
        saveSession(credentialId = credentialId, contractId = contractId)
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
        // - policies: Map([])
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
     * Submits a built deployment via relayer or direct RPC.
     *
     * Respects [forceMethod]: when null, auto-detects (relayer if configured, otherwise RPC).
     * Records failures while the caller is active. A known hash with an uncertain outcome
     * keeps the credential pending; a rejected or on-chain failed deployment marks it failed.
     * Polls for on-chain confirmation and returns the transaction hash.
     * Returns only after the confirmed transaction holds exactly the built wallet creation.
     *
     * @param deployment The envelope or relayer payload and wallet creation arguments
     * @param credentialIdBase64url The Base64URL-encoded credential ID (for failure marking)
     * @param forceMethod Optional override to force relayer or RPC submission
     * @return The confirmed transaction hash
     * @throws TransactionException if submission or confirmation fails
     */
    private suspend fun submitDeployTransaction(
        deployment: BuiltDeployment,
        credentialIdBase64url: String,
        forceMethod: SubmissionMethod? = null
    ): String {
        requireDeploySubmissionRoute(forceMethod)
        val useRelayer = resolveDeploySubmissionMethod(forceMethod) == SubmissionMethod.RELAYER

        val expectedCreation = deployment.hostFunction.value

        // Submit transaction via relayer or directly to Soroban RPC
        val transactionHash: String

        if (useRelayer) {
            val relayer = kit.relayerClient
                ?: throw TransactionException.submissionFailed(
                    "Relayer was selected but no relayer is configured"
                )
            val signedAuthEntry = deployment.signedAuthEntry
            val relayerResponse = if (signedAuthEntry != null) {
                relayer.send(deployment.hostFunction, listOf(signedAuthEntry))
            } else {
                relayer.sendXdr(deployment.transaction!!.toEnvelopeXdr())
            }

            if (!relayerResponse.success) {
                val errorMsg = relayerResponse.error ?: "Relayer submission failed"
                recordDeploymentOutcome(
                    credentialId = credentialIdBase64url,
                    error = "Relayer error: $errorMsg"
                )
                throw TransactionException.submissionFailed(
                    "Deployment relayer error: $errorMsg"
                )
            }

            transactionHash = relayerResponse.hash?.takeIf { it.isNotEmpty() }
                ?: failDeployment(credentialIdBase64url, "No transaction hash returned from relayer")
        } else {
            // No relayer configured (or forced RPC): submit directly to Soroban RPC.
            // The custom deployer account must be funded with XLM to pay fees.
            val sendResult = try {
                kit.sorobanServer.sendTransaction(transaction = deployment.transaction!!)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                recordDeploymentOutcome(
                    credentialId = credentialIdBase64url,
                    error = "Failed to send transaction: ${e.message}"
                )
                throw TransactionException.submissionFailed(
                    "Failed to send deployment transaction: ${e.message}",
                    e
                )
            }

            // A PENDING submission was accepted into the network's transaction queue and a
            // DUPLICATE one names a transaction already in that queue, so both poll to the true
            // outcome below. Any other status reports a submission the network did not queue,
            // so polling its hash cannot find a result.
            if (sendResult.status != SendTransactionStatus.PENDING &&
                sendResult.status != SendTransactionStatus.DUPLICATE
            ) {
                val reason = "Deployment transaction failed with status: ${sendResult.status}" +
                    (sendResult.errorResultXdr?.let { ", error transaction result xdr: $it" } ?: "")
                failDeployment(credentialIdBase64url, reason)
            }

            transactionHash = sendResult.hash?.takeIf { it.isNotEmpty() }
                ?: failDeployment(credentialIdBase64url, "No transaction hash returned from submission")
        }

        // Poll for confirmation
        var confirmed = false
        for (attempt in 1..10) {
            delay(2000) // Wait 2 seconds between polls

            val txStatus = try {
                kit.sorobanServer.getTransaction(hash = transactionHash)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Network error, retry
                if (attempt < 10) {
                    continue
                }
                recordDeploymentOutcome(
                    credentialId = credentialIdBase64url,
                    error = "Deployment confirmation timed out (transaction $transactionHash)",
                    transactionHash = transactionHash,
                    status = CredentialDeploymentStatus.PENDING
                )
                throw TransactionException.timeout(
                    "Deployment confirmation timed out (transaction $transactionHash)"
                )
            }

            when (txStatus.status) {
                GetTransactionStatus.SUCCESS -> {
                    confirmDeployment(
                        txStatus.envelopeXdr, transactionHash, expectedCreation, credentialIdBase64url
                    )
                    confirmed = true
                }
                GetTransactionStatus.FAILED -> {
                    recordDeploymentOutcome(
                        credentialId = credentialIdBase64url,
                        error = "${txStatus.resultXdr ?: "Deployment failed on-chain"} (transaction $transactionHash)",
                        transactionHash = transactionHash,
                        status = CredentialDeploymentStatus.FAILED
                    )
                    throw TransactionException.submissionFailed(
                        "Deployment failed: ${txStatus.resultXdr ?: "unknown"} (transaction $transactionHash)"
                    )
                }
                else -> {
                    // NOT_FOUND or unknown - continue polling
                    continue
                }
            }

            if (confirmed) break
        }

        if (!confirmed) {
            recordDeploymentOutcome(
                credentialId = credentialIdBase64url,
                error = "Deployment confirmation timed out (transaction $transactionHash)",
                transactionHash = transactionHash,
                status = CredentialDeploymentStatus.PENDING
            )
            throw TransactionException.timeout(
                "Deployment confirmation timed out (transaction $transactionHash)"
            )
        }

        return transactionHash
    }

    private suspend fun recordDeploymentOutcome(
        credentialId: String,
        error: String,
        transactionHash: String? = null,
        status: CredentialDeploymentStatus = CredentialDeploymentStatus.FAILED
    ) {
        // Cancellation must not replace the credential's last deployment outcome.
        currentCoroutineContext().ensureActive()
        try {
            credentialManager.updateCredential(credentialId, StoredCredentialUpdate(
                deploymentStatus = status, deploymentError = error,
                deploymentTransactionHash = transactionHash
            ))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {}
    }

    private suspend fun requireDeploySubmissionRoute(forceMethod: SubmissionMethod?) {
        if (forceMethod != SubmissionMethod.RPC && kit.relayerClient != null) return
        val deployer = kit.getDeployer()
        val signOnly = kit.config.signOnlyDeployer(deployer) ?: return
        throw TransactionException.submissionFailed(
            "Refusing to source a smart-account deployment from ${signOnly.description} " +
                "${deployer.getAccountId()}. It is sign-only: it may sign the deploy authorization entry, " +
                "but must never provide the transaction sequence or fees. Configure a `relayerUrl`, " +
                "or set a dedicated `deployerKeypair` you control."
        )
    }

    /** Refuses a deployer that can sign neither the deployment envelope nor its authorization entry. */
    private suspend fun requireDeployerCanSign() {
        val deployer = kit.getDeployer()
        if (deployer.canSign() || kit.config.deployerSigner != null) return
        throw TransactionException.submissionFailed(
            "The deployer ${deployer.getAccountId()} holds no secret key, so it cannot sign the wallet " +
                "creation. Set `deployerSigner` to sign its authorization entry, or set a `deployerKeypair` " +
                "with its secret key."
        )
    }

    /** Signs the deployer's [entry] through the deployerSigner when set, otherwise with [deployer]. */
    private suspend fun signDeployerEntry(
        entry: SorobanAuthorizationEntryXdr,
        deployer: KeyPair,
        expiration: Long
    ): SorobanAuthorizationEntryXdr {
        val network = Network(kit.config.networkPassphrase)
        val deployerSigner = kit.config.deployerSigner
            ?: return Auth.authorizeEntry(entry, deployer, expiration, network)
        val signer = Auth.Signer { preimage ->
            val preimageBytes = XdrWriter().also { preimage.encode(it) }.toByteArray()
            val result = try {
                deployerSigner.signAuthEntry(
                    Base64.encode(preimageBytes),
                    SignAuthEntryOptions(kit.config.networkPassphrase, deployer.getAccountId())
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw TransactionException.signingFailed(
                    "deployerSigner failed to sign the deployment: ${e.message}", e
                )
            }
            Auth.Signature(deployer.getAccountId(), verifiedDeployerSignature(preimageBytes, result, deployer))
        }
        return Auth.authorizeEntry(entry, signer, expiration, network)
    }

    /**
     * Checks the signature of [result] against [deployer] (64 bytes, no other signer, verifies), because
     * a build-only payload gets no further simulation; throws [TransactionException.SigningFailed].
     */
    private suspend fun verifiedDeployerSignature(
        preimageBytes: ByteArray,
        result: SignAuthEntryResult,
        deployer: KeyPair
    ): ByteArray {
        val signature = try {
            Base64.decode(result.signedAuthEntry)
        } catch (e: IllegalArgumentException) {
            throw TransactionException.signingFailed("deployerSigner returned a signature that is not valid base64", e)
        }
        if (signature.size != 64) throw TransactionException.signingFailed(
            "deployerSigner returned a ${signature.size}-byte signature; an Ed25519 signature has 64 bytes"
        )
        val signerAddress = result.signerAddress
        if (signerAddress != null && signerAddress != deployer.getAccountId()) throw TransactionException.signingFailed(
            "deployerSigner signed for ${SecretSeedRedaction.keyPositionText(signerAddress)}, not for the deployer " +
                deployer.getAccountId()
        )
        if (!deployer.verify(Util.hash(preimageBytes), signature)) throw TransactionException.signingFailed(
            "The deployerSigner signature does not verify against the deployer ${deployer.getAccountId()}"
        )
        return signature
    }

    private suspend fun failDeployment(credentialId: String, reason: String, transactionHash: String? = null): Nothing {
        if (transactionHash == null) recordDeploymentOutcome(credentialId, reason)
        else recordDeploymentOutcome(credentialId, reason, transactionHash, CredentialDeploymentStatus.PENDING)
        throw TransactionException.submissionFailed(reason)
    }

    private suspend fun confirmDeployment(
        envelopeXdr: String?,
        transactionHash: String,
        expectedCreation: CreateContractArgsV2Xdr,
        credentialId: String
    ) {
        val envelope = try {
            envelopeXdr?.let { TransactionEnvelopeXdr.fromXdrBase64(it) }
        } catch (_: Exception) {
            null
        }
        if (envelope == null) {
            failDeployment(
                credentialId,
                "The confirmed deployment transaction is unavailable (transaction $transactionHash)", transactionHash
            )
        }

        val unexpectedDeploymentReason =
            "The confirmed transaction does not contain the expected wallet deployment (transaction $transactionHash)"
        val (tagged, operations) = when (envelope) {
            // V0 has no Soroban data and cannot contain a wallet creation.
            is TransactionEnvelopeXdr.V0 -> failDeployment(
                credentialId,
                unexpectedDeploymentReason, transactionHash
            )
            is TransactionEnvelopeXdr.V1 ->
                TransactionSignaturePayloadTaggedTransactionXdr.Tx(envelope.value.tx) to envelope.value.tx.operations
            is TransactionEnvelopeXdr.FeeBump -> {
                val innerOperations = when (val inner = envelope.value.tx.innerTx) {
                    is FeeBumpTransactionInnerTxXdr.V1 -> inner.value.tx.operations
                }
                TransactionSignaturePayloadTaggedTransactionXdr.FeeBump(envelope.value.tx) to innerOperations
            }
        }

        // The decoded XDR encodes to the bytes the network hashed; a parsed Transaction re-encodes its own objects.
        val hash = Util.hash(
            AbstractTransaction.getTransactionSignatureBase(tagged, Network(kit.config.networkPassphrase))
        )
        if (Util.bytesToHex(hash).lowercase() != transactionHash.lowercase()) {
            failDeployment(
                credentialId,
                "The confirmed deployment envelope has the wrong transaction hash (transaction $transactionHash)", transactionHash
            )
        }

        val expectedBytes = XdrWriter().also { expectedCreation.encode(it) }.toByteArray()
        val matchingCreations = operations.count { operation ->
            val invoke = operation.body as? OperationBodyXdr.InvokeHostFunctionOp
            val creation = invoke?.value?.hostFunction as? HostFunctionXdr.CreateContractV2
            creation != null &&
                XdrWriter().also { creation.value.encode(it) }.toByteArray().contentEquals(expectedBytes)
        }
        if (matchingCreations != 1) {
            failDeployment(
                credentialId,
                unexpectedDeploymentReason, transactionHash
            )
        }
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
