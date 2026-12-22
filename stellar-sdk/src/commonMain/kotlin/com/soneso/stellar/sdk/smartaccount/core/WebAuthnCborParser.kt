//
//  WebAuthnCborParser.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.smartaccount.core

import com.soneso.stellar.sdk.Util

/**
 * Pure Kotlin CBOR parsing utilities for WebAuthn attestation and authenticator data.
 *
 * This object holds the shared CBOR parsing logic used by the Android, JavaScript, and Apple
 * WebAuthn provider implementations. It has no platform dependencies and can be called from any
 * source set.
 *
 * All methods are designed to be resilient to malformed or truncated input. They return
 * null instead of throwing when data cannot be parsed.
 *
 * Authenticator data structure (WebAuthn specification):
 * ```
 * [0..31]      rpIdHash         (32 bytes, SHA-256 of the relying party ID)
 * [32]         flags            (1 byte, bit field)
 * [33..36]     signCount        (4 bytes, big-endian)
 * [37..52]     aaguid           (16 bytes, if AT flag set)
 * [53..54]     credentialIdLen  (2 bytes, big-endian uint16, if AT flag set)
 * [55..55+N-1] credentialId     (N bytes, if AT flag set)
 * [55+N..]     COSE public key  (variable, if AT flag set)
 * ```
 *
 * Flag bits at offset 32 (relevant to this parser):
 * - Bit 6 (0x40): AT -- Attested credential data included
 * - Bit 3 (0x08): BE -- Backup Eligibility (multi-device credential)
 * - Bit 4 (0x10): BS -- Backup State (currently backed up)
 */
internal object WebAuthnCborParser {

    // =========================================================================
    // Named constants for all magic numbers
    // =========================================================================

    /** Byte offset of the flags field within authenticator data. */
    const val FLAGS_OFFSET: Int = 32

    /** Flag bit indicating Backup Eligibility (multi-device credential). */
    const val FLAG_BE: Int = 0x08

    /** Flag bit indicating Backup State (credential is currently backed up). */
    const val FLAG_BS: Int = 0x10

    /**
     * Minimum size of the attested credential data header within authenticator data:
     * rpIdHash (32) + flags (1) + signCount (4) + aaguid (16) + credentialIdLen (2) = 55.
     */
    const val ATTESTED_CRED_DATA_HEADER_SIZE: Int = 55

    /** Size in bytes of an uncompressed secp256r1 public key (0x04 prefix + X + Y). */
    const val UNCOMPRESSED_KEY_SIZE: Int = 65

    /** Uncompressed EC point prefix byte (SEC 1). */
    const val UNCOMPRESSED_KEY_PREFIX: Byte = 0x04

    /** String constant for single-device credential type. */
    const val DEVICE_TYPE_SINGLE: String = "singleDevice"

    /** String constant for multi-device (cloud-synced) credential type. */
    const val DEVICE_TYPE_MULTI: String = "multiDevice"

    /**
     * CBOR-encoded key for the "authData" field in a WebAuthn attestation object map.
     *
     * Encoding: 0x68 (text string, length 8) followed by ASCII bytes for "authData".
     */
    private val AUTH_DATA_CBOR_KEY: ByteArray = byteArrayOf(
        0x68,                                               // text string, length 8
        0x61, 0x75, 0x74, 0x68, 0x44, 0x61, 0x74, 0x61    // "authData"
    )

    // COSE key labels (RFC 9053) and the values an ES256 key on P-256 carries.
    private const val COSE_LABEL_KTY = 1
    private const val COSE_LABEL_ALG = 3
    private const val COSE_LABEL_CRV = -1
    private const val COSE_LABEL_X = -2
    private const val COSE_LABEL_Y = -3
    private val COSE_EC2_LABELS = setOf(COSE_LABEL_KTY, COSE_LABEL_ALG, COSE_LABEL_CRV, COSE_LABEL_X, COSE_LABEL_Y)

    /** CBOR encodings of kty 2 (EC2), alg -7 (ES256) and crv 1 (P-256). */
    private const val CBOR_KTY_EC2: Byte = 0x02
    private const val CBOR_ALG_ES256: Byte = 0x26
    private const val CBOR_CRV_P256: Byte = 0x01

