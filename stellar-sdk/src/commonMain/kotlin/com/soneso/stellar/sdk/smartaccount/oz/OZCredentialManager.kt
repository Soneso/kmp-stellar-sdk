//
//  OZCredentialManager.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.smartaccount.oz
import com.soneso.stellar.sdk.SecretSeedRedaction
import com.soneso.stellar.sdk.smartaccount.core.*
import com.soneso.stellar.sdk.currentTimeMillis
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.scval.Scv
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Manages the lifecycle of smart account credentials.
 *
 * A public suspend call whose coroutine is cancelled ends with
 * [kotlin.coroutines.cancellation.CancellationException].
 *
 * OZCredentialManager provides operations for creating, querying, updating, and deleting
 * stored credentials. It handles credential deployment state transitions and ensures
 * data integrity through validation and error handling.
 *
 * Credential State Machine:
 * ```
 * pending --[confirmed creation or verified connect]--> deployed (approved, birthWasmHash set)
 * pending --[failure before sending, or on-chain failure at an empty address]--> failed (deploymentError set)
 * pending --[sent creation with unknown outcome]--> pending (hash set)
 * pending --[sync discovers contract on-chain]--> credential DELETED from storage
 * failed  --[deleteCredential]--> credential DELETED from storage
 * ```
 *
 * An approved record lets later connects on this device skip the creation history. Failed
 * deployments can be retried with [OZWalletOperations.deployPendingCredential].
 *
 * Thread Safety:
 * All operations delegate to the StorageAdapter, which is responsible for thread-safety.
 *
 * Example usage:
 * ```kotlin
 * val manager = kit.credentialManager
 *
 * // Get all credentials
 * val all = manager.getAllCredentials()
 *
 * // Get pending and failed credentials
 * val pending = manager.getPendingCredentials()
 *
 * // Sync a credential with on-chain state (deletes if deployed)
 * val isDeployed = manager.sync(credentialId = "base64url-id")
 *
 * // Delete a pending credential
 * manager.deleteCredential(credentialId = "base64url-id")
 * ```
 */
