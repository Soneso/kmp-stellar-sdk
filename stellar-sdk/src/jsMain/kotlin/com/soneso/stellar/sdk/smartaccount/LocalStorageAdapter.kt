//
//  LocalStorageAdapter.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.smartaccount

import com.soneso.stellar.sdk.smartaccount.core.CredentialException
import com.soneso.stellar.sdk.smartaccount.core.StorageException
import com.soneso.stellar.sdk.smartaccount.oz.CredentialDeploymentStatus
import com.soneso.stellar.sdk.smartaccount.oz.StorageAdapter
import com.soneso.stellar.sdk.smartaccount.oz.StoredCredential
import com.soneso.stellar.sdk.smartaccount.oz.StoredCredentialUpdate
import com.soneso.stellar.sdk.smartaccount.oz.StoredSession
import com.soneso.stellar.sdk.smartaccount.oz.applyUpdate
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Storage adapter backed by the browser's `localStorage` API.
 *
 * Provides persistent credential and session storage that survives page reloads
 * and browser restarts. Data is serialized as JSON using hex encoding for byte
 * arrays.
 *
 * Limitations:
 * - Storage is limited to approximately 5 MB per origin.
 * - Data is not encrypted and is accessible to any script on the same origin.
 * - Only available in browser environments (throws on Node.js).
 *
 * For production applications with larger storage needs, consider
 * [IndexedDBStorageAdapter].
 *
 * Key scheme:
 * - Credentials: `{prefix}cred_{credentialId_hex}`
 * - Credential index: `{prefix}cred_index`
 * - Session: `{prefix}session`
 *
 * Example:
 * ```kotlin
 * val storage = LocalStorageAdapter()
 * storage.save(credential)
 * val retrieved = storage.get(credential.credentialId)
 * ```
 *
 * @param keyPrefix Prefix for all localStorage keys. Defaults to `stellar_sa_`.
 */
