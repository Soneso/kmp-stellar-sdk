//
//  SecretSeedRedaction.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk

/** Keeps secret seeds supplied in address and account ID positions out of error messages. */
internal object SecretSeedRedaction {
    private const val SECRET_SEED = "a secret seed (S...)"
    private const val VALUE_STARTING_WITH_S = "a value starting with S (not shown, it may be a secret seed)"

    /** Names a trimmed seed or S-prefixed value without changing its case; otherwise returns null. */
    fun seedKind(value: String): String? {
        val trimmed = value.trim()
        if (!trimmed.startsWith("S") && !trimmed.startsWith("s")) return null
        return if (StrKey.isValidEd25519SecretSeed(trimmed.toCharArray())) SECRET_SEED else VALUE_STARTING_WITH_S
    }

    /** Names a seed-like [value] in a key position, or preserves every other value verbatim. */
    fun keyPositionText(value: String): String = seedKind(value) ?: value
}
