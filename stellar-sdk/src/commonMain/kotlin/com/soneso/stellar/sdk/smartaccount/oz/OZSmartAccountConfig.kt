//
//  OZSmartAccountConfig.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.smartaccount.oz
import com.soneso.stellar.sdk.SecretSeedRedaction
import com.soneso.stellar.sdk.smartaccount.core.*

import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.StrKey
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.crypto.getSha256Crypto
import com.soneso.stellar.sdk.xdr.SCValXdr

/**
 * Configuration for OpenZeppelin Smart Account operations.
 *
 * A public suspend call whose coroutine is cancelled ends with
 * [kotlin.coroutines.cancellation.CancellationException].
 *
 * This configuration data class defines all parameters required to interact with OpenZeppelin
 * smart accounts on Stellar/Soroban. It includes network connectivity settings, contract
 * addresses, and operational parameters.
 *
 * Example usage:
 * ```kotlin
 * val config = OZSmartAccountConfig(
 *     rpcUrl = "https://soroban-testnet.stellar.org",
 *     networkPassphrase = "Test SDF Network ; September 2015",
 *     accountWasmHash = "abc123...",
 *     webauthnVerifierAddress = "CBCD1234..."
 * )
 *
 * // With custom settings using builder
 * val customConfig = OZSmartAccountConfig.builder(
 *     rpcUrl = "https://soroban-testnet.stellar.org",
 *     networkPassphrase = "Test SDF Network ; September 2015",
 *     accountWasmHash = "abc123...",
 *     webauthnVerifierAddress = "CBCD1234..."
 * )
 *     .sessionExpiryMs(86400000L) // 1 day
 *     .relayerUrl("https://relayer.example.com")
 *     .storage(myPersistentStorage)
 *     .externalWallet(freighterAdapter)
 *     .build()
 * ```
 *
 * | Field | Required | Default |
 * |-------|----------|---------|
 * | rpcUrl | Yes | - |
 * | networkPassphrase | Yes | - |
 * | accountWasmHash | Yes | - |
 * | webauthnVerifierAddress | Yes | - |
 * | deployerKeypair | No | Deterministic deployer |
 * | sessionExpiryMs | No | 604800000 (7 days) |
 * | signatureExpirationLedgers | No | 720 (~1 hour) |
 * | timeoutInSeconds | No | 30 |
 * | relayerUrl | No | null |
 * | indexerUrl | No | null |
 * | webauthnProvider | No | null |
 * | storage | No | InMemoryStorageAdapter |
 * | externalWallet | No | null |
 * | externalEd25519Adapter | No | null |
 * | maxContextRuleScanId | No | 50 |
 * | useUpgradedAuthForWalletSigners | No | true |
 * | useUpgradedAuth | No | true |
 * | authDigestSchemes | No | empty |
 * | acceptedWasmHashes | No | accountWasmHash alone |
 * | deployerSigner | No | null |
 * | acceptedDeployers | No | empty |
 * | acceptedBirthWasmHashes | No | accountWasmHash alone |
 * | acceptedPolicySets | No | empty |
 * | horizonUrl | No | OZHorizonUrl.NetworkDefault |
 *
 * @throws ConfigurationException if required parameters are blank or invalid
 *   (e.g., accountWasmHash or an authDigestSchemes key is not a 64-character hex string, two
 *   authDigestSchemes keys that differ only in case map to different schemes,
 *   webauthnVerifierAddress is not a valid C-address, deployerSigner is set together with
 *   deployerKeypair, the deployerSigner address or an acceptedDeployers entry is not an account
 *   address, defaultPolicies or an accepted policy set is invalid, or a custom horizonUrl does
 *   not use HTTPS, has no host, or cannot be parsed).
 */