class LocalStorageAdapter(
    private val keyPrefix: String = DEFAULT_KEY_PREFIX
) : StorageAdapter {

    companion object {
        /** Default key prefix for localStorage entries. */
        const val DEFAULT_KEY_PREFIX = "stellar_sa_"

        private const val CRED_KEY_PREFIX = "cred_"
        private const val CRED_INDEX_KEY = "cred_index"
        private const val SESSION_KEY = "session"
    }

    private val mutex = Mutex()

    // MARK: - Credential Operations

    override suspend fun save(credential: StoredCredential): Unit = mutex.withLock {
        val storage = requireLocalStorage()
        try {
            val json = serializeCredential(credential)
            val key = credentialKey(credential.credentialId)
            storage.setItem(key, json)
            addToIndex(storage, credential.credentialId)
        } catch (e: dynamic) {
            val message = e?.message?.toString() ?: "Unknown error"
            if (message.contains("QuotaExceeded", ignoreCase = true) ||
                message.contains("quota", ignoreCase = true)
            ) {
                throw StorageException.writeFailed(
                    "credential:${credential.credentialId}",
                    Exception("localStorage quota exceeded: $message")
                )
            }
            throw StorageException.writeFailed(
                "credential:${credential.credentialId}",
                Exception(message)
            )
        }
    }

    override suspend fun get(credentialId: String): StoredCredential? = mutex.withLock {
        readCredential(requireLocalStorage(), credentialId)
    }

    override suspend fun getByContract(contractId: String): List<StoredCredential> = mutex.withLock {
        readAllCredentials(requireLocalStorage()).filter { it.contractId == contractId }
    }

    override suspend fun getAll(): List<StoredCredential> = mutex.withLock {
        readAllCredentials(requireLocalStorage())
    }

    override suspend fun delete(credentialId: String): Unit = mutex.withLock {
        val storage = requireLocalStorage()
        val key = credentialKey(credentialId)
        writing("credential:$credentialId") { storage.removeItem(key) }
        removeFromIndex(storage, credentialId)
    }

    override suspend fun update(credentialId: String, updates: StoredCredentialUpdate): Unit = mutex.withLock {
        val storage = requireLocalStorage()
        val existing = readCredential(storage, credentialId)
            ?: throw CredentialException.notFound(credentialId)

        val updatedJson = serializeCredential(existing.applyUpdate(updates))
        try {
            storage.setItem(credentialKey(credentialId), updatedJson)
        } catch (e: dynamic) {
            val message = e?.message?.toString() ?: "Unknown error"
            throw StorageException.writeFailed("credential:$credentialId", Exception(message))
        }
    }

    /**
     * Removes the credentials by their key prefix, the credential index and the session,
     * without decoding stored data, so it also clears data that cannot be read.
     */
    override suspend fun clear(): Unit = mutex.withLock {
        val storage = requireLocalStorage()
        val credentialKeyPrefix = prefixedKey(CRED_KEY_PREFIX)
        writing("credentials:clear") {
            val credentialKeys = (0 until (storage.length as Int))
                .mapNotNull { storage.key(it) as? String }
                .filter { it.startsWith(credentialKeyPrefix) }
            for (key in credentialKeys) {
                storage.removeItem(key)
            }
            storage.removeItem(prefixedKey(CRED_INDEX_KEY))
        }
        clearSessionUnlocked(storage)
    }

    // MARK: - Session Operations

    override suspend fun saveSession(session: StoredSession): Unit = mutex.withLock {
        val storage = requireLocalStorage()
        try {
            val json = serializeSession(session)
            storage.setItem(prefixedKey(SESSION_KEY), json)
        } catch (e: dynamic) {
            val message = e?.message?.toString() ?: "Unknown error"
            throw StorageException.writeFailed("session", Exception(message))
        }
    }

    override suspend fun getSession(): StoredSession? = mutex.withLock {
        val storage = requireLocalStorage()
        val json = reading("session") { storage.getItem(prefixedKey(SESSION_KEY)) } ?: return@withLock null
        return@withLock try {
            deserializeSession(json)
        } catch (e: dynamic) {
            throw StorageException.readFailed(
                "session",
                Exception(e?.message?.toString() ?: "Failed to deserialize session")
            )
        }
    }

    override suspend fun clearSession(): Unit = mutex.withLock {
        clearSessionUnlocked(requireLocalStorage())
    }

    /**
     * Removes the session entry from localStorage without acquiring the mutex.
     *
     * Must only be called from within a [mutex]-locked context to avoid
     * deadlocks when composed with other locked operations (e.g., [clear], [clearSession]).
     */
    private fun clearSessionUnlocked(storage: dynamic) {
        writing("session:clear") { storage.removeItem(prefixedKey(SESSION_KEY)) }
    }

    // MARK: - Storage Call Guards

    /** Runs a raw localStorage read and throws its JavaScript error as [StorageException.ReadFailed]. */
    private inline fun <T> reading(key: String, call: () -> T): T =
        try { call() } catch (e: dynamic) { throw StorageException.readFailed(key, jsCause(e)) }

    /** Runs a raw localStorage write and throws its JavaScript error as [StorageException.WriteFailed]. */
    private inline fun <T> writing(key: String, call: () -> T): T =
        try { call() } catch (e: dynamic) { throw StorageException.writeFailed(key, jsCause(e)) }

    /** Returns a thrown JavaScript value as a [Throwable]; a value that is no `Error` is wrapped. */
    private fun jsCause(e: dynamic): Throwable = e as? Throwable ?: Exception("$e")

    // MARK: - Key Helpers

    private fun prefixedKey(suffix: String): String = "$keyPrefix$suffix"

    private fun credentialKey(credentialId: String): String {
        val hexId = credentialId.encodeToByteArray().toHexString()
        return prefixedKey("${CRED_KEY_PREFIX}$hexId")
    }

    // MARK: - Credential Reads

    private fun readCredential(storage: dynamic, credentialId: String): StoredCredential? {
        val json = reading("credential:$credentialId") { storage.getItem(credentialKey(credentialId)) } as? String
            ?: return null
        return try {
            deserializeCredential(json)
        } catch (e: dynamic) {
            throw StorageException.readFailed(
                "credential:$credentialId",
                Exception(e?.message?.toString() ?: "Failed to deserialize credential")
            )
        }
    }

    private fun readAllCredentials(storage: dynamic): List<StoredCredential> =
        readIndex(storage).mapNotNull { readCredential(storage, it) }

    // MARK: - Index Management

    private fun readIndex(storage: dynamic): List<String> =
        parseIndex(reading("credential index") { storage.getItem(prefixedKey(CRED_INDEX_KEY)) })

    private fun parseIndex(stored: dynamic): List<String> {
        val raw = stored as? String ?: return emptyList()
        return try {
            JSON.parse<Array<String>>(raw).toList()
        } catch (e: dynamic) {
            throw StorageException.readFailed(
                "credential index",
                Exception(e?.message?.toString() ?: "Failed to parse the credential index")
            )
        }
    }

    private fun writeIndex(storage: dynamic, index: List<String>) {
        val indexKey = prefixedKey(CRED_INDEX_KEY)
        storage.setItem(indexKey, JSON.stringify(index.toTypedArray()))
    }

    private fun addToIndex(storage: dynamic, credentialId: String) {
        // Unguarded read: save converts the raw error of localStorage itself and checks it for a quota failure
        val index = parseIndex(storage.getItem(prefixedKey(CRED_INDEX_KEY))).toMutableList()
        if (credentialId !in index) {
            index.add(credentialId)
        }
        writeIndex(storage, index)
    }

    private fun removeFromIndex(storage: dynamic, credentialId: String) {
        val index = readIndex(storage).toMutableList()
        index.remove(credentialId)
        writing("credential index") { writeIndex(storage, index) }
    }

    // MARK: - Environment Check

    private fun requireLocalStorage(): dynamic {
        val storage = js("(typeof localStorage !== 'undefined') ? localStorage : null")
        if (storage == null) {
            throw StorageException.readFailed(
                "localStorage",
                Exception(
                    "localStorage is not available in this environment. " +
                        "LocalStorageAdapter requires a browser environment."
                )
            )
        }
        return storage
    }
}