    /** Size of a P-256 coordinate in bytes. */
    private const val P256_COORDINATE_SIZE = 32

    /**
     * The DER bytes that begin a P-256 SubjectPublicKeyInfo with an uncompressed point (RFC 5480):
     * SEQUENCE(89) { SEQUENCE(19) { OID id-ecPublicKey, OID prime256v1 }, BIT STRING(66) with no
     * unused bits }. The 65-byte point follows.
     */
    private val P256_SPKI_PREFIX: ByteArray = byteArrayOf(
        0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x02,
        0x01, 0x06, 0x08, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x03, 0x01, 0x07, 0x03,
        0x42, 0x00
    )

    /**
     * Parsed authenticator flags from WebAuthn authenticator data.
     *
     * @property deviceType "singleDevice" if the credential is device-bound,
     *   "multiDevice" if it is eligible for cloud sync. Null if the flags byte
     *   could not be read.
     * @property backedUp True if the credential is currently backed up or synced to cloud,
     *   false if not, null if the flags byte could not be read.
     */
    data class AuthenticatorFlags(
        val deviceType: String?,
        val backedUp: Boolean?
    )

    // =========================================================================
    // 1. Attestation object parsing
    // =========================================================================

    /**
     * Extracts the raw authenticator data from a CBOR-encoded WebAuthn attestation object.
     *
     * A WebAuthn attestation object is a CBOR map with the following structure:
     * ```
     * {
     *   "fmt":      text string (attestation format, e.g. "none", "packed")
     *   "attStmt":  map        (attestation statement, may be empty)
     *   "authData": bstr       (raw authenticator data bytes)
     * }
     * ```
     *
     * This method performs a full CBOR map iteration to locate the "authData" key and
     * return its byte string value. The iteration approach is more robust than pattern
     * matching because it correctly handles variable-length values in preceding map entries
     * (such as non-empty attestation statements).
     *
     * @param attestationObject Raw CBOR-encoded attestation object bytes.
     * @return Authenticator data bytes, or null if the attestation object is malformed,
     *   empty, not a CBOR map, or does not contain an "authData" key.
     */
    fun extractAuthenticatorDataFromAttestation(attestationObject: ByteArray): ByteArray? {
        if (attestationObject.isEmpty()) return null

        var offset = 0
        val firstByte = attestationObject[offset].toInt() and 0xFF

        // Verify top-level CBOR type is a map (major type 5)
        val majorType = firstByte shr 5
        if (majorType != 5) return null

        val additionalInfo = firstByte and 0x1F
        val mapSize: Int

        when {
            additionalInfo < 24 -> {
                mapSize = additionalInfo
                offset = 1
            }
            additionalInfo == 24 -> {
                if (offset + 1 >= attestationObject.size) return null
                mapSize = attestationObject[offset + 1].toInt() and 0xFF
                offset = 2
            }
            else -> return null // Maps with more than 255 entries are not expected in attestation
        }

        // Iterate through map key-value pairs looking for "authData"
        for (i in 0 until mapSize) {
            if (offset >= attestationObject.size) return null

            val keyResult = readCborTextString(attestationObject, offset) ?: return null
            val key = keyResult.first
            offset = keyResult.second

            if (key == "authData") {
                val valueResult = readCborByteString(attestationObject, offset) ?: return null
                return valueResult.first
            } else {
                // Skip the value for this key to advance to the next map entry
                offset = skipCborValue(attestationObject, offset) ?: return null
            }
        }

        return null
    }

    // =========================================================================
    // 2. COSE key extraction
    // =========================================================================

