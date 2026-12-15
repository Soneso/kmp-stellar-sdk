//
//  SmartAccountUtils.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright © 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.smartaccount.core

import com.soneso.stellar.sdk.SecretSeedRedaction
import com.ionspin.kotlin.bignum.integer.BigInteger
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.StrKey
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.crypto.getSha256Crypto
import com.soneso.stellar.sdk.xdr.ContractIDPreimageFromAddressXdr
import com.soneso.stellar.sdk.xdr.ContractIDPreimageXdr
import com.soneso.stellar.sdk.xdr.HashIDPreimageContractIDXdr
import com.soneso.stellar.sdk.xdr.HashIDPreimageXdr
import com.soneso.stellar.sdk.xdr.HashXdr
import com.soneso.stellar.sdk.xdr.SCAddressXdr
import com.soneso.stellar.sdk.xdr.Uint256Xdr
import com.soneso.stellar.sdk.xdr.XdrWriter

/**
 * Utility functions for Smart Account operations.
 *
 * Provides cryptographic utilities for WebAuthn signature processing,
 * public key extraction, and contract address derivation.
 */
object SmartAccountUtils {

    // secp256r1 curve order and half-order, pre-computed as companion-level constants.
    // Reference: https://github.com/stellar/stellar-protocol/discussions/1435#discussioncomment-8809175
    private val curveOrder = BigInteger.parseString(
        "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551",
        16
    )
    private val halfCurveOrder = curveOrder / BigInteger.TWO

    private const val DER_SEQUENCE_TAG: Byte = 0x30
    private const val DER_INTEGER_TAG: Byte = 0x02

    /** The AT flag of the authenticator data flags byte: attested credential data follows. */
    private const val ATTESTED_CREDENTIAL_DATA_FLAG = 0x40

    // secp256r1 curve parameters for point-on-curve validation (FIPS 186-4 / SEC 2).
    // p:  the prime field modulus
    // a:  curve coefficient a = p - 3
    // b:  curve coefficient b
    private val curveP = BigInteger.parseString(
        "ffffffff00000001000000000000000000000000ffffffffffffffffffffffff",
        16
    )
    private val curveA = BigInteger.parseString(
        "ffffffff00000001000000000000000000000000fffffffffffffffffffffffc",
        16
    )
    private val curveB = BigInteger.parseString(
        "5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b",
        16
    )

    // ========================================================================
    // Signature Normalization
    // ========================================================================

    /**
     * Parses a DER-encoded secp256r1 signature and returns R and S as BigIntegers.
     *
     * The parse is strict: `0x30 [len] 0x02 [r_len] [r] 0x02 [s_len] [s]` with short-form
     * lengths that span the signature exactly, each INTEGER 1 to 33 bytes, non-negative and
     * minimally encoded (a leading 0x00 only before a byte with the high bit set), and each value
     * in [1, n) for the curve order n.
     *
     * @param derSignature DER-encoded signature bytes
     * @return Pair of (r, s) as validated BigIntegers in [1, n-1]
     * @throws ValidationException.InvalidInput if the DER structure is malformed or
     *         the R/S values violate secp256r1 constraints
     */
    internal fun parseDerSignature(derSignature: ByteArray): Pair<BigInteger, BigInteger> {
        // SEQUENCE header plus two INTEGERs of at least one byte each.
        if (derSignature.size < 8 || derSignature[0] != DER_SEQUENCE_TAG) {
            throw invalidDer("Invalid DER signature format")
        }
        val totalLength = derSignature[1].toInt() and 0xFF
        if (2 + totalLength != derSignature.size) {
            throw invalidDer("Invalid DER signature format: declared length does not match actual size")
        }
        val (r, sOffset) = readDerSignatureComponent(derSignature, 2, "r")
        val (s, endOffset) = readDerSignatureComponent(derSignature, sOffset, "s")
        if (endOffset != derSignature.size) {
            throw invalidDer("Invalid DER signature format: trailing bytes after s component")
        }
        return Pair(r, s)
    }