class OZCredentialManager internal constructor(
    private val kit: OZSmartAccountKit
) {
    /**
     * Storage adapter for credential persistence.
     */
    private val storage: StorageAdapter
        get() = kit.getStorage()

    // MARK: - Public API

    /**
     * Creates a new pending credential in storage.
     *
     * The credential is created with:
     * - deploymentStatus: PENDING
     * - isPrimary: false (set to true by wallet creation flow)
     * - createdAt: current timestamp
     *
     * Validation:
     * - Public key must be an uncompressed secp256r1 key on the curve (65 bytes, 0x04 prefix)
     * - Credential ID must be non-empty base64url; it is stored in its unpadded form
     * - Credential ID must be unique (no existing credential with same ID)
     *
     * @param credentialId The Base64URL-encoded credential ID (must be unique and non-empty)
     * @param publicKey The uncompressed secp256r1 public key (65 bytes, 0x04 prefix)
     * @param contractId The smart account contract address (C-address)
     * @param nickname Optional user-friendly display name for the credential
     * @param transports Authenticator transport hints (e.g., "usb", "nfc", "ble", "internal")
     * @param deviceType Authenticator device type ("singleDevice" or "multiDevice")
     * @param backedUp Whether the passkey is backed up or synced
     * @return The newly created credential
     * @throws ValidationException.InvalidInput if validation fails
     * @throws CredentialException.AlreadyExists if a credential with the same ID exists
     * @throws StorageException.WriteFailed if saving fails
     *
     * Example:
     * ```kotlin
     * val credential = manager.createPendingCredential(
     *     credentialId = "abc123",
     *     publicKey = publicKeyData,
     *     contractId = "CBCD1234...",
     *     nickname = "Alice",
     *     transports = listOf("internal"),
     *     deviceType = "multiDevice",
     *     backedUp = true
     * )
     * println("Created credential: ${credential.credentialId}")
     * ```
     */
    suspend fun createPendingCredential(
        credentialId: String,
        publicKey: ByteArray,
        contractId: String,
        nickname: String? = null,
        transports: List<String>? = null,
        deviceType: String? = null,
        backedUp: Boolean? = null
    ): StoredCredential = preserveCallerCancellation {
        createPendingCredentialInternal(credentialId, publicKey, contractId, nickname, transports, deviceType, backedUp)
    }

    /**
     * Creates a pending credential as [createPendingCredential] does; [isPrimary] marks the
     * passkey that creates its wallet, written in the same save.
     */
    internal suspend fun createPendingCredentialInternal(
        credentialId: String,
        publicKey: ByteArray,
        contractId: String,
        nickname: String?,
        transports: List<String>?,
        deviceType: String?,
        backedUp: Boolean?,
        isPrimary: Boolean = false
    ): StoredCredential {
        SmartAccountUtils.requireValidPublicKey(publicKey)
        val canonicalId = SmartAccountUtils.canonicalCredentialId(credentialId)

        if (readRecord(canonicalId) != null) {
            throw CredentialException.alreadyExists(canonicalId)
        }

        val credential = StoredCredential(
            credentialId = canonicalId,
            publicKey = publicKey,
            contractId = contractId,
            deploymentStatus = CredentialDeploymentStatus.PENDING,
            isPrimary = isPrimary,
            createdAt = currentTimeMillis(),
            nickname = nickname,
            transports = transports,
            deviceType = deviceType,
            backedUp = backedUp
        )

        currentCoroutineContext().ensureActive()
        writeRecord(credential, paddedId = null)
        return credential
    }

    /**
     * Saves a credential to storage.
     *
     * Saves a credential directly to storage with PENDING deployment status and
     * isPrimary = false. Unlike [createPendingCredential], this does not set deployment
     * metadata (transports, deviceType, backedUp). An existing record of the credential is
     * replaced, unless it is approved: a record with status
     * [CredentialDeploymentStatus.DEPLOYED] and a [StoredCredential.birthWasmHash] holds this
     * device's verification of its wallet, which a public writer does not overwrite.
     *
     * Validates that credentialId is non-empty base64url, stored in its unpadded form, and that
     * publicKey is an uncompressed secp256r1 key on the curve. A null [contractId] is stored as an
     * empty string.
     *
     * @param credentialId The Base64URL-encoded credential ID (must not be empty)
     * @param publicKey The uncompressed secp256r1 public key (65 bytes, 0x04 prefix)
     * @param nickname Optional user-friendly name for the credential
     * @param contractId Optional smart account contract address (C-address). Null is stored as empty string.
     * @return The saved credential
     * @throws ValidationException.InvalidInput if credentialId is not base64url or publicKey is
     *   not a valid key
     * @throws CredentialException.AlreadyExists if the stored record of the credential is approved
     * @throws StorageException.WriteFailed if saving fails
     *
     * Example:
     * ```kotlin
     * val credential = manager.saveCredential(
     *     credentialId = "abc123",
     *     publicKey = publicKeyData,
     *     nickname = "MacBook Pro",
     *     contractId = "CBCD1234..."
     * )
     * ```
     */
    suspend fun saveCredential(
        credentialId: String,
        publicKey: ByteArray,
        nickname: String? = null,
        contractId: String? = null
    ): StoredCredential = preserveCallerCancellation {
        saveCredentialInternal(credentialId, publicKey, nickname, contractId)
    }

    private suspend fun saveCredentialInternal(
        credentialId: String,
        publicKey: ByteArray,
        nickname: String?,
        contractId: String?
    ): StoredCredential {
        val canonicalId = SmartAccountUtils.canonicalCredentialId(credentialId)
        SmartAccountUtils.requireValidPublicKey(publicKey)

        val existing = readRecord(canonicalId)
        if (existing != null && existing.credential.isApproved) {
            throw CredentialException.AlreadyExists(
                "Credential $canonicalId holds this device's approval of wallet " +
                    "${existing.credential.contractId}; saveCredential does not overwrite it"
            )
        }

        val credential = StoredCredential(
            credentialId = canonicalId,
            publicKey = publicKey,
            contractId = contractId ?: "",
            nickname = nickname,
            createdAt = currentTimeMillis(),
            deploymentStatus = CredentialDeploymentStatus.PENDING
        )
        writeRecord(credential, existing?.paddedId)
        return credential
    }

    /**
     * Syncs a credential with on-chain state.
     *
     * Checks whether the smart account contract for this credential exists on-chain
     * by querying the contract instance via Soroban RPC. If the contract exists, the
     * credential is deleted from storage (deployment is confirmed) and the method
     * returns true. If the contract does not exist, or if the on-chain check fails
     * (e.g., network error, storage deletion failure), the method returns false.
     *
     * This is essential for the pending credentials workflow: when a deployment
     * transaction is submitted but the app closes before confirmation, sync() allows
     * the app to discover on next launch whether the deployment actually succeeded.
     *
     * @param credentialId The ID of the credential to sync
     * @return true if the contract exists on-chain (credential was deployed), false otherwise
     * @throws ValidationException.InvalidInput if credentialId is empty or not base64url
     * @throws CredentialException.NotFound if the credential does not exist in storage
     * @throws StorageException.ReadFailed if reading the credential fails
     *
     * Example:
     * ```kotlin
     * val isDeployed = manager.sync(credentialId = "abc123")
     * if (isDeployed) {
     *     println("Contract is deployed on-chain, credential removed from storage")
     * } else {
     *     println("Contract not yet deployed, credential still pending")
     * }
     * ```
     */
    suspend fun sync(credentialId: String): Boolean = preserveCallerCancellation {
        syncInternal(credentialId)
    }

    private suspend fun syncInternal(credentialId: String): Boolean {
        val found = readRecord(SmartAccountUtils.canonicalCredentialId(credentialId))
            ?: throw CredentialException.notFound(credentialId)
        val credential = found.credential

        val contractAddress = credential.contractId
        if (contractAddress.isNullOrEmpty()) {
            return false
        }

        // Check on-chain contract existence via getContractData
        return try {
            val result = kit.sorobanServer.getContractData(
                contractId = contractAddress,
                key = Scv.toLedgerKeyContractInstance(),
                durability = SorobanServer.Durability.PERSISTENT
            )
            if (result != null) {
                // Contract exists on-chain -- remove credential from storage
                currentCoroutineContext().ensureActive()
                deleteRecord(found)
                true
            } else {
                false
            }
        } catch (e: Exception) {
            // Contract does not exist or RPC error -- treat as not deployed
            false
        }
    }

    /**
     * Syncs all stored credentials with on-chain state.
     *
     * Iterates through all stored credentials and checks each one against on-chain
     * state. Deployed credentials are removed from storage. Returns a summary of
     * deployment statuses.
     *
     * @return A [SyncResult] containing counts of deployed, pending, and failed credentials
     * @throws StorageException.ReadFailed if reading credentials fails
     *
     * Example:
     * ```kotlin
     * val result = manager.syncAll()
     * println("Deployed: ${result.deployed}, Pending: ${result.pending}, Failed: ${result.failed}")
     * ```
     */
    suspend fun syncAll(): SyncResult = preserveCallerCancellation {
        syncAllInternal()
    }

    private suspend fun syncAllInternal(): SyncResult {
        val all = try {
            storage.getAll()
        } catch (e: StorageException) {
            throw e
        } catch (e: Exception) {
            throw StorageException.readFailed(
                key = "all",
                cause = e
            )
        }

        var deployed = 0
        var pending = 0
        var failed = 0

        for (credential in all) {
            val exists = try {
                sync(credential.credentialId)
            } catch (e: CredentialException) {
                // Credential may have been deleted by a previous sync in this loop
                false
            }

            if (exists) {
                deployed++
            } else if (credential.deploymentStatus == CredentialDeploymentStatus.FAILED) {
                failed++
            } else {
                pending++
            }
        }

        return SyncResult(deployed = deployed, pending = pending, failed = failed)
    }

    /**
     * Deletes a pending credential from storage.
     *
     * Before deleting, checks whether the contract exists on-chain by calling [sync].
     * If the contract is already deployed, the deletion is rejected because the wallet
     * exists on-chain and the credential has already been removed by sync.
     *
     * @param credentialId The ID of the credential to delete
     * @throws ValidationException.InvalidInput if credentialId is empty or not base64url
     * @throws CredentialException.NotFound if the credential does not exist
     * @throws CredentialException.Invalid if the credential is already deployed on-chain
     * @throws StorageException.WriteFailed if deletion fails
     *
     * Example:
     * ```kotlin
     * manager.deleteCredential(credentialId = "abc123")
     * ```
     */
    suspend fun deleteCredential(credentialId: String) = preserveCallerCancellation {
        deleteCredentialInternal(credentialId)
    }

    private suspend fun deleteCredentialInternal(credentialId: String) {
        val canonicalId = SmartAccountUtils.canonicalCredentialId(credentialId)
        // Verify credential exists before sync
        val found = readRecord(canonicalId) ?: throw CredentialException.notFound(credentialId)

        // Check on-chain status -- if deployed, sync removes it and we throw
        val isDeployed = sync(canonicalId)
        if (isDeployed) {
            throw CredentialException.invalid(
                "Cannot delete a deployed credential. The wallet exists on-chain."
            )
        }

        deleteRecord(found)

        // Emit credential deleted event
        kit.events.emit(SmartAccountEvent.CredentialDeleted(credentialId = canonicalId))
    }

    /**
     * Retrieves a credential by its ID.
     *
     * @param credentialId The credential ID to look up
     * @return The stored credential, or null if not found
     * @throws ValidationException.InvalidInput if credentialId is empty or not base64url
     * @throws StorageException.ReadFailed if reading fails
     *
     * Example:
     * ```kotlin
     * val credential = manager.getCredential(credentialId = "abc123")
     * if (credential != null) {
     *     println("Found credential for contract: ${credential.contractId ?: "unknown"}")
     * } else {
     *     println("Credential not found")
     * }
     * ```
     */
    suspend fun getCredential(credentialId: String): StoredCredential? = preserveCallerCancellation {
        readRecord(SmartAccountUtils.canonicalCredentialId(credentialId))?.credential
    }

    /**
     * Retrieves all credentials associated with a specific contract.
     *
     * Returns credentials where the contractId matches the provided contract address.
     * Useful for finding all credentials (including failed deployments) for a wallet.
     *
     * @param contractId The contract address to filter by
     * @return List of credentials for this contract (empty if none found)
     * @throws StorageException.ReadFailed if reading fails
     *
     * Example:
     * ```kotlin
     * val credentials = manager.getCredentialsByContract(contractId = "CBCD1234...")
     * println("Found ${credentials.size} credential(s) for this contract")
     * ```
     */
    suspend fun getCredentialsByContract(contractId: String): List<StoredCredential> = preserveCallerCancellation {
        try {
            storage.getByContract(contractId)
        } catch (e: StorageException) {
            throw e
        } catch (e: Exception) {
            throw StorageException.readFailed(
                key = "contract:${SecretSeedRedaction.keyPositionText(contractId)}",
                cause = e
            )
        }
    }

    /**
     * Retrieves all stored credentials.
     *
     * Returns all credentials regardless of deployment status or contract address.
     * Useful for displaying all wallets or performing batch operations.
     *
     * @return List of all stored credentials (empty if none exist)
     * @throws StorageException.ReadFailed if reading fails
     *
     * Example:
     * ```kotlin
     * val allCredentials = manager.getAllCredentials()
     * println("Total credentials: ${allCredentials.size}")
     * ```
     */
    suspend fun getAllCredentials(): List<StoredCredential> = preserveCallerCancellation {
        try {
            storage.getAll()
        } catch (e: StorageException) {
            throw e
        } catch (e: Exception) {
            throw StorageException.readFailed(
                key = "all",
                cause = e
            )
        }
    }

    /**
     * Retrieves credentials for the currently connected wallet.
     *
     * Returns credentials where the contractId matches the kit's currently connected
     * contract ID. Returns an empty list if no wallet is connected.
     *
     * @return List of credentials for the connected wallet (empty if not connected or none found)
     * @throws StorageException.ReadFailed if reading fails
     *
     * Example:
     * ```kotlin
     * val walletCredentials = manager.getForConnectedWallet()
     * println("Found ${walletCredentials.size} credential(s) for current wallet")
     * ```
     */
    suspend fun getForConnectedWallet(): List<StoredCredential> {
        currentCoroutineContext().ensureActive()
        val contractId = kit.contractId ?: return emptyList()
        return getCredentialsByContract(contractId)
    }

    /**
     * Retrieves credentials that are pending deployment, have failed deployment, or whose
     * address another creation occupies.
     *
     * Returns all credentials with deployment status PENDING, FAILED or OCCUPIED. These are
     * credentials whose wallet this device has not verified and may need attention
     * (retry, sync, or delete).
     *
     * @return List of pending, failed and occupied credentials (empty if none exist)
     * @throws StorageException.ReadFailed if reading fails
     *
     * Example:
     * ```kotlin
     * val pendingCredentials = manager.getPendingCredentials()
     * for (cred in pendingCredentials) {
     *     println("${cred.credentialId}: ${cred.deploymentStatus}")
     * }
     * ```
     */
    suspend fun getPendingCredentials(): List<StoredCredential> {
        val all = getAllCredentials()

        return all.filter { it.deploymentStatus != CredentialDeploymentStatus.DEPLOYED }
    }

    /**
     * Updates a credential with partial changes.
     *
     * Only non-null fields in the update are applied. The credential must exist
     * in storage before updating.
     *
     * @param credentialId The ID of the credential to update
     * @param updates The partial updates to apply
     * @throws CredentialException.NotFound if the credential does not exist
     * @throws StorageException.WriteFailed if the update fails
     *
     * Example:
     * ```kotlin
     * val update = StoredCredentialUpdate(
     *     nickname = "MacBook Pro",
     *     lastUsedAt = currentTimeMillis()
     * )
     * manager.updateCredential(credentialId = "abc123", updates = update)
     * ```
     */
    internal suspend fun updateCredential(credentialId: String, updates: StoredCredentialUpdate) {
        val canonicalId = SmartAccountUtils.canonicalCredentialId(credentialId)
        val found = readRecord(canonicalId) ?: throw CredentialException.notFound(credentialId)

        currentCoroutineContext().ensureActive()
        if (found.paddedId != null) {
            writeRecord(found.credential.applyUpdate(updates), found.paddedId)
            return
        }
        try {
            storage.update(canonicalId, updates)
        } catch (e: CredentialException) {
            throw e
        } catch (e: StorageException) {
            throw e
        } catch (e: Exception) {
            throw StorageException.writeFailed(
                key = canonicalId,
                cause = e
            )
        }
    }

    /**
     * Updates the last used timestamp for a credential.
     *
     * @param credentialId The credential ID to update
     * @throws CredentialException.NotFound if the credential does not exist
     * @throws StorageException.WriteFailed if the update fails
     *
     * Example:
     * ```kotlin
     * manager.updateLastUsed(credentialId = "abc123")
     * ```
     */
    internal suspend fun updateLastUsed(credentialId: String) {
        val update = StoredCredentialUpdate(
            lastUsedAt = currentTimeMillis()
        )
        updateCredential(credentialId, update)
    }

    /**
     * Updates the nickname of a credential.
     *
     * @param credentialId The credential ID to update
     * @param nickname The new nickname (null to clear)
     * @throws ValidationException.InvalidInput if credentialId is empty or not base64url
     * @throws CredentialException.NotFound if the credential does not exist
     * @throws StorageException.WriteFailed if the update fails
     *
     * Example:
     * ```kotlin
     * manager.updateNickname(credentialId = "abc123", nickname = "MacBook Pro Touch ID")
     * ```
     */
    suspend fun updateNickname(credentialId: String, nickname: String?) = preserveCallerCancellation {
        val update = StoredCredentialUpdate(nickname = nickname)
        updateCredential(credentialId, update)
    }

    // MARK: - Records of the connect path

    /**
     * The addresses of the wallets [credentialIdBytes] would create with the configured deployer
     * and with each of [OZSmartAccountConfig.acceptedDeployers], the configured deployer's first.
     */
    internal suspend fun derivedAddresses(credentialIdBytes: ByteArray): List<String> =
        (listOf(kit.getDeployer().getAccountId()) + kit.config.acceptedDeployers).distinct().map { deployer ->
            SmartAccountUtils.deriveContractAddress(credentialIdBytes, deployer, kit.config.networkPassphrase)
        }

    /**
     * Applies [change] to the stored record of [credentialId] in one save. A record under the
     * padded spelling of the ID moves to the canonical ID.
     *
     * @throws CredentialException.NotFound if no record is stored
     */
    internal suspend fun rewriteRecord(credentialId: String, change: (StoredCredential) -> StoredCredential) {
        val found = readRecord(SmartAccountUtils.canonicalCredentialId(credentialId))
            ?: throw CredentialException.notFound(credentialId)
        currentCoroutineContext().ensureActive()
        writeRecord(change(found.credential), found.paddedId)
    }

    /**
     * Saves the record of a verified primary connect: approved with [birthWasmHash], the birth
     * signer's [publicKey], [contractId] and primary, without rule ID, error or transaction hash.
     * The app's metadata of an existing record is kept; without one the record is created.
     */
    internal suspend fun saveVerifiedPrimary(
        credentialId: String,
        contractId: String,
        publicKey: ByteArray,
        birthWasmHash: String
    ) {
        val canonicalId = SmartAccountUtils.canonicalCredentialId(credentialId)
        val found = readRecord(canonicalId)
        val base = found?.credential ?: StoredCredential(credentialId = canonicalId, publicKey = publicKey)
        currentCoroutineContext().ensureActive()
        writeRecord(
            base.copy(
                publicKey = publicKey,
                contractId = contractId,
                deploymentStatus = CredentialDeploymentStatus.DEPLOYED,
                deploymentError = null,
                deploymentTransactionHash = null,
                isPrimary = true,
                contextRuleId = null,
                birthWasmHash = birthWasmHash
            ),
            found?.paddedId
        )
    }

    // MARK: - Records by canonical credential ID

    /**
     * The record of a credential, under its canonical ID, and the padded spelling of that ID
     * when a record is also stored under it.
     */
    private class FoundRecord(val credential: StoredCredential, val paddedId: String?)

    /**
     * Reads the record of [canonicalId]. A credential ID may be stored under its padded
     * spelling, so that spelling is read too. Of two records the approved one wins, otherwise the one under the
     * canonical ID. The returned record carries the canonical ID.
     *
     * @throws StorageException.ReadFailed if reading fails
     */
    private suspend fun readRecord(canonicalId: String): FoundRecord? {
        val padding = (4 - canonicalId.length % 4) % 4
        val paddedId = (canonicalId + "=".repeat(padding)).takeIf { padding > 0 }
        val canonical = readStored(canonicalId)
        val padded = paddedId?.let { readStored(it) }
        val chosen = when {
            padded != null && padded.isApproved && canonical?.isApproved != true -> padded
            else -> canonical ?: padded ?: return null
        }
        return FoundRecord(chosen.copy(credentialId = canonicalId), paddedId.takeIf { padded != null })
    }

    private suspend fun readStored(credentialId: String): StoredCredential? = try {
        storage.get(credentialId)
    } catch (e: StorageException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw StorageException.readFailed(key = credentialId, cause = e)
    }

    /**
     * Saves [credential] under its canonical ID and removes the record stored under [paddedId],
     * so the credential keeps one record.
     *
     * @throws StorageException.WriteFailed if writing fails
     */
    private suspend fun writeRecord(credential: StoredCredential, paddedId: String?) {
        try {
            storage.save(credential)
            if (paddedId != null) storage.delete(paddedId)
        } catch (e: StorageException) {
            throw e
        } catch (e: Exception) {
            throw StorageException.writeFailed(key = credential.credentialId, cause = e)
        }
    }

    /**
     * Removes the record of a credential under its canonical ID and its padded spelling.
     *
     * @throws StorageException.WriteFailed if deleting fails
     */
    private suspend fun deleteRecord(found: FoundRecord) {
        try {
            storage.delete(found.credential.credentialId)
            if (found.paddedId != null) storage.delete(found.paddedId)
        } catch (e: StorageException) {
            throw e
        } catch (e: Exception) {
            throw StorageException.writeFailed(key = found.credential.credentialId, cause = e)
        }
    }

    /**
     * Clears all credentials and the stored session from storage.
     *
     * This operation is irreversible. Use with caution.
     *
     * @throws StorageException.WriteFailed if clearing fails
     *
     * Example:
     * ```kotlin
     * // Clear all credentials and the session (e.g., on account deletion or reset)
     * manager.clearAll()
     * ```
     */
    suspend fun clearAll() = preserveCallerCancellation {
        try {
            storage.clear()
        } catch (e: StorageException) {
            throw e
        } catch (e: Exception) {
            throw StorageException.writeFailed(
                key = "all",
                cause = e
            )
        }
    }
}

