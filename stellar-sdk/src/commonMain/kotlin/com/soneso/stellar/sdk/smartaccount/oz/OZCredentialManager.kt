//
//  OZCredentialManager.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.smartaccount.oz
import com.soneso.stellar.sdk.SecretSeedRedaction
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.smartaccount.core.*
import com.soneso.stellar.sdk.currentTimeMillis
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
 * pending  --[confirmed creation, verified connect, or the signer of an added passkey found]--> deployed (approved)
 * pending  --[failure before sending, or on-chain failure at an empty address or without the added signer]--> failed
 * pending  --[sent creation or addition with unknown outcome]--> pending (hash set)
 * pending  --[sync finds a creation outside the birth profile at the address]--> occupied (deploymentError set)
 * occupied --[sync verifies the creation and reads context rule 0]--> pending
 * failed   --[sync verifies the creation and reads context rule 0]--> pending
 * failed   --[the signer of an added passkey found]--> deployed
 * any      --[confirmPasskeySigner]--> deployed
 * any      --[deleteCredential, when sync returns false or birth is permanently uncheckable]--> credential DELETED from storage
 * ```
 *
 * An approved record (status deployed with `birthWasmHash`) lets later connects on this device
 * skip the creation history. Failed deployments can be retried with
 * [OZWalletOperations.deployPendingCredential], failed additions with [OZSignerManager.addPasskey].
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
 * // Check a credential against the chain
 * val confirmed = manager.sync(credentialId = "base64url-id")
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
     * - Credential ID must be non-empty Base64URL or standard Base64, padded or unpadded; it is
     *   stored in its unpadded Base64URL form
     * - Credential ID must be unique (no existing credential with same ID)
     *
     * @param credentialId The credential ID, Base64URL or standard Base64, padded or unpadded
     *   (must be unique and non-empty)
     * @param publicKey The uncompressed secp256r1 public key (65 bytes, 0x04 prefix)
     * @param contractId The smart account contract address (C-address)
     * @param nickname Optional user-friendly display name for the credential
     * @param transports Authenticator transport hints (e.g., "usb", "nfc", "ble", "internal")
     * @param deviceType Authenticator device type ("singleDevice" or "multiDevice")
     * @param backedUp Whether the passkey is backed up or synced
     * @return The newly created credential
     * @throws ValidationException.InvalidInput if credentialId is empty or not valid Base64URL or
     *   standard Base64 (wrong padding, nonzero pad bits), or publicKey is not a valid key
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
     * passkey that creates its wallet, and [contextRuleId] with [birthWasmHash] mark a passkey
     * added to the wallet, each written in the same save.
     */
    internal suspend fun createPendingCredentialInternal(
        credentialId: String,
        publicKey: ByteArray,
        contractId: String,
        nickname: String?,
        transports: List<String>?,
        deviceType: String?,
        backedUp: Boolean?,
        isPrimary: Boolean = false,
        contextRuleId: UInt? = null,
        birthWasmHash: String? = null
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
            backedUp = backedUp,
            contextRuleId = contextRuleId,
            birthWasmHash = birthWasmHash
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
     * Validates that credentialId is non-empty Base64URL or standard Base64, padded or unpadded,
     * stored in its unpadded Base64URL form, and that
     * publicKey is an uncompressed secp256r1 key on the curve. A null [contractId] is stored as an
     * empty string.
     *
     * @param credentialId The credential ID, Base64URL or standard Base64, padded or unpadded
     *   (must not be empty)
     * @param publicKey The uncompressed secp256r1 public key (65 bytes, 0x04 prefix)
     * @param nickname Optional user-friendly name for the credential
     * @param contractId Optional smart account contract address (C-address). Null is stored as empty string.
     * @return The saved credential
     * @throws ValidationException.InvalidInput if credentialId is empty or not valid Base64URL or
     *   standard Base64 (wrong padding, nonzero pad bits), or publicKey is not a valid key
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
     * Checks a credential's wallet on chain and returns whether the passkey controls it.
     *
     * The record's kind decides the check:
     * - A record of the passkey that created its wallet (no context rule ID, and no contract or one
     *   at an address derived from the passkey and an accepted deployer; without a contract the
     *   configured deployer's address): false when no wallet exists there. An approved record gives
     *   true when context rule 0 is unexpired and holds the passkey's signer exactly once, otherwise
     *   false. An unapproved record first needs the wallet's creation to verify with this passkey
     *   as its single constructor signer, as a passkey connect verifies it; context rule 0 is then
     *   checked as for an approved record and decides the result. When the creation verifies and the
     *   rule read does not throw, a record that was [CredentialDeploymentStatus.OCCUPIED] or
     *   [CredentialDeploymentStatus.FAILED] returns to [CredentialDeploymentStatus.PENDING], also
     *   when the result is false. A creation that contradicts the birth profile or accepted
     *   builds, or that names another constructor signer, marks the record
     *   [CredentialDeploymentStatus.OCCUPIED] with the reason in `deploymentError` and gives false.
     * - A record of a passkey added to its wallet (with a context rule ID): false when the wallet
     *   does not exist. Otherwise true when the stored rule is unexpired and holds the passkey's
     *   signer exactly once, which approves a record of a passkey added on this device. When the
     *   rule does not, false; an unapproved record whose stored addition transaction failed is
     *   marked [CredentialDeploymentStatus.FAILED].
     * - Any other record: false.
     *
     * No approval is written for the creating passkey; the next passkey connect asserts and
     * approves it.
     *
     * @param credentialId The ID of the credential to sync
     * @return true if the passkey controls the wallet as described above, false otherwise
     * @throws ValidationException.InvalidInput if credentialId is empty or not valid Base64URL or
     *   standard Base64 (wrong padding, nonzero pad bits)
     * @throws CredentialException.NotFound if the credential does not exist in storage
     * @throws StorageException.ReadFailed if reading the credential fails
     * @throws WalletException.ProvenanceUnverified if the wallet's creation cannot be verified
     *   for a reason other than a contradiction; the record stays unchanged
     * @throws WalletException.IndexerBehind if an indexer behind the latest ledger does not list
     *   the wallet; the record stays unchanged
     * @throws TransactionException.SimulationFailed if a context rule read fails other than for a
     *   missing rule; the record stays unchanged
     *
     * Example:
     * ```kotlin
     * if (manager.sync(credentialId = "abc123")) {
     *     println("The passkey controls its wallet on chain")
     * }
     * ```
     */
    suspend fun sync(credentialId: String): Boolean = preserveCallerCancellation {
        val canonicalId = SmartAccountUtils.canonicalCredentialId(credentialId)
        val found = readRecord(canonicalId) ?: throw CredentialException.notFound(credentialId)
        syncRecord(found.credential) == CredentialSyncOutcome.DEPLOYED
    }

    /**
     * Syncs [record] as [sync] describes.
     *
     * @return [CredentialSyncOutcome.DEPLOYED] when [sync] returns true,
     *   [CredentialSyncOutcome.NOT_APPLICABLE] for a record of neither kind, otherwise the outcome
     *   of the record's status after the sync
     */
    private suspend fun syncRecord(record: StoredCredential): CredentialSyncOutcome {
        val credentialIdBytes = Util.base64urlDecode(record.credentialId)
        val derivedAddresses = derivedAddresses(credentialIdBytes)
        return when (record.kind(derivedAddresses)) {
            RecordKind.NEITHER -> CredentialSyncOutcome.NOT_APPLICABLE
            RecordKind.BIRTH_SIGNER -> syncBirthSigner(record, credentialIdBytes, derivedAddresses.first())
            RecordKind.SECONDARY -> syncSecondary(record, credentialIdBytes)
        }
    }

    private suspend fun syncBirthSigner(
        record: StoredCredential,
        credentialIdBytes: ByteArray,
        configuredAddress: String
    ): CredentialSyncOutcome {
        val target = record.contractId?.takeIf { it.isNotEmpty() } ?: configuredAddress
        val instance = kit.readInstance(target)
        if (instance.entry == null) return record.deploymentStatus.syncOutcome()
        if (record.isApproved) {
            return if (holdsLiveSigner(target, BIRTH_RULE_ID, record, credentialIdBytes)) {
                CredentialSyncOutcome.DEPLOYED
            } else {
                record.deploymentStatus.syncOutcome()
            }
        }
        val contradiction = try {
            val birth = kit.walletProvenance.verifyBirth(
                target, record.credentialId, record.deploymentTransactionHash, instance.latestLedger
            )
            // The salt ties the creating signer to the record's credential ID; its key may differ.
            "the wallet's creating passkey has another public key"
                .takeUnless { birth.signer.publicKey.contentEquals(record.publicKey) }
        } catch (e: WalletException.ProvenanceUnverified) {
            // Only the creation's own content proves the address taken; other reasons leave it open.
            if (e.reason != WalletProvenanceReason.BIRTH_PROFILE_MISMATCH &&
                e.reason != WalletProvenanceReason.BIRTH_BUILD_NOT_ACCEPTED
            ) {
                throw e
            }
            e.message
        }
        if (contradiction != null) {
            markStatus(record.credentialId, CredentialDeploymentStatus.OCCUPIED, "Address $target is occupied: $contradiction")
            return CredentialSyncOutcome.OCCUPIED
        }
        val live = holdsLiveSigner(target, BIRTH_RULE_ID, record, credentialIdBytes)
        var status = record.deploymentStatus
        if (status == CredentialDeploymentStatus.OCCUPIED || status == CredentialDeploymentStatus.FAILED) {
            markStatus(record.credentialId, CredentialDeploymentStatus.PENDING)
            status = CredentialDeploymentStatus.PENDING
        }
        return if (live) CredentialSyncOutcome.DEPLOYED else status.syncOutcome()
    }

    private suspend fun syncSecondary(record: StoredCredential, credentialIdBytes: ByteArray): CredentialSyncOutcome {
        val target = record.contractId.orEmpty()
        if (kit.readInstance(target).entry == null) return record.deploymentStatus.syncOutcome()
        if (holdsLiveSigner(target, checkNotNull(record.contextRuleId), record, credentialIdBytes)) {
            if (record.isAdditionMarker) markStatus(record.credentialId, CredentialDeploymentStatus.DEPLOYED)
            return CredentialSyncOutcome.DEPLOYED
        }
        val additionHash = record.deploymentTransactionHash
        if (!record.isApproved && additionHash != null &&
            kit.walletProvenance.readTransactionSuccess(target, additionHash) == false
        ) {
            markStatus(record.credentialId, CredentialDeploymentStatus.FAILED, "The addition transaction $additionHash failed")
            return CredentialSyncOutcome.FAILED
        }
        return record.deploymentStatus.syncOutcome()
    }

    private suspend fun holdsLiveSigner(
        contractId: String,
        ruleId: UInt,
        record: StoredCredential,
        credentialIdBytes: ByteArray
    ) = kit.contextRuleManager.holdsLiveSigner(contractId, ruleId, record.credentialId, record.publicKey, credentialIdBytes)

    private fun CredentialDeploymentStatus.syncOutcome(): CredentialSyncOutcome = when (this) {
        CredentialDeploymentStatus.PENDING -> CredentialSyncOutcome.PENDING
        CredentialDeploymentStatus.FAILED -> CredentialSyncOutcome.FAILED
        CredentialDeploymentStatus.OCCUPIED -> CredentialSyncOutcome.OCCUPIED
        CredentialDeploymentStatus.DEPLOYED -> CredentialSyncOutcome.SIGNER_ABSENT
    }

    /**
     * Syncs all stored credentials as [sync] does and reports each credential's outcome.
     *
     * A credential whose sync throws is reported with [CredentialSyncOutcome.ERROR] and its error
     * in [SyncResult.errors]; the remaining credentials are still synced.
     *
     * @return A [SyncResult] with the outcome of every stored credential and the counts per outcome
     * @throws StorageException.ReadFailed if reading the credential list fails
     *
     * Example:
     * ```kotlin
     * val result = manager.syncAll()
     * println("Deployed: ${result.deployed}, Pending: ${result.pending}, Occupied: ${result.occupied}")
     * result.errors.forEach { (id, error) -> println("$id: ${error.message}") }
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

        val outcomes = linkedMapOf<String, CredentialSyncOutcome>()
        val errors = linkedMapOf<String, Exception>()
        for (listed in all) {
            // A credential stored under both spellings of its ID syncs once, as one record.
            val id = try {
                SmartAccountUtils.canonicalCredentialId(listed.credentialId)
            } catch (_: ValidationException) {
                listed.credentialId
            }
            if (id in outcomes) continue
            try {
                val found = readRecord(SmartAccountUtils.canonicalCredentialId(id)) ?: throw CredentialException.notFound(id)
                outcomes[id] = syncRecord(found.credential)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                outcomes[id] = CredentialSyncOutcome.ERROR
                errors[id] = e
            }
        }

        fun count(outcome: CredentialSyncOutcome) = outcomes.values.count { it == outcome }
        return SyncResult(
            deployed = count(CredentialSyncOutcome.DEPLOYED),
            pending = count(CredentialSyncOutcome.PENDING),
            failed = count(CredentialSyncOutcome.FAILED),
            occupied = count(CredentialSyncOutcome.OCCUPIED),
            signerAbsent = count(CredentialSyncOutcome.SIGNER_ABSENT),
            notApplicable = count(CredentialSyncOutcome.NOT_APPLICABLE),
            outcomes = outcomes,
            errors = errors
        )
    }

    /**
     * Deletes a credential from storage.
     *
     * Before deleting, checks the credential as [sync] does. The deletion is refused when the
     * check returns true, since the passkey controls its wallet, and when it throws, since the
     * passkey may control it. A check that throws [WalletException.ProvenanceUnverified] with a
     * permanent [WalletProvenanceReason] allows the deletion: the wallet's creation stays
     * unverifiable, so checking again cannot change the result.
     *
     * @param credentialId The ID of the credential to delete
     * @throws ValidationException.InvalidInput if credentialId is empty or not valid Base64URL or
     *   standard Base64 (wrong padding, nonzero pad bits)
     * @throws CredentialException.NotFound if the credential does not exist
     * @throws CredentialException.Invalid if the passkey controls its wallet or the check fails;
     *   the check's error is the cause
     * @throws StorageException.ReadFailed if the stored credential cannot be read; [clearAll]
     *   removes such data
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
        val found = try {
            readRecord(canonicalId)
        } catch (e: StorageException.ReadFailed) {
            throw StorageException.ReadFailed(
                "Credential $canonicalId cannot be read, so it cannot be checked before deletion; " +
                    "clearAll() removes all stored credentials without reading them",
                e
            )
        } ?: throw CredentialException.notFound(credentialId)

        val controlsWallet = try {
            syncRecord(found.credential) == CredentialSyncOutcome.DEPLOYED
        } catch (e: WalletException.ProvenanceUnverified) {
            if (e.reason?.isPermanent != true) throw deletionRefused(canonicalId, "its wallet cannot be checked: ${e.message}", e)
            false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw deletionRefused(canonicalId, "its wallet cannot be checked: ${e.message}", e)
        }
        if (controlsWallet) throw deletionRefused(canonicalId, "the passkey controls its wallet on chain", null)

        currentCoroutineContext().ensureActive()
        deleteRecord(found)

        // Emit credential deleted event
        kit.events.emit(SmartAccountEvent.CredentialDeleted(credentialId = canonicalId))
    }

    private fun deletionRefused(credentialId: String, reason: String, cause: Throwable?) =
        CredentialException.invalid("Cannot delete credential $credentialId: $reason", cause)

    /**
     * Retrieves a credential by its ID.
     *
     * @param credentialId The credential ID to look up
     * @return The stored credential, or null if not found
     * @throws ValidationException.InvalidInput if credentialId is empty or not valid Base64URL or
     *   standard Base64 (wrong padding, nonzero pad bits)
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
     * @throws ValidationException.InvalidInput if credentialId is empty or not valid Base64URL or
     *   standard Base64 (wrong padding, nonzero pad bits)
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
     * Saves the approved record of a verified passkey of [contractId]: [publicKey], [birthWasmHash]
     * and [contextRuleId], without error or transaction hash. A record without rule ID is the
     * wallet's creating passkey and primary. The app's metadata of an existing record is kept, for
     * any wallet; without one the record is created.
     *
     * @return The saved record
     */
    internal suspend fun saveApprovedRecord(
        credentialId: String,
        contractId: String,
        publicKey: ByteArray,
        birthWasmHash: String,
        contextRuleId: UInt?
    ): StoredCredential {
        val canonicalId = SmartAccountUtils.canonicalCredentialId(credentialId)
        val found = readRecord(canonicalId)
        val base = found?.credential ?: StoredCredential(credentialId = canonicalId, publicKey = publicKey)
        val approved = base.copy(
            publicKey = publicKey,
            contractId = contractId,
            deploymentStatus = CredentialDeploymentStatus.DEPLOYED,
            deploymentError = null,
            deploymentTransactionHash = null,
            isPrimary = contextRuleId == null,
            contextRuleId = contextRuleId,
            birthWasmHash = birthWasmHash
        )
        currentCoroutineContext().ensureActive()
        writeRecord(approved, found?.paddedId)
        return approved
    }

    /**
     * Sets the status of the stored record of [credentialId] with [error] as its
     * `deploymentError`, which is cleared when [error] is null.
     *
     * @throws CredentialException.NotFound if no record is stored
     */
    internal suspend fun markStatus(credentialId: String, status: CredentialDeploymentStatus, error: String? = null) =
        rewriteRecord(credentialId) { it.copy(deploymentStatus = status, deploymentError = error) }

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
     * Clears all credentials and the stored session from storage and ends the kit's connection,
     * without any check. Emits [SmartAccountEvent.WalletDisconnected] when a wallet was connected.
     *
     * Every step runs even when an earlier one fails; the first failure is thrown afterwards.
     * This operation is irreversible. Use with caution.
     *
     * @throws StorageException.WriteFailed if clearing the credentials or the session fails
     *
     * Example:
     * ```kotlin
     * // Clear all credentials and the session (e.g., on account deletion or reset)
     * manager.clearAll()
     * ```
     */
    suspend fun clearAll(): Unit = preserveCallerCancellation {
        var failure: Exception? = null
        for (clear in listOf<suspend () -> Unit>({ storage.clear() }, { storage.clearSession() })) {
            try {
                clear()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (failure == null) failure = e
            }
        }
        kit.endConnection()
        failure?.let { throw it as? StorageException ?: StorageException.writeFailed(key = "all", cause = it) }
    }
}