    /**
     * Reads the DER INTEGER at [offset] as a signature component and returns its value and the
     * offset after it.
     */
    private fun readDerSignatureComponent(
        der: ByteArray,
        offset: Int,
        name: String
    ): Pair<BigInteger, Int> {
        if (offset + 1 >= der.size || der[offset] != DER_INTEGER_TAG) {
            throw invalidDer("Invalid DER signature format: missing $name component marker")
        }
        val length = der[offset + 1].toInt() and 0xFF
        val start = offset + 2
        // A 32-byte value with the high bit set takes one leading zero byte, so 33 is the maximum.
        if (length == 0 || length > 33) {
            throw invalidDer("Invalid DER signature format: $name component length $length is out of range")
        }
        if (start + length > der.size) {
            throw invalidDer("Invalid DER signature format: truncated $name component")
        }
        val bytes = der.copyOfRange(start, start + length)
        if (bytes[0] < 0) {
            throw invalidDer("Invalid DER signature: $name component is negative")
        }
        if (bytes.size > 1 && bytes[0] == 0x00.toByte() && bytes[1] >= 0) {
            throw invalidDer("Invalid DER signature: $name component has a superfluous leading zero")
        }
        val value = bytesToUnsignedBigInteger(bytes)
        if (value == BigInteger.ZERO) {
            throw invalidDer("Invalid DER signature: $name component is zero (invalid ECDSA value)")
        }
        if (value >= curveOrder) {
            throw invalidDer("Invalid DER signature: $name component exceeds curve order")
        }
        return Pair(value, start + length)
    }

    private fun invalidDer(reason: String) = ValidationException.invalidInput("derSignature", reason)

    /**
     * Normalizes a DER-encoded secp256r1 signature to compact format with low-S normalization.
     *
     * This function performs the following steps:
     * 1. Parses DER format via [parseDerSignature], which returns R and S as BigIntegers
     * 2. Normalizes S to low-S form if S > halfOrder
     * 3. Pads both R and S to exactly 32 bytes
     * 4. Returns concatenated R || S (64 bytes total)
     *
     * Low-S normalization ensures that s values greater than half the curve order
     * are converted to their complements (n - s), which is required for Stellar/Soroban
     * signature verification.
     *
     * @param derSignature DER-encoded signature bytes
     * @return Compact 64-byte signature (32-byte r || 32-byte s)
     * @throws ValidationException.InvalidInput if the DER format is invalid
     *
     * Example:
     * ```kotlin
     * val derSig = byteArrayOf(...)  // DER-encoded signature from WebAuthn
     * val compactSig = SmartAccountUtils.normalizeSignature(derSig)
     * // compactSig is now 64 bytes: r (32 bytes) || s (32 bytes)
     * ```
     */
    fun normalizeSignature(derSignature: ByteArray): ByteArray {
        val (rBigInt, sBigInt) = parseDerSignature(derSignature)

        // If s > halfOrder, normalize: s = n - s
        val sNormalized = if (sBigInt > halfCurveOrder) curveOrder - sBigInt else sBigInt

        val rPadded = bigIntegerToUnsignedBytes(rBigInt, 32)
        val sPadded = bigIntegerToUnsignedBytes(sNormalized, 32)

        return rPadded + sPadded
    }

    // ========================================================================
    // Public Key Extraction
    // ========================================================================

