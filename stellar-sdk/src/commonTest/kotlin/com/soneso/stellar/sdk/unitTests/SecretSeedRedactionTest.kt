//
//  SecretSeedRedactionTest.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.unitTests

import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.SecretSeedRedaction
import com.soneso.stellar.sdk.StrKey
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue

class SecretSeedRedactionTest {
    @Test
    fun classifiesKeyPositionsWithoutChangingOtherValues() = runTest {
        val pair = KeyPair.random()
        val seed = pair.getSecretSeed()!!.concatToString()
        val damaged = seed.dropLast(1) + if (seed.last() == 'A') "B" else "A"
        val valid = "a secret seed (S...)"
        val suspect = "a value starting with S (not shown, it may be a secret seed)"
        val cases = listOf(
            seed to valid, damaged to suspect, seed.dropLast(1) to suspect,
            (seed + "A") to suspect, seed.lowercase() to suspect,
            " \t$seed\r\n" to valid, " \t$damaged\r\n" to suspect,
            pair.getAccountId() to null, "" to null, " \t" to null,
            " ${pair.getAccountId()} " to null
        )
        assertTrue(!StrKey.isValidEd25519SecretSeed(damaged.toCharArray()))
        for ((input, kind) in cases) {
            assertTrue(SecretSeedRedaction.seedKind(input) == kind)
            assertTrue(SecretSeedRedaction.keyPositionText(input) == (kind ?: input))
        }
    }
}