    /**
     * Extracts the uncompressed secp256r1 public key from a CBOR-encoded COSE key.
     *
     * The data must begin with a CBOR map that holds kty 2 (EC2, label 1), alg -7 (ES256,
     * label 3), crv 1 (P-256, label -1), and 32-byte byte strings for X (label -2) and Y
     * (label -3), each label once and in any order. Other entries are skipped, and bytes after
     * the map are ignored, since extensions may follow the key in authenticator data.
     *
     * @param coseKeyData Raw CBOR-encoded COSE key bytes, starting at the first byte of
     *   the COSE map (i.e., the portion of authenticator data from the credential offset
     *   onwards).
     * @return Uncompressed secp256r1 public key (65 bytes: 0x04 || X || Y), or null if the data
     *   is not such a COSE key.
     */
    fun extractPublicKeyFromCoseKey(coseKeyData: ByteArray): ByteArray? {
        if (coseKeyData.isEmpty() || (coseKeyData[0].toInt() and 0xFF) shr 5 != 5) return null
        val (entryCount, entriesStart) = readCborLength(coseKeyData, 0) ?: return null

        val valueOffsets = HashMap<Int, Int>()
        var offset = entriesStart
        repeat(entryCount) {
            val valueOffset = skipCborValue(coseKeyData, offset) ?: return null
            val label = readCborSmallInt(coseKeyData, offset)
            if (label != null && label in COSE_EC2_LABELS && valueOffsets.put(label, valueOffset) != null) return null
            offset = skipCborValue(coseKeyData, valueOffset) ?: return null
        }

        fun headByteAt(label: Int): Byte? = valueOffsets[label]?.let { coseKeyData[it] }
        if (headByteAt(COSE_LABEL_KTY) != CBOR_KTY_EC2 ||
            headByteAt(COSE_LABEL_ALG) != CBOR_ALG_ES256 ||
            headByteAt(COSE_LABEL_CRV) != CBOR_CRV_P256
        ) {
            return null
        }
        val x = readCborByteString(coseKeyData, valueOffsets[COSE_LABEL_X] ?: return null)?.first
        val y = readCborByteString(coseKeyData, valueOffsets[COSE_LABEL_Y] ?: return null)?.first
        if (x?.size != P256_COORDINATE_SIZE || y?.size != P256_COORDINATE_SIZE) return null

        return buildUncompressedKey(x, y)
    }

    /**
     * Reads a CBOR integer whose value fits in the initial byte (-24 to 23), the form of COSE
     * key labels.
     *
     * @return The integer, or null if the item at [offset] is not such an integer.
     */
    private fun readCborSmallInt(data: ByteArray, offset: Int): Int? {
        val initialByte = data[offset].toInt() and 0xFF
        val additionalInfo = initialByte and 0x1F
        if (additionalInfo >= 24) return null
        return when (initialByte shr 5) {
            0 -> additionalInfo
            1 -> -1 - additionalInfo
            else -> null
        }
    }

    // =========================================================================
    // 3. SPKI key extraction
    // =========================================================================

    /**
     * Extracts the uncompressed point from a P-256 SubjectPublicKeyInfo (SPKI), the form of
     * `response.getPublicKey()` in the WebAuthn browser API.
     *
     * The structure for a P-256 key (RFC 5480 / SEC 1) is:
     * ```
     * SEQUENCE {
     *   SEQUENCE {
     *     OID 1.2.840.10045.2.1   (id-ecPublicKey)
     *     OID 1.2.840.10045.3.1.7 (secp256r1 / prime256v1)
     *   }
     *   BIT STRING { 0x04 || X (32 bytes) || Y (32 bytes) }
     * }
     * ```
     *
     * DER has one encoding of this structure, so the input must be those 91 bytes exactly: the
     * fixed 26-byte prefix and the 65-byte point. The point is returned unchecked; the caller
     * validates it.
     *
     * @param spkiBytes Raw SPKI/DER-encoded public key bytes.
     * @return The 65 bytes of the point, or null if the input is not a P-256 SPKI.
     */
    fun extractPublicKeyFromSpki(spkiBytes: ByteArray): ByteArray? {
        if (spkiBytes.size != P256_SPKI_PREFIX.size + UNCOMPRESSED_KEY_SIZE) return null
        if (!spkiBytes.copyOfRange(0, P256_SPKI_PREFIX.size).contentEquals(P256_SPKI_PREFIX)) return null
        return spkiBytes.copyOfRange(P256_SPKI_PREFIX.size, spkiBytes.size)
    }

    // =========================================================================
    // 4. Authenticator flags parsing
    // =========================================================================

