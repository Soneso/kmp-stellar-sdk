package com.soneso.stellar.sdk.integrationTests

import com.ionspin.kotlin.bignum.integer.BigInteger
import com.ionspin.kotlin.bignum.integer.Sign
import com.ionspin.kotlin.bignum.integer.util.toTwosComplementByteArray
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.secureRandomBytes
import com.soneso.stellar.sdk.smartaccount.oz.AllowCredential
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnAuthenticationResult
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnProvider
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnRegistrationResult
import com.soneso.stellar.sdk.unitTests.smartaccount.MockWebAuthnProvider.Companion.P256_P
import com.soneso.stellar.sdk.unitTests.smartaccount.TEST_PASSKEY_PUBLIC_KEY

/**
 * A WebAuthn authenticator in software: a P-256 key per registration, and assertions with the flags for a
 * present and verified user. For tests only, because the time of its calculations depends on the key.
 */
internal class SoftwareP256WebAuthnProvider : WebAuthnProvider {

    private class Passkey(val credentialId: ByteArray, val privateKey: BigInteger)

    private val passkeys = mutableListOf<Passkey>()

    /** The number of assertions the authenticator was asked for. */
    var authenticateCalls = 0
        private set

    override suspend fun register(
        challenge: ByteArray,
        userId: ByteArray,
        userName: String
    ): WebAuthnRegistrationResult {
        val passkey = Passkey(credentialId = secureRandomBytes(32), privateKey = P256.randomScalar())
        passkeys.add(passkey)
        return WebAuthnRegistrationResult(
            credentialId = passkey.credentialId,
            publicKey = P256.publicKey(passkey.privateKey),
            // The SDK takes the key from publicKey and does not read the attestation.
            attestationObject = ByteArray(0),
            transports = listOf("internal"),
            deviceType = "singleDevice",
            backedUp = false
        )
    }

    /** Signs with the first allowed passkey, or with the first registered one when the prompt names none. */
    override suspend fun authenticate(
        challenge: ByteArray,
        allowCredentials: List<AllowCredential>?
    ): WebAuthnAuthenticationResult {
        authenticateCalls++
        val passkey = passkeys.first { passkey ->
            allowCredentials == null || allowCredentials.any { it.id.contentEquals(passkey.credentialId) }
        }
        val clientDataJson = (
            """{"type":"webauthn.get","challenge":"${Util.base64urlEncode(challenge)}",""" +
                """"origin":"https://localhost","crossOrigin":false}"""
            ).encodeToByteArray()
        val userPresentAndVerified: Byte = 0x05
        val signCount = byteArrayOf(0, 0, 0, 1)
        val authenticatorData = Util.hash("localhost".encodeToByteArray()) + userPresentAndVerified + signCount
        val signature = P256.sign(
            hash = Util.hash(authenticatorData + Util.hash(clientDataJson)),
            privateKey = passkey.privateKey,
            nonce = P256.randomScalar()
        )
        return WebAuthnAuthenticationResult(
            credentialId = passkey.credentialId,
            authenticatorData = authenticatorData,
            clientDataJSON = clientDataJson,
            signature = signature.toDer()
        )
    }
}

/** Public keys and ECDSA signatures of the P-256 curve. */
internal object P256 {

    class Signature(val r: BigInteger, val s: BigInteger) {

        /** The DER form, in which an authenticator returns a signature. */
        fun toDer(): ByteArray {
            val integers = derElement(INTEGER_TAG, r.toTwosComplementByteArray()) +
                derElement(INTEGER_TAG, s.toTwosComplementByteArray())
            return derElement(SEQUENCE_TAG, integers)
        }

        /** The lengths of a P-256 signature stay below 128, where DER writes them as one byte. */
        private fun derElement(tag: Byte, content: ByteArray): ByteArray =
            byteArrayOf(tag, content.size.toByte()) + content

        private companion object {
            const val SEQUENCE_TAG: Byte = 0x30
            const val INTEGER_TAG: Byte = 0x02
        }
    }

    private class Point(val x: BigInteger, val y: BigInteger)

    private val order =
        BigInteger.parseString("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551", 16)

    private val generator = Point(
        x = unsigned(TEST_PASSKEY_PUBLIC_KEY.copyOfRange(1, 33)),
        y = unsigned(TEST_PASSKEY_PUBLIC_KEY.copyOfRange(33, 65))
    )

    /** A random private key or nonce, from 1 to the order of the curve less 1. */
    fun randomScalar(): BigInteger = unsigned(secureRandomBytes(32)).mod(order - 1) + 1

    /** The public key of [privateKey] in its uncompressed form of 65 bytes. */
    fun publicKey(privateKey: BigInteger): ByteArray {
        val point = generatorTimes(privateKey)
        val coordinates = listOf(point.x, point.y).joinToString("") { it.toString(16).padStart(64, '0') }
        return Util.hexToBytes("04$coordinates")
    }

    fun sign(hash: ByteArray, privateKey: BigInteger, nonce: BigInteger): Signature {
        val r = generatorTimes(nonce).x.mod(order)
        val s = (nonce.modInverse(order) * (unsigned(hash) + r * privateKey)).mod(order)
        return Signature(r, s)
    }

    /**
     * Doubles and adds along the bits of [scalar], which is positive and below the order. The two points of an
     * addition then always have different x coordinates, so the point at infinity does not occur.
     */
    private fun generatorTimes(scalar: BigInteger): Point =
        scalar.toString(2).drop(1).fold(generator) { point, bit ->
            val doubled = double(point)
            if (bit == '1') add(doubled, generator) else doubled
        }

    private fun double(p: Point): Point = thirdPoint(p, p, slope = divide((p.x * p.x - 1) * 3, p.y * 2))

    private fun add(p: Point, q: Point): Point = thirdPoint(p, q, slope = divide(q.y - p.y, q.x - p.x))

    /** The sum of [p] and [q], which lie on a line with this [slope]. */
    private fun thirdPoint(p: Point, q: Point, slope: BigInteger): Point {
        val x = (slope * slope - p.x - q.x).mod(P256_P)
        return Point(x, y = (slope * (p.x - x) - p.y).mod(P256_P))
    }

    private fun divide(dividend: BigInteger, divisor: BigInteger): BigInteger =
        (dividend * divisor.mod(P256_P).modInverse(P256_P)).mod(P256_P)

    private fun unsigned(bytes: ByteArray): BigInteger = BigInteger.fromByteArray(bytes, Sign.POSITIVE)
}
