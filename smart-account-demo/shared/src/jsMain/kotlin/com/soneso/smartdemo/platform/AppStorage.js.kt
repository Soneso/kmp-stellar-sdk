package com.soneso.smartdemo.platform

import kotlinx.browser.localStorage

/** [AppStorage] in `localStorage`, each key prefixed with [keyPrefix]. */
class LocalStorageAppStorage(private val keyPrefix: String) : AppStorage {
    override fun read(key: String): String? = guarded(key) { localStorage.getItem(keyPrefix + key) }

    override fun write(key: String, value: String) = guarded(key) { localStorage.setItem(keyPrefix + key, value) }

    override fun remove(key: String) = guarded(key) { localStorage.removeItem(keyPrefix + key) }

    // localStorage throws JavaScript errors (quota, storage disabled), which a Kotlin catch of
    // Exception does not catch.
    private inline fun <T> guarded(key: String, call: () -> T): T =
        try {
            call()
        } catch (e: dynamic) {
            throw IllegalStateException("localStorage failed for $key: $e")
        }
}
