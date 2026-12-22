//
//  SmartAccountUtilsTest.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.unitTests.smartaccount.core

import com.ionspin.kotlin.bignum.integer.BigInteger
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.StrKey
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountUtils
import com.soneso.stellar.sdk.smartaccount.core.ValidationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Tests for [SmartAccountUtils].
 *
 * Covers:
 * - DER signature parsing and validation
 * - Low-S signature normalization
 * - Public key extraction (direct, authenticator data, attestation object)
 * - Contract salt computation
 * - Contract address derivation
 * - Credential ID canonicalization
 */
class SmartAccountUtilsTest {

    // ========================================================================
    // Known secp256r1 test point used across public key extraction tests.
    // This is the NIST P-256 generator point G, which lies on the curve.
    // ========================================================================

    private val generatorX = hexToBytes(
        "6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296"
    )
    private val generatorY = hexToBytes(
        "4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5"
    )

    // Uncompressed form: 0x04 || X || Y (65 bytes)
    private val validUncompressedKey: ByteArray
        get() = byteArrayOf(0x04) + generatorX + generatorY

    // DER prefix of a P-256 SubjectPublicKeyInfo with an uncompressed point (RFC 5480)
    private val p256SpkiPrefix = hexToBytes("3059301306072a8648ce3d020106082a8648ce3d030107034200")

    // Second known-good P-256 point: public key Q from the ECDSA test vector in
    // RFC 6979 section A.2.5 (private key d = C9AFA9D8...120F6721).
    private val rfc6979PublicKeyX = hexToBytes(
        "60fed4ba255a9d31c961eb74c6356d68c049b8923b61fa6ce669622e60f29fb6"
    )
    private val rfc6979PublicKeyY = hexToBytes(
        "7903fe1008b8bc99a41ae9e95628bc64f2f1b20c2d7e9f5177a3c294d4462299"
    )

    // ========================================================================
    // parseDerSignature
    // ========================================================================

    @Test
    fun parseDerSignature_validMinimalSignature() {
        // Build a valid DER signature with small R and S values
        val r = byteArrayOf(0x01)
        val s = byteArrayOf(0x01)
        val der = buildDer(r, s)
        val (rBig, sBig) = SmartAccountUtils.parseDerSignature(der)
        assertEquals("1", rBig.toString(10))
        assertEquals("1", sBig.toString(10))
    }

    @Test
    fun parseDerSignature_valid32ByteComponents() {
        // 32-byte R and S, both well below curve order
        val r = ByteArray(32) { 0x01 }
        val s = ByteArray(32) { 0x02 }
        val (rBig, sBig) = SmartAccountUtils.parseDerSignature(buildDer(r, s))
        assertEquals(bigIntFromHex("01".repeat(32)), rBig)
        assertEquals(bigIntFromHex("02".repeat(32)), sBig)
    }

    @Test
    fun parseDerSignature_stripsLeadingZeroPadding() {
        // DER encodes a high-bit value with a leading 0x00 to keep it positive.
        // R = 0x00 || 32 bytes with high bit set; S = 0x00 || 1 byte
        val rInner = ByteArray(32) { if (it == 0) 0x80.toByte() else 0x01.toByte() }
        val rPadded = byteArrayOf(0x00) + rInner
        val s = byteArrayOf(0x01)
        val der = buildDer(rPadded, s)
        val (rBig, sBig) = SmartAccountUtils.parseDerSignature(der)
        // R is the component whose padding stripping this test exists to prove.
        assertEquals(bigIntFromHex("80" + "01".repeat(31)), rBig)
        assertEquals("1", sBig.toString(10))
    }

    @Test
    fun parseDerSignature_validStandard() {
        // 32-byte R and S with the high bit clear, so no DER padding is involved
        val rBytes = hexToBytes("1c7ab8e46f91d3f9dbff8c50a37a0d13bbf835ac31c5d0da2dbf1e8a91c10521")
        val sBytes = hexToBytes("2a3b4c5d6e7f8091a2b3c4d5e6f70819283746556677889900aabbccddeeff01")
        val (rBig, sBig) = SmartAccountUtils.parseDerSignature(buildDer(rBytes, sBytes))
        assertEquals(
            bigIntFromHex("1c7ab8e46f91d3f9dbff8c50a37a0d13bbf835ac31c5d0da2dbf1e8a91c10521"),
            rBig
        )
        assertEquals(
            bigIntFromHex("2a3b4c5d6e7f8091a2b3c4d5e6f70819283746556677889900aabbccddeeff01"),
            sBig
        )
    }

    @Test
    fun parseDerSignature_leadingZeroStrippedFromR() {
        // R carries the 0x00 byte DER prepends when the high bit is set; the value is unchanged
        val rBytes = hexToBytes("b23694f0367f3e621a8458fc24d1dce654be3e2e2c1bacea40cd7a5e7a134540")
        val sBytes = hexToBytes("1c7ab8e46f91d3f9dbff8c50a37a0d13bbf835ac31c5d0da2dbf1e8a91c10521")
        val der = buildDer(byteArrayOf(0x00) + rBytes, sBytes)
        val (rBig, sBig) = SmartAccountUtils.parseDerSignature(der)
        assertEquals(
            bigIntFromHex("b23694f0367f3e621a8458fc24d1dce654be3e2e2c1bacea40cd7a5e7a134540"),
            rBig
        )
        assertEquals(
            bigIntFromHex("1c7ab8e46f91d3f9dbff8c50a37a0d13bbf835ac31c5d0da2dbf1e8a91c10521"),
            sBig
        )
    }

    @Test
    fun parseDerSignature_leadingZeroStrippedFromS() {
        val rBytes = hexToBytes("1c7ab8e46f91d3f9dbff8c50a37a0d13bbf835ac31c5d0da2dbf1e8a91c10521")
        val sBytes = hexToBytes("d7fbd22ba32e17ce0f862e83e9c43e768eb3cc7a4ce050f6f71f33f27ce97ba2")
        val der = buildDer(rBytes, byteArrayOf(0x00) + sBytes)
        val (rBig, sBig) = SmartAccountUtils.parseDerSignature(der)
        assertEquals(
            bigIntFromHex("1c7ab8e46f91d3f9dbff8c50a37a0d13bbf835ac31c5d0da2dbf1e8a91c10521"),
            rBig
        )
        assertEquals(
            bigIntFromHex("d7fbd22ba32e17ce0f862e83e9c43e768eb3cc7a4ce050f6f71f33f27ce97ba2"),
            sBig
        )
    }

