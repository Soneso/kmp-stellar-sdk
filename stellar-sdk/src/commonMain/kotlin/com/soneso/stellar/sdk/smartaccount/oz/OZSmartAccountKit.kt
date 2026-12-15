//
//  OZSmartAccountKit.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.smartaccount.oz
import com.soneso.stellar.sdk.smartaccount.core.*

import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.horizon.HorizonServer
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.rpc.responses.GetLedgerEntriesResponse
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.xdr.ContractDataDurabilityXdr
import com.soneso.stellar.sdk.xdr.ContractExecutableXdr
import com.soneso.stellar.sdk.xdr.HostFunctionXdr
import com.soneso.stellar.sdk.xdr.LedgerEntryDataXdr
import com.soneso.stellar.sdk.xdr.LedgerKeyContractDataXdr
import com.soneso.stellar.sdk.xdr.LedgerKeyXdr
import com.soneso.stellar.sdk.xdr.SCValXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizationEntryXdr
import kotlinx.coroutines.sync.Mutex
import kotlin.concurrent.Volatile
import kotlinx.coroutines.sync.withLock

/**
 * Main orchestrator for OpenZeppelin Smart Account operations on Stellar/Soroban.
 *
 * A public suspend call whose coroutine is cancelled ends with
 * [kotlin.coroutines.cancellation.CancellationException].
 *
 * OZSmartAccountKit is the primary entry point for creating and managing smart accounts
 * with WebAuthn/passkey authentication. It provides a high-level interface for:
 *
 * - Creating new smart account wallets with biometric authentication
 * - Connecting to existing wallets with a passkey or a saved session
 * - Managing wallet sessions and credentials
 * - Submitting transactions with WebAuthn signatures
 * - Interacting with signers, policies, and context rules
 *
 * The kit orchestrates multiple components:
 * - Storage adapter for credential persistence
 * - Soroban RPC server for blockchain interaction
 * - Relayer client for fee-sponsored transactions (optional)
 * - Indexer client for the creation claims of wallets (optional)
 *
 * Example usage:
 * ```kotlin
 * // Initialize the kit
 * val config = OZSmartAccountConfig(
 *     rpcUrl = "https://soroban-testnet.stellar.org",
 *     networkPassphrase = "Test SDF Network ; September 2015",
 *     accountWasmHash = "abc123...",
 *     webauthnVerifierAddress = "CBCD1234...",
 *     relayerUrl = "https://relayer.example.com",
 *     indexerUrl = "https://indexer.example.com"
 * )
 * val kit = OZSmartAccountKit.create(config)
 *
 * // Create a new wallet (prompts for biometric authentication)
 * val wallet = kit.walletOperations.createWallet(userName = "My Wallet")
 * println("Created wallet: ${wallet.contractId}")
 *
 * // Silent session check (returns null if no valid session)
 * val existing = kit.walletOperations.connectWallet()
 * if (existing is ConnectWalletResult.Connected) {
 *     println("Connected to: ${existing.contractId}")
 * }
 *
 * // Session check with WebAuthn fallback if no session
 * val connected = kit.walletOperations.connectWallet(
 *     OZWalletOperations.ConnectWalletOptions(prompt = true)
 * )
 * if (connected is ConnectWalletResult.Connected) println("Connected to: ${connected.contractId}")
 *
 * // Explicit connect with fresh WebAuthn prompt (skips session restore)
 * val fresh = kit.walletOperations.connectWallet(
 *     OZWalletOperations.ConnectWalletOptions(fresh = true)
 * )
 * if (fresh is ConnectWalletResult.Connected) println("Authenticated and connected to: ${fresh.contractId}")
 *
 * // Disconnect
 * kit.disconnect()
 * ```
 *
 * Thread Safety:
 * This class is thread-safe. All internal state is protected by a Mutex.
 * Public methods can be safely called from any coroutine context.
 */
