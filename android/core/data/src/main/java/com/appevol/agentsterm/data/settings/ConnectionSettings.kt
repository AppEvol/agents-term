package com.appevol.agentsterm.data.settings

import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.SavedVmHost

interface SavedVmSettings {
    /** Loads remembered VMs ordered most-recently-connected first. */
    fun loadSavedVmHosts(): List<SavedVmHost> = emptyList()

    /**
     * Upserts a successfully connected VM into the bounded recent list, preserving existing
     * non-blank metadata when omitted in [entry]. Returns `false` if a non-blank token failed to
     * encrypt.
     */
    fun saveVmHost(entry: SavedVmHost): Boolean = true

    /** Removes a remembered VM and deletes any locally stored encrypted token for it. */
    fun removeSavedVmHost(host: String, port: Int) {}
}

interface ConnectionSettings : SavedVmSettings {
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

    /** Loads the last selected tab ID scoped to [host]:[port], falling back to [loadLastTabId]. */
    fun loadLastTabId(host: String, port: Int): String? = loadLastTabId()

    /** Saves the last selected tab ID scoped to [host]:[port]. */
    fun saveLastTabId(host: String, port: Int, tabId: String?) {
        saveLastTabId(tabId)
    }

    fun loadLastCwd(host: String): String? = null

    fun saveLastCwd(host: String, cwd: String?) {}
}
