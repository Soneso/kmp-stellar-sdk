//
//  OZExternalSignerManager.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.smartaccount.oz

import com.soneso.stellar.sdk.SecretSeedRedaction
import com.soneso.stellar.sdk.smartaccount.core.*

import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.crypto.getSha256Crypto
import com.soneso.stellar.sdk.platformSynchronized
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.cancellation.CancellationException

// MARK: - Ed25519 Adapter Interface

/**
 * Adapter for out-of-process Ed25519 signing sources.
 *
 * Implement this interface to plug in a hardware wallet, remote signing service, or any
 * other signing backend into the multi-signer pipeline. The manager consults the adapter
 * before falling back to its in-memory keypair registry (adapter-first precedence rule).
 *
 * Example:
 * ```kotlin
 * class MyHardwareAdapter : OZExternalEd25519SignerAdapter {
 *     override fun canSignFor(verifierAddress: String, publicKey: ByteArray): Boolean =
 *         hardwareWallet.hasSigner(publicKey)
 *
 *     override suspend fun signAuthDigest(authDigest: ByteArray, publicKey: ByteArray): ByteArray =
 *         hardwareWallet.sign(authDigest, publicKey)
 * }
 *
 * val manager = OZExternalSignerManager(
 *     networkPassphrase = "...",
 *     ed25519Adapter = MyHardwareAdapter()
 * )
 * ```
 */
interface OZExternalEd25519SignerAdapter {
    /**
     * Returns whether this adapter can produce an Ed25519 signature for the given
     * verifier-contract address and public-key pair.
     *
     * Called before the in-memory keypair registry is consulted. When this method returns
     * `true`, the adapter must be able to fulfil a subsequent [signAuthDigest] call for
     * the same key without error.
     *
     * @param verifierAddress The C-strkey of the Ed25519 verifier contract identifying
     *   the on-chain signer slot.
     * @param publicKey The 32-byte Ed25519 public key identifying the signer slot.
     * @return `true` when the adapter can sign for this `(verifierAddress, publicKey)` pair.
     */
    fun canSignFor(verifierAddress: String, publicKey: ByteArray): Boolean

    /**
     * Produces a 64-byte Ed25519 signature over [authDigest].
     *
     * Called by the multi-signer pipeline when [canSignFor] returned `true` for the same
     * key pair. The pipeline locally verifies the returned signature before incorporating
     * it into the authorization payload.
     *
     * @param authDigest The 32-byte digest to sign, of the scheme the wallet's code checks
     *   ([com.soneso.stellar.sdk.smartaccount.core.AuthDigestScheme]):
     *   `SHA-256(signaturePayload || contextRuleIds.toXDR())` for stellar-accounts 0.7 and
     *   `SHA-256(XDR(AuthDigestPreimage))`, which also binds the smart account address, for
     *   stellar-accounts 0.8.0.
     * @param publicKey The 32-byte Ed25519 public key that identifies which key to sign with.
     * @return The 64-byte raw Ed25519 signature over [authDigest].
     */
    suspend fun signAuthDigest(authDigest: ByteArray, publicKey: ByteArray): ByteArray
}

/** Size in bytes of the SHA-256 auth digest an Ed25519 signer signs. */
private const val AUTH_DIGEST_SIZE = 32

// MARK: - Ed25519 Storage Key

/**
 * Composite key for the Ed25519 signer registry.
 *
 * Stores the public key as a hex string so that standard [Map] equality (string equality)
 * gives content-based semantics without a custom equals/hashCode per lookup. Two entries
 * with the same public key but different verifier addresses are distinct on-chain signers
 * and must be stored as separate entries, mirroring the on-chain
 * `External(verifierAddress, publicKey)` signer identity.
 */
private data class Ed25519SignerKey(
    val verifierAddress: String,
    val publicKeyHex: String,
)

// MARK: - External Signer Type

/**
 * The type of an external signer managed by [OZExternalSignerManager].
 */
enum class ExternalSignerType {
    /**
     * Ed25519 keypair-based signer. Stored in memory only, never persisted.
     */
    KEYPAIR,