    /**
     * Extracts the secp256r1 public key from a WebAuthn registration response.
     *
     * The first source given decides; an empty [publicKey] counts as not given:
     *
     * 1. [publicKey]: a raw uncompressed key (65 bytes with the 0x04 prefix) or a P-256
     *    SubjectPublicKeyInfo, the form of the browser's `getPublicKey()` and of the `publicKey`
     *    member of a registration response.
     * 2. [authenticatorData]: the COSE key in its attested credential data.
     * 3. [attestationObject]: the COSE key in the attested credential data of its `authData`.
     *
     * A COSE key must be an ES256 key on P-256 (kty 2, alg -7, crv 1, 32-byte coordinates). The
     * extracted key must lie on the secp256r1 curve.
     *
     * @param publicKey Optional raw key or P-256 SubjectPublicKeyInfo
     * @param authenticatorData Optional raw authenticator data from WebAuthn registration
     * @param attestationObject Optional raw attestation object from WebAuthn registration
     * @return Uncompressed secp256r1 public key (65 bytes: 0x04 prefix + X + Y)
     * @throws ValidationException.InvalidInput if no source is given, or the first source given
     *         holds no valid secp256r1 key
     *
     * Example:
     * ```kotlin
     * val pk = SmartAccountUtils.extractPublicKeyFromRegistration(
     *     publicKey = registrationResult.publicKey,
     *     attestationObject = registrationResult.attestationObject
     * )
     * ```
     */
    fun extractPublicKeyFromRegistration(
        publicKey: ByteArray? = null,
        authenticatorData: ByteArray? = null,
        attestationObject: ByteArray? = null
    ): ByteArray {
        if (publicKey != null && publicKey.isNotEmpty()) {
            val key = if (publicKey.size == SmartAccountConstants.SECP256R1_PUBLIC_KEY_SIZE) {
                publicKey
            } else {
                WebAuthnCborParser.extractPublicKeyFromSpki(publicKey) ?: throw ValidationException.invalidInput(
                    "publicKey",
                    "Expected a raw uncompressed secp256r1 key of " +
                        "${SmartAccountConstants.SECP256R1_PUBLIC_KEY_SIZE} bytes or a P-256 " +
                        "SubjectPublicKeyInfo, got ${publicKey.size} bytes"
                )
            }
            requireValidPublicKey(key)
            return key
        }
        if (authenticatorData != null) return extractPublicKeyFromAuthenticatorData(authenticatorData)
        if (attestationObject != null) return extractPublicKeyFromAttestationObject(attestationObject)

        throw ValidationException.invalidInput(
            "registration",
            "Could not extract public key from attestation response: " +
                "no publicKey, authenticatorData, or attestationObject provided"
        )
    }

    /**
     * Checks that [publicKey] is an uncompressed secp256r1 key on the curve: 65 bytes, the 0x04
     * prefix, then X and Y, each below the field prime.
     *
     * @throws ValidationException.InvalidInput naming the field `publicKey` if the key is not
     *         such a key
     */
    internal fun requireValidPublicKey(publicKey: ByteArray) {
        if (publicKey.size != SmartAccountConstants.SECP256R1_PUBLIC_KEY_SIZE ||
            publicKey[0] != SmartAccountConstants.UNCOMPRESSED_PUBKEY_PREFIX
        ) {
            val prefix = publicKey.firstOrNull()?.let { " with the prefix 0x${Util.bytesToHex(byteArrayOf(it))}" }
            throw ValidationException.invalidInput(
                "publicKey",
                "Expected an uncompressed secp256r1 key of ${SmartAccountConstants.SECP256R1_PUBLIC_KEY_SIZE} " +
                    "bytes with the 0x04 prefix, got ${publicKey.size} bytes${prefix.orEmpty()}"
            )
        }
        validatePointOnCurve(publicKey.copyOfRange(1, 33), publicKey.copyOfRange(33, 65))
    }

    /**
     * Extracts the secp256r1 public key from the attested credential data of WebAuthn
     * authenticator data.
     *
     * Authenticator data layout:
     * ```
     * [0..31]   rpIdHash          (32 bytes)
     * [32]      flags             (1 byte, AT flag 0x40 marks attested credential data)
     * [33..36]  signCount         (4 bytes, big-endian)
     * [37..52]  aaguid            (16 bytes)
     * [53..54]  credentialIdLen   (2 bytes, big-endian)
     * [55..55+N-1] credentialId  (N bytes)
     * [55+N..]  COSE public key   (CBOR map)
     * ```
     *
     * @param authenticatorData Raw authenticator data bytes
     * @return Uncompressed secp256r1 public key (65 bytes)
     * @throws ValidationException.InvalidInput if the data carries no attested credential data,
     *         its COSE key is not an ES256 key on P-256, or the key does not lie on the curve
     */
    internal fun extractPublicKeyFromAuthenticatorData(authenticatorData: ByteArray): ByteArray {
        val headerSize = WebAuthnCborParser.ATTESTED_CRED_DATA_HEADER_SIZE
        if (authenticatorData.size < headerSize ||
            authenticatorData[WebAuthnCborParser.FLAGS_OFFSET].toInt() and ATTESTED_CREDENTIAL_DATA_FLAG == 0
        ) {
            throw ValidationException.invalidInput(
                "authenticatorData",
                "Authenticator data of ${authenticatorData.size} bytes carries no attested credential data"
            )
        }
        val credentialIdLength =
            ((authenticatorData[headerSize - 2].toInt() and 0xFF) shl 8) or
                (authenticatorData[headerSize - 1].toInt() and 0xFF)
        val coseKeyStart = headerSize + credentialIdLength
        val publicKey = if (coseKeyStart < authenticatorData.size) {
            WebAuthnCborParser.extractPublicKeyFromCoseKey(
                authenticatorData.copyOfRange(coseKeyStart, authenticatorData.size)
            )
        } else {
            null
        }
        if (publicKey == null) {
            throw ValidationException.invalidInput(
                "authenticatorData",
                "The credential public key in the authenticator data is not an ES256 COSE key " +
                    "on P-256 with 32-byte coordinates"
            )
        }
        requireValidPublicKey(publicKey)
        return publicKey
    }

