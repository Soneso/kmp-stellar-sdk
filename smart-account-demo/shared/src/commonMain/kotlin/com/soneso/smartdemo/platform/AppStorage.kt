package com.soneso.smartdemo.platform

/**
 * The app's own string storage in the platform's preference store, separate from the storage of
 * the Smart Account SDK. On Android and the web a failed write or remove throws; NSUserDefaults on
 * iOS and macOS saves to disk later and reports no failure.
 */
interface AppStorage {
    fun read(key: String): String?
    fun write(key: String, value: String)
    fun remove(key: String)
}