    /**
     * Parses the flags byte from raw authenticator data and extracts device type and
     * backup state.
     *
     * The flags byte is located at offset [FLAGS_OFFSET] (32) within authenticator data.
     * Two bits are relevant:
     * - Bit 3 ([FLAG_BE] = 0x08): BE -- Backup Eligibility. When set, the credential is
     *   eligible for cloud synchronisation across devices (device type = [DEVICE_TYPE_MULTI]).
     *   When clear, the credential is bound to a single device ([DEVICE_TYPE_SINGLE]).
     * - Bit 4 ([FLAG_BS] = 0x10): BS -- Backup State. When set, the credential is currently
     *   backed up or synced to a cloud provider.
     *
     * If [authenticatorData] is null or shorter than [FLAGS_OFFSET] + 1 bytes, both
     * [AuthenticatorFlags.deviceType] and [AuthenticatorFlags.backedUp] are null, indicating
     * that the device type and backup state are genuinely unknown.
     *
     * @param authenticatorData Raw authenticator data bytes (directly from the authenticator
     *   response, not CBOR-wrapped). May be null.
     * @return Parsed [AuthenticatorFlags] containing device type and backup status.
     *   Fields are null when the flags byte cannot be read.
     */
    fun parseAuthenticatorFlags(authenticatorData: ByteArray?): AuthenticatorFlags {
        if (authenticatorData == null || authenticatorData.size <= FLAGS_OFFSET) {
            return AuthenticatorFlags(deviceType = null, backedUp = null)
        }

        val flags = authenticatorData[FLAGS_OFFSET].toInt() and 0xFF

        val deviceType = if (flags and FLAG_BE != 0) DEVICE_TYPE_MULTI else DEVICE_TYPE_SINGLE
        val backedUp = (flags and FLAG_BS) != 0

        return AuthenticatorFlags(deviceType = deviceType, backedUp = backedUp)
    }

    // =========================================================================
    // 5. Low-level CBOR helpers (accessible for testing)
    // =========================================================================

    /**
     * Reads a CBOR byte string (major type 2) at the given offset.
     *
     * Supports byte strings with lengths encoded as:
     * - 0 to 23 bytes (inline additional info)
     * - 1-byte length prefix (additional info 24)
     * - 2-byte big-endian length prefix (additional info 25)
     * - 4-byte big-endian length prefix (additional info 26, with overflow guard)
     *
     * @param data The CBOR-encoded byte array.
     * @param offset Byte offset of the CBOR byte string header.
     * @return A [Pair] of (decoded bytes, offset after the byte string), or null if
     *   the data is truncated, the major type is not 2, or a 4-byte length overflows
     *   [Int.MAX_VALUE].
     */
    fun readCborByteString(data: ByteArray, offset: Int): Pair<ByteArray, Int>? {
        if (offset >= data.size) return null

        val firstByte = data[offset].toInt() and 0xFF
        val majorType = firstByte shr 5

        if (majorType != 2) return null // Not a byte string

        val additionalInfo = firstByte and 0x1F
        val length: Int
        val dataStart: Int

        when {
            additionalInfo < 24 -> {
                length = additionalInfo
                dataStart = offset + 1
            }
            additionalInfo == 24 -> {
                if (offset + 1 >= data.size) return null
                length = data[offset + 1].toInt() and 0xFF
                dataStart = offset + 2
            }
            additionalInfo == 25 -> {
                if (offset + 2 >= data.size) return null
                length = ((data[offset + 1].toInt() and 0xFF) shl 8) or
                    (data[offset + 2].toInt() and 0xFF)
                dataStart = offset + 3
            }
            additionalInfo == 26 -> {
                if (offset + 4 >= data.size) return null
                val raw = ((data[offset + 1].toInt() and 0xFF) shl 24) or
                    ((data[offset + 2].toInt() and 0xFF) shl 16) or
                    ((data[offset + 3].toInt() and 0xFF) shl 8) or
                    (data[offset + 4].toInt() and 0xFF)
                if (raw < 0) return null // Integer overflow guard: length > Int.MAX_VALUE
                length = raw
                dataStart = offset + 5
            }
            else -> return null // Indefinite-length or 8-byte length not supported
        }

        if (length > data.size - dataStart) return null

        val bytes = data.copyOfRange(dataStart, dataStart + length)
        return Pair(bytes, dataStart + length)
    }