/**
 * Result of syncing all credentials with on-chain state.
 *
 * Returned by [OZCredentialManager.syncAll]: the outcome of every stored credential and the
 * number of credentials per outcome.
 *
 * @property deployed Number of credentials whose passkey controls its wallet
 *   ([CredentialSyncOutcome.DEPLOYED])
 * @property pending Number of pending credentials whose sync returned false
 * @property failed Number of failed credentials whose sync returned false
 * @property occupied Number of occupied credentials
 * @property signerAbsent Number of credentials with status deployed whose context rule no longer
 *   holds the passkey or has expired, or whose wallet is absent
 * @property notApplicable Number of credentials of neither kind that sync checks
 * @property outcomes The outcome per credential ID
 * @property errors The error per credential ID whose sync threw ([CredentialSyncOutcome.ERROR])
 */
data class SyncResult(
    val deployed: Int,
    val pending: Int,
    val failed: Int,
    val occupied: Int = 0,
    val signerAbsent: Int = 0,
    val notApplicable: Int = 0,
    val outcomes: Map<String, CredentialSyncOutcome> = emptyMap(),
    val errors: Map<String, Exception> = emptyMap()
)

/** The outcome of syncing one credential; see [OZCredentialManager.sync]. */
enum class CredentialSyncOutcome {
    /** The sync returned true: the passkey controls its wallet. */
    DEPLOYED,

    /** The sync returned false and the credential is pending. */
    PENDING,

    /** The sync returned false and the credential is failed. */
    FAILED,

    /** The credential's address holds a wallet created outside the birth profile. */
    OCCUPIED,

    /** The credential's status is deployed, but its context rule no longer holds the passkey or its wallet is absent. */
    SIGNER_ABSENT,

    /** The credential is of neither kind that sync checks: no context rule ID and a contract off its derived addresses. */
    NOT_APPLICABLE,

    /** The sync threw; [SyncResult.errors] holds the error. */
    ERROR
}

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