    /**
     * Extracts the secp256r1 public key from a CBOR-encoded WebAuthn attestation object: the
     * COSE key in the attested credential data of its `authData` byte string.
     *
     * @param attestationObject Raw attestation object data from WebAuthn registration
     * @return Uncompressed secp256r1 public key (65 bytes: 0x04 prefix + X + Y)
     * @throws ValidationException.InvalidInput if the object is not a CBOR map with an `authData`
     *         byte string, or its authenticator data holds no valid key
     */
    internal fun extractPublicKeyFromAttestationObject(attestationObject: ByteArray): ByteArray {
        val authenticatorData = WebAuthnCborParser.extractAuthenticatorDataFromAttestation(attestationObject)
            ?: throw ValidationException.invalidInput(
                "attestationObject",
                "The attestation object is not a CBOR map with an authData byte string"
            )
        return extractPublicKeyFromAuthenticatorData(authenticatorData)
    }

    // ========================================================================
    // Credential ID
    // ========================================================================

    /**
     * Returns the canonical form of a credential ID: the decoded bytes encoded again as unpadded
     * base64url, so the padded and unpadded spellings in the base64url and the standard base64
     * alphabet name the same credential.
     *
     * @throws ValidationException.InvalidInput if [credentialId] is empty, carries padding that
     *   does not fill its last group of four characters, or is not base64 or base64url
     */
    internal fun canonicalCredentialId(credentialId: String): String {
        if (credentialId.isEmpty()) {
            throw ValidationException.invalidInput("credentialId", "Credential ID cannot be empty")
        }
        fun notBase64url(cause: Throwable?) = ValidationException.invalidInput(
            "credentialId",
            "Credential ID is not base64url: ${SecretSeedRedaction.keyPositionText(credentialId)}",
            cause
        )
        // Util.base64urlDecode completes short padding, so "AA=" would decode as "AA==".
        if (credentialId.endsWith('=') && credentialId.length % 4 != 0) throw notBase64url(null)
        val bytes = try {
            Util.base64urlDecode(credentialId.replace('+', '-').replace('/', '_'))
        } catch (e: IllegalArgumentException) {
            throw notBase64url(e)
        }
        return Util.base64urlEncode(bytes)
    }

    // ========================================================================
    // Contract Salt
    // ========================================================================

    /**
     * Computes the contract salt from a WebAuthn credential ID.
     *
     * The salt is used as part of the contract address derivation process to ensure
     * each credential ID results in a unique contract address. This is computed as
     * the SHA-256 hash of the credential ID.
     *
     * @param credentialId WebAuthn credential ID
     * @return SHA-256 hash of the credential ID (32 bytes)
     *
     * Example:
     * ```kotlin
     * val credentialId = ... // from WebAuthn registration
     * val salt = SmartAccountUtils.getContractSalt(credentialId)
     * ```
     */
    suspend fun getContractSalt(credentialId: ByteArray): ByteArray {
        return getSha256Crypto().hash(credentialId)
    }

    // ========================================================================
    // Contract Address Derivation
    // ========================================================================

