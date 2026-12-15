//
//  OZSignerManager.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.smartaccount.oz
import com.soneso.stellar.sdk.smartaccount.core.*

import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.crypto.getEd25519Crypto
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.xdr.HostFunctionXdr
import com.soneso.stellar.sdk.xdr.InvokeContractArgsXdr
import com.soneso.stellar.sdk.xdr.SCSymbolXdr
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Result of the [OZSignerManager.addNewPasskeySigner] operation.
 *
 * Contains the WebAuthn credential information from the registration ceremony
 * and the on-chain transaction result from adding the passkey signer to the
 * smart account contract.
 *
 * @property credentialId Base64URL-encoded credential ID (no padding)
 * @property publicKey 65-byte uncompressed secp256r1 public key (0x04 prefix + X + Y)
 * @property transactionResult Result from the on-chain signer addition transaction
 */
data class AddPasskeySignerResult(
    val credentialId: String,
    val publicKey: ByteArray,
    val transactionResult: TransactionResult
) {
    /**
     * Custom equals implementation that properly compares ByteArray fields.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other == null || this::class != other::class) return false

        other as AddPasskeySignerResult

        if (credentialId != other.credentialId) return false
        if (!Util.constantTimeEquals(publicKey, other.publicKey)) return false
        if (transactionResult != other.transactionResult) return false

        return true
    }

    /**
     * Custom hashCode implementation that properly handles ByteArray fields.
     */
    override fun hashCode(): Int {
        var result = credentialId.hashCode()
        result = 31 * result + publicKey.contentHashCode()
        result = 31 * result + transactionResult.hashCode()
        return result
    }
}

/**
 * Manager for smart account signer operations.
 *
 * A public suspend call whose coroutine is cancelled ends with
 * [kotlin.coroutines.cancellation.CancellationException].
 * Work already started may complete; cancellation does not undo a submitted transaction.
 * [SmartAccountEvent.TransactionSubmitted] carries its hash for
 * [addNewPasskeySigner], [addPasskey], [addDelegated], [addEd25519], and [removeSigner].
 *
 * OZSignerManager provides high-level operations for managing signers on a smart account.
 * It handles adding and removing different types of signers (passkeys, delegated accounts,
 * Ed25519 keys) to context rules, with automatic validation and transaction building.
 *
 * Signer types supported:
 * - WebAuthn passkeys: secp256r1 signature verification via WebAuthn verifier contract
 * - Delegated signers: Stellar accounts or contracts using built-in require_auth verification
 * - Ed25519 signers: Traditional Ed25519 keys via Ed25519 verifier contract
 *
 * Each context rule can have up to 15 signers. Signers are identified by their on-chain
 * representation (address for delegated, verifier+key for external).
 *
 * All state-changing methods accept an optional [selectedSigners] parameter for multi-signer
 * authorization. When empty (default), the operation uses single-signer auth with the
 * connected passkey. When non-empty, signatures are collected from all listed signers
 * through the multi-signer admin signing pipeline.
 *
 * Example usage:
 * ```kotlin
 * val kit = OZSmartAccountKit.create(config)
 * val signerManager = kit.signerManager
 *
 * // Add a passkey signer to the Default context rule (single-signer)
 * val result = signerManager.addPasskey(
 *     contextRuleId = 0u,
 *     publicKey = secp256r1PublicKey,       // ByteArray, 65 bytes
 *     credentialId = credentialIdBytes      // ByteArray, raw WebAuthn credential ID
 * )
 * println("Signer added: ${result.success}")
 *
 * // Add a delegated account signer (multi-signer)
 * val delegatedResult = signerManager.addDelegated(
 *     contextRuleId = 0u,
 *     address = "GA7QYNF7...",
 *     selectedSigners = listOf(
 *         SelectedSigner.Passkey(credentialId = cred1, credentialIdBytes = cred1Bytes, keyData = key1),
 *         SelectedSigner.Wallet("GA7Q...")
 *     )
 * )
 * ```
 *
 * Thread Safety:
 * This class holds no mutable state. Thread safety of operations depends on the
 * parent [OZSmartAccountKit] instance which synchronizes connection state via Mutex.
 *
 * @property kit Reference to the parent OZSmartAccountKit instance
 */