// MARK: - JSON Serialization Helpers

/**
 * Hex encoding/decoding utilities for byte array serialization in storage.
 *
 * Uses hex encoding (rather than Base64) for byte arrays because hex provides
 * unambiguous round-trip fidelity and is simpler to debug in browser devtools.
 */
private object StorageHex {
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    /**
     * Encodes a byte array to a lowercase hex string.
     */
    fun encode(bytes: ByteArray): String {
        val result = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val i = byte.toInt() and 0xFF
            result.append(HEX_CHARS[i shr 4])
            result.append(HEX_CHARS[i and 0x0F])
        }
        return result.toString()
    }

    /**
     * Decodes a lowercase hex string to a byte array.
     */
    fun decode(hex: String): ByteArray {
        if (hex.isEmpty()) return ByteArray(0)
        require(hex.length % 2 == 0) { "Hex string must have even length" }
        return ByteArray(hex.length / 2) { i ->
            val high = hexCharToInt(hex[i * 2])
            val low = hexCharToInt(hex[i * 2 + 1])
            ((high shl 4) or low).toByte()
        }
    }

    private fun hexCharToInt(char: Char): Int = when (char) {
        in '0'..'9' -> char - '0'
        in 'a'..'f' -> char - 'a' + 10
        in 'A'..'F' -> char - 'A' + 10
        else -> throw IllegalArgumentException("Invalid hex character: '$char'")
    }
}

/**
 * Extension to convert a ByteArray to a hex string for storage keys.
 */
private fun ByteArray.toHexString(): String = StorageHex.encode(this)

/**
 * Serializes a [StoredCredential] to a JSON string.
 *
 * ByteArray fields (publicKey) are encoded as hex strings.
 */
private fun serializeCredential(credential: StoredCredential): String {
    val obj = js("{}")
    obj.credentialId = credential.credentialId
    obj.publicKey = StorageHex.encode(credential.publicKey)
    obj.contractId = credential.contractId
    obj.deploymentStatus = credential.deploymentStatus.name
    obj.deploymentTransactionHash = credential.deploymentTransactionHash
    obj.deploymentError = credential.deploymentError
    obj.createdAt = credential.createdAt.toDouble()
    obj.lastUsedAt = credential.lastUsedAt?.toDouble()
    obj.nickname = credential.nickname
    obj.isPrimary = credential.isPrimary
    obj.transports = credential.transports?.toTypedArray()
    obj.deviceType = credential.deviceType
    obj.backedUp = credential.backedUp
    obj.contextRuleId = credential.contextRuleId?.toDouble()
    obj.birthWasmHash = credential.birthWasmHash
    return JSON.stringify(obj)
}

