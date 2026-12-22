package com.soneso.smartdemo.platform

import platform.Foundation.NSUserDefaults

/** [AppStorage] in the NSUserDefaults suite [suiteName]. */
class UserDefaultsAppStorage(suiteName: String) : AppStorage {
    private val defaults = NSUserDefaults(suiteName = suiteName)
        ?: throw IllegalStateException("Could not open the NSUserDefaults suite $suiteName")

    override fun read(key: String): String? = defaults.stringForKey(key)

    override fun write(key: String, value: String) = defaults.setObject(value, forKey = key)

    override fun remove(key: String) = defaults.removeObjectForKey(key)
}