/**
 * Result of syncing all credentials with on-chain state.
 *
 * Returned by [OZCredentialManager.syncAll] to provide a summary
 * of how many credentials are deployed, pending, or failed.
 *
 * @property deployed Number of credentials confirmed as deployed on-chain (removed from storage)
 * @property pending Number of credentials still pending deployment
 * @property failed Number of credentials with failed deployment status
 */
data class SyncResult(
    val deployed: Int,
    val pending: Int,
    val failed: Int
)

/**
 * Whether this record holds this device's verification of its wallet: status
 * [CredentialDeploymentStatus.DEPLOYED] together with the wallet's
 * [StoredCredential.birthWasmHash].
 */
internal val StoredCredential.isApproved: Boolean
    get() = deploymentStatus == CredentialDeploymentStatus.DEPLOYED && birthWasmHash != null

/**
 * Whether this record marks a passkey added to a wallet on this device and not yet approved: a
 * context rule ID without status [CredentialDeploymentStatus.DEPLOYED].
 */
internal val StoredCredential.isAdditionMarker: Boolean
    get() = contextRuleId != null && deploymentStatus != CredentialDeploymentStatus.DEPLOYED

/** What a passkey's record says about the passkey's place in its wallet. */
internal enum class RecordKind {
    /** The passkey created the wallet: no rule ID, and no contract or one at a derived address. */
    BIRTH_SIGNER,

    /** The passkey was added to or confirmed on the wallet: the record holds its rule ID. */
    SECONDARY,

    /** No rule ID and a contract off the derived addresses of the passkey. */
    NEITHER
}

/**
 * The kind of this record given the passkey's [derivedAddresses]; the primary flag decides
 * nothing, and an empty contract ID counts as none.
 */
internal fun StoredCredential.kind(derivedAddresses: List<String>): RecordKind = when {
    contextRuleId != null -> RecordKind.SECONDARY
    contractId.isNullOrEmpty() || contractId in derivedAddresses -> RecordKind.BIRTH_SIGNER
    else -> RecordKind.NEITHER
}