/**
 * Deserializes a [StoredCredential] from a JSON string.
 *
 * Hex-encoded byte array fields are decoded back to ByteArray.
 */
private fun deserializeCredential(json: String): StoredCredential {
    val obj = JSON.parse<dynamic>(json)

    val publicKeyHex = obj.publicKey as String
    val publicKey = StorageHex.decode(publicKeyHex)

    val statusName = obj.deploymentStatus as String
    val deploymentStatus = CredentialDeploymentStatus.valueOf(statusName)

    val transportsRaw = obj.transports
    val transports: List<String>? = if (transportsRaw != null && transportsRaw != undefined) {
        (transportsRaw as Array<String>).toList()
    } else {
        null
    }

    val lastUsedAtRaw = obj.lastUsedAt
    val lastUsedAt: Long? = if (lastUsedAtRaw != null && lastUsedAtRaw != undefined) {
        (lastUsedAtRaw as Double).toLong()
    } else {
        null
    }

    val backedUpRaw = obj.backedUp
    val backedUp: Boolean? = if (backedUpRaw != null && backedUpRaw != undefined) {
        backedUpRaw as Boolean
    } else {
        null
    }

    return StoredCredential(
        credentialId = obj.credentialId as String,
        publicKey = publicKey,
        contractId = obj.contractId as? String,
        deploymentStatus = deploymentStatus,
        deploymentTransactionHash = obj.deploymentTransactionHash as? String,
        deploymentError = obj.deploymentError as? String,
        createdAt = (obj.createdAt as Double).toLong(),
        lastUsedAt = lastUsedAt,
        nickname = obj.nickname as? String,
        isPrimary = obj.isPrimary as Boolean,
        transports = transports,
        deviceType = obj.deviceType as? String,
        backedUp = backedUp,
        contextRuleId = storedContextRuleId(obj.contextRuleId),
        birthWasmHash = storedOptionalString(obj.birthWasmHash, "birthWasmHash")
    )
}

/**
 * Reads a stored context rule ID of the browser adapters.
 *
 * @throws IllegalArgumentException if the value is present but not a whole number in the
 *   range of [UInt]
 */
internal fun storedContextRuleId(raw: dynamic): UInt? {
    if (raw == null || raw == undefined) return null
    val number = raw as? Double ?: throw IllegalArgumentException("contextRuleId is not a number")
    require(number % 1.0 == 0.0 && number >= 0.0 && number <= UInt.MAX_VALUE.toDouble()) {
        "contextRuleId $number is not a context rule ID"
    }
    return number.toLong().toUInt()
}

/**
 * Reads an optional stored string field of the browser adapters.
 *
 * @throws IllegalArgumentException if the value is present but not a string
 */
internal fun storedOptionalString(raw: dynamic, field: String): String? {
    if (raw == null || raw == undefined) return null
    return raw as? String ?: throw IllegalArgumentException("$field is not a string")
}

/**
 * Serializes a [StoredSession] to a JSON string.
 */
private fun serializeSession(session: StoredSession): String {
    val obj = js("{}")
    obj.credentialId = session.credentialId
    obj.contractId = session.contractId
    obj.connectedAt = session.connectedAt.toDouble()
    obj.expiresAt = session.expiresAt.toDouble()
    return JSON.stringify(obj)
}

/**
 * Deserializes a [StoredSession] from a JSON string.
 */
private fun deserializeSession(json: String): StoredSession {
    val obj = JSON.parse<dynamic>(json)
    return StoredSession(
        credentialId = obj.credentialId as String,
        contractId = obj.contractId as String,
        connectedAt = (obj.connectedAt as Double).toLong(),
        expiresAt = (obj.expiresAt as Double).toLong()
    )
}