    /**
     * External wallet signer (e.g., Freighter, LOBSTR). The connection is
     * owned and surfaced by the configured [ExternalWalletAdapter].
     */
    WALLET
}

// MARK: - External Signer Info

/**
 * Information about a managed external signer.
 *
 * Represents either a keypair-based signer (in-memory Ed25519 key) or a wallet-based
 * signer (external wallet connection). Used by [OZExternalSignerManager.getAll] and
 * [OZExternalSignerManager.get] to report signer details.
 *
 * Example:
 * ```kotlin
 * val signers = manager.getAll()
 * for (signer in signers) {
 *     println("${signer.address} (${signer.type})")
 *     if (signer.type == ExternalSignerType.WALLET) {
 *         println("  Wallet: ${signer.walletName}")
 *     }
 * }
 * ```
 *
 * @property address The Stellar G-address of the signer
 * @property type Whether this signer is a keypair or wallet
 * @property walletName Human-readable wallet name (only for WALLET type)
 * @property walletId Wallet identifier (only for WALLET type)
 */
data class ExternalSignerInfo(
    val address: String,
    val type: ExternalSignerType,
    val walletName: String? = null,
    val walletId: String? = null
)

// MARK: - External Signer Manager

/**
 * Manager for external (non-passkey) signers for multi-signature smart account operations.
 *
 * A public suspend call whose coroutine is cancelled ends with
 * [kotlin.coroutines.cancellation.CancellationException].
 *
 * OZExternalSignerManager provides a unified interface for managing Stellar account signers
 * that originate from Ed25519 secret keys or external wallet connections (e.g., Freighter,
 * LOBSTR). It supports two methods of adding signers:
 *
 * 1. **Keypair signers** (via [addFromSecret]): Created from a raw Ed25519 secret key.
 *    These are held in memory only and are never persisted to storage. The secret key
 *    material is accessible only through the in-memory KeyPair instance.
 *
 * 2. **Wallet signers**: Connected through an [ExternalWalletAdapter]. The adapter owns the
 *    connection lifecycle (e.g., WalletConnect sessions) and surfaces live connections via
 *    [ExternalWalletAdapter.getConnectedWallets]; the manager delegates signing to it.
 *
 * Thread Safety:
 * The in-memory signer registries are protected by a non-suspending platform lock so they
 * can also be cleared from non-suspend teardown paths ([OZSmartAccountKit.close]). Public
 * methods can be safely called from any coroutine context.
 *
 * Example usage:
 * ```kotlin
 * val manager = OZExternalSignerManager(
 *     networkPassphrase = "Test SDF Network ; September 2015",
 *     walletAdapter = myWalletAdapter
 * )
 *
 * // Add from secret key (memory-only)
 * val address = manager.addFromSecret("SCZANGBA5YHT...")
 * println("Added keypair signer: $address")
 *
 * // Check signing capability
 * if (manager.canSignFor("GABC...")) {
 *     val result = manager.signAuthEntry("GABC...", preimageXdr)
 *     println("Signed by: ${result.signerAddress}")
 * }
 *
 * // List all signers
 * val signers = manager.getAll()
 * ```
 *
 * @param networkPassphrase The Stellar network passphrase used when delegating to wallet adapters.
 * @param walletAdapter Optional wallet adapter backing the wallet (G-address) custody model.
 *   The SDK never sees the wallet's private key — signing is delegated out of process.
 * @param ed25519Adapter Optional adapter backing the Ed25519 adapter custody model. When set,
 *   it is consulted via [OZExternalEd25519SignerAdapter.canSignFor] before the in-memory
 *   Ed25519 keypair registry (adapter-first precedence rule). Set a concrete
 *   [OZExternalEd25519SignerAdapter] to route Ed25519 signing through a hardware wallet, HSM,
 *   or remote signing service; leave `null` to use only in-memory keypairs registered via
 *   [addEd25519FromRawKey].
 */