class OZSmartAccountKit private constructor(
    // MARK: - Configuration

    /**
     * The configuration defining network endpoints, contract addresses, and operational parameters.
     */
    val config: OZSmartAccountConfig,

    // MARK: - Internal Components

    /**
     * Storage adapter for persisting credentials and sessions.
     */
    private val storage: StorageAdapter,

    /**
     * Optional relayer client for fee-sponsored transaction submission.
     * Null when no relayer URL is configured.
     */
    val relayerClient: OZRelayerClient?,

    /**
     * Optional indexer client for the creation claims of wallets.
     * Null when no indexer URL is configured and the network has no default indexer.
     */
    val indexerClient: OZIndexerClient?,

    /**
     * The kit-owned [OZExternalSignerManager] — the single front door for all external
     * (non-passkey) signers.
     *
     * The manager is constructed by the factories from [config], injecting the wallet adapter
     * ([OZSmartAccountConfig.externalWallet]) and the Ed25519 adapter
     * ([OZSmartAccountConfig.externalEd25519Adapter]). Use it to register in-memory keypairs and to
     * query signing capability before submitting multi-signer operations.
     *
     * Example:
     * ```kotlin
     * val config = OZSmartAccountConfig.builder(...)
     *     .externalEd25519Adapter(myHardwareAdapter)
     *     .build()
     * val kit = OZSmartAccountKit.create(config)
     *
     * // Register an in-memory Ed25519 signer at runtime
     * kit.externalSigners.addEd25519FromRawKey(secretKeyBytes, verifierAddress)
     *
     * // Register an in-memory wallet (G-address) signer at runtime
     * kit.externalSigners.addFromSecret("S...")
     * ```
     */
    val externalSigners: OZExternalSignerManager,

    /**
     * Soroban RPC server shared by all operation managers. Closed by [close].
     */
    internal val sorobanServer: SorobanServer,

    /**
     * Horizon server a passkey connect reads creation transactions from when the RPC no longer
     * holds them; null when [OZSmartAccountConfig.effectiveHorizonUrl] is null. Closed by [close].
     */
    internal val horizonServer: HorizonServer?
) {
    // MARK: - Connection State

    /**
     * Currently connected credential ID (Base64URL-encoded).
     * Volatile for thread-safe reads from non-suspend contexts (e.g., isConnected).
     */
    @Volatile
    private var _credentialId: String? = null

    /**
     * Currently connected smart account contract address (C-address).
     * Volatile for thread-safe reads from non-suspend contexts (e.g., isConnected).
     */
    @Volatile
    private var _contractId: String? = null

    /**
     * Raised by every write of the connection state, so a session restore can tell whether the
     * connection it read is still the current one.
     */
    @Volatile
    internal var connectionGeneration: Long = 0
        private set

    /**
     * Mutex for thread-safe state access.
     */
    private val stateLock = Mutex()

    // MARK: - Events

    /**
     * Event emitter for wallet lifecycle events.
     *
     * Subscribe to events to monitor wallet creation, connection, transactions,
     * and credential lifecycle operations.
     *
     * Example:
     * ```kotlin
     * kit.events.on<SmartAccountEvent.WalletConnected> { event ->
     *     println("Connected to ${event.contractId}")
     * }
     * ```
     */
    val events: SmartAccountEventEmitter = SmartAccountEventEmitter()

    // MARK: - Sub-Managers

    /**
     * Manages wallet operations (creation, connection, disconnection).
     */
    val walletOperations: OZWalletOperations by lazy { OZWalletOperations(this) }

    /**
     * Manages transaction operations (building, signing, submitting).
     */
    val transactionOperations: OZTransactionOperations by lazy { OZTransactionOperations(this) }

    /**
     * Manages signer operations (adding, removing, querying signers).
     */
    val signerManager: OZSignerManager by lazy { OZSignerManager(this) }

    /**
     * Manages context rule operations (creating, updating, removing rules).
     */
    val contextRuleManager: OZContextRuleManager by lazy { OZContextRuleManager(this) }

    /**
     * Manages policy operations (installing, removing, querying policies).
     */
    val policyManager: OZPolicyManager by lazy { OZPolicyManager(this) }

    /**
     * Manages multi-signer operations (coordinating multiple signers).
     */
    val multiSignerManager: OZMultiSignerManager by lazy { OZMultiSignerManager(this) }

    /**
     * Manages credential operations (storing, retrieving, updating credentials).
     */
    val credentialManager: OZCredentialManager by lazy { OZCredentialManager(this) }

    /** Verifies wallet creations and passkey assertions for the passkey connect and sync. */
    internal val walletProvenance: OZWalletProvenance by lazy { OZWalletProvenance(this) }

    // MARK: - Public State Accessors

    /**
     * Indicates whether a wallet is currently connected.
     *
     * A connection is defined by the smart-account contract; the credential is optional and is
     * absent for a headless [walletOperations].connectToContract() connection. This property
     * reflects in-memory state only. After an app restart, call
     * [walletOperations].connectWallet() to restore a saved session.
     */
    val isConnected: Boolean
        get() = _contractId != null

    /**
     * Indicates whether the current connection is headless: bound to a smart-account contract
     * with no passkey credential.
     *
     * `true` only for a connection established through
     * [walletOperations].connectToContract(). Headless connections are operable only through
     * the multi-signer / external-signer pipeline; the single-passkey paths reject them.
     */
    val isHeadless: Boolean
        get() = _contractId != null && _credentialId == null

    /**
     * The credential ID of the currently connected wallet, when one is present.
     *
     * Returns null when no wallet is connected, and also for a headless
     * [walletOperations].connectToContract() connection, which binds a contract without a
     * passkey credential. Use [isHeadless] to tell a headless connection apart from no
     * connection. When present, the credential ID is Base64URL-encoded without padding,
     * matching the WebAuthn specification.
     */
    val credentialId: String?
        get() = _credentialId

    /**
     * The contract address of the currently connected wallet.
     *
     * Returns null if no wallet is connected. The contract ID is a Stellar C-address
     * (56 characters, starting with 'C').
     */
    val contractId: String?
        get() = _contractId

    // MARK: - Connection Management

    /**
     * Sets the connected wallet state.
     *
     * This method is called by wallet operation modules after successful wallet
     * creation or connection. It updates the in-memory state with the provided
     * credential ID and contract ID.
     *
     * Thread-safe: This method can be called from any coroutine.
     *
     * @param credentialId The Base64URL-encoded credential ID, or null for a headless
     *   connection bound to the contract alone.
     * @param contractId The smart account contract address (C-address)
     */
    internal suspend fun setConnectedState(credentialId: String?, contractId: String) {
        stateLock.withLock { writeState(credentialId, contractId) }
    }

    /** Writes the connection state and raises [connectionGeneration]; the caller holds [stateLock]. */
    private fun writeState(credentialId: String?, contractId: String?) {
        _credentialId = credentialId
        _contractId = contractId
        connectionGeneration++
    }

    /**
     * Disconnects the currently connected wallet.
     *
     * Clears the in-memory connection state (credential ID and contract ID) and
     * removes the stored session. The stored credentials remain in storage and
     * can be reconnected later. Emits a [SmartAccountEvent.WalletDisconnected]
     * event if a wallet was connected at the time of the call.
     *
     * This method is safe to call even if no wallet is connected.
     *
     * Example:
     * ```kotlin
     * kit.disconnect()
     * println("Disconnected. isConnected: ${kit.isConnected}") // false
     * ```
     */
    suspend fun disconnect() = preserveCallerCancellation {
        disconnectInternal()
    }

    private suspend fun disconnectInternal() {
        val contractIdToEmit = takeConnection()
        storage.clearSession()

        // Emit wallet disconnected event (if a wallet was connected)
        contractIdToEmit?.let { cId ->
            events.emit(SmartAccountEvent.WalletDisconnected(contractId = cId))
        }
    }

    /**
     * Ends the in-memory connection and emits [SmartAccountEvent.WalletDisconnected] when one
     * existed. The stored session is left to the caller.
     */
    internal suspend fun endConnection() {
        takeConnection()?.let { events.emit(SmartAccountEvent.WalletDisconnected(contractId = it)) }
    }

    /** Clears the in-memory connection and returns the contract it was connected to. */
    private suspend fun takeConnection(): String? = stateLock.withLock {
        val currentContractId = _contractId
        writeState(null, null)
        currentContractId
    }

    /**
     * Ends the in-memory connection when it is still the connection of [credentialId] and
     * [contractId] at [generation], and returns whether it ended it. Emits nothing.
     */
    internal suspend fun endConnectionIf(generation: Long, credentialId: String, contractId: String): Boolean =
        stateLock.withLock {
            val current = connectionGeneration == generation && _credentialId == credentialId && _contractId == contractId
            if (current) writeState(null, null)
            current
        }

    /**
     * Removes the stored session when it names this contract.
     */
    private suspend fun removeSessionIfFor(contractId: String) {
        // The comparison keeps the session of another wallet. A connect that saves its session
        // between the read and the clear still loses it; smart-account-kit clears without a
        // comparison.
        val stored = storage.getSession()
        if (stored?.contractId == contractId) storage.clearSession()
    }

    /**
     * Removes the stored session when it names this contract, and disconnects the kit when it is
     * connected to this contract. Any other connection and any other session stay untouched. A
     * failure to remove the stored session is dropped, so the error that led here reaches the
     * caller.
     */
    internal suspend fun dropRefusedWallet(contractId: String) {
        val disconnected = stateLock.withLock {
            if (_contractId == contractId) {
                writeState(null, null)
                true
            } else {
                false
            }
        }
        try {
            removeSessionIfFor(contractId)
        } catch (_: Exception) {
        }
        if (disconnected) {
            events.emit(SmartAccountEvent.WalletDisconnected(contractId = contractId))
        }
    }

    // MARK: - Resource Management

    /**
     * Closes this kit and releases all held resources: the Soroban RPC, Horizon, indexer, and
     * relayer HTTP clients, plus in-memory state (event listeners and registered
     * signing keys).
     *
     * This method does not clear the connection state or stored session. Call [disconnect]
     * before [close] if you also want to end the session. The kit must not be used after
     * calling this method.
     *
     * Example:
     * ```kotlin
     * val kit = OZSmartAccountKit.create(config)
     * try {
     *     // use kit
     * } finally {
     *     kit.close()
     * }
     * ```
     */
    fun close() {
        sorobanServer.close()
        horizonServer?.close()
        indexerClient?.close()
        relayerClient?.close()

        // Drop subscriber references so listener closures do not keep consumer
        // objects reachable through the kit.
        events.removeAllListeners()

        // Drop in-memory signing secrets (registered keypairs / Ed25519 keys). The
        // external-wallet adapter is intentionally left intact.
        externalSigners.clearInMemorySigners()
    }

    // MARK: - Internal Helpers

    /**
     * Requires that a wallet is currently connected, throwing an error if not.
     *
     * This helper method is used by operations that require an active connection.
     * It provides a consistent error message and atomic access to the credential ID
     * and contract ID. A connection is defined by the contract alone, so the returned
     * credential ID is null for a headless connection.
     *
     * @return A pair containing the (nullable) credential ID and the non-null contract ID
     * @throws WalletException.NotConnected if no wallet is connected
     *
     * Example usage in operation modules:
     * ```kotlin
     * val (credentialId, contractId) = kit.requireConnected()
     * // Proceed with operation using credentialId and contractId
     * ```
     */
    internal suspend fun requireConnected(): Pair<String?, String> {
        return stateLock.withLock {
            val cId = _credentialId
            val ctId = _contractId
            if (ctId == null) {
                throw WalletException.notConnected(
                    "No wallet connected. Call connectWallet() first."
                )
            }
            Pair(cId, ctId)
        }
    }

    /**
     * Prepares one signing operation over the simulated [authEntries] for the smart account
     * [contractId]. Both signing pipelines call it once, before they ask any signer.
     *
     * Before any RPC request, validates that every address-bearing credential in [authEntries]
     * carries an account or contract address ([requireAccountOrContractAddress]), checks every
     * auth entry of the smart account against [walletMutationHostFunction]
     * ([requireWalletMutationIntent]), and validates the signers its root call adds to the
     * wallet ([requireValidAddedSigners]). With at least one such entry, reads the wallet's
     * instance once ([resolveAuthDigestScheme]) and takes the signature expiration from the
     * latest ledger of that response; otherwise reads the latest ledger alone and makes no
     * instance read.
     *
     * @param contractId The connected smart account (C-address)
     * @param authEntries The auth entries the simulation returned
     * @param walletMutationHostFunction The frozen host function of an admin operation, or null
     *   on a generic signing path
     * @return The digest scheme of the wallet (null without a smart account entry), the latest
     *   ledger the read reported, and the ledger at which the signatures expire
     * @throws ValidationException if a credential or invocation target address has an unsupported
     *   type, a smart account entry carries a refused wallet mutation or upgrade target, or an
     *   added signer is refused
     * @throws TransactionException.SigningFailed if an added signer is malformed, the RPC returns
     *   no instance entry, or the entry cannot be read as a contract instance
     * @throws WalletException.CodeNotAccepted if the smart account runs code that is not accepted
     */
    internal suspend fun prepareSigningOperation(
        contractId: String,
        authEntries: List<SorobanAuthorizationEntryXdr>,
        walletMutationHostFunction: HostFunctionXdr?
    ): SigningOperationState {
        val walletEntries = requireValidAuthEntries(
            authEntries = authEntries,
            walletContractId = contractId,
            adminHostFunction = walletMutationHostFunction,
            acceptedWasmHashes = config.acceptedCodeSchemes.keys
        )

        val (scheme, latestLedger) = if (walletEntries.isNotEmpty()) {
            val read = resolveAuthDigestScheme(contractId)
            read.scheme to read.latestLedger
        } else {
            null to sorobanServer.getLatestLedger().sequence
        }
        return SigningOperationState(
            authDigestScheme = scheme,
            expirationLedger = latestLedger.toUInt() + config.signatureExpirationLedgers.toUInt(),
            latestLedger = latestLedger.toUInt()
        )
    }

    /**
     * Returns the digest scheme of the code the smart account runs. Throws the code identity error
     * when the executable is not a WASM hash or its hash is not accepted. Makes no request.
     */
    internal fun requireAcceptedCode(
        contractId: String,
        executable: ContractExecutableXdr?
    ): AuthDigestScheme {
        val wasmHash = when (executable) {
            is ContractExecutableXdr.WasmHash -> Util.bytesToHex(executable.value.value)
            is ContractExecutableXdr.ExternalRef, ContractExecutableXdr.Void, null -> null
        }
        if (wasmHash != null) {
            config.acceptedCodeSchemes[wasmHash]?.let { return it }
        }
        throw WalletException.codeNotAccepted(
            contractId = contractId,
            actualWasmHash = wasmHash,
            acceptedWasmHashes = config.resolvedAcceptedWasmHashes
        )
    }

    /**
     * Reads the WASM hash the smart account [contractId] runs and checks it with
     * [requireAcceptedCode].
     *
     * One `getLedgerEntries` request for the persistent contract instance entry. RPC errors
     * propagate.
     *
     * @param contractId The smart account (C-address)
     * @return The scheme and the latest ledger of the response
     * @throws TransactionException.SigningFailed if the RPC returns no instance entry, or the
     *   entry cannot be read as a contract instance
     * @throws WalletException.CodeNotAccepted if the smart account runs code that is not accepted
     */
    internal suspend fun resolveAuthDigestScheme(contractId: String): AuthDigestSchemeRead {
        val read = readInstance(contractId)
        val entry = read.entry
            ?: throw TransactionException.signingFailed(
                "Smart account $contractId has no contract instance entry, so its code cannot be checked before signing"
            )

        val data = try {
            entry.parseXdr()
        } catch (e: Exception) {
            throw TransactionException.signingFailed(
                "Failed to decode the instance entry of $contractId to read its code: ${e.message}",
                e
            )
        }
        val instance = when (data) {
            is LedgerEntryDataXdr.ContractData -> (data.value.`val` as? SCValXdr.Instance)?.value
            else -> null
        } ?: throw TransactionException.signingFailed(
            "The instance entry of $contractId is not a contract instance (${data.discriminant})"
        )
        val scheme = requireAcceptedCode(contractId, instance.executable)
        return AuthDigestSchemeRead(scheme, read.latestLedger)
    }

    /**
     * Reads the persistent contract instance entry of [contractId] with one `getLedgerEntries`
     * request. RPC errors propagate.
     *
     * @return The entry, null when the RPC holds none, and the latest ledger of the response
     */
    internal suspend fun readInstance(contractId: String): InstanceRead {
        val instanceKey = LedgerKeyXdr.ContractData(
            LedgerKeyContractDataXdr(
                contract = Address(contractId).toSCAddress(),
                key = Scv.toLedgerKeyContractInstance(),
                durability = ContractDataDurabilityXdr.PERSISTENT
            )
        )
        val response = sorobanServer.getLedgerEntries(listOf(instanceKey))
        return InstanceRead(response.entries?.firstOrNull(), response.latestLedger)
    }

    /** Cached deployer keypair to avoid repeated creation. See [getDeployer]. */
    private var cachedDeployer: KeyPair? = null

    /**
     * Returns the deployer keypair, resolving to the default if not explicitly configured.
     * The result is cached after the first call to avoid repeated keypair creation.
     * The cache is not synchronized; concurrent callers may redundantly create the
     * deployer, but the result is deterministic and idempotent.
     *
     * The deployer keypair is used for deploying smart account contracts. If no deployer
     * was provided in the configuration, a deterministic deployer is derived from
     * SHA256("openzeppelin-smart-account-kit") for deterministic address derivation.
     *
     * A custom deployer provides the transaction sequence and pays the fees of RPC submissions.
     * The shared default signs only the deployment authorization and never sources or pays a
     * transaction, so deployment with autoSubmit and every other transaction need a relayer.
     * Neither deployer controls user wallets. With [OZSmartAccountConfig.deployerSigner] the
     * result is the keypair of its address and holds no secret key.
     *
     * @return The configured or default deployer keypair
     * @throws ConfigurationException if default deployer creation fails
     */
    suspend fun getDeployer(): KeyPair = preserveCallerCancellation {
        cachedDeployer ?: config.effectiveDeployer().also { cachedDeployer = it }
    }

    /**
     * Provides access to the storage adapter for credential persistence.
     *
     * Used by operation modules to save, retrieve, update, and delete credentials
     * and sessions.
     */
    internal fun getStorage(): StorageAdapter = storage

    companion object {
        /**
         * Creates a new OZSmartAccountKit instance.
         *
         * Initializes all required components including:
         * - Soroban RPC server connection
         * - Storage adapter (from config, defaults to in-memory)
         * - Relayer client (if relayerUrl is configured)
         * - Indexer client (if indexerUrl is configured or the network has a default indexer)
         *
         * This factory method does not perform any network requests or load saved sessions.
         * Call the wallet operations' `connectWallet()` separately if you want to restore
         * a previous connection.
         *
         * @param config The configuration for smart account operations
         * @return A new OZSmartAccountKit instance
         * @throws ConfigurationException.InvalidConfig if [OZSmartAccountConfig.relayerUrl] or the
         *   indexer URL the config resolves to is blank, does not use HTTPS (http://localhost is
         *   permitted for development), has no host, or cannot be parsed
         *
         * Example:
         * ```kotlin
         * val config = OZSmartAccountConfig(
         *     rpcUrl = "https://soroban-testnet.stellar.org",
         *     networkPassphrase = "Test SDF Network ; September 2015",
         *     accountWasmHash = "abc123...",
         *     webauthnVerifierAddress = "CBCD1234..."
         * )
         * val kit = OZSmartAccountKit.create(config)
         * ```
         */
        fun create(config: OZSmartAccountConfig): OZSmartAccountKit {
            // Initialize relayer client if configured
            val relayerClient = config.relayerUrl?.let { url ->
                OZRelayerClient(
                    relayerUrl = url,
                    timeoutMs = OZConstants.DEFAULT_RELAYER_TIMEOUT_MS
                )
            }

            // Initialize indexer client if configured or if a default URL exists for the network
            val indexerClient = config.effectiveIndexerUrl()?.let { url ->
                OZIndexerClient(
                    indexerUrl = url,
                    timeoutMs = OZConstants.DEFAULT_INDEXER_TIMEOUT_MS
                )
            }

            return OZSmartAccountKit(
                config = config,
                storage = config.storage,
                relayerClient = relayerClient,
                indexerClient = indexerClient,
                externalSigners = OZExternalSignerManager(
                    networkPassphrase = config.networkPassphrase,
                    walletAdapter = config.externalWallet,
                    ed25519Adapter = config.externalEd25519Adapter,
                ),
                sorobanServer = SorobanServer(config.rpcUrl),
                horizonServer = config.effectiveHorizonUrl()?.let { HorizonServer(it) }
            )
        }

        /**
         * Creates a kit with a pre-built [SorobanServer] and optional pre-built relayer, indexer
         * and Horizon clients, used in tests to inject mock HTTP engines. Not intended for
         * production use.
         */
        internal fun createWithServer(
            config: OZSmartAccountConfig,
            sorobanServer: SorobanServer,
            relayerClient: OZRelayerClient? = null,
            indexerClient: OZIndexerClient? = null,
            horizonServer: HorizonServer? = null
        ): OZSmartAccountKit = OZSmartAccountKit(
            config = config,
            storage = config.storage,
            relayerClient = relayerClient,
            indexerClient = indexerClient,
            externalSigners = OZExternalSignerManager(
                networkPassphrase = config.networkPassphrase,
                walletAdapter = config.externalWallet,
                ed25519Adapter = config.externalEd25519Adapter,
            ),
            sorobanServer = sorobanServer,
            horizonServer = horizonServer
        )
    }
}

