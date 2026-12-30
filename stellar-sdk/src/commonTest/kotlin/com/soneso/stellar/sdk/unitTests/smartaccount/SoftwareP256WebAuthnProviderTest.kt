package com.soneso.stellar.sdk.unitTests.smartaccount

import com.ionspin.kotlin.bignum.integer.BigInteger
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.integrationTests.P256
import com.soneso.stellar.sdk.secureRandomBytes
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountUtils
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class SoftwareP256WebAuthnProviderTest {

    private fun number(hex: String) = BigInteger.parseString(hex, 16)

    @Test
    fun testKeyAndSignature_equalThePublishedOnes() = runTest {
        // RFC 6979, A.2.5, SHA-256, message "sample".
        val privateKey = number("C9AFA9D845BA75166B5C215767B1D6934E50C3DB36E89B127B8A622B120F6721")
        val nonce = number("A6E3C57DD01ABE90086538398355DD4C3B17AA873382B0F24D6129493D8AAD60")
        assertContentEquals(
            Util.hexToBytes(
                "04" + "60FED4BA255A9D31C961EB74C6356D68C049B8923B61FA6CE669622E60F29FB6" +
                    "7903FE1008B8BC99A41AE9E95628BC64F2F1B20C2D7E9F5177A3C294D4462299"
            ),
            P256.publicKey(privateKey)
        )
        val published = P256.sign(Util.hash("sample".encodeToByteArray()), privateKey, nonce)
        assertEquals(number("EFD48B2AACB6A8FD1140DD9CD45E81D69D2C877B56AAF991C34D0EA84EAF3716"), published.r)
        assertEquals(number("F7CB1C942D657C41D436C7A1B6E29F65F3E900DBB9AFF4064DC4AB2F843ACDA8"), published.s)
    }

    @Test
    fun testDerSignature_isReadAndNormalized() {
        val signature = P256.sign(secureRandomBytes(32), P256.randomScalar(), P256.randomScalar())
        assertEquals(signature.r to signature.s, SmartAccountUtils.parseDerSignature(signature.toDer()))
        val order = number("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551")
        val lowS = minOf(signature.s, order - signature.s)
        assertEquals(
            listOf(signature.r, lowS).joinToString("") { it.toString(16).padStart(64, '0') },
            Util.bytesToHex(SmartAccountUtils.normalizeSignature(signature.toDer()))
        )
    }
}
