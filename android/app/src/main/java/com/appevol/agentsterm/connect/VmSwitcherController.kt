package com.appevol.agentsterm.connect

import androidx.compose.runtime.Immutable
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.SavedVmHost
import com.appevol.agentsterm.storage.AppSettings
import com.appevol.agentsterm.sync.AgentsTermRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

@Immutable
data class VmSwitchUiState(
    val switchingHostKey: String? = null,
    val failedHostKey: String? = null,
    val errorMessage: String? = null,
)

/**
 * Coordinates the saved VM host list, 1-tap switching between remembered VMs, and pre-filling
 * ConnectScreen when a saved host needs re-authentication.
 */
class VmSwitcherController(
    private val settings: AppSettings,
    private val repo: AgentsTermRepository,
    private val scope: CoroutineScope,
    private val clockMs: () -> Long,
    private val onBeforePersistNewVm: (ConnectionConfig) -> Unit,
    private val onSshProfileSynced: () -> Unit,
    private val onSwitchedWorkspace: () -> Unit,
    private val onOpenConnect: (preferSsh: Boolean) -> Unit,
) {
    private val _savedVmHosts = MutableStateFlow(settings.loadSavedVmHosts())
    val savedVmHosts: StateFlow<List<SavedVmHost>> = _savedVmHosts.asStateFlow()

    private val _switchState = MutableStateFlow(VmSwitchUiState())
    val switchState: StateFlow<VmSwitchUiState> = _switchState.asStateFlow()

    private val _pendingSavedVm = MutableStateFlow<SavedVmHost?>(null)
    val pendingSavedVm: StateFlow<SavedVmHost?> = _pendingSavedVm.asStateFlow()

    private var switchJob: Job? = null
    private var switchGeneration = 0L

    fun refresh() {
        _savedVmHosts.value = settings.loadSavedVmHosts()
    }

    fun clearError() {
        switchGeneration += 1L
        switchJob?.cancel()
        switchJob = null
        _switchState.value = VmSwitchUiState()
    }

    fun clearPendingSavedVm() {
        _pendingSavedVm.value = null
    }

    fun recordBootstrappedVm(sshConfig: SshBootstrapConfig, connConfig: ConnectionConfig) {
        settings.saveVmHost(
            SavedVmHost(
                host = connConfig.host.trim(),
                port = connConfig.port,
                token = connConfig.token.trim(),
                hostname = repo.chromeState.value.serverInfo?.hostname.orEmpty(),
                sshHost = sshConfig.host.trim(),
                sshUsername = sshConfig.username.trim(),
                sshPort = sshConfig.sshPort,
                sshAuthMethodKey = sshConfig.authMethod.storageKey,
                lastConnectedAtMs = clockMs(),
            ),
        )
        refresh()
    }

    fun remove(vm: SavedVmHost) {
        settings.removeSavedVmHost(vm.host, vm.port)
        refresh()
        if (_switchState.value.failedHostKey == vm.key) {
            _switchState.value = VmSwitchUiState()
        }
    }

    fun openConnectionFor(vm: SavedVmHost) {
        clearError()
        _pendingSavedVm.value = vm
        val preferSsh = !vm.hasToken && vm.sshUsername.isNotBlank()
        onOpenConnect(preferSsh)
    }

    fun switchTo(vm: SavedVmHost, onSwitched: () -> Unit = {}) {
        val current = repo.chromeState.value
        if (
            vm.matchesConfig(current.config) && current.connectionState == ConnectionState.CONNECTED
        ) {
            clearError()
            onSwitched()
            return
        }
        if (!vm.hasToken) {
            onSwitched()
            openConnectionFor(vm)
            return
        }
        val targetConfig = vm.toConnectionConfig()
        val generation = switchGeneration + 1L
        switchGeneration = generation
        switchJob?.cancel()
        _switchState.value = VmSwitchUiState(switchingHostKey = vm.key)
        switchJob = scope.launch {
            val result =
                repo.testAndConnect(
                    config = targetConfig,
                    preserveCurrentOnFailure = true,
                    onBeforePersist = { onBeforePersistNewVm(targetConfig) },
                )
            if (switchGeneration != generation) return@launch
            if (result.isSuccess) {
                syncSshProfileFromSavedVm(vm)
                refresh()
                onSwitchedWorkspace()
                _switchState.value = VmSwitchUiState()
                onSwitched()
            } else {
                _switchState.value =
                    VmSwitchUiState(
                        failedHostKey = vm.key,
                        errorMessage =
                            result.exceptionOrNull()?.message
                                ?: "Unable to reach ${vm.displayName}",
                    )
            }
        }
    }

    private fun syncSshProfileFromSavedVm(vm: SavedVmHost) {
        if (vm.sshUsername.isBlank() && vm.sshHost.isBlank()) return
        settings.saveSshProfile(
            SshProfile(
                host = vm.preferredSshHost,
                sshPort = vm.sshPort,
                username = vm.sshUsername,
                authMethod = SshAuthMethod.fromStorageKey(vm.sshAuthMethodKey),
                daemonPort = vm.port,
                isBootstrapped = settings.isHostBootstrapped(vm.preferredSshHost),
            ),
        )
        onSshProfileSynced()
    }
}