class OZExternalSignerManager(
    private val networkPassphrase: String,
    private val walletAdapter: ExternalWalletAdapter? = null,
    private val ed25519Adapter: OZExternalEd25519SignerAdapter? = null,
) {
    // MARK: - Internal State

    /**
     * Keypair-based signers keyed by G-address.
     * Memory-only, never persisted.
     */
    private val keypairSigners = mutableMapOf<String, KeyPair>()

    /**
     * Ed25519 keypairs keyed by `(verifierAddress, publicKeyHex)`. Memory-only, never persisted.
     * The composite key mirrors the on-chain `External(verifierAddress, publicKey)` signer identity.
     */
    private val ed25519Signers = mutableMapOf<Ed25519SignerKey, KeyPair>()

    /**
     * Non-suspending lock protecting [keypairSigners] and [ed25519Signers].
     *
     * A platform lock (rather than a coroutine Mutex) is used so the registries can be
     * cleared from the non-suspend [OZSmartAccountKit.close] via [clearInMemorySigners].
     * All critical sections are short, non-suspending map operations.
     */
    private val registryLock = Any()

    // MARK: - Wallet Adapter Access

    /**
     * Whether an external wallet adapter is configured.
     *
     * Returns true if the manager was initialized with a non-null [ExternalWalletAdapter].
     */
    val hasWalletAdapter: Boolean
        get() = walletAdapter != null

    // MARK: - Add Signers

    /**
     * Adds an Ed25519 keypair signer from a raw secret key.
     *
     * Creates a [KeyPair] from the provided Stellar secret key (S...) and stores it
     * in memory. The keypair is never persisted to storage -- it is lost when the
     * application terminates or the manager is garbage collected.
     *
     * If a signer with the same G-address already exists (either keypair or wallet),
     * the keypair signer takes precedence and overwrites the existing entry.
     *
     * @param secretKey A valid Stellar secret key (S-address, 56 characters)
     * @return The derived G-address of the signer
     * @throws SignerException.Invalid if the secret key is invalid or keypair creation fails
     *
     * Example:
     * ```kotlin
     * val address = manager.addFromSecret("SCZANGBA5YHTNYVVV3C7CAZMTQDBJHJG6C34REYB6WBMG7CKKFJHYAEGQ")
     * println("Added signer: $address")
     * ```
     */
    suspend fun addFromSecret(secretKey: String): String = preserveCallerCancellation {
        addFromSecretInternal(secretKey)
    }

    private suspend fun addFromSecretInternal(secretKey: String): String {
        // Validate and create keypair
        val keypair: KeyPair = try {
            KeyPair.fromSecretSeed(secretKey)
        } catch (e: Exception) {
            throw SignerException.invalid(
                "Invalid secret key. Must be a valid Stellar secret key (S...): ${e.message}",
                e
            )
        }

        val address = keypair.getAccountId()

        platformSynchronized(registryLock) {
            keypairSigners[address] = keypair
        }

        return address
    }

    // MARK: - Query Signers

    /**
     * Checks if any managed signer can sign for the given address.
     *
     * Checks keypair signers first (O(1) map lookup), then delegates to the
     * wallet adapter's [ExternalWalletAdapter.canSignFor] if available.
     *
     * @param address The Stellar G-address to check
     * @return True if a keypair or connected wallet can sign for this address
     * @throws TransactionException.SigningFailed if the wallet adapter throws, with its exception
     *   as cause; a cancellation passes through
     *
     * Example:
     * ```kotlin
     * if (manager.canSignFor("GABC123...")) {
     *     println("Can sign for this address")
     * }
     * ```
     */
    suspend fun canSignFor(address: String): Boolean = preserveCallerCancellation {
        canSignForInternal(address)
    }

    private suspend fun canSignForInternal(address: String): Boolean {
        // Check keypair signers first
        val hasKeypair = platformSynchronized(registryLock) {
            keypairSigners.containsKey(address)
        }
        if (hasKeypair) return true

        // Check wallet adapter
        return walletAdapter != null && walletCanSignFor(walletAdapter, address)
    }

    /**
     * Gets information about a specific signer by address.
     *
     * Checks keypair signers first (takes precedence), then wallet signers.
     *
     * @param address The Stellar G-address to look up
     * @return The signer info, or null if no signer exists for this address
     *
     * Example:
     * ```kotlin
     * val info = manager.get("GABC123...")
     * if (info != null) {
     *     println("Signer type: ${info.type}")
     * }
     * ```
     */
    suspend fun get(address: String): ExternalSignerInfo? = preserveCallerCancellation {
        getInternal(address)
    }

    private suspend fun getInternal(address: String): ExternalSignerInfo? {
        // Check keypair signers
        val hasKeypair = platformSynchronized(registryLock) {
            keypairSigners.containsKey(address)
        }
        if (hasKeypair) {
            return ExternalSignerInfo(
                address = address,
                type = ExternalSignerType.KEYPAIR
            )
        }

        // Check wallet adapter
        if (walletAdapter != null) {
            val wallet = walletAdapter.getWalletForAddress(address)
            if (wallet != null) {
                return ExternalSignerInfo(
                    address = wallet.address,
                    type = ExternalSignerType.WALLET,
                    walletName = wallet.walletName,
                    walletId = wallet.walletId
                )
            }
        }

        return null
    }

    /**
     * Lists all managed external signers (both keypair and wallet).
     *
     * Keypair signers are listed first. If a G-address exists as both a keypair signer
     * and a wallet signer, only the keypair entry is returned (keypair takes precedence).
     *
     * @return List of all external signer info objects
     *
     * Example:
     * ```kotlin
     * val signers = manager.getAll()
     * for (signer in signers) {
     *     println("${signer.address} - ${signer.type}")
     * }
     * ```
     */
    suspend fun getAll(): List<ExternalSignerInfo> = preserveCallerCancellation {
        getAllInternal()
    }

    private suspend fun getAllInternal(): List<ExternalSignerInfo> {
        val signers = mutableListOf<ExternalSignerInfo>()

        // Add keypair signers (snapshot taken under the registry lock)
        val keypairAddresses: Set<String> = platformSynchronized(registryLock) {
            keypairSigners.keys.toSet()
        }
        for (address in keypairAddresses) {
            signers.add(
                ExternalSignerInfo(
                    address = address,
                    type = ExternalSignerType.KEYPAIR
                )
            )
        }

        // Add wallet signers (skip addresses already present as keypair)
        if (walletAdapter != null) {
            val wallets = walletAdapter.getConnectedWallets()
            for (wallet in wallets) {
                if (!keypairAddresses.contains(wallet.address)) {
                    signers.add(
                        ExternalSignerInfo(
                            address = wallet.address,
                            type = ExternalSignerType.WALLET,
                            walletName = wallet.walletName,
                            walletId = wallet.walletId
                        )
                    )
                }
            }
        }

        return signers
    }

    /**
     * Checks if any external signers are registered (keypair or wallet).
     *
     * @return True if at least one signer is managed
     */
    suspend fun hasSigners(): Boolean = preserveCallerCancellation {
        hasSignersInternal()
    }

    private suspend fun hasSignersInternal(): Boolean {
        val hasKeypairs = platformSynchronized(registryLock) {
            keypairSigners.isNotEmpty()
        }
        if (hasKeypairs) return true

        val walletCount = walletAdapter?.getConnectedWallets()?.size ?: 0
        return walletCount > 0
    }

    // MARK: - Sign Auth Entry

    /**
     * Signs an authorization entry preimage with the appropriate signer for the given address.
     *
     * For keypair signers, the preimage XDR is decoded, hashed (SHA-256), and signed directly
     * with the in-memory Ed25519 keypair. For wallet signers, the signing is delegated to
     * the [ExternalWalletAdapter.signAuthEntry] method.
     *
     * Keypair signers take precedence over wallet signers when both exist for the same address.
     *
     * This method does not check whether the entry changes the smart account; the signing pipelines
     * of the kit make that check.
     *
     * @param address The G-address identifying which signer to use
     * @param authEntry Base64-encoded HashIdPreimage XDR to sign
     * @return The signing result containing the base64-encoded signature and signer address
     * @throws SignerException.NotFound if no signer is available for the address
     * @throws TransactionException.SigningFailed if the signing operation fails, or with the
     *   adapter's exception as cause if a call to the wallet adapter throws; a cancellation passes
     *   through
     *
     * Example:
     * ```kotlin
     * val result = manager.signAuthEntry(
     *     address = "GABC123...",
     *     authEntry = preimageXdrBase64
     * )
     * println("Signature: ${result.signedAuthEntry}")
     * println("Signer: ${result.signerAddress}")
     * ```
     */
    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    suspend fun signAuthEntry(
        address: String,
        authEntry: String
    ): SignAuthEntryResult = preserveCallerCancellation {
        signAuthEntryInternal(address, authEntry)
    }

    private suspend fun signAuthEntryInternal(
        address: String,
        authEntry: String
    ): SignAuthEntryResult {
        // Try keypair signer first
        val keypair = platformSynchronized(registryLock) {
            keypairSigners[address]
        }

        if (keypair != null) {
            return signWithKeypair(keypair, authEntry, address)
        }

        // Try wallet adapter
        if (walletAdapter != null && walletCanSignFor(walletAdapter, address)) {
            val result = adapterCall("External wallet signing failed for ${SecretSeedRedaction.keyPositionText(address)}") {
                walletAdapter.signAuthEntry(
                    authEntry,
                    SignAuthEntryOptions(
                        networkPassphrase = networkPassphrase,
                        address = address
                    )
                )
            }

            return SignAuthEntryResult(
                signedAuthEntry = result.signedAuthEntry,
                signerAddress = result.signerAddress ?: address
            )
        }

        throw SignerException.notFound(SecretSeedRedaction.keyPositionText(address))
    }

    // MARK: - Remove Signers

    /**
     * Removes a signer by address.
     *
     * For keypair signers, removes the keypair from memory. For wallet signers,
     * calls [ExternalWalletAdapter.disconnectByAddress] to clean up the adapter's
     * runtime state. Both types are cleaned up if present.
     *
     * The in-memory keypair is removed even when the calling coroutine is already
     * cancelled, so signing secrets are released on cancelled cleanup paths. The
     * call still ends with [kotlin.coroutines.cancellation.CancellationException]
     * afterwards, stopping before disconnecting the external wallet adapter when
     * already cancelled.
     *
     * @param address The G-address of the signer to remove
     *
     * Example:
     * ```kotlin
     * manager.remove("GABC123...")
     * println("Signer removed")
     * ```
     */
    suspend fun remove(address: String) {
        // Remove from keypair signers before checking cancellation so in-memory signing
        // material is released even when the caller is cancelled.
        platformSynchronized(registryLock) {
            keypairSigners.remove(address)
        }

        // Disconnect from wallet adapter
        preserveCallerCancellation {
            walletAdapter?.disconnectByAddress(address)
        }
    }

    /**
     * Removes all signers.
     *
     * Clears all keypair signers and all Ed25519 registrations from memory and
     * disconnects all external wallets.
     *
     * All in-memory signing material is cleared even when the calling coroutine is
     * already cancelled, so signing secrets are released on cancelled cleanup paths.
     * The call still ends with [kotlin.coroutines.cancellation.CancellationException]
     * afterwards, stopping before disconnecting external wallets when already
     * cancelled.
     *
     * Example:
     * ```kotlin
     * manager.removeAll()
     * println("All signers removed")
     * ```
     */
    suspend fun removeAll() {
        // Clear in-memory signing material before checking cancellation so secrets are
        // released even when the caller is cancelled.
        clearInMemorySigners()

        // Disconnect all wallets
        preserveCallerCancellation {
            walletAdapter?.disconnect()
        }
    }

    /**
     * Removes the in-memory signing secrets: all keypair signers registered via
     * [addFromSecret] and all Ed25519 keypairs registered via [addEd25519FromRawKey].
     *
     * The external wallet adapter is left intact — unlike [removeAll], this does not
     * disconnect wallets. Called from [OZSmartAccountKit.close] so that raw key material
     * does not outlive the kit.
     */
    internal fun clearInMemorySigners() {
        platformSynchronized(registryLock) {
            keypairSigners.clear()
            ed25519Signers.clear()
        }
    }

    // MARK: - Ed25519 Methods

    /**
     * Registers an Ed25519 signing keypair derived from raw 32-byte secret key material
     * and stores it in memory under the composite `(verifierAddress, publicKey)` key.
     * The keypair is never persisted to storage and is lost when the application terminates.
     *
     * If a keypair is already registered for the same `(verifierAddress, publicKey)` pair
     * it is silently overwritten.
     *
     * [secretKeyBytes] must be exactly 32 bytes — the raw Ed25519 seed. This is not a
     * Stellar S-strkey; it is the raw seed material. For hardware wallets, HSMs, or remote
     * signing services, supply an [OZExternalEd25519SignerAdapter] at construction instead —
     * the raw secret never enters process memory.
     *
     * [verifierAddress] is the C-strkey of the Ed25519 verifier contract under which the
     * signer is registered on-chain.
     *
     * @param secretKeyBytes The 32-byte raw Ed25519 seed.
     * @param verifierAddress The C-strkey of the Ed25519 verifier contract.
     * @return The derived 32-byte Ed25519 public key.
     * @throws ValidationException.InvalidInput when [secretKeyBytes] is not exactly 32 bytes.
     * @throws SignerException.Invalid when keypair construction fails.
     */
    suspend fun addEd25519FromRawKey(secretKeyBytes: ByteArray, verifierAddress: String): ByteArray = preserveCallerCancellation {
        addEd25519FromRawKeyInternal(secretKeyBytes, verifierAddress)
    }

    private suspend fun addEd25519FromRawKeyInternal(secretKeyBytes: ByteArray, verifierAddress: String): ByteArray {
        if (secretKeyBytes.size != SmartAccountConstants.ED25519_SECRET_KEY_SIZE) {
            throw ValidationException.invalidInput(
                "secretKeyBytes",
                "Ed25519 secret key seed must be exactly ${SmartAccountConstants.ED25519_SECRET_KEY_SIZE} bytes, " +
                    "got ${secretKeyBytes.size}"
            )
        }

        val keypair: KeyPair = try {
            KeyPair.fromSecretSeed(secretKeyBytes)
        } catch (e: Exception) {
            throw SignerException.invalid(
                "Failed to construct Ed25519 keypair from provided secret key bytes: ${e.message}",
                e
            )
        }

        val publicKey = keypair.getPublicKey()
        val storeKey = Ed25519SignerKey(
            verifierAddress = verifierAddress,
            publicKeyHex = Util.bytesToHex(publicKey)
        )

        platformSynchronized(registryLock) {
            ed25519Signers[storeKey] = keypair
        }

        return publicKey
    }

    /**
     * Returns whether a signing source is available for the given Ed25519 signer.
     *
     * Checks the adapter first (adapter-first precedence rule). When the adapter returns
     * `true` for [OZExternalEd25519SignerAdapter.canSignFor], this method returns `true`
     * without consulting the in-memory registry. Falls back to checking whether an
     * in-memory keypair is registered for `(verifierAddress, publicKey)`.
     *
     * @param verifierAddress The C-strkey of the Ed25519 verifier contract.
     * @param publicKey The 32-byte Ed25519 public key identifying the signer slot.
     * @return `true` when a signing source is available for this signer.
     * @throws TransactionException.SigningFailed if the adapter throws, with its exception as
     *   cause; a cancellation passes through
     */
    fun canSignEd25519For(verifierAddress: String, publicKey: ByteArray): Boolean {
        val adapter = ed25519Adapter
        if (adapter != null && ed25519AdapterCanSignFor(adapter, verifierAddress, publicKey)) {
            return true
        }
        val storeKey = Ed25519SignerKey(
            verifierAddress = verifierAddress,
            publicKeyHex = Util.bytesToHex(publicKey)
        )
        return platformSynchronized(registryLock) {
            ed25519Signers.containsKey(storeKey)
        }
    }

    /**
     * Produces a 64-byte Ed25519 signature over [authDigest].
     *
     * Resolves the signing source using the adapter-first precedence rule: the adapter is
     * consulted first via [OZExternalEd25519SignerAdapter.canSignFor]. If the adapter claims
     * it can sign, it is invoked via [OZExternalEd25519SignerAdapter.signAuthDigest]. Otherwise
     * the in-memory keypair registry is used. Throws when neither source is available.
     *
     * The registry lock is never held while the adapter's
     * [OZExternalEd25519SignerAdapter.signAuthDigest] is awaited, preventing deadlock with
     * adapters that may call back into the manager.
     *
     * This method does not check whether the entry changes the smart account; the signing pipelines
     * of the kit make that check. It does not verify the signature; the multi-signer submission
     * does.
     *
     * @param verifierAddress The C-strkey of the Ed25519 verifier contract.
     * @param publicKey The 32-byte Ed25519 public key identifying the signer slot.
     * @param authDigest The 32-byte auth digest to sign.
     * @return The 64-byte raw Ed25519 signature over [authDigest].
     * @throws ValidationException.InvalidInput when [authDigest] is not 32 bytes, checked before
     *   the adapter is called, or when no signing source is registered.
     * @throws TransactionException.SigningFailed when the in-memory keypair fails, when the
     *   adapter returns a signature that is not 64 bytes, or with the adapter's exception as cause
     *   when an adapter call throws; a cancellation passes through.
     */
    suspend fun signEd25519AuthDigest(
        verifierAddress: String,
        publicKey: ByteArray,
        authDigest: ByteArray,
    ): ByteArray = preserveCallerCancellation {
        signEd25519AuthDigestInternal(verifierAddress, publicKey, authDigest)
    }

    private suspend fun signEd25519AuthDigestInternal(
        verifierAddress: String,
        publicKey: ByteArray,
        authDigest: ByteArray
    ): ByteArray {
        if (authDigest.size != AUTH_DIGEST_SIZE) {
            throw ValidationException.invalidInput(
                "authDigest",
                "Auth digest must be exactly $AUTH_DIGEST_SIZE bytes, got ${authDigest.size}"
            )
        }
        val adapter = ed25519Adapter

        if (adapter != null && ed25519AdapterCanSignFor(adapter, verifierAddress, publicKey)) {
            // The registry lock is NOT held during the adapter await — the adapter may take
            // several seconds (e.g. user confirmation on a hardware device) and may itself call
            // back into this manager. Holding the lock across the suspend point would deadlock.
            val verifier = SecretSeedRedaction.keyPositionText(verifierAddress)
            val rawSignature = adapterCall("Ed25519 adapter signing failed for verifier $verifier") {
                adapter.signAuthDigest(authDigest, publicKey)
            }
            if (rawSignature.size != SmartAccountConstants.ED25519_SIGNATURE_SIZE) {
                throw TransactionException.signingFailed(
                    "Ed25519 adapter signature for verifier $verifier must be exactly " +
                        "${SmartAccountConstants.ED25519_SIGNATURE_SIZE} bytes, got ${rawSignature.size}"
                )
            }
            return rawSignature
        }

        val storeKey = Ed25519SignerKey(
            verifierAddress = verifierAddress,
            publicKeyHex = Util.bytesToHex(publicKey)
        )
        val keypair = platformSynchronized(registryLock) { ed25519Signers[storeKey] }

        if (keypair == null) {
            val prefix = SecretSeedRedaction.seedKind(verifierAddress)
                ?: (verifierAddress.take(SmartAccountConstants.ADDRESS_PREFIX_LENGTH) + "...")
            throw ValidationException.invalidInput(
                "selectedSigners",
                "Ed25519 signer (verifier=$prefix) has no registered keypair or adapter. " +
                    "Register an in-memory key via kit.externalSigners.addEd25519FromRawKey(...), " +
                    "or supply config.externalEd25519Adapter when constructing the kit."
            )
        }

        if (!keypair.canSign()) {
            throw TransactionException.signingFailed(
                "Ed25519 keypair for verifier $verifierAddress is public-only and cannot sign"
            )
        }

        return keypair.sign(authDigest)
    }

    /**
     * Removes a registered Ed25519 signer from the in-memory registry.
     *
     * Clears the keypair stored under `(verifierAddress, publicKey)`. No-op when no keypair
     * is registered for that pair. The adapter is not affected by this call.
     *
     * The in-memory keypair is removed even when the calling coroutine is already
     * cancelled, so signing secrets are released on cancelled cleanup paths. The
     * call still ends with [kotlin.coroutines.cancellation.CancellationException]
     * afterwards.
     *
     * @param verifierAddress The C-strkey of the Ed25519 verifier contract.
     * @param publicKey The 32-byte Ed25519 public key identifying the signer slot to remove.
     */
    suspend fun removeEd25519(verifierAddress: String, publicKey: ByteArray) {
        val storeKey = Ed25519SignerKey(
            verifierAddress = verifierAddress,
            publicKeyHex = Util.bytesToHex(publicKey)
        )
        platformSynchronized(registryLock) {
            ed25519Signers.remove(storeKey)
        }
        currentCoroutineContext().ensureActive()
    }

    // MARK: - Private Signing Helpers

    private fun walletCanSignFor(adapter: ExternalWalletAdapter, address: String): Boolean =
        adapterCall("External wallet canSignFor failed for ${SecretSeedRedaction.keyPositionText(address)}") {
            adapter.canSignFor(address)
        }

    private fun ed25519AdapterCanSignFor(
        adapter: OZExternalEd25519SignerAdapter,
        verifierAddress: String,
        publicKey: ByteArray
    ): Boolean = adapterCall(
        "Ed25519 adapter canSignFor failed for verifier ${SecretSeedRedaction.keyPositionText(verifierAddress)}"
    ) {
        adapter.canSignFor(verifierAddress, publicKey)
    }

    /**
     * Runs a call of an adapter. An exception it throws becomes [TransactionException.SigningFailed]
     * with [failure], its message and the exception as cause; a cancellation passes through.
     */
    private inline fun <T> adapterCall(failure: String, call: () -> T): T = try {
        call()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw TransactionException.signingFailed("$failure: ${e.message}", e)
    }

    /**
     * Signs an auth entry preimage with an Ed25519 keypair.
     *
     * Decodes the base64-encoded HashIdPreimage XDR, computes its SHA-256 hash,
     * signs the hash with the keypair, and returns the base64-encoded signature.
     */
    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    private suspend fun signWithKeypair(
        keypair: KeyPair,
        preimageXdrBase64: String,
        address: String
    ): SignAuthEntryResult {
        // Decode the base64 preimage
        val preimageXdrBytes: ByteArray = try {
            kotlin.io.encoding.Base64.decode(preimageXdrBase64)
        } catch (e: Exception) {
            throw TransactionException.signingFailed(
                "Failed to decode base64 auth entry preimage: ${e.message}",
                e
            )
        }

        // Hash the preimage XDR bytes
        val payload: ByteArray = try {
            getSha256Crypto().hash(preimageXdrBytes)
        } catch (e: Exception) {
            throw TransactionException.signingFailed(
                "Failed to hash auth entry preimage: ${e.message}",
                e
            )
        }

        // Sign with keypair
        val signature: ByteArray = try {
            keypair.sign(payload)
        } catch (e: Exception) {
            throw TransactionException.signingFailed(
                "Ed25519 signing failed for $address: ${e.message}",
                e
            )
        }

        // Encode signature to base64
        val signatureBase64 = kotlin.io.encoding.Base64.encode(signature)

        return SignAuthEntryResult(
            signedAuthEntry = signatureBase64,
            signerAddress = address
        )
    }
}