    /**
     * Derives the smart account contract address from a credential ID and deployer.
     *
     * Computes the deterministic contract address that will be created when deploying
     * a smart account contract with the given credential ID from the specified deployer
     * account on the specified network.
     *
     * Algorithm:
     * ```
     * salt = SHA256(credentialId)
     * deployerAddress = SCAddress::Account(deployerPublicKey)
     * networkId = SHA256(networkPassphrase as UTF-8)
     *
     * preimage = HashIdPreimage::ContractId {
     *   networkId: networkId,
     *   contractIdPreimage: ContractIdPreimage::FromAddress {
     *     address: deployerAddress,
     *     salt: Uint256(salt)
     *   }
     * }
     *
     * contractIdBytes = SHA256(XDR_encode(preimage))
     * contractId = StrKey.encodeContract(contractIdBytes)
     * ```
     *
     * @param credentialId WebAuthn credential ID used to generate the salt
     * @param deployerPublicKey Stellar account ID (G-address) of the deployer
     * @param networkPassphrase Network passphrase (e.g., "Test SDF Network ; September 2015")
     * @return Contract address as a C-address (StrKey encoded)
     * @throws ValidationException.InvalidAddress if the deployer public key is invalid
     * @throws ValidationException.InvalidInput if contract ID encoding fails
     * @throws TransactionException.SigningFailed if hash computation fails
     *
     * Example:
     * ```kotlin
     * val credentialId = ... // from WebAuthn registration
     * val deployerKey = "GBXYZ..." // deployer G-address
     * val networkPassphrase = "Test SDF Network ; September 2015"
     * val contractAddress = SmartAccountUtils.deriveContractAddress(
     *     credentialId,
     *     deployerKey,
     *     networkPassphrase
     * )
     * println("Contract will be deployed at: $contractAddress")
     * ```
     */
    suspend fun deriveContractAddress(
        credentialId: ByteArray,
        deployerPublicKey: String,
        networkPassphrase: String
    ): String {
        // Step 1: Compute contract salt from credential ID
        val contractSalt = getContractSalt(credentialId)

        // Step 2: Create deployer SCAddress from public key
        val deployerAddress: SCAddressXdr = try {
            val keyPair = KeyPair.fromAccountId(deployerPublicKey)
            SCAddressXdr.AccountId(keyPair.getXdrAccountId())
        } catch (e: Exception) {
            throw ValidationException.invalidAddress(
                SecretSeedRedaction.keyPositionText(deployerPublicKey),
                e
            )
        }

        // Step 3: Compute network ID (SHA-256 of network passphrase)
        val networkIdBytes = getSha256Crypto().hash(networkPassphrase.encodeToByteArray())
        val networkId = HashXdr(networkIdBytes)

        // Step 4: Construct ContractIDPreimage::FromAddress
        val contractIdPreimage = ContractIDPreimageXdr.FromAddress(
            ContractIDPreimageFromAddressXdr(
                address = deployerAddress,
                salt = Uint256Xdr(contractSalt)
            )
        )

        // Step 5: Construct HashIDPreimage::ContractID
        val hashIdPreimageContractId = HashIDPreimageContractIDXdr(
            networkId = networkId,
            contractIdPreimage = contractIdPreimage
        )

        val preimage = HashIDPreimageXdr.ContractID(hashIdPreimageContractId)

        // Step 6: XDR encode the preimage
        val encodedPreimage: ByteArray = try {
            val writer = XdrWriter()
            preimage.encode(writer)
            writer.toByteArray()
        } catch (e: Exception) {
            throw TransactionException.signingFailed(
                "Failed to XDR encode contract ID preimage",
                e
            )
        }

        // Step 7: Hash the encoded preimage
        val contractIdBytes = getSha256Crypto().hash(encodedPreimage)

        // Step 8: Encode as StrKey contract ID (C-address)
        return try {
            StrKey.encodeContract(contractIdBytes)
        } catch (e: Exception) {
            throw ValidationException.invalidInput(
                "contractId",
                "Failed to encode contract ID: ${e.message}",
                e
            )
        }
    }

    // ========================================================================
    // Private Helper Functions
    // ========================================================================