    /**
     * Reads a CBOR text string (major type 3) at the given offset.
     *
     * Supports text strings with lengths encoded as:
     * - 0 to 23 bytes (inline additional info)
     * - 1-byte length prefix (additional info 24)
     * - 2-byte big-endian length prefix (additional info 25)
     *
     * The raw bytes are decoded as strict UTF-8.
     *
     * @param data The CBOR-encoded byte array.
     * @param offset Byte offset of the CBOR text string header.
     * @return A [Pair] of (decoded string, offset after the text string), or null if
     *   the data is truncated, the major type is not 3, or the bytes are not valid UTF-8.
     */
    fun readCborTextString(data: ByteArray, offset: Int): Pair<String, Int>? {
        if (offset >= data.size) return null

        val firstByte = data[offset].toInt() and 0xFF
        val majorType = firstByte shr 5

        if (majorType != 3) return null // Not a text string

        val additionalInfo = firstByte and 0x1F
        val length: Int
        val dataStart: Int

        when {
            additionalInfo < 24 -> {
                length = additionalInfo
                dataStart = offset + 1
            }
            additionalInfo == 24 -> {
                if (offset + 1 >= data.size) return null
                length = data[offset + 1].toInt() and 0xFF
                dataStart = offset + 2
            }
            additionalInfo == 25 -> {
                if (offset + 2 >= data.size) return null
                length = ((data[offset + 1].toInt() and 0xFF) shl 8) or
                    (data[offset + 2].toInt() and 0xFF)
                dataStart = offset + 3
            }
            else -> return null
        }

        if (length > data.size - dataStart) return null

        val text = Util.utf8OrNull(data.copyOfRange(dataStart, dataStart + length)) ?: return null
        return Pair(text, dataStart + length)
    }

    /**
     * Reads the length value from a CBOR item head (applicable to major types 2, 3, 4, 5).
     *
     * Does not read the actual content — only the length field and the header bytes.
     *
     * Supports lengths encoded as:
     * - Inline (0..23)
     * - 1-byte (additional info 24)
     * - 2-byte big-endian (additional info 25)
     * - 4-byte big-endian (additional info 26, with overflow guard)
     *
     * @param data The CBOR-encoded byte array.
     * @param offset Byte offset of the CBOR item head.
     * @return A [Pair] of (length value, offset immediately after the head bytes), or
     *   null if the data is truncated or the additional info encodes an unsupported
     *   or overflowing length.
     */
    fun readCborLength(data: ByteArray, offset: Int): Pair<Int, Int>? {
        if (offset >= data.size) return null

        val firstByte = data[offset].toInt() and 0xFF
        val additionalInfo = firstByte and 0x1F

        return when {
            additionalInfo < 24 -> Pair(additionalInfo, offset + 1)
            additionalInfo == 24 -> {
                if (offset + 1 >= data.size) null
                else Pair(data[offset + 1].toInt() and 0xFF, offset + 2)
            }
            additionalInfo == 25 -> {
                if (offset + 2 >= data.size) null
                else Pair(
                    ((data[offset + 1].toInt() and 0xFF) shl 8) or
                        (data[offset + 2].toInt() and 0xFF),
                    offset + 3
                )
            }
            additionalInfo == 26 -> {
                if (offset + 4 >= data.size) null
                else {
                    val raw = ((data[offset + 1].toInt() and 0xFF) shl 24) or
                        ((data[offset + 2].toInt() and 0xFF) shl 16) or
                        ((data[offset + 3].toInt() and 0xFF) shl 8) or
                        (data[offset + 4].toInt() and 0xFF)
                    if (raw < 0) null // Integer overflow guard
                    else Pair(raw, offset + 5)
                }
            }
            else -> null
        }
    }

