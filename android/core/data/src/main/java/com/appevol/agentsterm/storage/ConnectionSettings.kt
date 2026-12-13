package com.appevol.agentsterm.storage

import com.appevol.agentsterm.data.ConnectionConfig

interface ConnectionSettings {
    fun loadConnection(): ConnectionConfig

    fun saveConnection(config: ConnectionConfig)

    /**
     * Persists [config] and returns `false` when a non-empty bearer token failed to encrypt and
     * could not be stored.
     */
    fun saveConnectionChecked(config: ConnectionConfig): Boolean {
        saveConnection(config)
        return true
    }

    fun loadLastTabId(): String?

    fun saveLastTabId(tabId: String?)

    fun loadLastCwd(host: String): String? = null

    fun saveLastCwd(host: String, cwd: String?) {}
}