class OZSignerManager internal constructor(
    private val kit: OZSmartAccountKit
) {
    // MARK: - Add Signers

    /**
     * Registers a new WebAuthn passkey and adds it as a signer to a context rule.
     *
     * Performs the full end-to-end flow of creating a new passkey via the platform's
     * WebAuthn API, persisting the credential locally, and adding it as a signer on
     * the smart account contract. This is the high-level method for adding passkey
     * signers; use [addPasskey] if you already have the public key and credential ID.
     *
     * Flow:
     * 1. Requires a connection made with a passkey whose record on this device approves the
     *    connected wallet, a WebAuthnProvider, and context rule [contextRuleId] on the wallet
     * 2. Triggers the platform WebAuthn registration ceremony (biometric prompt) and validates the
     *    registered public key as [OZWalletOperations.createWallet] does
     * 3. Saves the credential as pending with [contextRuleId] and the wallet's birth build, and
     *    emits a [SmartAccountEvent.CredentialCreated] event
     * 4. Adds the passkey signer on-chain and stores the transaction hash once it is known
     * 5. Once the network reports the transaction, reads the rule: the record is approved when
     *    the rule holds the new signer, and failed when it does not after a failed transaction
     *
     * The wallet authorizes the change through one of its context rules, which automatic
     * resolution or `resolveContextRuleIds` selects; it need not be the rule the change edits.
     * Without [selectedSigners], the user is prompted twice: once for the new passkey
     * registration and once for the connected passkey to authorize the on-chain transaction.
     *
     * A transaction refused before it reached the network marks the record failed and returns a
     * failed result; retry it with [addPasskey] and the stored key. When the outcome of a sent
     * transaction is unknown, a confirmation timeout included, the record stays pending and the
     * failed result carries the transaction hash, when known, and the error; a send or poll request
     * that fails after the transaction left the device throws its error and leaves the record pending.
     * A later [OZCredentialManager.sync] or passkey connect approves the record once the rule holds
     * the signer.
     *
     * @param contextRuleId The context rule ID to add the signer to (e.g., 0 for Default)
     * @param userName User-friendly name for the new passkey (displayed by the authenticator)
     * @param selectedSigners Optional list of signers for multi-signer authorization.
     *   When empty (default), uses single-signer auth with the connected passkey.
     *   When non-empty, coordinates signatures from all listed signers.
     * @param forceMethod Optional submission method override. When null (default), uses the
     *   configured submission method (relayer if available, RPC otherwise).
     * @param resolveContextRuleIds Optional callback to resolve context rule IDs per auth entry.
     * @return [AddPasskeySignerResult] containing the credential ID, public key, and transaction result
     * @throws WalletException.NotConnected if no wallet is connected
     * @throws WalletException.HeadlessConnection if the kit is connected without a passkey
     *   ([OZWalletOperations.connectToContract]); [addPasskey] adds a known key there
     * @throws WalletException.OwnershipUnverified if this device holds no approved record of the
     *   connected passkey for the connected wallet
     * @throws ValidationException.InvalidInput if the wallet has no context rule [contextRuleId],
     *   or the registered public key is invalid
     * @throws CredentialException.AlreadyExists if a record of the registered credential exists
     * @throws TransactionException.SubmissionFailed if the shared default or a keyless deployer
     *   would source the envelope: before the registration on the RPC route; for a source-account
     *   entry on the relayer route after the registration and before the signing pass. Also after
     *   signing if a custom deployer that signs the envelope has no account
     * @throws TransactionException.SimulationFailed if the rule read after the transaction fails;
     *   the record stays pending
     * @throws WebAuthnException.NotSupported if no WebAuthnProvider is configured
     * @throws WebAuthnException if the WebAuthn registration ceremony fails or the user cancels
     * @throws SmartAccountException if credential storage or on-chain signer addition fails
     *
     * Example:
     * ```kotlin
     * val result = signerManager.addNewPasskeySigner(
     *     contextRuleId = 0u,
     *     userName = "Recovery Passkey"
     * )
     *
     * println("Credential ID: ${result.credentialId}")
     * println("On-chain result: ${result.transactionResult.success}")
     * ```
     */
    suspend fun addNewPasskeySigner(
        contextRuleId: UInt,
        userName: String,
        selectedSigners: List<SelectedSigner> = emptyList(),
        forceMethod: SubmissionMethod? = null,
        resolveContextRuleIds: ResolveContextRuleIds? = null
    ): AddPasskeySignerResult = preserveCallerCancellation {
        addNewPasskeySignerInternal(contextRuleId, userName, selectedSigners, forceMethod, resolveContextRuleIds)
    }

    private suspend fun addNewPasskeySignerInternal(
        contextRuleId: UInt,
        userName: String,
        selectedSigners: List<SelectedSigner>,
        forceMethod: SubmissionMethod?,
        resolveContextRuleIds: ResolveContextRuleIds?
    ): AddPasskeySignerResult {
        val (connectedCredential, contractId) = kit.requireConnected()
        if (connectedCredential == null) throw WalletException.HeadlessConnection(
            "addNewPasskeySigner() needs a connection made with a passkey. On a connection without passkey, " +
                "add a passkey whose key and credential ID you know with addPasskey()."
        )
        val webauthnProvider = kit.config.webauthnProvider
            ?: throw WebAuthnException.notSupported(
                "No WebAuthnProvider configured. Set webauthnProvider in config before calling addNewPasskeySigner()."
            )

        // Every refusal comes before the registration prompt; local input errors first.
        kit.multiSignerManager.validateSelectedSigners(selectedSigners)
        kit.transactionOperations.requireDeployerCanSourceEnvelope(forceMethod)
        val birthWasmHash = connectedBirthWasmHash(
            connectedCredential, contractId, ". Confirm the connected passkey with confirmPasskeySigner() first."
        )
        if (kit.contextRuleManager.readRule(contractId, contextRuleId) == null) throw ValidationException.invalidInput(
            "contextRuleId", "The connected wallet has no context rule $contextRuleId"
        )

        // Generate cryptographically secure random challenge and user ID (32 bytes each)
        val crypto = getEd25519Crypto()
        val challengeData = crypto.generatePrivateKey()
        val userIdData = crypto.generatePrivateKey()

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
                e.message ?: "Unknown error",
                e
            )
        }
        val publicKey = SmartAccountUtils.extractPublicKeyFromRegistration(
            publicKey = registrationResult.publicKey,
            attestationObject = registrationResult.attestationObject
        )
        val signer = ExternalSigner.webAuthn(kit.config.webauthnVerifierAddress, publicKey, registrationResult.credentialId)
        requireValidSigners(listOf(signer), contractId)
        val credentialId = Util.base64urlEncode(registrationResult.credentialId)

        // Save the completed ceremony even when the caller cancelled during the prompt.
        val credential = withContext(NonCancellable) {
            kit.credentialManager.createPendingCredentialInternal(
                credentialId = credentialId,
                publicKey = publicKey,
                contractId = contractId,
                nickname = null,
                transports = registrationResult.transports,
                deviceType = registrationResult.deviceType,
                backedUp = registrationResult.backedUp,
                contextRuleId = contextRuleId,
                birthWasmHash = birthWasmHash
            )
        }
        kit.events.emit(SmartAccountEvent.CredentialCreated(credential = credential))

        val transactionResult = submitAddition(
            credential, contractId, contextRuleId, signer, registrationResult.credentialId, selectedSigners, forceMethod,
            resolveContextRuleIds
        )
        return AddPasskeySignerResult(credentialId = credentialId, publicKey = publicKey, transactionResult = transactionResult)
    }

    /**
     * Submits the addition of [signer] for the pending [credential] and records each outcome on
     * it: the hash once known; FAILED for a transaction that did not reach the network; and, once
     * the network reports the transaction, DEPLOYED when [contextRuleId] holds the signer, FAILED
     * when it does not after a failed transaction, otherwise PENDING. A sent transaction whose
     * outcome is unknown leaves the record PENDING and gives a failed result with the hash, when
     * known, and the error.
     *
     * @throws Exception the error of a send or poll request that fails after the transaction left
     *   the device, or of a rule read after a known outcome; the record stays PENDING
     */
    private suspend fun submitAddition(
        credential: StoredCredential,
        contractId: String,
        contextRuleId: UInt,
        signer: ExternalSigner,
        credentialIdBytes: ByteArray,
        selectedSigners: List<SelectedSigner>,
        forceMethod: SubmissionMethod?,
        resolveContextRuleIds: ResolveContextRuleIds?
    ): TransactionResult {
        val credentialId = credential.credentialId
        val hostFunction = addSignerCall(contractId, contextRuleId, signer)
        var sent = false
        var knownHash: String? = null
        val recordHash: suspend (String) -> Unit = { hash ->
            currentCoroutineContext().ensureActive()
            kit.credentialManager.rewriteRecord(credentialId) { it.copy(deploymentTransactionHash = hash) }
            knownHash = hash
        }
        val observer = SubmissionObserver(
            onSending = { builtHash ->
                builtHash?.let { recordHash(it) }
                sent = true
            },
            onSubmittedHash = { hash -> if (!hash.isNullOrEmpty()) recordHash(hash) }
        )
        val outcome = try {
            if (selectedSigners.isEmpty()) {
                kit.transactionOperations.submitForOutcome(hostFunction, forceMethod, resolveContextRuleIds, observer)
            } else {
                kit.multiSignerManager.submitForOutcome(hostFunction, selectedSigners, forceMethod, resolveContextRuleIds, observer)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A transaction that left the device may still land, so its record stays PENDING.
            if (!sent) markFailedQuietly(credentialId, e.message ?: "The addition was not sent")
            throw e
        }
        when (outcome) {
            is SubmissionOutcome.NotSent -> kit.credentialManager.markStatus(
                credentialId, CredentialDeploymentStatus.FAILED, outcome.error.message
            )
            // The record stays PENDING; a later sync or passkey connect reads the rule.
            is SubmissionOutcome.Uncertain ->
                return TransactionResult(success = false, hash = outcome.hash ?: knownHash, error = outcome.error.message)
            is SubmissionOutcome.Known -> {
                // A repeated addition of a signer that did land fails on chain, so the rule decides.
                val holds = kit.contextRuleManager.holdsLiveSigner(
                    contractId, contextRuleId, credentialId, credential.publicKey, credentialIdBytes
                )
                if (holds) {
                    kit.credentialManager.markStatus(credentialId, CredentialDeploymentStatus.DEPLOYED)
                } else if (!outcome.success) {
                    kit.credentialManager.markStatus(
                        credentialId, CredentialDeploymentStatus.FAILED, "The addition transaction ${outcome.hash} failed"
                    )
                }
            }
        }
        return outcome.toTransactionResult()
    }

    /** Marks the record FAILED with [reason]; a storage error is dropped so the submission error reaches the caller. */
    private suspend fun markFailedQuietly(credentialId: String, reason: String) {
        try {
            kit.credentialManager.markStatus(credentialId, CredentialDeploymentStatus.FAILED, reason)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    /**
     * The birth build of the connected wallet from this device's approved record of the connected
     * passkey [credentialId] for [contractId].
     *
     * @param hint What the caller can do, appended to the message
     * @throws WalletException.OwnershipUnverified without such a record
     */
    private suspend fun connectedBirthWasmHash(credentialId: String, contractId: String, hint: String): String {
        return kit.credentialManager.getCredential(credentialId)
            ?.takeIf { it.isApproved && it.contractId == contractId }?.birthWasmHash
            ?: throw WalletException.ownershipUnverified(
                contractId, credentialId, "this device holds no approved record of the connected passkey for the wallet$hint"
            )
    }

    // MARK: - Confirm Passkey Signer

    /**
     * Confirms on this device a passkey that is already a signer of the connected wallet, and
     * saves its approved record, so the passkey connects to the wallet. Use it for a passkey added
     * on another device or without a local record. No transaction is sent.
     *
     * Requires a connection made with a passkey whose record on this device approves the
     * connected wallet. Reads context rule [contextRuleId] when given, otherwise every rule below
     * [OZSmartAccountConfig.maxContextRuleScanId]. The External signers whose key data ends with
     * the passkey's credential ID must be one signer of the configured WebAuthn verifier, held
     * exactly once by an unexpired rule; the lowest such rule ID is stored. A passkey assertion
     * for [credentialId] must then pass the verifier with that signer's key.
     *
     * The saved record replaces any record of the passkey, also one for another wallet. When the
     * passkey created that other wallet, its next connect there reads the creation history; when
     * it was added there, it needs a new confirmation.
     *
     * @param credentialId The credential ID of the passkey to confirm: Base64URL or standard Base64,
     *   padded or unpadded
     * @param contextRuleId The context rule that holds the passkey, or null to scan the rules
     * @return The saved record
     * @throws ValidationException.InvalidInput if [credentialId] is empty or not valid Base64URL or
     *   standard Base64 (wrong padding, nonzero pad bits), the passkey created the connected
     *   wallet (it connects without a confirmation), several distinct signers carry its credential
     *   ID, the signer has another verifier, or its key is invalid
     * @throws WalletException.NotConnected if no wallet is connected
     * @throws WalletException.HeadlessConnection if the kit is connected without a passkey
     * @throws WalletException.OwnershipUnverified if this device holds no approved record of the
     *   connected passkey for the connected wallet, or the verifier refuses the assertion
     * @throws SignerException.NotFound if no rule read holds the passkey's signer exactly once
     *   while unexpired; the message names [OZSmartAccountConfig.maxContextRuleScanId] when the
     *   wallet has rules beyond it
     * @throws TransactionException.SimulationFailed if a rule read fails other than for a missing
     *   rule, or the assertion simulation fails
     * @throws WebAuthnException if the passkey ceremony fails or the user cancels
     */
    suspend fun confirmPasskeySigner(credentialId: String, contextRuleId: UInt? = null): StoredCredential =
        preserveCallerCancellation {
            confirmPasskeySignerInternal(credentialId, contextRuleId)
        }

    private suspend fun confirmPasskeySignerInternal(credentialId: String, contextRuleId: UInt?): StoredCredential {
        val canonicalId = SmartAccountUtils.canonicalCredentialId(credentialId)
        val credentialIdBytes = Util.base64urlDecode(canonicalId)
        val (connectedCredential, contractId) = kit.transactionOperations.requirePasskeyConnection()
        val birthWasmHash = connectedBirthWasmHash(connectedCredential, contractId, hint = "")
        if (contractId in kit.credentialManager.derivedAddresses(credentialIdBytes)) throw ValidationException.invalidInput(
            "credentialId", "Passkey $canonicalId created wallet $contractId and connects to it without a confirmation"
        )

        val scan = if (contextRuleId != null) {
            // A single rule read is no scan, so no scan bound applies.
            OZContextRuleManager.RuleScan(0u, listOfNotNull(kit.contextRuleManager.readRule(contractId, contextRuleId)))
        } else {
            kit.contextRuleManager.scanRules(contractId, kit.config.maxContextRuleScanId)
        }
        val rules = scan.rules.map { it to kit.contextRuleManager.parseContextRule(it.requireRule()) }
        fun notFound(details: String): Nothing = throw SignerException.NotFound(
            "No signer for passkey $canonicalId: $details" + if (scan.count > scan.rules.size.toUInt()) {
                ". The wallet has ${scan.count} context rules and maxContextRuleScanId " +
                    "${kit.config.maxContextRuleScanId} ends the scan before all of them; raise it or pass contextRuleId"
            } else {
                ""
            }
        )

        val signers = rules.flatMap { (_, rule) -> rule.signers }.filterIsInstance<ExternalSigner>()
            .filter { SmartAccountBuilders.signerMatchesCredential(it, credentialIdBytes) }
            .distinctBy { it.uniqueKey }
        if (signers.size > 1) throw ValidationException.invalidInput(
            "credentialId", "${signers.size} distinct signers of wallet $contractId carry credential ID $canonicalId"
        )
        val signer = signers.singleOrNull() ?: notFound("no context rule read holds it")
        if (signer.verifierAddress != kit.config.webauthnVerifierAddress) throw ValidationException.invalidInput(
            "credentialId",
            "The signer of passkey $canonicalId has verifier ${signer.verifierAddress}, not the configured WebAuthn verifier"
        )
        // A signer that matches a credential carries a key before it.
        val publicKey = checkNotNull(SmartAccountBuilders.getPublicKeyFromSigner(signer))
        SmartAccountUtils.requireValidPublicKey(publicKey)
        val ruleId = rules.filter { (read, rule) -> !rule.isExpiredAt(read.latestLedger) && rule.countOf(signer) == 1 }
            .minOfOrNull { (_, rule) -> rule.id }
            ?: notFound("no unexpired context rule holds it exactly once")

        val existing = kit.credentialManager.getCredential(canonicalId)
        val assertion = kit.walletOperations.acquireAssertion(canonicalId, credentialIdBytes, existing?.transports, "confirmPasskeySigner")
        kit.walletProvenance.verifyAssertion(contractId, canonicalId, publicKey, credentialIdBytes, assertion.challenge, assertion.result)
        currentCoroutineContext().ensureActive()
        return kit.credentialManager.saveApprovedRecord(canonicalId, contractId, publicKey, birthWasmHash, ruleId)
    }

    /**
     * Adds a WebAuthn passkey signer to a context rule.
     *
     * Creates an external signer with WebAuthn verification and adds it to the specified
     * context rule on the smart account contract. The public key must be an uncompressed
     * secp256r1 key (65 bytes starting with 0x04), and the credential ID must be non-empty.
     *
     * The wallet authorizes the change through one of its context rules, which automatic
     * resolution or `resolveContextRuleIds` selects; it need not be the rule the change edits.
     * The user will be prompted for biometric authentication if the current passkey is the
     * authorizing signer.
     *
     * Contract call: `smart_account.add_signer(context_rule_id, signer)` — returns a u32 signer ID.
     * The assigned ID is available via [ParsedContextRule.signerIds] after fetching the context rule.
     *
     * @param contextRuleId The context rule ID to add the signer to (e.g., 0 for Default)
     * @param publicKey The uncompressed secp256r1 public key (65 bytes, starting with 0x04)
     * @param credentialId The WebAuthn credential identifier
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
     * @throws SmartAccountException if validation fails or transaction fails
     *
     * Example:
     * ```kotlin
     * val result = signerManager.addPasskey(
     *     contextRuleId = 0u,
     *     publicKey = secp256r1PublicKey,
     *     credentialId = credentialIdData
     * )
     *
     * if (result.success) {
     *     println("Passkey signer added successfully")
     * } else {
     *     println("Failed to add signer: ${result.error ?: ""}")
     * }
     * ```
     */
    suspend fun addPasskey(
        contextRuleId: UInt,
        publicKey: ByteArray,
        credentialId: ByteArray,
        selectedSigners: List<SelectedSigner> = emptyList(),
        forceMethod: SubmissionMethod? = null,
        resolveContextRuleIds: ResolveContextRuleIds? = null
    ): TransactionResult {
        currentCoroutineContext().ensureActive()
        // Validate inputs
        kit.requireConnected()

        // Validate public key
        if (publicKey.size != SmartAccountConstants.SECP256R1_PUBLIC_KEY_SIZE) {
            throw ValidationException.invalidInput(
                "publicKey",
                "Public key must be ${SmartAccountConstants.SECP256R1_PUBLIC_KEY_SIZE} bytes, got: ${publicKey.size}"
            )
        }

        if (publicKey[0] != SmartAccountConstants.UNCOMPRESSED_PUBKEY_PREFIX) {
            throw ValidationException.invalidInput(
                "publicKey",
                "Public key must start with 0x04 (uncompressed format), got: 0x${publicKey[0].toString(16).padStart(2, '0')}"
            )
        }

        if (credentialId.isEmpty()) {
            throw ValidationException.invalidInput("credentialId", "Credential ID cannot be empty")
        }

        // Build WebAuthn external signer
        val signer = ExternalSigner.webAuthn(
            verifierAddress = kit.config.webauthnVerifierAddress,
            publicKey = publicKey,
            credentialId = credentialId
        )

        // Add signer via contract invocation
        return addSigner(contextRuleId = contextRuleId, signer = signer, selectedSigners = selectedSigners, forceMethod = forceMethod, resolveContextRuleIds = resolveContextRuleIds)
    }

    /**
     * Adds a delegated signer to a context rule.
     *
     * Creates a delegated signer that uses built-in Soroban require_auth verification
     * and adds it to the specified context rule. The address must be a Stellar account
     * (G-address) other than the shared default deployer, whose secret derives from a public
     * string. A contract address, the wallet included, is refused, because a contract delegate
     * can let anyone authorize the account (GHSA-jpg9-m7w4-c7wc).
     *
     * Delegated signers authorize transactions using the native Soroban authorization
     * mechanism, which calls `require_auth_for_args()` on the signer's address.
     *
     * The wallet authorizes the change through one of its context rules, which automatic
     * resolution or `resolveContextRuleIds` selects; it need not be the rule the change edits.
     *
     * Contract call: `smart_account.add_signer(context_rule_id, signer)` — returns a u32 signer ID.
     * The assigned ID is available via [ParsedContextRule.signerIds] after fetching the context rule.
     *
     * @param contextRuleId The context rule ID to add the signer to (e.g., 0 for Default)
     * @param address The Stellar account address (G-address) of the signer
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
     * @throws ValidationException.InvalidAddress if the address is not a G-address
     * @throws ValidationException.InvalidInput if the address is the shared default deployer, or if,
     *   when [selectedSigners] is empty, a simulated authorization entry is for
     *   another address
     * @throws SmartAccountException if validation fails or transaction fails
     *
     * Example:
     * ```kotlin
     * // Add an account signer (single-signer)
     * val result = signerManager.addDelegated(
     *     contextRuleId = 0u,
     *     address = "GA7QYNF7SOWQ..."
     * )
     *
     * // Add an account signer to another rule (multi-signer)
     * val multiResult = signerManager.addDelegated(
     *     contextRuleId = 1u,
     *     address = "GBXF4...",
     *     selectedSigners = listOf(
     *         SelectedSigner.Passkey(credentialId = cred1, credentialIdBytes = cred1Bytes, keyData = key1),
     *         SelectedSigner.Wallet("GA7Q...")
     *     )
     * )
     * ```
     */
    suspend fun addDelegated(
        contextRuleId: UInt,
        address: String,
        selectedSigners: List<SelectedSigner> = emptyList(),
        forceMethod: SubmissionMethod? = null,
        resolveContextRuleIds: ResolveContextRuleIds? = null
    ): TransactionResult {
        currentCoroutineContext().ensureActive()
        // Validate inputs
        kit.requireConnected()

        // Build delegated signer (validation happens in initializer)
        val signer = DelegatedSigner(address = address)

        // Add signer via contract invocation
        return addSigner(contextRuleId = contextRuleId, signer = signer, selectedSigners = selectedSigners, forceMethod = forceMethod, resolveContextRuleIds = resolveContextRuleIds)
    }

    /**
     * Adds an Ed25519 signer to a context rule.
     *
     * Creates an external signer with Ed25519 signature verification and adds it to the
     * specified context rule on the smart account contract. The public key must be a
     * 32-byte Ed25519 public key.
     *
     * Ed25519 signers use the traditional Stellar signing algorithm. The verifier contract
     * validates signatures against the provided public key.
     *
     * The wallet authorizes the change through one of its context rules, which automatic
     * resolution or `resolveContextRuleIds` selects; it need not be the rule the change edits.
     *
     * Contract call: `smart_account.add_signer(context_rule_id, signer)` — returns a u32 signer ID.
     * The assigned ID is available via [ParsedContextRule.signerIds] after fetching the context rule.
     *
     * @param contextRuleId The context rule ID to add the signer to (e.g., 0 for Default)
     * @param verifierAddress The Ed25519 verifier contract address (C-address)
     * @param publicKey The Ed25519 public key (32 bytes)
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
     * @throws SmartAccountException if validation fails or transaction fails
     *
     * Example:
     * ```kotlin
     * val result = signerManager.addEd25519(
     *     contextRuleId = 0u,
     *     verifierAddress = "CDEF5678...",
     *     publicKey = ed25519PublicKey
     * )
     *
     * if (result.success) {
     *     println("Ed25519 signer added successfully")
     * }
     * ```
     */
    suspend fun addEd25519(
        contextRuleId: UInt,
        verifierAddress: String,
        publicKey: ByteArray,
        selectedSigners: List<SelectedSigner> = emptyList(),
        forceMethod: SubmissionMethod? = null,
        resolveContextRuleIds: ResolveContextRuleIds? = null
    ): TransactionResult {
        currentCoroutineContext().ensureActive()
        // Validate inputs
        kit.requireConnected()

        // Build Ed25519 external signer (validation happens in factory method)
        val signer = ExternalSigner.ed25519(
            verifierAddress = verifierAddress,
            publicKey = publicKey
        )

        // Add signer via contract invocation
        return addSigner(contextRuleId = contextRuleId, signer = signer, selectedSigners = selectedSigners, forceMethod = forceMethod, resolveContextRuleIds = resolveContextRuleIds)
    }

    // MARK: - Remove Signer

    /**
     * Removes a signer from a context rule by its ID.
     *
     * Removes the signer with the given ID from the specified context rule on the smart
     * account contract. The signer ID is assigned by the contract when the signer is added
     * and is available via [ParsedContextRule.signerIds] after fetching the context rule.
     *
     * The wallet authorizes the change through one of its context rules, which automatic
     * resolution or `resolveContextRuleIds` selects; it need not be the rule the change edits.
     *
     * IMPORTANT: You cannot remove the last signer from a context rule unless the rule
     * has policies that provide authorization. The contract will throw error 3004
     * if you attempt to remove the last signer with no policies configured.
     *
     * Contract call: `smart_account.remove_signer(context_rule_id, signer_id)`
     *
     * @param contextRuleId The context rule ID to remove the signer from
     * @param signerId The on-chain signer ID assigned by the contract (available from [ParsedContextRule.signerIds])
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
     * @throws WalletException.NotConnected if no wallet is connected
     * @throws TransactionException if simulation, signing, or submission fails
     * @throws WebAuthnException if biometric authentication fails
     *
     * Example:
     * ```kotlin
     * // Fetch the parsed context rule to get signer IDs
     * val rules = kit.contextRuleManager.listContextRules()
     * val rule = rules.first { it.id == 0u }
     * val signerIdToRemove = rule.signerIds.first()
     *
     * val result = signerManager.removeSigner(
     *     contextRuleId = 0u,
     *     signerId = signerIdToRemove
     * )
     * ```
     */
    suspend fun removeSigner(
        contextRuleId: UInt,
        signerId: UInt,
        selectedSigners: List<SelectedSigner> = emptyList(),
        forceMethod: SubmissionMethod? = null,
        resolveContextRuleIds: ResolveContextRuleIds? = null
    ): TransactionResult {
        currentCoroutineContext().ensureActive()
        // Validate inputs
        val (_, contractId) = kit.requireConnected()

        // Build contract invocation for remove_signer
        val functionArgs = listOf(
            Scv.toUint32(contextRuleId),
            Scv.toUint32(signerId)
        )

        val invokeArgs = InvokeContractArgsXdr(
            contractAddress = Address(contractId).toSCAddress(),
            functionName = SCSymbolXdr("remove_signer"),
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

    /**
     * Removes a signer from a context rule by matching the signer value.
     *
     * Convenience overload that resolves the on-chain signer ID internally. Fetches the
     * specified context rule (single RPC call), finds the matching signer by equality,
     * and delegates to the ID-based [removeSigner]. Use this when you have the
     * [SmartAccountSigner] object but not the numeric signer ID.
     *
     * @param contextRuleId The context rule ID to remove the signer from
     * @param signer The signer to remove (matched by equality against the rule's signers)
     * @param selectedSigners Optional list of [SelectedSigner] for multi-signer authorization.
     * @param forceMethod Optional submission method override.
     * @param resolveContextRuleIds Optional callback to resolve context rule IDs per auth entry.
     * @return TransactionResult indicating success or failure
     * @throws TransactionException.SubmissionFailed before any prompt if the shared default or a keyless
     *   deployer would source the envelope (RPC submission, or a source-account entry on the
     *   relayer route); after signing if a custom deployer that signs the envelope has no account
     * @throws WalletException.NotConnected if no wallet is connected
     * @throws ValidationException if the signer is not found on the context rule, or if,
     *   when [selectedSigners] is empty, a simulated authorization entry is for
     *   another address
     * @throws TransactionException if simulation, signing, or submission fails
     * @throws WebAuthnException if biometric authentication fails
     *
     * Example:
     * ```kotlin
     * val result = kit.signerManager.removeSigner(
     *     contextRuleId = 1u,
     *     signer = DelegatedSigner(address = "GA7Q...")
     * )
     * ```
     */
    suspend fun removeSigner(
        contextRuleId: UInt,
        signer: SmartAccountSigner,
        selectedSigners: List<SelectedSigner> = emptyList(),
        forceMethod: SubmissionMethod? = null,
        resolveContextRuleIds: ResolveContextRuleIds? = null
    ): TransactionResult {
        kit.requireConnected()
        // A refused submission must not reach the rule lookup; local input errors come first.
        kit.multiSignerManager.validateSelectedSigners(selectedSigners)
        if (selectedSigners.isEmpty()) kit.transactionOperations.requirePasskeyConnection()
        kit.transactionOperations.requireDeployerCanSourceEnvelope(forceMethod)

        // Fetch only the target context rule (single RPC call) and parse it
        val ruleScVal = kit.contextRuleManager.getContextRule(contextRuleId)
        val rule = kit.contextRuleManager.parseContextRule(ruleScVal)

        // Find the matching signer index
        val signerIndex = rule.signers.indexOfFirst { SmartAccountBuilders.signersEqual(it, signer) }
        if (signerIndex == -1) {
            throw ValidationException.invalidInput(
                "signer",
                "Signer not found on context rule $contextRuleId"
            )
        }

        // Bounds check: signerIds must be aligned with signers
        if (signerIndex >= rule.signerIds.size) {
            throw ValidationException.invalidInput(
                "signer",
                "Signer found at index $signerIndex but signerIds has only ${rule.signerIds.size} entries"
            )
        }

        val signerId = rule.signerIds[signerIndex]
        return removeSigner(contextRuleId, signerId, selectedSigners, forceMethod, resolveContextRuleIds = resolveContextRuleIds)
    }

    // MARK: - Private Helpers

    /**
     * Internal helper to add a signer to a context rule.
     *
     * Builds the contract invocation for add_signer and submits it via the appropriate
     * submission path. When [selectedSigners] is empty, uses single-signer submission.
     * When non-empty, uses the multi-signer admin signing pipeline.
     *
     * Note: The contract assigns a u32 signer ID to the newly added signer. This ID is not
     * included in the [TransactionResult]. To discover it, fetch the context rule via
     * [OZContextRuleManager.listContextRules] and read [ParsedContextRule.signerIds].
     *
     * @param contextRuleId The context rule ID
     * @param signer The signer to add
     * @param selectedSigners List of signers for multi-signer authorization (empty for single-signer)
     * @param forceMethod Optional submission method override. When null (default), uses the
     *   configured submission method (relayer if available, RPC otherwise).
     * @param resolveContextRuleIds Optional callback to resolve context rule IDs per auth entry.
     * @return TransactionResult indicating success or failure
     * @throws SmartAccountException if the operation fails
     */
    private suspend fun addSigner(
        contextRuleId: UInt,
        signer: SmartAccountSigner,
        selectedSigners: List<SelectedSigner> = emptyList(),
        forceMethod: SubmissionMethod? = null,
        resolveContextRuleIds: ResolveContextRuleIds? = null
    ): TransactionResult {
        val (_, contractId) = kit.requireConnected()

        requireValidSigners(listOf(signer), contractId)
        val hostFunction = addSignerCall(contractId, contextRuleId, signer)

        // Route to single-signer or multi-signer submission
        return if (selectedSigners.isEmpty()) {
            kit.transactionOperations.submitWithIntent(hostFunction = hostFunction, auth = emptyList(), forceMethod = forceMethod, resolveContextRuleIds = resolveContextRuleIds, mutationIntent = OZMutationIntent.ADMIN)
        } else {
            kit.multiSignerManager.submitWithMultipleSignersWithIntent(hostFunction, selectedSigners, forceMethod = forceMethod, resolveContextRuleIds = resolveContextRuleIds, mutationIntent = OZMutationIntent.ADMIN)
        }
    }

    /** The `add_signer` call that adds [signer] to context rule [contextRuleId] of [contractId]. */
    private fun addSignerCall(contractId: String, contextRuleId: UInt, signer: SmartAccountSigner): HostFunctionXdr =
        HostFunctionXdr.InvokeContract(
            InvokeContractArgsXdr(
                contractAddress = Address(contractId).toSCAddress(),
                functionName = SCSymbolXdr("add_signer"),
                args = listOf(Scv.toUint32(contextRuleId), signer.toScVal())
            )
        )
}