    @Test
    fun parseDerSignature_tooShort() {
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.parseDerSignature(ByteArray(7))
        }
        assertTrue(ex.message!!.contains("Invalid DER signature format"))
    }

    @Test
    fun parseDerSignature_wrongLeadingByte() {
        val der = byteArrayOf(0x31, 0x06, 0x02, 0x01, 0x01, 0x02, 0x01, 0x01)
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.parseDerSignature(der)
        }
        assertTrue(ex.message!!.contains("Invalid DER signature format"))
    }

    @Test
    fun parseDerSignature_lengthMismatch() {
        // Declare total length as 7 but actual remaining is 6
        val der = byteArrayOf(0x30, 0x07, 0x02, 0x01, 0x01, 0x02, 0x01, 0x01)
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.parseDerSignature(der)
        }
        assertTrue(ex.message!!.contains("declared length does not match"))
    }

    @Test
    fun parseDerSignature_missingRMarker() {
        // 0x03 instead of 0x02 for R marker
        val der = byteArrayOf(0x30, 0x06, 0x03, 0x01, 0x01, 0x02, 0x01, 0x01)
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.parseDerSignature(der)
        }
        assertTrue(ex.message!!.contains("missing r component marker"))
    }

    @Test
    fun parseDerSignature_zeroLengthR() {
        // R length = 0. Structure: 0x30 0x06 [0x02 0x00] [0x02 0x02 0x01 0x01]
        // Total remaining = 2 (r envelope) + 4 (s envelope with 2-byte value) = 6.
        // Full size = 8 bytes, which passes the minimum-length check (>= 8).
        val der = byteArrayOf(0x30, 0x06, 0x02, 0x00, 0x02, 0x02, 0x01, 0x01)
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.parseDerSignature(der)
        }
        assertTrue(ex.message!!.contains("r component length 0 is out of range"))
    }

    @Test
    fun parseDerSignature_truncatedRComponent() {
        // R length claims 10 bytes but only 1 follows
        val der = byteArrayOf(0x30, 0x06, 0x02, 0x0A, 0x01, 0x02, 0x01, 0x01)
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.parseDerSignature(der)
        }
        assertTrue(ex.message!!.contains("truncated r component"))
    }

    @Test
    fun parseDerSignature_missingSMarker() {
        // S marker byte is 0x03 instead of 0x02
        val der = byteArrayOf(0x30, 0x06, 0x02, 0x01, 0x01, 0x03, 0x01, 0x01)
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.parseDerSignature(der)
        }
        assertTrue(ex.message!!.contains("missing s component marker"))
    }

    @Test
    fun parseDerSignature_zeroLengthS() {
        // S length = 0. Structure: 0x30 0x06 [0x02 0x02 0x01 0x01] [0x02 0x00]
        // Total remaining = 4 (r envelope with 2-byte value) + 2 (s envelope) = 6.
        // Full size = 8 bytes, which passes the minimum-length check (>= 8).
        val der = byteArrayOf(0x30, 0x06, 0x02, 0x02, 0x01, 0x01, 0x02, 0x00)
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.parseDerSignature(der)
        }
        assertTrue(ex.message!!.contains("s component length 0 is out of range"))
    }

    @Test
    fun parseDerSignature_truncatedSComponent() {
        val der = byteArrayOf(0x30, 0x06, 0x02, 0x01, 0x01, 0x02, 0x0A, 0x01)
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.parseDerSignature(der)
        }
        assertTrue(ex.message!!.contains("truncated s component"))
    }

    @Test
    fun parseDerSignature_trailingBytesAfterS() {
        // Valid DER content followed by an extra byte.
        // buildDer sets the length correctly, so appending creates an outer-length mismatch.
        val validDer = buildDer(byteArrayOf(0x01), byteArrayOf(0x01))
        val withTrailing = validDer + byteArrayOf(0xFF.toByte())
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.parseDerSignature(withTrailing)
        }
        assertTrue(ex.message!!.contains("declared length does not match"))
    }

    @Test
    fun parseDerSignature_trailingBytesInsideEnvelope() {
        // Create a DER where the outer length includes trailing bytes after S
        val r = byteArrayOf(0x01)
        val s = byteArrayOf(0x01)
        // Manual construction: 0x30 [totalLen] 0x02 0x01 R 0x02 0x01 S 0xFF
        val totalLen = 3 + 3 + 1 // r_part + s_part + trailing
        val der = byteArrayOf(
            0x30, totalLen.toByte(),
            0x02, 0x01, r[0],
            0x02, 0x01, s[0],
            0xFF.toByte()
        )
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.parseDerSignature(der)
        }
        assertTrue(ex.message!!.contains("trailing bytes after s component"))
    }

    @Test
    fun parseDerSignature_r33BytesWithoutLeadingZero() {
        // 33 bytes without a leading zero encode a value above 2^256, beyond the curve order
        val r = ByteArray(33) { 0x01 }
        val s = byteArrayOf(0x01)
        val der = buildDer(r, s)
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.parseDerSignature(der)
        }
        assertTrue(ex.message!!.contains("r component exceeds curve order"))
    }

    @Test
    fun parseDerSignature_s34BytesRefused() {
        val r = byteArrayOf(0x01)
        val s = byteArrayOf(0x00) + ByteArray(33) { 0x81.toByte() }
        val der = buildDer(r, s)
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.parseDerSignature(der)
        }
        assertTrue(ex.message!!.contains("s component length 34 is out of range"))
    }

    @Test
    fun parseDerSignature_superfluousLeadingZeroRefused() {
        // 0x00 before 0x7f is not needed for a positive value, so DER forbids it
        val rEx = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.parseDerSignature(buildDer(byteArrayOf(0x00, 0x7f), byteArrayOf(0x01)))
        }
        assertEquals(
            "Invalid input for derSignature: Invalid DER signature: r component has a superfluous leading zero",
            rEx.message
        )
        val sEx = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.parseDerSignature(buildDer(byteArrayOf(0x01), byteArrayOf(0x00, 0x00, 0x01)))
        }
        assertTrue(sEx.message!!.contains("s component has a superfluous leading zero"))
    }

    @Test
    fun parseDerSignature_negativeComponentRefused() {
        // A first byte with the high bit set is a negative DER INTEGER
        val rEx = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.parseDerSignature(buildDer(byteArrayOf(0x80.toByte()), byteArrayOf(0x01)))
        }
        assertTrue(rEx.message!!.contains("r component is negative"))
        val sEx = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.parseDerSignature(buildDer(byteArrayOf(0x01), ByteArray(32) { 0xFF.toByte() }))
        }
        assertTrue(sEx.message!!.contains("s component is negative"))
    }

    @Test
    fun parseDerSignature_rIsZero() {
        // R = 0x00 with no other bytes; after stripping, size == 1 and value == 0x00
        val r = byteArrayOf(0x00)
        val s = byteArrayOf(0x01)
        val der = buildDer(r, s)
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.parseDerSignature(der)
        }
        assertTrue(ex.message!!.contains("r component is zero"))
    }

    @Test
    fun parseDerSignature_sIsZero() {
        val r = byteArrayOf(0x01)
        val s = byteArrayOf(0x00)
        val der = buildDer(r, s)
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.parseDerSignature(der)
        }
        assertTrue(ex.message!!.contains("s component is zero"))
    }

    @Test
    fun parseDerSignature_rOfCurveOrderWithoutLeadingZero_isNegative() {
        // secp256r1 curve order n = FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551
        // Without the 0x00 byte DER requires before a high bit, the INTEGER is negative
        val rBytes = hexToBytes(
            "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551"
        )
        val s = byteArrayOf(0x01)
        val der = buildDer(rBytes, s)
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.parseDerSignature(der)
        }
        assertTrue(ex.message!!.contains("r component is negative"))
    }

    @Test
    fun parseDerSignature_sOfCurveOrderWithoutLeadingZero_isNegative() {
        val r = byteArrayOf(0x01)
        val sBytes = hexToBytes(
            "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551"
        )
        val der = buildDer(r, sBytes)
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.parseDerSignature(der)
        }
        assertTrue(ex.message!!.contains("s component is negative"))
    }

    @Test
    fun parseDerSignature_rEqualsCurveOrder() {
        // n in canonical DER form: the high bit is set, so a 0x00 padding byte is prepended.
        // Stripping must happen before the range check, otherwise the 33-byte size rejects first.
        val nWithPrefix = hexToBytes(
            "00ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551"
        )
        val s = byteArrayOf(0x01)
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.parseDerSignature(buildDer(nWithPrefix, s))
        }
        assertTrue(ex.message!!.contains("r component exceeds curve order"))
    }

    @Test
    fun parseDerSignature_sEqualsCurveOrder() {
        val r = byteArrayOf(0x01)
        val nWithPrefix = hexToBytes(
            "00ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551"
        )
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.parseDerSignature(buildDer(r, nWithPrefix))
        }
        assertTrue(ex.message!!.contains("s component exceeds curve order"))
    }

    @Test
    fun parseDerSignature_rAboveCurveOrder() {
        // n + 1 is above the valid range [1, n-1]
        val nPlusOneWithPrefix = hexToBytes(
            "00ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632552"
        )
        val s = byteArrayOf(0x01)
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.parseDerSignature(buildDer(nPlusOneWithPrefix, s))
        }
        assertTrue(ex.message!!.contains("r component exceeds curve order"))
    }

    @Test
    fun parseDerSignature_rJustBelowCurveOrder() {
        // n - 1 is valid
        val rBytes = hexToBytes(
            "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632550"
        )
        val s = byteArrayOf(0x01)
        // R has high bit set, so DER needs 0x00 prefix
        val rDer = byteArrayOf(0x00) + rBytes
        val der = buildDer(rDer, s)
        val (rBig, sBig) = SmartAccountUtils.parseDerSignature(der)
        assertEquals(
            bigIntFromHex("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632550"),
            rBig
        )
        assertEquals(BigInteger.ONE, sBig)
    }

    @Test
    fun parseDerSignature_sJustBelowCurveOrder() {
        // S = n - 1 is in range; parseDerSignature enforces only [1, n-1] and leaves
        // the low-S folding to normalizeSignature
        val r = byteArrayOf(0x01)
        val sBytes = hexToBytes(
            "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632550"
        )
        val der = buildDer(r, byteArrayOf(0x00) + sBytes)
        val (rBig, sBig) = SmartAccountUtils.parseDerSignature(der)
        assertEquals(BigInteger.ONE, rBig)
        assertEquals(
            bigIntFromHex("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632550"),
            sBig
        )
    }

    // ========================================================================
    // normalizeSignature
    // ========================================================================

    @Test
    fun normalizeSignature_outputIs64Bytes() {
        val r = byteArrayOf(0x01)
        val s = byteArrayOf(0x01)
        val der = buildDer(r, s)
        val compact = SmartAccountUtils.normalizeSignature(der)
        assertEquals(64, compact.size)
    }

    @Test
    fun normalizeSignature_lowSUnchanged() {
        // S = 1, which is well below halfOrder; should remain 1
        val rMinimal = byteArrayOf(0x0A)
        val sMinimal = byteArrayOf(0x01)
        val der = buildDer(rMinimal, sMinimal)
        val compact = SmartAccountUtils.normalizeSignature(der)

        // Last byte of R portion (bytes 0..31) should be 0x0A
        assertEquals(0x0A.toByte(), compact[31])
        // Last byte of S portion (bytes 32..63) should be 0x01
        assertEquals(0x01.toByte(), compact[63])
    }

    @Test
    fun normalizeSignature_highSIsNormalized() {
        // Use S = curveOrder - 1 (which is > halfOrder), should become n - S = 1
        val sBytes = hexToBytes(
            "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632550"
        )
        // DER requires 0x00 prefix for high-bit values
        val sDer = byteArrayOf(0x00) + sBytes
        val rMinimal = byteArrayOf(0x01)
        val der = buildDer(rMinimal, sDer)
        val compact = SmartAccountUtils.normalizeSignature(der)

        assertEquals(64, compact.size)
        // Normalized S should be n - (n-1) = 1
        // So bytes 32..62 should be zero and byte 63 should be 0x01
        for (i in 32..62) {
            assertEquals(0x00.toByte(), compact[i], "Byte $i should be zero")
        }
        assertEquals(0x01.toByte(), compact[63])
    }

    @Test
    fun normalizeSignature_sEqualToHalfOrder() {
        // S = halfOrder (n/2 rounded down); this is NOT > halfOrder, so no normalization.
        // n  = FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551
        // n/2 = 7FFFFFFF800000007FFFFFFFFFFFFFFFDE737D56D38BCF4279DCE5617E3192A8
        val halfOrder = hexToBytes(
            "7fffffff800000007fffffffffffffffde737d56d38bcf4279dce5617e3192a8"
        )
        // High bit (0x7f) is not set, so no 0x00 DER prefix needed
        val rMinimal = byteArrayOf(0x01)
        val der = buildDer(rMinimal, halfOrder)
        val compact = SmartAccountUtils.normalizeSignature(der)
        assertEquals(64, compact.size)
        // S portion should equal halfOrder
        assertContentEquals(halfOrder, compact.copyOfRange(32, 64))
    }

    @Test
    fun normalizeSignature_halfOrderPlusOne() {
        // S = halfOrder + 1 is the smallest high-S value; n - S folds it back to halfOrder
        val der = hexToBytes(
            "3044022001020304050607080910111213141516171819202122232425262728293031320220" +
                "7fffffff800000007fffffffffffffffde737d56d38bcf4279dce5617e3192a9"
        )
        val expected = hexToBytes(
            "0102030405060708091011121314151617181920212223242526272829303132" +
                "7fffffff800000007fffffffffffffffde737d56d38bcf4279dce5617e3192a8"
        )
        val compact = SmartAccountUtils.normalizeSignature(der)
        assertEquals(64, compact.size)
        assertContentEquals(expected, compact)
    }

    @Test
    fun normalizeSignature_curveOrderConstantVerification() {
        // n - (n - 1) == 1 holds only if the curve order constant is exact to the bit
        val der = hexToBytes(
            "3026" +
                "020101" +
                "022100ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632550"
        )
        val compact = SmartAccountUtils.normalizeSignature(der)
        assertContentEquals(
            hexToBytes("0000000000000000000000000000000000000000000000000000000000000001"),
            compact.copyOfRange(32, 64)
        )
    }

    @Test
    fun normalizeSignature_realisticWebAuthnHighS() {
        // Authenticator-shaped signature: 33-byte R and 33-byte S, S above halfOrder
        val der = hexToBytes(
            "3046" +
                "022100b23694f0367f3e621a8458fc24d1dce654be3e2e2c1bacea40cd7a5e7a134540" +
                "022100d7fbd22ba32e17ce0f862e83e9c43e768eb3cc7a4ce050f6f71f33f27ce97ba2"
        )
        val expected = hexToBytes(
            "b23694f0367f3e621a8458fc24d1dce654be3e2e2c1bacea40cd7a5e7a134540" +
                "28042dd35cd1e832f079d17c163bc1892e332e335a374d8dfc9a96d07f79a9af"
        )
        val compact = SmartAccountUtils.normalizeSignature(der)
        assertEquals(64, compact.size)
        assertContentEquals(expected, compact)
    }

    @Test
    fun normalizeSignature_realisticWebAuthnLowS() {
        // Authenticator-shaped signature with S already below halfOrder: passes through unchanged
        val der = hexToBytes(
            "3045" +
                "022100e47b78d0e44411cf2c94d2e4f14dfc2b91cc8c18ae3d9141a2798cadc9c5c8aa" +
                "02201c7ab8e46f91d3f9dbff8c50a37a0d13bbf835ac31c5d0da2dbf1e8a91c10521"
        )
        val expected = hexToBytes(
            "e47b78d0e44411cf2c94d2e4f14dfc2b91cc8c18ae3d9141a2798cadc9c5c8aa" +
                "1c7ab8e46f91d3f9dbff8c50a37a0d13bbf835ac31c5d0da2dbf1e8a91c10521"
        )
        val compact = SmartAccountUtils.normalizeSignature(der)
        assertEquals(64, compact.size)
        assertContentEquals(expected, compact)
    }

    @Test
    fun normalizeSignature_withRequiredLeadingZero() {
        // 33-byte R with the 0x00 byte DER requires before a high bit; 1-byte S
        val der = hexToBytes(
            "3026022100ff02030405060708091011121314151617181920212223242526272829303132020110"
        )
        val expected = hexToBytes(
            "ff02030405060708091011121314151617181920212223242526272829303132" +
                "0000000000000000000000000000000000000000000000000000000000000010"
        )
        val compact = SmartAccountUtils.normalizeSignature(der)
        assertEquals(64, compact.size)
        assertContentEquals(expected, compact)
    }

    @Test
    fun normalizeSignature_shortComponents() {
        // 4-byte R and 5-byte S are left-padded to 32 bytes each
        val der = hexToBytes("300d02040102030402050506070809")
        val expected = hexToBytes(
            "0000000000000000000000000000000000000000000000000000000001020304" +
                "0000000000000000000000000000000000000000000000000000000506070809"
        )
        val compact = SmartAccountUtils.normalizeSignature(der)
        assertEquals(64, compact.size)
        assertContentEquals(expected, compact)
    }

    @Test
    fun normalizeSignature_rIsPaddedTo32Bytes() {
        val rMinimal = byteArrayOf(0x01)
        val sMinimal = byteArrayOf(0x01)
        val der = buildDer(rMinimal, sMinimal)
        val compact = SmartAccountUtils.normalizeSignature(der)
        // First 31 bytes should be zero, byte 31 should be 0x01
        for (i in 0..30) {
            assertEquals(0x00.toByte(), compact[i], "R padding byte $i should be zero")
        }
        assertEquals(0x01.toByte(), compact[31])
    }

    @Test
    fun normalizeSignature_invalidDerThrows() {
        assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.normalizeSignature(byteArrayOf(0x00, 0x01, 0x02))
        }
    }

    // ========================================================================
    // extractPublicKeyFromRegistration - publicKey (raw key or SPKI)
    // ========================================================================

    @Test
    fun extractPublicKey_directUncompressedKey() {
        val result = SmartAccountUtils.extractPublicKeyFromRegistration(
            publicKey = validUncompressedKey
        )
        assertContentEquals(validUncompressedKey, result)
    }

    @Test
    fun extractPublicKey_p256Spki() {
        val result = SmartAccountUtils.extractPublicKeyFromRegistration(
            publicKey = p256SpkiPrefix + validUncompressedKey
        )
        assertContentEquals(validUncompressedKey, result)
    }

    @Test
    fun extractPublicKey_spkiWithAnotherHeaderThrows() {
        // 26 arbitrary bytes before the point: a slice of the last 65 bytes is not accepted
        val wrapped = ByteArray(26) { 0x30 } + validUncompressedKey
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.extractPublicKeyFromRegistration(publicKey = wrapped)
        }
        assertTrue(ex.message!!.contains("got 91 bytes"))
    }

    @Test
    fun extractPublicKey_spkiOfAnotherCurveThrows() {
        // The same layout with the OID of secp256k1 (1.3.132.0.10) instead of prime256v1
        val secp256k1Spki = hexToBytes("3056301006072a8648ce3d020106052b8104000a034200") + validUncompressedKey
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.extractPublicKeyFromRegistration(publicKey = secp256k1Spki)
        }
        assertTrue(ex.message!!.contains("SubjectPublicKeyInfo"))
    }

    @Test
    fun extractPublicKey_spkiWithOffCurvePointThrows() {
        val offCurve = byteArrayOf(0x04) + generatorX + generatorX
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.extractPublicKeyFromRegistration(publicKey = p256SpkiPrefix + offCurve)
        }
        assertTrue(ex.message!!.contains("not on the P-256 curve"))
    }

    @Test
    fun extractPublicKey_compressedKeyThrows() {
        val compressed = byteArrayOf(0x02) + generatorX
        assertEquals(33, compressed.size)

        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.extractPublicKeyFromRegistration(publicKey = compressed)
        }
        assertTrue(ex.message!!.contains("got 33 bytes"))
    }

    @Test
    fun extractPublicKey_invalidPublicKeyDoesNotFallThrough() {
        // The first source given decides, even when a valid attestation object is also supplied
        val compressed = byteArrayOf(0x02) + generatorX
        assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.extractPublicKeyFromRegistration(
                publicKey = compressed,
                attestationObject = buildAttestationObject(generatorX, generatorY)
            )
        }
    }

    @Test
    fun extractPublicKey_directKeyOffCurveThrows() {
        // Valid format (0x04 prefix, 65 bytes) but invalid coordinates
        val offCurveKey = ByteArray(65)
        offCurveKey[0] = 0x04
        // X = 1, Y = 1 -- not on the curve
        offCurveKey[32] = 0x01
        offCurveKey[64] = 0x01
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.extractPublicKeyFromRegistration(publicKey = offCurveKey)
        }
        assertTrue(ex.message!!.contains("not on the P-256 curve"))
    }

    @Test
    fun extractPublicKey_directKeyZeroCoordinatesThrows() {
        // X = 0, Y = 0 (point at infinity representation)
        val zeroKey = ByteArray(65)
        zeroKey[0] = 0x04
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.extractPublicKeyFromRegistration(publicKey = zeroKey)
        }
        assertTrue(ex.message!!.contains("zero component"))
    }

    @Test
    fun extractPublicKey_directKeyCoordinatesExceedFieldPrime() {
        // X and Y both set to all 0xFF (larger than field prime p)
        val bigKey = ByteArray(65)
        bigKey[0] = 0x04
        for (i in 1..64) bigKey[i] = 0xFF.toByte()
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.extractPublicKeyFromRegistration(publicKey = bigKey)
        }
        assertTrue(ex.message!!.contains("exceed the field prime"))
    }

    @Test
    fun extractPublicKey_emptyPublicKeyCountsAsAbsent() {
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.extractPublicKeyFromRegistration(
                publicKey = ByteArray(0)
            )
        }
        assertTrue(ex.message!!.contains("Could not extract public key"))

        val result = SmartAccountUtils.extractPublicKeyFromRegistration(
            publicKey = ByteArray(0),
            attestationObject = buildAttestationObject(generatorX, generatorY)
        )
        assertContentEquals(validUncompressedKey, result)
    }

    @Test
    fun extractPublicKey_noParametersThrows() {
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.extractPublicKeyFromRegistration()
        }
        assertTrue(ex.message!!.contains("Could not extract public key"))
    }

    // ========================================================================
    // requireValidPublicKey
    // ========================================================================

    @Test
    fun requireValidPublicKey_acceptsUncompressedKeyOnTheCurve() {
        SmartAccountUtils.requireValidPublicKey(validUncompressedKey)
        SmartAccountUtils.requireValidPublicKey(byteArrayOf(0x04) + rfc6979PublicKeyX + rfc6979PublicKeyY)
    }

    @Test
    fun requireValidPublicKey_refusesWrongPrefix() {
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.requireValidPublicKey(byteArrayOf(0x02) + generatorX + generatorY)
        }
        assertEquals(
            "Invalid input for publicKey: Expected an uncompressed secp256r1 key of 65 bytes with the " +
                "0x04 prefix, got 65 bytes with the prefix 0x02",
            ex.message
        )
    }

    @Test
    fun requireValidPublicKey_refusesOffCurvePoint() {
        // G with its Y coordinate's last byte changed is not on the curve
        val offCurve = validUncompressedKey.copyOf().also { it[64] = (it[64] + 1).toByte() }
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.requireValidPublicKey(offCurve)
        }
        assertTrue(ex.message!!.contains("not on the P-256 curve"))
    }

    @Test
    fun requireValidPublicKey_refusesOtherSizes() {
        for (key in listOf(validUncompressedKey + byteArrayOf(0x00), validUncompressedKey.copyOf(64), ByteArray(0))) {
            val ex = assertFailsWith<ValidationException.InvalidInput> {
                SmartAccountUtils.requireValidPublicKey(key)
            }
            assertTrue(ex.message!!.contains("got ${key.size} bytes"))
        }
    }

    // ========================================================================
    // extractPublicKeyFromRegistration - authenticator data
    // ========================================================================

    @Test
    fun extractPublicKey_fromAuthenticatorData() {
        val authData = buildAuthenticatorData(
            credentialId = ByteArray(32),
            x = generatorX,
            y = generatorY
        )
        val result = SmartAccountUtils.extractPublicKeyFromRegistration(
            authenticatorData = authData
        )
        assertContentEquals(validUncompressedKey, result)
    }

    @Test
    fun extractPublicKeyFromAuthData_tooShortThrows() {
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.extractPublicKeyFromAuthenticatorData(ByteArray(54))
        }
        assertTrue(ex.message!!.contains("carries no attested credential data"))
    }

    @Test
    fun extractPublicKeyFromAuthData_noATFlagThrows() {
        val authData = buildAuthenticatorData(credentialId = ByteArray(0), x = generatorX, y = generatorY)
        authData[32] = 0x01 // UP only, no AT flag
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.extractPublicKeyFromAuthenticatorData(authData)
        }
        assertTrue(ex.message!!.contains("carries no attested credential data"))
    }

    @Test
    fun extractPublicKeyFromAuthData_coseKeyInAnotherOrder() {
        // y, x, crv, alg, kty: the order of the map entries does not matter
        val coseKey = byteArrayOf(0xA5.toByte(), 0x22, 0x58, 0x20) + generatorY +
            byteArrayOf(0x21, 0x58, 0x20) + generatorX +
            byteArrayOf(0x20, 0x01, 0x03, 0x26, 0x01, 0x02)
        val result = SmartAccountUtils.extractPublicKeyFromAuthenticatorData(authenticatorDataWithCoseKey(coseKey))
        assertContentEquals(validUncompressedKey, result)
    }

    @Test
    fun extractPublicKeyFromAuthData_refusesOtherKeyParameters() {
        val x = byteArrayOf(0x21, 0x58, 0x20) + generatorX
        val y = byteArrayOf(0x22, 0x58, 0x20) + generatorY
        val variants = mapOf(
            "kty OKP" to byteArrayOf(0xA5.toByte(), 0x01, 0x01, 0x03, 0x26, 0x20, 0x01) + x + y,
            "alg EdDSA" to byteArrayOf(0xA5.toByte(), 0x01, 0x02, 0x03, 0x27, 0x20, 0x01) + x + y,
            "crv P-384" to byteArrayOf(0xA5.toByte(), 0x01, 0x02, 0x03, 0x26, 0x20, 0x02) + x + y,
            "no crv" to byteArrayOf(0xA4.toByte(), 0x01, 0x02, 0x03, 0x26) + x + y,
            "x twice" to byteArrayOf(0xA6.toByte(), 0x01, 0x02, 0x03, 0x26, 0x20, 0x01) + x + x + y,
            "31-byte y" to byteArrayOf(0xA5.toByte(), 0x01, 0x02, 0x03, 0x26, 0x20, 0x01) + x +
                byteArrayOf(0x22, 0x58, 0x1F) + generatorY.copyOf(31)
        )
        for ((name, coseKey) in variants) {
            val ex = assertFailsWith<ValidationException.InvalidInput>(name) {
                SmartAccountUtils.extractPublicKeyFromAuthenticatorData(authenticatorDataWithCoseKey(coseKey))
            }
            assertTrue(ex.message!!.contains("not an ES256 COSE key"), name)
        }
    }

    @Test
    fun extractPublicKeyFromAuthData_invalidYLabelThrows() {
        val authData = buildAuthenticatorData(
            credentialId = ByteArray(0),
            x = generatorX,
            y = generatorY
        )
        // The Y label at offset 55 + 10 + 32 = 97 becomes label -4
        authData[97] = 0x23
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.extractPublicKeyFromAuthenticatorData(authData)
        }
        assertTrue(ex.message!!.contains("not an ES256 COSE key"))
    }

    @Test
    fun extractPublicKeyFromAuthData_offCurveCoordinatesThrow() {
        // Valid structure but coordinates not on curve
        val fakeX = ByteArray(32) { 0x01 }
        val fakeY = ByteArray(32) { 0x02 }
        val authData = buildAuthenticatorData(
            credentialId = ByteArray(0),
            x = fakeX,
            y = fakeY
        )
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.extractPublicKeyFromAuthenticatorData(authData)
        }
        assertTrue(ex.message!!.contains("not on the P-256 curve"))
    }

    @Test
    fun extractPublicKeyFromAuthData_bigEndianCredIdLength() {
        // credentialIdLength = 256 encodes as 0x01 0x00, so the high length byte carries the
        // value and the COSE key sits 256 bytes further into the data
        val authData = buildAuthenticatorData(
            credentialId = ByteArray(256) { 0x88.toByte() },
            x = generatorX,
            y = generatorY
        )
        val result = SmartAccountUtils.extractPublicKeyFromAuthenticatorData(authData)
        assertContentEquals(validUncompressedKey, result)
    }

    @Test
    fun extractPublicKeyFromAuthData_rfc6979TestVectorAccepted() {
        // A second known-good P-256 point confirms on-curve validation is not tied to G
        val authData = buildAuthenticatorData(
            credentialId = ByteArray(16) { 0x02 },
            x = rfc6979PublicKeyX,
            y = rfc6979PublicKeyY
        )
        val result = SmartAccountUtils.extractPublicKeyFromAuthenticatorData(authData)
        assertContentEquals(rfc6979PublicKeyX, result.copyOfRange(1, 33))
        assertContentEquals(rfc6979PublicKeyY, result.copyOfRange(33, 65))
    }

    @Test
    fun extractPublicKeyFromAuthData_zeroXRejected() {
        // X = 0 is not a valid curve point component
        val authData = buildAuthenticatorData(
            credentialId = ByteArray(16) { 0x04 },
            x = ByteArray(32),
            y = generatorY
        )
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.extractPublicKeyFromAuthenticatorData(authData)
        }
        assertTrue(ex.message!!.contains("zero component"))
    }

    @Test
    fun extractPublicKeyFromAuthData_xExceedsFieldPrimeRejected() {
        // 32 bytes of 0xFF is 2^256 - 1, which is greater than the field prime p
        val authData = buildAuthenticatorData(
            credentialId = ByteArray(16) { 0x10 },
            x = ByteArray(32) { 0xFF.toByte() },
            y = generatorY
        )
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.extractPublicKeyFromAuthenticatorData(authData)
        }
        assertTrue(ex.message!!.contains("exceed the field prime"))
    }

    @Test
    fun extractPublicKeyFromAuthData_zeroYRejected() {
        val authData = buildAuthenticatorData(
            credentialId = ByteArray(16) { 0x05 },
            x = generatorX,
            y = ByteArray(32)
        )
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.extractPublicKeyFromAuthenticatorData(authData)
        }
        assertTrue(ex.message!!.contains("zero component"))
    }

    @Test
    fun extractPublicKeyFromAuthData_yExceedsFieldPrimeRejected() {
        val authData = buildAuthenticatorData(
            credentialId = ByteArray(16) { 0x11 },
            x = generatorX,
            y = ByteArray(32) { 0xFF.toByte() }
        )
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.extractPublicKeyFromAuthenticatorData(authData)
        }
        assertTrue(ex.message!!.contains("exceed the field prime"))
    }

    @Test
    fun extractPublicKeyFromAuthData_truncatedCoseKeyThrows() {
        // The data ends after the first 25 bytes of the COSE key
        val authData = buildAuthenticatorData(credentialId = ByteArray(0), x = generatorX, y = generatorY)
            .copyOf(80)
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.extractPublicKeyFromAuthenticatorData(authData)
        }
        assertTrue(ex.message!!.contains("not an ES256 COSE key"))
    }

    @Test
    fun extractPublicKeyFromAuthData_credentialIdLengthBeyondDataThrows() {
        val authData = buildAuthenticatorData(credentialId = ByteArray(0), x = generatorX, y = generatorY)
        authData[53] = 0x01 // credentialIdLength 256, beyond the end of the data
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.extractPublicKeyFromAuthenticatorData(authData)
        }
        assertTrue(ex.message!!.contains("not an ES256 COSE key"))
    }

    // ========================================================================
    // extractPublicKeyFromRegistration - attestation object
    // ========================================================================

    @Test
    fun extractPublicKey_fromAttestationObject() {
        val attestation = buildAttestationObject(generatorX, generatorY)
        val result = SmartAccountUtils.extractPublicKeyFromRegistration(
            attestationObject = attestation
        )
        assertContentEquals(validUncompressedKey, result)
    }

    @Test
    fun extractPublicKeyFromAttestation_withoutAuthDataThrows() {
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.extractPublicKeyFromAttestationObject(ByteArray(100) { 0x00 })
        }
        assertTrue(ex.message!!.contains("not a CBOR map with an authData byte string"))

        // A two-entry map whose first key `61 FF` is not UTF-8, then a valid authData entry
        val authData = buildAuthenticatorData(ByteArray(16) { 0x07 }, generatorX, generatorY)
        val invalidKeyFirst = byteArrayOf(0xA2.toByte(), 0x61, 0xFF.toByte(), 0x40, 0x68) + "authData".encodeToByteArray() +
            byteArrayOf(0x59, (authData.size shr 8).toByte(), authData.size.toByte()) + authData
        val invalidKeyError = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.extractPublicKeyFromRegistration(attestationObject = invalidKeyFirst)
        }
        assertTrue(invalidKeyError.message!!.contains("not a CBOR map with an authData byte string"))
    }

    @Test
    fun extractPublicKeyFromAttestation_coseKeyOutsideAuthDataIsNotUsed() {
        // A COSE key after a map whose authData has no attested credential data is not read
        val authDataWithoutKey = ByteArray(37).also { it[32] = 0x01 }
        val coseKey = buildAuthenticatorData(ByteArray(0), generatorX, generatorY).copyOfRange(55, 55 + 77)
        val attestation = attestationObjectWithAuthData(authDataWithoutKey) + coseKey
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.extractPublicKeyFromAttestationObject(attestation)
        }
        assertTrue(ex.message!!.contains("carries no attested credential data"))
    }

    @Test
    fun extractPublicKeyFromAttestation_offCurveThrows() {
        val fakeX = ByteArray(32) { 0x01 }
        val fakeY = ByteArray(32) { 0x02 }
        val attestation = buildAttestationObject(fakeX, fakeY)
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.extractPublicKeyFromAttestationObject(attestation)
        }
        assertTrue(ex.message!!.contains("not on the P-256 curve"))
    }

    @Test
    fun extractPublicKey_authenticatorDataBeforeAttestationObject() {
        val authData = buildAuthenticatorData(
            credentialId = ByteArray(0),
            x = generatorX,
            y = generatorY
        )
        val result = SmartAccountUtils.extractPublicKeyFromRegistration(
            publicKey = null,
            authenticatorData = authData,
            attestationObject = buildAttestationObject(rfc6979PublicKeyX, rfc6979PublicKeyY)
        )
        assertContentEquals(validUncompressedKey, result)
    }

    // ========================================================================
    // canonicalCredentialId
    // ========================================================================

    @Test
    fun canonicalCredentialId_dropsPadding() {
        assertEquals("AQID", SmartAccountUtils.canonicalCredentialId("AQID"))
        assertEquals("AQ", SmartAccountUtils.canonicalCredentialId("AQ=="))
        assertEquals("AQI", SmartAccountUtils.canonicalCredentialId("AQI="))
        assertEquals("-_8", SmartAccountUtils.canonicalCredentialId("-_8="))
        assertEquals("-_8", SmartAccountUtils.canonicalCredentialId("+/8="))
    }

    @Test
    fun canonicalCredentialId_refusesEmptyAndNonBase64url() {
        val empty = assertFailsWith<ValidationException.InvalidInput> {
            SmartAccountUtils.canonicalCredentialId("")
        }
        assertTrue(empty.message!!.contains("Credential ID cannot be empty"))
        // "AR" carries non-zero bits after its single byte; the padding of "AA=" does not fill its group
        for (id in listOf("AR", "A", "AA=", "not base64url!!")) {
            val ex = assertFailsWith<ValidationException.InvalidInput>(id) {
                SmartAccountUtils.canonicalCredentialId(id)
            }
            assertTrue(ex.message!!.contains("Credential ID is not base64url"), id)
        }
    }

    // ========================================================================
    // getContractSalt
    // ========================================================================

    @Test
    fun getContractSalt_returnsSha256() = runTest {
        val credentialId = "test-credential-id".encodeToByteArray()
        val salt = SmartAccountUtils.getContractSalt(credentialId)
        assertEquals(32, salt.size)
    }

    @Test
    fun getContractSalt_deterministicForSameInput() = runTest {
        val credentialId = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val salt1 = SmartAccountUtils.getContractSalt(credentialId)
        val salt2 = SmartAccountUtils.getContractSalt(credentialId)
        assertContentEquals(salt1, salt2)
    }

    @Test
    fun getContractSalt_differentInputsDifferentSalts() = runTest {
        val salt1 = SmartAccountUtils.getContractSalt(byteArrayOf(0x01))
        val salt2 = SmartAccountUtils.getContractSalt(byteArrayOf(0x02))
        kotlin.test.assertFalse(salt1.contentEquals(salt2))
    }

    @Test
    fun getContractSalt_emptyInput() = runTest {
        val salt = SmartAccountUtils.getContractSalt(ByteArray(0))
        assertEquals(32, salt.size)
        // SHA-256 of empty input is the well-known hash:
        // e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855
        val expectedHex = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        val expected = hexToBytes(expectedHex)
        assertContentEquals(expected, salt)
    }

    // ========================================================================
    // deriveContractAddress
    // ========================================================================

    @Test
    fun deriveContractAddress_returnsValidCAddress() = runTest {
        val keyPair = KeyPair.random()
        val credentialId = "test-cred".encodeToByteArray()
        val address = SmartAccountUtils.deriveContractAddress(
            credentialId,
            keyPair.getAccountId(),
            Network.TESTNET.networkPassphrase
        )
        assertTrue(address.startsWith("C"), "Contract address should start with C")
        assertEquals(56, address.length, "Contract address should be 56 characters")
        // Should be decodable
        val decoded = StrKey.decodeContract(address)
        assertEquals(32, decoded.size)
    }

    @Test
    fun deriveContractAddress_deterministic() = runTest {
        val keyPair = KeyPair.random()
        val credentialId = byteArrayOf(0x01, 0x02, 0x03)
        val addr1 = SmartAccountUtils.deriveContractAddress(
            credentialId,
            keyPair.getAccountId(),
            Network.TESTNET.networkPassphrase
        )
        val addr2 = SmartAccountUtils.deriveContractAddress(
            credentialId,
            keyPair.getAccountId(),
            Network.TESTNET.networkPassphrase
        )
        assertEquals(addr1, addr2)
    }

    @Test
    fun deriveContractAddress_differentCredentialIdsDifferentAddresses() = runTest {
        val keyPair = KeyPair.random()
        val addr1 = SmartAccountUtils.deriveContractAddress(
            byteArrayOf(0x01),
            keyPair.getAccountId(),
            Network.TESTNET.networkPassphrase
        )
        val addr2 = SmartAccountUtils.deriveContractAddress(
            byteArrayOf(0x02),
            keyPair.getAccountId(),
            Network.TESTNET.networkPassphrase
        )
        assertTrue(addr1 != addr2)
    }

    @Test
    fun deriveContractAddress_differentNetworksDifferentAddresses() = runTest {
        val keyPair = KeyPair.random()
        val credentialId = byteArrayOf(0x01)
        val testnetAddr = SmartAccountUtils.deriveContractAddress(
            credentialId,
            keyPair.getAccountId(),
            Network.TESTNET.networkPassphrase
        )
        val pubnetAddr = SmartAccountUtils.deriveContractAddress(
            credentialId,
            keyPair.getAccountId(),
            Network.PUBLIC.networkPassphrase
        )
        assertTrue(testnetAddr != pubnetAddr)
    }

    @Test
    fun deriveContractAddress_invalidDeployerKeyThrows() = runTest {
        val seed = KeyPair.random().getSecretSeed()!!.concatToString()
        val error = runCatching { SmartAccountUtils.deriveContractAddress(byteArrayOf(1), seed, Network.TESTNET.networkPassphrase) }.exceptionOrNull()
        assertTrue(error is ValidationException.InvalidAddress)
        assertTrue(error.message?.contains(seed) == false)
        assertTrue(error.message?.contains("a secret seed (S...)") == true)
    }

    // ========================================================================
    // Helper functions
    // ========================================================================

    /**
     * Builds a valid DER-encoded ECDSA signature from raw R and S byte arrays.
     * R and S may already include DER padding (leading 0x00 for positive interpretation).
     */
    private fun buildDer(r: ByteArray, s: ByteArray): ByteArray {
        val rPart = byteArrayOf(0x02, r.size.toByte()) + r
        val sPart = byteArrayOf(0x02, s.size.toByte()) + s
        val totalLen = rPart.size + sPart.size
        return byteArrayOf(0x30, totalLen.toByte()) + rPart + sPart
    }

    /**
     * Builds a synthetic WebAuthn authenticator data blob with an ES256 COSE key.
     *
     * Layout:
     * [0..31]  rpIdHash (32 bytes, zeros)
     * [32]     flags (0x41 = UP + AT)
     * [33..36] signCount (4 bytes, zeros)
     * [37..52] aaguid (16 bytes, zeros)
     * [53..54] credentialIdLength (big-endian uint16, taken from credentialId.size)
     * [55..55+N-1] credentialId (N bytes)
     * [55+N..] COSE ES256 key: prefix(10) + X(32) + separator(3) + Y(32) = 77 bytes
     */
    private fun buildAuthenticatorData(
        credentialId: ByteArray,
        x: ByteArray,
        y: ByteArray
    ): ByteArray {
        val cosePrefix = byteArrayOf(
            0xA5.toByte(), 0x01, 0x02, 0x03, 0x26.toByte(), 0x20,
            0x01, 0x21, 0x58, 0x20
        )
        val ySeparator = byteArrayOf(0x22, 0x58, 0x20)

        val totalSize = 55 + credentialId.size + 10 + 32 + 3 + 32
        val data = ByteArray(totalSize)

        // flags: UP (bit 0) + AT (bit 6) = 0x41
        data[32] = 0x41.toByte()

        // credentialIdLength at bytes 53-54 (big-endian)
        data[53] = ((credentialId.size shr 8) and 0xFF).toByte()
        data[54] = (credentialId.size and 0xFF).toByte()
        credentialId.copyInto(data, 55)

        val coseStart = 55 + credentialId.size
        cosePrefix.copyInto(data, coseStart)
        x.copyInto(data, coseStart + 10)
        ySeparator.copyInto(data, coseStart + 10 + 32)
        y.copyInto(data, coseStart + 10 + 32 + 3)

        return data
    }

    /** Builds a CBOR attestation object `{fmt: "none", attStmt: {}, authData: ...}` with an ES256 key. */
    private fun buildAttestationObject(x: ByteArray, y: ByteArray): ByteArray =
        attestationObjectWithAuthData(buildAuthenticatorData(ByteArray(16) { 0x07 }, x, y))

    private fun attestationObjectWithAuthData(authData: ByteArray): ByteArray =
        byteArrayOf(0xA3.toByte(), 0x63) + "fmt".encodeToByteArray() + byteArrayOf(0x64) + "none".encodeToByteArray() +
            byteArrayOf(0x67) + "attStmt".encodeToByteArray() + byteArrayOf(0xA0.toByte()) +
            byteArrayOf(0x68) + "authData".encodeToByteArray() +
            byteArrayOf(0x59, (authData.size shr 8).toByte(), authData.size.toByte()) + authData

    /** Authenticator data whose attested credential data holds an empty credential ID and [coseKey]. */
    private fun authenticatorDataWithCoseKey(coseKey: ByteArray): ByteArray =
        ByteArray(32) + byteArrayOf(0x41) + ByteArray(4) + ByteArray(16) + byteArrayOf(0x00, 0x00) + coseKey

    private fun hexToBytes(hex: String): ByteArray {
        val cleanHex = hex.replace(" ", "")
        return ByteArray(cleanHex.length / 2) { i ->
            val index = i * 2
            cleanHex.substring(index, index + 2).toInt(16).toByte()
        }
    }

    /** Parses an unsigned base-16 string into a BigInteger for exact R/S comparisons. */
    private fun bigIntFromHex(hex: String): BigInteger = BigInteger.parseString(hex, 16)
}