    /**
     * Skips a single CBOR value at the given offset and returns the offset of the next value.
     *
     * Handles all standard CBOR major types:
     * - 0 (unsigned int): skip head only
     * - 1 (negative int): skip head only
     * - 2 (byte string): skip head + content
     * - 3 (text string): skip head + content
     * - 4 (array): skip head + N recursively skipped items
     * - 5 (map): skip head + N recursively skipped key-value pairs
     * - 6 (tag): skip tag head + 1 recursively skipped tagged value
     * - 7 (float/simple): skip head only (1, 2, 3, 5, or 9 bytes depending on additional info)
     *
     * @param data The CBOR-encoded byte array.
     * @param offset Byte offset of the CBOR value to skip.
     * @return The byte offset immediately after the skipped value, or null if the data
     *   is truncated or an unsupported encoding is encountered.
     */
    fun skipCborValue(data: ByteArray, offset: Int): Int? {
        if (offset >= data.size) return null

        val firstByte = data[offset].toInt() and 0xFF
        val majorType = firstByte shr 5
        val additionalInfo = firstByte and 0x1F

        return when (majorType) {
            0, 1 -> {
                // Unsigned integer or negative integer: head only
                skipCborHead(data, offset)
            }
            2, 3 -> {
                // Byte string or text string: head + content
                val lengthResult = readCborLength(data, offset) ?: return null
                val length = lengthResult.first
                val contentStart = lengthResult.second
                if (length > data.size - contentStart) return null
                contentStart + length
            }
            4 -> {
                // Array: head + N items
                val lengthResult = readCborLength(data, offset) ?: return null
                val count = lengthResult.first
                var pos = lengthResult.second
                for (j in 0 until count) {
                    pos = skipCborValue(data, pos) ?: return null
                }
                pos
            }
            5 -> {
                // Map: head + N key-value pairs
                val lengthResult = readCborLength(data, offset) ?: return null
                val count = lengthResult.first
                var pos = lengthResult.second
                for (j in 0 until count) {
                    pos = skipCborValue(data, pos) ?: return null // key
                    pos = skipCborValue(data, pos) ?: return null // value
                }
                pos
            }
            6 -> {
                // Tag: skip tag head + tagged value
                val headEnd = skipCborHead(data, offset) ?: return null
                skipCborValue(data, headEnd)
            }
            7 -> {
                // Simple value or float
                when (additionalInfo) {
                    in 0..23 -> offset + 1
                    24 -> if (offset + 1 < data.size) offset + 2 else null
                    25 -> if (offset + 2 < data.size) offset + 3 else null
                    26 -> if (offset + 4 < data.size) offset + 5 else null
                    27 -> if (offset + 8 < data.size) offset + 9 else null
                    else -> null
                }
            }
            else -> null
        }
    }

    /**
     * Skips the initial byte (and any additional info bytes) of a CBOR item head.
     *
     * This advances past the type/length header without reading or skipping the content.
     * Used for integer types (major types 0 and 1) where there is no subsequent content,
     * and internally within [skipCborValue] for tags.
     *
     * @param data The CBOR-encoded byte array.
     * @param offset Byte offset of the CBOR item head.
     * @return The byte offset immediately after the head, or null if the data is truncated.
     */
    fun skipCborHead(data: ByteArray, offset: Int): Int? {
        if (offset >= data.size) return null

        val firstByte = data[offset].toInt() and 0xFF
        val additionalInfo = firstByte and 0x1F

        return when {
            additionalInfo < 24 -> offset + 1
            additionalInfo == 24 -> if (offset + 1 < data.size) offset + 2 else null
            additionalInfo == 25 -> if (offset + 2 < data.size) offset + 3 else null
            additionalInfo == 26 -> if (offset + 4 < data.size) offset + 5 else null
            additionalInfo == 27 -> if (offset + 8 < data.size) offset + 9 else null
            else -> null
        }
    }

    // =========================================================================
    // Private helpers
    // =========================================================================

    /**
     * Constructs an uncompressed secp256r1 public key byte array from X and Y coordinates.
     *
     * @param x 32-byte X coordinate.
     * @param y 32-byte Y coordinate.
     * @return 65-byte array: [UNCOMPRESSED_KEY_PREFIX] || x || y.
     */
    private fun buildUncompressedKey(x: ByteArray, y: ByteArray): ByteArray {
        val publicKey = ByteArray(UNCOMPRESSED_KEY_SIZE)
        publicKey[0] = UNCOMPRESSED_KEY_PREFIX
        x.copyInto(publicKey, 1)
        y.copyInto(publicKey, 33)
        return publicKey
    }
}