/**
 * The state one signing operation signs against, read before any signer is asked.
 *
 * @property authDigestScheme The digest scheme of the wallet's code, or null when no auth entry
 *   belongs to the wallet and no instance read was made
 * @property expirationLedger The ledger at which the signatures expire
 * @property latestLedger The latest ledger the signing read reported; expired context rules are judged against it
 */
internal data class SigningOperationState(
    val authDigestScheme: AuthDigestScheme?,
    val expirationLedger: UInt,
    val latestLedger: UInt
) {
    /**
     * The digest scheme an auth entry of the smart account [contractId] signs with.
     *
     * @throws IllegalStateException if the state was prepared without an entry of [contractId],
     *   so no scheme was read
     */
    fun schemeForWalletEntry(contractId: String): AuthDigestScheme = checkNotNull(authDigestScheme) {
        "No digest scheme was resolved for the auth entry of $contractId"
    }
}

/**
 * The persistent contract instance entry of a smart account as one read returned it.
 *
 * @property entry The entry, or null when the RPC holds none
 * @property latestLedger The latest ledger the RPC reported with the read
 */
internal class InstanceRead(
    val entry: GetLedgerEntriesResponse.LedgerEntryResult?,
    val latestLedger: Long
)

/**
 * The result of one instance read of a smart account.
 *
 * @property scheme The digest scheme the wallet's code checks
 * @property latestLedger The latest ledger the RPC reported with the read
 */
internal data class AuthDigestSchemeRead(
    val scheme: AuthDigestScheme,
    val latestLedger: Long
)
