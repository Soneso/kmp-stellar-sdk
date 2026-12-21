package com.soneso.smartdemo.platform

import android.content.Context

/** [AppStorage] in the SharedPreferences file [name]. */
class SharedPreferencesAppStorage(context: Context, name: String) : AppStorage {
    private val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    override fun read(key: String): String? = preferences.getString(key, null)

    override fun write(key: String, value: String) {
        check(preferences.edit().putString(key, value).commit()) { "Could not write $key" }
    }

    override fun remove(key: String) {
        check(preferences.edit().remove(key).commit()) { "Could not remove $key" }
    }
}