data class OZSmartAccountConfig(
    // Required Configuration

    /**
     * The Soroban RPC endpoint URL.
     *
     * Example: "https://soroban-testnet.stellar.org"
     */
    val rpcUrl: String,

    /**
     * The Stellar network passphrase.
     *
     * Examples:
     * - Testnet: "Test SDF Network ; September 2015"
     * - Mainnet: "Public Global Stellar Network ; September 2015"
     */
    val networkPassphrase: String,

    /**
     * The WASM hash of the smart account contract (64-character hex string).
     *
     * This is the SHA-256 hash of the smart account contract WASM code,
     * used for deploying new smart account instances.
     */
    val accountWasmHash: String,

    /**
     * The contract address of the WebAuthn signature verifier (C-address).
     *
     * This verifier contract validates secp256r1 signatures from WebAuthn/passkeys.
     */
    val webauthnVerifierAddress: String,

    // Optional Configuration with Defaults

    /**
     * The keypair of the app's own deployer account. It signs wallet creations, sources the
     * transactions the SDK builds itself, and pays their fees when they do not go through a
     * relayer. Its secret key is in the app and can be extracted from it; a [deployerSigner] with
     * a relayer is recommended instead. A keypair without a secret key cannot deploy.
     *
     * Without either option the kit uses the shared default deployer, derived from
     * SHA256("openzeppelin-smart-account-kit"). Its key is public, so it signs only the deployment
     * authorization and needs a relayer. Neither deployer controls user wallets.
     */
    val deployerKeypair: KeyPair? = null,

    /**
     * Session expiry time in milliseconds.
     *
     * Sessions enable silent reconnection without re-authentication.
     * Default: 604800000 (7 days)
     */
    val sessionExpiryMs: Long = OZConstants.DEFAULT_SESSION_EXPIRY_MS,

    /**
     * Signature expiration in ledgers for auth entries.
     *
     * Auth entries expire after this many ledgers to prevent replay attacks.
     * Default: 720 (approximately 1 hour, since approximately 5 seconds per ledger)
     */
    val signatureExpirationLedgers: Int = Util.LEDGERS_PER_HOUR,

    /**
     * Transaction time bounds in seconds: how long a built transaction stays valid
     * for submission. Default: 30 seconds
     */
    val timeoutInSeconds: Int = OZConstants.DEFAULT_TIMEOUT_SECONDS,

    /**
     * Optional relayer endpoint URL. The relayer submits wallet creations and wallet transactions
     * and pays their fees. Recommended for every app; required to submit with the shared default
     * deployer or a [deployerSigner].
     *
     * Example: "https://relayer.example.com"
     */
    val relayerUrl: String? = null,

    /**
     * Optional indexer endpoint URL for the creation claims of wallets.
     *
     * A passkey connect and a credential sync read the indexer only for the creation claim of a
     * wallet that this device has not confirmed. Such a wallet has neither this device's approval
     * nor an addition marker, and its record holds no confirmed creation transaction. Without an
     * indexer, its connect fails with [WalletException.ProvenanceUnverified]. Null uses the
     * default indexer of testnet and mainnet.
     *
     * Example: "https://indexer.example.com"
     */
    val indexerUrl: String? = null,

    /**
     * Optional WebAuthn provider for passkey authentication.
     *
     * Platform-specific implementation that handles WebAuthn registration and authentication.
     * This is required for signing transactions with passkeys.
     */
    val webauthnProvider: WebAuthnProvider? = null,

    /**
     * Storage adapter for persisting credentials and session data.
     *
     * Defaults to [InMemoryStorageAdapter] (non-persistent, suitable for testing).
     */
    val storage: StorageAdapter = InMemoryStorageAdapter(),

    /**
     * External wallet adapter for signing transactions with an external signer.
     *
     * When set, the kit delegates transaction signing to this adapter instead of
     * using WebAuthn credentials.
     */
    val externalWallet: ExternalWalletAdapter? = null,

    /**
     * Ed25519 external-signer adapter for out-of-process Ed25519 signing.
     *
     * The kit injects this adapter into the manager exposed as [OZSmartAccountKit.externalSigners],
     * backing the adapter custody model for [SelectedSigner.Ed25519] signers (hardware wallet,
     * HSM, or remote signing service). It is the symmetric sibling of [externalWallet] for the
     * Ed25519 signer kind.
     *
     * When null, [SelectedSigner.Ed25519] signers resolve only against in-memory keypairs
     * registered at runtime via [OZExternalSignerManager.addEd25519FromRawKey].
     */
    val externalEd25519Adapter: OZExternalEd25519SignerAdapter? = null,

    /**
     * Maximum rule ID to scan when iterating context rules.
     *
     * The contract assigns monotonically increasing IDs to context rules. When rules are
     * removed, their IDs leave gaps. [OZContextRuleManager.getAllContextRules] iterates
     * the IDs lower than this value to find the rules, expired ones included. Increase if the account has
     * had many add/remove cycles.
     */
    val maxContextRuleScanId: UInt = 50u,

    /**
     * Policies installed on the new wallet's default context rule at deploy time, keyed by
     * policy contract address (C...) with the policy's install parameters as the value (see
     * [PolicyInstallParams.toScVal]). Applied through the account constructor by
     * [OZWalletOperations.createWallet] and [OZWalletOperations.deployPendingCredential];
     * a per-call `policies` argument overrides this default. Defaults to no policies.
     */
    val defaultPolicies: Map<String, SCValXdr> = emptyMap(),

    /**
     * Governs the credential arm of delegated external-wallet auth entries.
     *
     * When true, delegated entries built for [SelectedSigner.Wallet] signers carry
     * upgraded ADDRESS_V2 credentials, whose signed preimage
     * (ENVELOPE_TYPE_SOROBAN_AUTHORIZATION_WITH_ADDRESS) carries the wallet address.
     * When false, they carry the legacy ADDRESS arm with its non-address-bound
     * preimage, for wallet software that cannot sign the address-bound preimage type.
     */
    val useUpgradedAuthForWalletSigners: Boolean = true,

    /**
     * Governs the credential arm of the kit's internal simulations and of the
     * [OZTransactionOperations.fundWallet] source-account conversion.
     *
     * When true, simulations request Protocol-27 ADDRESS_V2 entries and the funding
     * conversion produces ADDRESS_V2 credentials, whose signed preimage
     * (ENVELOPE_TYPE_SOROBAN_AUTHORIZATION_WITH_ADDRESS) carries the temporary account
     * address. When false, simulations request legacy entries and the conversion produces
     * legacy ADDRESS credentials with the non-address-bound preimage, for relayer services
     * that cannot parse Protocol-27 auth XDR.
     *
     * This is separate from [useUpgradedAuthForWalletSigners]: that flag serves wallet
     * software that signs a preimage, this one serves services that parse the submitted
     * auth XDR.
     */
    val useUpgradedAuth: Boolean = true,

    /**
     * Maps account WASM hashes (64-character hex, any case) to the digest their `__check_auth`
     * checks.
     *
     * Before it asks the first signer of an operation, the kit reads the WASM hash the wallet
     * runs with one `getLedgerEntries` request, whose latest ledger also sets the signature
     * expiration, and signs the digest this map gives for it. The built-in table maps the builds
     * `1b5f4534...` (stellar-contracts 1e513890) and `203e2970...` (stellar-accounts 0.7.3) to
     * the legacy digest and the stellar-accounts 0.8.0 build `c514d35e...` to the preimage digest.
     * An entry here takes precedence over it. A hash in [acceptedWasmHashes] without an entry in
     * either table is a configuration error.
     *
     * Map each own build to the digest it implements and list its hash in [acceptedWasmHashes].
     * With an entry that names the wrong scheme, the contract rejects the authorization after
     * the signers have signed, the passkey prompt included, and nothing executes.
     */
    val authDigestSchemes: Map<String, AuthDigestScheme> = emptyMap(),

    /**
     * The account builds this kit connects to, as WASM hashes (64-character hex, any case). The
     * default is [accountWasmHash] alone. Every connect, a session restore included, and every
     * signing operation with an authorization entry of the smart account read the WASM hash the
     * smart account runs and refuse an account whose hash is not listed. The list must contain
     * [accountWasmHash], and every listed hash needs a digest scheme, from the built-in table or
     * from [authDigestSchemes]. List the hash of each build the wallets of the app run, an
     * upgraded build included.
     */
    val acceptedWasmHashes: List<String>? = null,

    /**
     * Signs the deployment authorization of a deployer account whose secret key the app does not
     * hold. Like the shared default deployer it only signs, so transactions go through a relayer.
     * Configs compare it by identity.
     *
     * If the signer throws or does not return a valid entry, `createWallet` or
     * `deployPendingCredential` throws [TransactionException.SigningFailed].
     * `deployPendingCredential` tries the deployment again, also after the network refused the
     * signatures. When the app cancels either call, it throws `CancellationException`.
     */
    val deployerSigner: OZDeployerSigner? = null,

    /**
     * Account (G...) addresses of further deployers, beside the configured deployer, whose
     * wallets this kit connects to by passkey. A passkey connect accepts a wallet at an address
     * derived from the passkey and one of these deployers; list a deployer the app used before so
     * that its wallets stay reachable. Empty by default.
     */
    val acceptedDeployers: List<String> = emptyList(),

    /**
     * The account builds a wallet may have been created with, as WASM hashes (64-character hex,
     * any case). A device verifies a wallet's creation once and refuses a wallet created with a
     * build outside this list. The default is [accountWasmHash] alone, and the list must contain
     * it. A hash listed only here needs no digest scheme; list it in [acceptedWasmHashes] too
     * while wallets run that build.
     */
    val acceptedBirthWasmHashes: List<String>? = null,

    /**
     * Policy maps, in the form of [defaultPolicies], that a wallet's constructor may have
     * installed besides [defaultPolicies]. A device verifies a wallet's creation once and refuses
     * a wallet whose constructor policies equal neither [defaultPolicies] nor one of these sets.
     * List the earlier map when [defaultPolicies] changes. Empty by default.
     */
    val acceptedPolicySets: List<Map<String, SCValXdr>> = emptyList(),

    /**
     * The Horizon server a device reads a wallet's creation transaction from when the RPC no
     * longer holds it. SDF's public Horizon, the default on testnet and mainnet, keeps about one
     * year of history; a wallet created earlier needs a full-history server on a device that has
     * not verified it yet. See [OZHorizonUrl] for the options.
     */
    val horizonUrl: OZHorizonUrl = OZHorizonUrl.NetworkDefault
) {
    /**
     * The accepted WASM hashes as the kit applies them: lowercase, duplicates collapsed,
     * [accountWasmHash] alone when [acceptedWasmHashes] is null.
     */
    val resolvedAcceptedWasmHashes: List<String>

    /** The digest scheme of each accepted WASM hash, keyed by the lowercase hash. */
    internal val acceptedCodeSchemes: Map<String, AuthDigestScheme>

    /**
     * The accepted birth WASM hashes as the kit applies them: lowercase, duplicates collapsed,
     * [accountWasmHash] alone when [acceptedBirthWasmHashes] is null.
     */
    val resolvedAcceptedBirthWasmHashes: List<String>

    /**
     * The constructor policy maps a wallet's creation may carry, encoded as the constructor
     * argument: [defaultPolicies] first, then each of [acceptedPolicySets].
     */
    internal val acceptedBirthPolicyMaps: List<SCValXdr>

    /** The [deployerSigner] address, read and checked once at construction. */
    private val deployerSignerAccountId: String?

    init {
        // Validate required parameters
        if (rpcUrl.isBlank()) throw ConfigurationException.missingConfig("rpcUrl")

        if (networkPassphrase.isBlank()) throw ConfigurationException.missingConfig("networkPassphrase")

        if (accountWasmHash.isBlank()) throw ConfigurationException.missingConfig("accountWasmHash")
        if (!accountWasmHash.matches(WASM_HASH_PATTERN)) throw ConfigurationException.invalidConfig(
            "accountWasmHash must be a 64-character hex string (SHA-256 of WASM), got: $accountWasmHash"
        )

        if (!StrKey.isValidContract(webauthnVerifierAddress)) throw ConfigurationException.invalidConfig(
            "webauthnVerifierAddress must be a valid contract address (C...), got: ${SecretSeedRedaction.keyPositionText(webauthnVerifierAddress)}"
        )

        val authDigestSchemeTable = mergeAuthDigestSchemes(authDigestSchemes)
        acceptedCodeSchemes = resolveAcceptedCodeSchemes(
            acceptedWasmHashes = acceptedWasmHashes,
            accountWasmHash = accountWasmHash,
            schemeTable = authDigestSchemeTable
        )
        resolvedAcceptedWasmHashes = acceptedCodeSchemes.keys.toList()
        resolvedAcceptedBirthWasmHashes = normalizeWasmHashList(
            acceptedBirthWasmHashes, accountWasmHash, "acceptedBirthWasmHashes"
        )
        acceptedBirthPolicyMaps = listOf(encodePolicies(defaultPolicies, "defaultPolicies")) +
            acceptedPolicySets.mapIndexed { i, set -> encodePolicies(set, "acceptedPolicySets[$i]") }

        if (deployerSigner != null && deployerKeypair != null) throw ConfigurationException.invalidConfig(
            "Set either deployerKeypair or deployerSigner, not both"
        )
        deployerSignerAccountId = deployerSigner?.address?.also { requireAccountAddress(it, "deployerSigner.address") }
        acceptedDeployers.forEach { requireAccountAddress(it, "acceptedDeployers entry") }
        (horizonUrl as? OZHorizonUrl.Custom)?.let { requireSecureEndpointUrl(it.url, "Horizon") }
    }

    // A signer has no value equality; two configs are equal only with the same signer instance.
    override fun equals(other: Any?): Boolean = this === other || other is OZSmartAccountConfig &&
        deployerSigner === other.deployerSigner && comparedFields() == other.comparedFields()

    override fun hashCode(): Int = comparedFields().hashCode()

    private fun comparedFields(): List<Any?> = listOf(
        rpcUrl, networkPassphrase, accountWasmHash, webauthnVerifierAddress, deployerKeypair,
        sessionExpiryMs, signatureExpirationLedgers, timeoutInSeconds, relayerUrl, indexerUrl,
        webauthnProvider, storage, externalWallet, externalEd25519Adapter, maxContextRuleScanId,
        defaultPolicies, useUpgradedAuthForWalletSigners, useUpgradedAuth, authDigestSchemes,
        acceptedWasmHashes, acceptedDeployers, acceptedBirthWasmHashes, acceptedPolicySets, horizonUrl
    )

    companion object {
        private val WASM_HASH_PATTERN = Regex("[0-9a-fA-F]{64}")

        private val DEFAULT_HORIZON_URLS: Map<String, String> = mapOf(
            Network.TESTNET.networkPassphrase to "https://horizon-testnet.stellar.org",
            Network.PUBLIC.networkPassphrase to "https://horizon.stellar.org"
        )

        private fun requireAccountAddress(address: String, field: String) {
            if (StrKey.isValidEd25519PublicKey(address)) return
            val kind = when {
                StrKey.isValidMed25519PublicKey(address) -> "a muxed account (M...) address: $address"
                StrKey.isValidContract(address) -> "a contract (C...) address: $address"
                StrKey.isValidMuxedContract(address) -> "a muxed contract (W...) address: $address"
                else -> SecretSeedRedaction.keyPositionText(address)
            }
            throw ConfigurationException.invalidConfig(
                "$field must be an account (G...) address, got $kind"
            )
        }

        /**
         * Validates a policy map as the constructor takes it and encodes it as the constructor
         * argument, so a map that would fail at creation fails at construction.
         */
        private fun encodePolicies(policies: Map<String, SCValXdr>, field: String): SCValXdr = try {
            requireValidPolicies(policies)
            OZPolicyManager.policiesToScVal(policies)
        } catch (e: ValidationException) {
            throw ConfigurationException.invalidConfig("$field is invalid: ${e.message}", e)
        }

        /**
         * Lowercases [hashes] and collapses duplicates; null gives [accountWasmHash] alone.
         *
         * @throws ConfigurationException.InvalidConfig if the list is empty, an entry is not a
         *   64-character hex string, or the list lacks [accountWasmHash]
         */
        private fun normalizeWasmHashList(
            hashes: List<String>?,
            accountWasmHash: String,
            field: String
        ): List<String> {
            val normalizedAccountHash = accountWasmHash.lowercase()
            if (hashes == null) return listOf(normalizedAccountHash)
            if (hashes.isEmpty()) throw ConfigurationException.invalidConfig(
                "$field must not be empty; omit it to accept only accountWasmHash"
            )
            val seen = LinkedHashSet<String>()
            for (entry in hashes) {
                if (!entry.matches(WASM_HASH_PATTERN)) throw ConfigurationException.invalidConfig(
                    "$field entry must be a 64-character hex string (SHA-256 of WASM), got: $entry"
                )
                seen.add(entry.lowercase())
            }
            // createWallet deploys accountWasmHash, so a list without it would refuse the
            // wallets this kit creates.
            if (normalizedAccountHash !in seen) throw ConfigurationException.invalidConfig(
                "$field must contain accountWasmHash ($normalizedAccountHash)"
            )
            return seen.toList()
        }

        private fun mergeAuthDigestSchemes(
            configured: Map<String, AuthDigestScheme>
        ): Map<String, AuthDigestScheme> {
            val table = OZConstants.KNOWN_AUTH_DIGEST_SCHEMES.toMutableMap()
            val normalizedEntries = mutableMapOf<String, AuthDigestScheme>()
            for ((wasmHash, scheme) in configured) {
                if (!wasmHash.matches(WASM_HASH_PATTERN)) throw ConfigurationException.invalidConfig(
                    "authDigestSchemes key must be a 64-character hex string (SHA-256 of WASM), got: $wasmHash"
                )
                val normalizedHash = wasmHash.lowercase()
                val previous = normalizedEntries.put(normalizedHash, scheme)
                if (previous != null && previous != scheme) throw ConfigurationException.invalidConfig(
                    "authDigestSchemes maps $normalizedHash to both $previous and $scheme"
                )
                table[normalizedHash] = scheme
            }
            return table
        }

        private fun resolveAcceptedCodeSchemes(
            acceptedWasmHashes: List<String>?,
            accountWasmHash: String,
            schemeTable: Map<String, AuthDigestScheme>
        ): Map<String, AuthDigestScheme> {
            val resolvedHashes = normalizeWasmHashList(acceptedWasmHashes, accountWasmHash, "acceptedWasmHashes")

            // A hash without a scheme would fail at the first signature, after the passkey prompt;
            // the config fails at construction.
            val schemes = LinkedHashMap<String, AuthDigestScheme>(resolvedHashes.size)
            for (hash in resolvedHashes) {
                schemes[hash] = schemeTable[hash] ?: throw ConfigurationException.invalidConfig(
                    "acceptedWasmHashes entry $hash has no digest scheme; add it to authDigestSchemes"
                )
            }
            return schemes
        }

        /**
         * Creates a deterministic deployer keypair for smart account deployment.
         *
         * Derives a keypair from SHA256("openzeppelin-smart-account-kit"). The derivation is
         * deterministic and reproducible across all Smart Account Kit implementations.
         * This publicly derivable keypair signs only the deployment authorization entry and
         * never sources or pays a transaction, so deployment with autoSubmit and every other
         * transaction need a relayer. It does not control user wallets.
         *
         * @return A deterministic KeyPair for contract deployment
         * @throws ConfigurationException if seed generation fails
         */
        suspend fun createDefaultDeployer(): KeyPair = preserveCallerCancellation {
            try {
                val seedString = "openzeppelin-smart-account-kit"
                val seedHash = getSha256Crypto().hash(seedString.encodeToByteArray())
                KeyPair.fromSecretSeed(seedHash)
            } catch (e: Exception) {
                throw ConfigurationException.invalidConfig(
                    "Failed to create default deployer keypair: ${e.message}",
                    e
                )
            }
        }

        internal suspend fun isSharedDeployer(deployer: KeyPair): Boolean =
            deployer.getAccountId() == createDefaultDeployer().getAccountId()

        /**
         * Creates a builder for constructing OZSmartAccountConfig with a fluent API.
         *
         * Example:
         * ```kotlin
         * val config = OZSmartAccountConfig.builder(
         *     rpcUrl = "https://soroban-testnet.stellar.org",
         *     networkPassphrase = "Test SDF Network ; September 2015",
         *     accountWasmHash = "abc123...",
         *     webauthnVerifierAddress = "CBCD1234..."
         * )
         *     .sessionExpiryMs(86400000L)
         *     .relayerUrl("https://relayer.example.com")
         *     .storage(myPersistentStorage)
         *     .externalWallet(freighterAdapter)
         *     .build()
         * ```
         *
         * @param rpcUrl The Soroban RPC endpoint URL
         * @param networkPassphrase The Stellar network passphrase
         * @param accountWasmHash The smart account contract WASM hash
         * @param webauthnVerifierAddress The WebAuthn verifier contract address
         * @return A new Builder instance
         */
        fun builder(
            rpcUrl: String,
            networkPassphrase: String,
            accountWasmHash: String,
            webauthnVerifierAddress: String
        ): Builder = Builder(rpcUrl, networkPassphrase, accountWasmHash, webauthnVerifierAddress)
    }

    /**
     * Returns the deployer keypair, creating the default if needed.
     *
     * This is a suspend function because creating the default deployer involves
     * cryptographic operations (SHA-256 hashing and Ed25519 seed derivation).
     * With [deployerSigner] it returns the keypair of its address, which holds no secret key.
     *
     * @return The configured deployer or the default deterministic deployer
     * @throws ConfigurationException if default deployer creation fails
     */
    suspend fun effectiveDeployer(): KeyPair = preserveCallerCancellation {
        deployerKeypair ?: deployerSignerAccountId?.let { KeyPair.fromAccountId(it) } ?: createDefaultDeployer()
    }

    /** The kind of [deployer] when it is sign-only, or null when it may source transactions. */
    internal suspend fun signOnlyDeployer(deployer: KeyPair): SignOnlyDeployer? = when {
        isSharedDeployer(deployer) -> SignOnlyDeployer.SHARED
        deployerSigner != null -> SignOnlyDeployer.SIGNER
        else -> null
    }

    /**
     * Returns the indexer URL that will be used after applying fallback logic.
     *
     * If an indexer URL is explicitly configured, it is returned. Otherwise, falls back
     * to the built-in default URL for well-known networks (testnet and mainnet have
     * defaults).
     *
     * @return The resolved indexer URL, or null if no URL is configured and no default exists for the network
     */
    fun effectiveIndexerUrl(): String? {
        return indexerUrl ?: OZIndexerClient.getDefaultUrl(networkPassphrase)
    }

    /**
     * Returns the Horizon URL that [horizonUrl] resolves to: SDF's Horizon on testnet and
     * mainnet for [OZHorizonUrl.NetworkDefault], the configured URL for [OZHorizonUrl.Custom].
     *
     * @return The resolved Horizon URL, or null when Horizon is disabled or the network has no
     *   default
     */
    fun effectiveHorizonUrl(): String? = when (val source = horizonUrl) {
        OZHorizonUrl.NetworkDefault -> DEFAULT_HORIZON_URLS[networkPassphrase]
        OZHorizonUrl.Disabled -> null
        is OZHorizonUrl.Custom -> source.url
    }

    /**
     * Builder for creating OZSmartAccountConfig with a fluent API.
     *
     * Example:
     * ```kotlin
     * val config = OZSmartAccountConfig.builder(
     *     rpcUrl = "https://soroban-testnet.stellar.org",
     *     networkPassphrase = "Test SDF Network ; September 2015",
     *     accountWasmHash = "abc123...",
     *     webauthnVerifierAddress = "CBCD1234..."
     * )
     *     .sessionExpiryMs(86400000L)
     *     .relayerUrl("https://relayer.example.com")
     *     .storage(myPersistentStorage)
     *     .externalWallet(freighterAdapter)
     *     .build()
     * ```
     */
    class Builder(
        private val rpcUrl: String,
        private val networkPassphrase: String,
        private val accountWasmHash: String,
        private val webauthnVerifierAddress: String
    ) {
        private var deployerKeypair: KeyPair? = null
        private var sessionExpiryMs: Long = OZConstants.DEFAULT_SESSION_EXPIRY_MS
        private var signatureExpirationLedgers: Int = Util.LEDGERS_PER_HOUR
        private var timeoutInSeconds: Int = OZConstants.DEFAULT_TIMEOUT_SECONDS
        private var relayerUrl: String? = null
        private var indexerUrl: String? = null
        private var webauthnProvider: WebAuthnProvider? = null
        private var storage: StorageAdapter = InMemoryStorageAdapter()
        private var externalWallet: ExternalWalletAdapter? = null
        private var externalEd25519Adapter: OZExternalEd25519SignerAdapter? = null
        private var maxContextRuleScanId: UInt = 50u
        private var defaultPolicies: Map<String, SCValXdr> = emptyMap()
        private var useUpgradedAuthForWalletSigners: Boolean = true
        private var useUpgradedAuth: Boolean = true
        private var authDigestSchemes: Map<String, AuthDigestScheme> = emptyMap()
        private var acceptedWasmHashes: List<String>? = null
        private var deployerSigner: OZDeployerSigner? = null
        private var acceptedDeployers: List<String> = emptyList()
        private var acceptedBirthWasmHashes: List<String>? = null
        private var acceptedPolicySets: List<Map<String, SCValXdr>> = emptyList()
        private var horizonUrl: OZHorizonUrl = OZHorizonUrl.NetworkDefault

        /**
         * Sets the deployer keypair.
         *
         * @param value The deployer keypair (null to use default)
         * @return This builder for chaining
         */
        fun deployerKeypair(value: KeyPair?): Builder {
            deployerKeypair = value
            return this
        }

        /**
         * Sets the deployer signer.
         *
         * @param value The deployer signer (null to deploy with a keypair)
         * @return This builder for chaining
         */
        fun deployerSigner(value: OZDeployerSigner?): Builder {
            deployerSigner = value
            return this
        }

        /**
         * Sets the session expiry in milliseconds.
         *
         * @param value The session expiry duration
         * @return This builder for chaining
         */
        fun sessionExpiryMs(value: Long): Builder {
            sessionExpiryMs = value
            return this
        }

        /**
         * Sets the signature expiration in ledgers.
         *
         * @param value The signature expiration ledgers
         * @return This builder for chaining
         */
        fun signatureExpirationLedgers(value: Int): Builder {
            signatureExpirationLedgers = value
            return this
        }

        /**
         * Sets the operation timeout in seconds.
         *
         * @param value The timeout in seconds
         * @return This builder for chaining
         */
        fun timeoutInSeconds(value: Int): Builder {
            timeoutInSeconds = value
            return this
        }

        /**
         * Sets the relayer URL.
         *
         * @param value The relayer endpoint URL (null to disable)
         * @return This builder for chaining
         */
        fun relayerUrl(value: String?): Builder {
            relayerUrl = value
            return this
        }

        /**
         * Sets the indexer URL.
         *
         * @param value The indexer endpoint URL (null for the default indexer of testnet and mainnet)
         * @return This builder for chaining
         */
        fun indexerUrl(value: String?): Builder {
            indexerUrl = value
            return this
        }

        /**
         * Sets the WebAuthn provider.
         *
         * @param webauthnProvider The WebAuthn provider (null to disable passkey support)
         * @return This builder for chaining
         */
        fun webauthnProvider(webauthnProvider: WebAuthnProvider?) = apply { this.webauthnProvider = webauthnProvider }

        /**
         * Sets the storage adapter.
         *
         * @param storage The storage adapter for persisting credentials and sessions
         * @return This builder for chaining
         */
        fun storage(storage: StorageAdapter) = apply { this.storage = storage }

        /**
         * Sets the external wallet adapter.
         *
         * @param externalWallet The external wallet adapter (null to disable external signing)
         * @return This builder for chaining
         */
        fun externalWallet(externalWallet: ExternalWalletAdapter?) = apply { this.externalWallet = externalWallet }

        /**
         * Sets the Ed25519 external-signer adapter used by [OZSmartAccountKit.externalSigners]
         * for the out-of-process Ed25519 signing path.
         *
         * @param value The Ed25519 external-signer adapter, or null to disable the adapter path.
         * @return This builder for chaining.
         */
        fun externalEd25519Adapter(value: OZExternalEd25519SignerAdapter?): Builder {
            externalEd25519Adapter = value
            return this
        }

        /**
         * Sets the maximum context rule ID to scan when iterating rules.
         *
         * @param value The maximum scan ID (default 50)
         * @return This builder for chaining
         */
        fun maxContextRuleScanId(value: UInt): Builder {
            maxContextRuleScanId = value
            return this
        }

        /**
         * Sets the policies installed on the new wallet's default context rule at deploy time.
         *
         * @param value Policy install params keyed by policy contract address (C...); a per-call
         *   `policies` argument to createWallet/deployPendingCredential overrides this default.
         * @return This builder for chaining
         */
        fun defaultPolicies(value: Map<String, SCValXdr>): Builder {
            defaultPolicies = value
            return this
        }

        /**
         * Sets the credential arm used for delegated external-wallet auth entries.
         *
         * @param value True (the default) builds ADDRESS_V2 credentials, whose signed
         *   preimage carries the wallet address; false builds the legacy ADDRESS arm
         *   for wallet software that cannot sign the address-bound preimage type.
         * @return This builder for chaining
         */
        fun useUpgradedAuthForWalletSigners(value: Boolean): Builder {
            useUpgradedAuthForWalletSigners = value
            return this
        }

        /**
         * Sets the credential arm of the kit's internal simulations and of the
         * fundWallet source-account conversion.
         *
         * @param value True (the default) requests ADDRESS_V2 entries from simulation and
         *   converts funding source-account credentials to the ADDRESS_V2 arm; false requests
         *   legacy entries and converts to the legacy ADDRESS arm, for relayer services that
         *   cannot parse Protocol-27 auth XDR.
         * @return This builder for chaining
         */
        fun useUpgradedAuth(value: Boolean): Builder {
            useUpgradedAuth = value
            return this
        }

        /**
         * Sets the digest scheme of account builds by WASM hash.
         *
         * @param value Account WASM hashes (64-character hex, any case) mapped to the digest
         *   their `__check_auth` checks; see [OZSmartAccountConfig.authDigestSchemes]
         * @return This builder for chaining
         */
        fun authDigestSchemes(value: Map<String, AuthDigestScheme>): Builder {
            authDigestSchemes = value
            return this
        }

        /**
         * Sets the account builds the kit connects to.
         *
         * @param value The accepted WASM hashes; see [OZSmartAccountConfig.acceptedWasmHashes]
         * @return This builder for chaining
         */
        fun acceptedWasmHashes(value: List<String>): Builder {
            acceptedWasmHashes = value
            return this
        }

        /**
         * Sets the further deployers whose wallets the kit connects to by passkey.
         *
         * @param value Account (G...) addresses; see [OZSmartAccountConfig.acceptedDeployers]
         * @return This builder for chaining
         */
        fun acceptedDeployers(value: List<String>): Builder {
            acceptedDeployers = value
            return this
        }

        /**
         * Sets the account builds a wallet may have been created with.
         *
         * @param value The accepted birth WASM hashes; see [OZSmartAccountConfig.acceptedBirthWasmHashes]
         * @return This builder for chaining
         */
        fun acceptedBirthWasmHashes(value: List<String>): Builder {
            acceptedBirthWasmHashes = value
            return this
        }

        /**
         * Sets the constructor policy maps accepted besides the default policies.
         *
         * @param value Policy maps in the form of `defaultPolicies`; see
         *   [OZSmartAccountConfig.acceptedPolicySets]
         * @return This builder for chaining
         */
        fun acceptedPolicySets(value: List<Map<String, SCValXdr>>): Builder {
            acceptedPolicySets = value
            return this
        }

        /**
         * Sets the Horizon server for creation transactions.
         *
         * @param value The Horizon source; see [OZSmartAccountConfig.horizonUrl]
         * @return This builder for chaining
         */
        fun horizonUrl(value: OZHorizonUrl): Builder {
            horizonUrl = value
            return this
        }

        /**
         * Builds the OZSmartAccountConfig.
         *
         * @return A new OZSmartAccountConfig instance
         * @throws ConfigurationException if validation fails
         */
        fun build(): OZSmartAccountConfig {
            return OZSmartAccountConfig(
                rpcUrl = rpcUrl,
                networkPassphrase = networkPassphrase,
                accountWasmHash = accountWasmHash,
                webauthnVerifierAddress = webauthnVerifierAddress,
                deployerKeypair = deployerKeypair,
                sessionExpiryMs = sessionExpiryMs,
                signatureExpirationLedgers = signatureExpirationLedgers,
                timeoutInSeconds = timeoutInSeconds,
                relayerUrl = relayerUrl,
                indexerUrl = indexerUrl,
                webauthnProvider = webauthnProvider,
                storage = storage,
                externalWallet = externalWallet,
                externalEd25519Adapter = externalEd25519Adapter,
                maxContextRuleScanId = maxContextRuleScanId,
                defaultPolicies = defaultPolicies,
                useUpgradedAuthForWalletSigners = useUpgradedAuthForWalletSigners,
                useUpgradedAuth = useUpgradedAuth,
                authDigestSchemes = authDigestSchemes,
                acceptedWasmHashes = acceptedWasmHashes,
                deployerSigner = deployerSigner,
                acceptedDeployers = acceptedDeployers,
                acceptedBirthWasmHashes = acceptedBirthWasmHashes,
                acceptedPolicySets = acceptedPolicySets,
                horizonUrl = horizonUrl
            )
        }
    }
}

/**
 * The Horizon server a kit reads a wallet's creation transaction from; see
 * [OZSmartAccountConfig.horizonUrl].
 */
sealed interface OZHorizonUrl {
    /** SDF's Horizon on testnet and mainnet; no Horizon server on other networks. */
    data object NetworkDefault : OZHorizonUrl

    /** No Horizon server: creation transactions are read from the RPC only. */
    data object Disabled : OZHorizonUrl

    /**
     * The Horizon server at [url], which must use HTTPS (or http://localhost for development)
     * and include a host.
     *
     * @property url The Horizon base URL
     */
    data class Custom(val url: String) : OZHorizonUrl
}

/** A deployer that signs deployment authorizations and never sources or pays a transaction. */
internal enum class SignOnlyDeployer(val description: String, val reason: String) {
    SHARED("the shared default deployer", "its signing key is public"),
    SIGNER("the `deployerSigner` deployer", "it only signs deployment authorizations")
}