    /**
     * Validates that the point (x, y) lies on the secp256r1 curve.
     *
     * Verifies the short Weierstrass equation: y^2 ≡ x^3 + a*x + b (mod p)
     *
     * Constants used (FIPS 186-4 / SEC 2):
     * - p  = 0xffffffff00000001000000000000000000000000ffffffffffffffffffffffff
     * - a  = p - 3 = 0xffffffff00000001000000000000000000000000fffffffffffffffffffffffc
     * - b  = 0x5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b
     *
     * Also verifies that both coordinates are strictly less than the field prime p.
     * Values >= p are not valid field elements and must be rejected to prevent
     * multiple byte-encodings from being accepted for the same logical point.
     *
     * @param x 32-byte big-endian X coordinate
     * @param y 32-byte big-endian Y coordinate
     * @throws ValidationException.InvalidInput if the coordinates exceed the field prime
     *         or if the point does not lie on the secp256r1 curve
     */
    private fun validatePointOnCurve(x: ByteArray, y: ByteArray) {
        val xBig = bytesToUnsignedBigInteger(x)
        val yBig = bytesToUnsignedBigInteger(y)

        // Reject the point at infinity and trivially invalid coordinates.
        if (xBig == BigInteger.ZERO || yBig == BigInteger.ZERO) {
            throw ValidationException.invalidInput(
                "publicKey",
                "The secp256r1 public key coordinates contain a zero component; " +
                    "the point is not a valid curve point"
            )
        }

        // Coordinates must be strictly less than the field prime.
        // Values >= p are not valid field elements; accepting them would silently reduce
        // them mod p and could admit multiple encodings of the same logical point.
        if (xBig >= curveP || yBig >= curveP) {
            throw ValidationException.invalidInput(
                "publicKey",
                "The secp256r1 public key coordinates exceed the field prime"
            )
        }

        // Compute left side: y^2 mod p
        val lhs = (yBig * yBig).mod(curveP)

        // Compute right side: x^3 + a*x + b mod p
        val x3 = (xBig * xBig * xBig).mod(curveP)
        val ax = (curveA * xBig).mod(curveP)
        val rhs = (x3 + ax + curveB).mod(curveP)

        if (lhs != rhs) {
            throw ValidationException.invalidInput(
                "publicKey",
                "The secp256r1 public key coordinates are not on the P-256 curve"
            )
        }
    }

    /**
     * Converts an unsigned byte array to BigInteger.
     *
     * This function interprets the byte array as an unsigned big-endian integer.
     *
     * @param bytes Unsigned byte array (big-endian)
     * @return BigInteger representation
     */
    private fun bytesToUnsignedBigInteger(bytes: ByteArray): BigInteger {
        // Convert bytes to hex string
        val hex = bytes.joinToString("") { byte ->
            (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
        }
        return BigInteger.parseString(hex, 16)
    }

    /**
     * Converts a BigInteger to unsigned byte array with padding.
     *
     * @param value BigInteger value (must be non-negative)
     * @param byteCount Target byte count (left-padded with zeros if needed)
     * @return Unsigned byte array of exact length byteCount
     * @throws IllegalArgumentException if value is negative or requires more than [byteCount] bytes
     */
    private fun bigIntegerToUnsignedBytes(value: BigInteger, byteCount: Int): ByteArray {
        require(value >= BigInteger.ZERO) {
            "Cannot convert negative BigInteger to unsigned bytes"
        }

        // Convert to hex string
        val hex = value.toString(16)

        // Ensure even number of hex digits
        val paddedHex = if (hex.length % 2 != 0) "0$hex" else hex

        // Convert hex string to byte array
        val bytes = ByteArray(paddedHex.length / 2) { i ->
            val index = i * 2
            paddedHex.substring(index, index + 2).toInt(16).toByte()
        }

        // Left-pad with zeros or throw if too large
        return when {
            bytes.size == byteCount -> bytes
            bytes.size < byteCount -> {
                // Left-pad with zeros
                val padded = ByteArray(byteCount)
                bytes.copyInto(padded, byteCount - bytes.size)
                padded
            }
            else -> throw IllegalArgumentException(
                "BigInteger value requires ${bytes.size} bytes, exceeds target size of $byteCount"
            )
        }
    }
}

