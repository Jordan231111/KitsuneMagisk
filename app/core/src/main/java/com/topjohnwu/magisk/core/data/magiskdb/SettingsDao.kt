package com.topjohnwu.magisk.core.data.magiskdb

import com.topjohnwu.magisk.core.Config

class SettingsDao : MagiskDB() {

    suspend fun delete(key: String) {
        val query = "DELETE FROM ${Table.SETTINGS} WHERE key=\"$key\""
        exec(query)
    }

    suspend fun put(key: String, value: Int) {
        val kv = mapOf("key" to key, "value" to value)
        val query = "REPLACE INTO ${Table.SETTINGS} ${kv.toQuery()}"
        exec(query)
        val saved = exec("SELECT value FROM ${Table.SETTINGS} WHERE key=\"$key\" LIMIT 1") {
            it["value"]?.toIntOrNull()
        }.singleOrNull()
        if (saved != value) throw java.io.IOException("Could not confirm setting update")
    }

    // A missing counter means a normal boot. A failed read must stay unknown.
    suspend fun safeModeEnabled(): Boolean {
        val query = "SELECT COALESCE((SELECT value FROM ${Table.SETTINGS} " +
            "WHERE key=\"${Config.Key.BOOTLOOP}\" LIMIT 1), 0) AS value"
        val count = exec(query) { it["value"]?.toIntOrNull() }.singleOrNull()
            ?: throw java.io.IOException("Could not read the boot counter")
        return count >= 2
    }

    suspend fun fetch(key: String, default: Int = -1): Int {
        val query = "SELECT value FROM ${Table.SETTINGS} WHERE key=\"$key\" LIMIT 1"
        return exec(query) { it["value"]?.toIntOrNull() }.firstOrNull() ?: default
    }
}
