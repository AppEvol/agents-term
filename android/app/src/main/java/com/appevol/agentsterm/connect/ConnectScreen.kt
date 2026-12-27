package com.appevol.agentsterm.connect

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.core.ui.R as CoreUiR
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.SavedVmHost
import com.appevol.agentsterm.data.debug.sanitizeDebugText
import com.appevol.agentsterm.data.savedVmHostKey
import com.appevol.agentsterm.ui.SecureWindowEffect
import com.appevol.agentsterm.ui.defaultSecureCredentialWindows
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.CompactFadeLength
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.ThemedAlertDialog
import com.appevol.agentsterm.ui.theme.ThemedButton
import com.appevol.agentsterm.ui.theme.ThemedFilterChip
import com.appevol.agentsterm.ui.theme.ThemedHeroCard
import com.appevol.agentsterm.ui.theme.ThemedOutlinedButton
import com.appevol.agentsterm.ui.theme.ThemedSegmentedBar
import com.appevol.agentsterm.ui.theme.ThemedSegmentedTab
import com.appevol.agentsterm.ui.theme.ThemedTextButton
import com.appevol.agentsterm.ui.theme.ThemedTextField
import com.appevol.agentsterm.ui.theme.TitleBarBackground
import com.appevol.agentsterm.ui.theme.TitleBarIconButton
import com.appevol.agentsterm.ui.theme.screenBackdrop
import com.appevol.agentsterm.ui.theme.themedCalloutFrame
import com.appevol.agentsterm.ui.theme.themedCorner
import com.appevol.agentsterm.ui.theme.titleBarColors
import com.appevol.agentsterm.ui.theme.titleBarTitleStyle
import com.appevol.agentsterm.ui.theme.verticalFadingEdges
import java.util.Locale
import kotlinx.coroutines.delay

/** Live Tailscale status of this phone; null until the first reading arrives. */
@Composable
internal fun rememberTailscaleStatus(): TailscaleStatus? {
    val context = LocalContext.current.applicationContext
    return produceState<TailscaleStatus?>(initialValue = null, context) {
            tailscaleStatusFlow(context).collect { value = it }
        }
        .value
}

/** One-line hint telling the user whether this phone can reach a tailnet at all. */
@Composable
private fun TailscaleStatusHint(status: TailscaleStatus) {
    val active = status as? TailscaleStatus.Active
    val tint = if (active != null) AppTheme.colors.success else AppTheme.colors.warning
    Row(
        modifier =
            Modifier.fillMaxWidth().padding(horizontal = 4.dp).testTag("tailscale_status_hint"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = if (active != null) Icons.Rounded.CheckCircle else Icons.Rounded.Warning,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(15.dp),
        )
        Text(
            text =
                if (active != null) {
                    stringResource(R.string.tailscale_status_active, active.address)
                } else {
                    stringResource(R.string.tailscale_status_not_detected)
                },
            style = MaterialTheme.typography.labelSmall,
            color = tint,
        )
    }
}

@Immutable
data class ConnectScreenState(
    val initialConfig: ConnectionConfig,
    val sshProfile: SshProfile = SshProfile(),
    val bootstrapState: BootstrapUiState = BootstrapUiState(),
    val pendingPairing: ConnectionConfig? = null,
    val pendingSshAutofill: SshSetupAutofill? = null,
    val pendingSavedVm: SavedVmHost? = null,
    val savedVms: List<SavedVmHost> = emptyList(),
    val isTesting: Boolean = false,
    val errorMessage: String? = null,
    val canCancel: Boolean = false,
    val preferSshMode: Boolean = false,
)

@Immutable
data class ConnectScreenActions(
    val onCancel: () -> Unit = {},
    val onConnect: (ConnectionConfig) -> Unit = {},
    val onStartSshBootstrap: (SshBootstrapConfig) -> Unit = {},
    val onCancelSshBootstrap: () -> Unit = {},
    val onConfirmUnknownHostKey: (SshBootstrapConfig) -> Unit = {},
    val onDismissUnknownHostKey: () -> Unit = {},
    val onTrustNewHostKeyAndRetry: (SshBootstrapConfig) -> Unit = {},
    val onConsumedPendingPairing: () -> Unit = {},
    val onConsumedPendingSshAutofill: () -> Unit = {},
    val onConsumedPendingSavedVm: () -> Unit = {},
    val onOpenAppSettings: () -> Unit = {},
)

private enum class ConnectMode {
    SSH_BOOTSTRAP,
    DIRECT_URI,
}

/**
 * Parses the Direct Connect port field: blank uses the default daemon port (7501); any non-blank
 * input must be a valid TCP port in `1..65535` (returns null otherwise so the form shows an error
 * instead of silently falling back).
 */
internal fun parseDirectConnectPort(portText: String): Int? =
    if (portText.isBlank()) {
        7501
    } else {
        portText.trim().toIntOrNull()?.takeIf { it in 1..65535 }
    }

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun ConnectScreen(
    state: ConnectScreenState,
    actions: ConnectScreenActions = ConnectScreenActions(),
    tailscaleStatus: TailscaleStatus? = rememberTailscaleStatus(),
    secureWindowEnabled: Boolean = defaultSecureCredentialWindows(),
) {
    val initialConfig = state.initialConfig
    val sshProfile = state.sshProfile
    val bootstrapState = state.bootstrapState
    val pendingPairing = state.pendingPairing
    val pendingSshAutofill = state.pendingSshAutofill
    val pendingSavedVm = state.pendingSavedVm
    val savedVms = state.savedVms
    val isTesting = state.isTesting
    val errorMessage = state.errorMessage
    val canCancel = state.canCancel
    val preferSshMode = state.preferSshMode

    // Keep the screen awake during SSH bootstrap so Android does not suspend the SSH socket.
    val view = LocalView.current
    val autofillManager = LocalAutofillManager.current
    DisposableEffect(view, bootstrapState.isRunning) {
        val prevKeepScreenOn = view.keepScreenOn
        if (bootstrapState.isRunning) {
            view.keepScreenOn = true
        }
        onDispose {
            view.keepScreenOn = prevKeepScreenOn
        }
    }

    var mode by remember {
        mutableStateOf(
            when {
                pendingSshAutofill != null -> ConnectMode.SSH_BOOTSTRAP
                pendingPairing != null -> ConnectMode.DIRECT_URI
                preferSshMode -> ConnectMode.SSH_BOOTSTRAP
                initialConfig.isValid -> ConnectMode.DIRECT_URI
                else -> ConnectMode.SSH_BOOTSTRAP
            },
        )
    }

    // Direct / Pairing URI state
    var host by
        remember(initialConfig, sshProfile) {
            mutableStateOf(initialConfig.host.ifBlank { sshProfile.host })
        }
    var portText by
        remember(initialConfig, sshProfile) {
            mutableStateOf(
                (if (initialConfig.isValid) initialConfig.port else sshProfile.daemonPort)
                    .toString(),
            )
        }
    var token by remember(initialConfig) { mutableStateOf(initialConfig.token) }
    var showToken by remember { mutableStateOf(false) }
    var pasteFeedback by remember { mutableStateOf<String?>(null) }
    val clipboard = LocalClipboardManager.current

    // SSH + Antigravity (agy) Bootstrap state
    var sshHost by
        remember(sshProfile) { mutableStateOf(sshProfile.host.ifBlank { initialConfig.host }) }
    var sshUsername by remember(sshProfile) { mutableStateOf(sshProfile.username) }
    var sshPortText by remember(sshProfile) { mutableStateOf(sshProfile.sshPort.toString()) }
    var daemonPortText by remember(sshProfile) { mutableStateOf(sshProfile.daemonPort.toString()) }
    var sshAuthMethod by remember(sshProfile) { mutableStateOf(sshProfile.authMethod) }
    var sshPassword by remember { mutableStateOf("") }
    var showSshPassword by remember { mutableStateOf(false) }
    var sshPrivateKey by remember { mutableStateOf("") }
    var sshPassphrase by remember { mutableStateOf("") }
    var showSshPassphrase by remember { mutableStateOf(false) }
    var sshAutofillFeedback by remember { mutableStateOf<String?>(null) }
    var sshFormInteracted by remember { mutableStateOf(false) }
    var directFormInteracted by remember { mutableStateOf(false) }

    // Only block screenshots/Recents when an unmasked secret is actually visible on screen, so
    // users can still screenshot setup errors, Tailscale SSH, or masked credential forms.
    val hasVisiblePlaintextSecret =
        when (mode) {
            ConnectMode.DIRECT_URI -> showToken && token.isNotEmpty()
            ConnectMode.SSH_BOOTSTRAP ->
                when (sshAuthMethod) {
                    SshAuthMethod.TAILSCALE_SSH -> false
                    SshAuthMethod.PASSWORD -> showSshPassword && sshPassword.isNotEmpty()
                    SshAuthMethod.PRIVATE_KEY ->
                        sshPrivateKey.isNotEmpty() ||
                            (showSshPassphrase && sshPassphrase.isNotEmpty())
                }
        }
    SecureWindowEffect(enabled = secureWindowEnabled && hasVisiblePlaintextSecret)

    fun clearSshSecrets() {
        sshPassword = ""
        showSshPassword = false
        sshPrivateKey = ""
        sshPassphrase = ""
        showSshPassphrase = false
    }

    LaunchedEffect(bootstrapState.phase) {
        if (bootstrapState.phase == BootstrapPhase.SUCCEEDED) {
            clearSshSecrets()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            clearSshSecrets()
        }
    }

    if (canCancel) {
        BackHandler {
            clearSshSecrets()
            actions.onCancel()
        }
    }

    val pasteSuccessMsg = stringResource(R.string.connect_paste_success)
    val linkReviewMsg = stringResource(R.string.connect_link_review)
    val pasteInvalidMsg = stringResource(R.string.connect_paste_invalid)
    val sshPasteSuccessMsg = stringResource(R.string.ssh_paste_success)
    val sshPasteSwitchedDirectMsg = stringResource(R.string.ssh_paste_switched_direct)
    val sshPasteInvalidMsg = stringResource(R.string.ssh_paste_invalid)
    val sshInlineAutofilledMsg = stringResource(R.string.ssh_inline_autofilled)

    fun applySshAutofill(autofill: SshSetupAutofill) {
        mode = ConnectMode.SSH_BOOTSTRAP
        sshHost = autofill.host
        autofill.username?.let { sshUsername = it }
        autofill.sshPort?.let { sshPortText = it.toString() }
        autofill.daemonPort?.let { dPort ->
            daemonPortText = dPort.toString()
        }
        autofill.authMethod?.let { sshAuthMethod = it }
    }

    fun applySavedVm(vm: SavedVmHost) {
        clearSshSecrets()
        host = vm.host
        portText = vm.port.toString()
        token = vm.token
        sshHost = vm.preferredSshHost
        daemonPortText = vm.port.toString()
        sshPortText = vm.sshPort.toString()
        if (vm.sshUsername.isNotBlank()) {
            sshUsername = vm.sshUsername
        }
        vm.sshAuthMethodKey?.let { sshAuthMethod = SshAuthMethod.fromStorageKey(it) }
    }

    LaunchedEffect(pendingSavedVm) {
        if (pendingSavedVm != null) {
            applySavedVm(pendingSavedVm)
            mode =
                when {
                    pendingSavedVm.hasToken && !preferSshMode -> ConnectMode.DIRECT_URI
                    pendingSavedVm.sshUsername.isNotBlank() || preferSshMode ->
                        ConnectMode.SSH_BOOTSTRAP
                    else -> ConnectMode.DIRECT_URI
                }
            actions.onConsumedPendingSavedVm()
        }
    }

    LaunchedEffect(pendingPairing) {
        if (pendingPairing != null) {
            mode = ConnectMode.DIRECT_URI
            host = pendingPairing.host
            portText = pendingPairing.port.toString()
            token = pendingPairing.token
            pasteFeedback = linkReviewMsg
            actions.onConsumedPendingPairing()
        }
    }

    LaunchedEffect(pendingSshAutofill) {
        if (pendingSshAutofill != null) {
            applySshAutofill(pendingSshAutofill)
            sshAutofillFeedback = sshPasteSuccessMsg
            actions.onConsumedPendingSshAutofill()
        }
    }

    fun buildSshConfig(): SshBootstrapConfig {
        val sPort = parsePortOrDefault(sshPortText, defaultPort = 22) ?: 22
        val dPort = parsePortOrDefault(daemonPortText, defaultPort = 7501) ?: 7501
        return SshBootstrapConfig(
            host = sshHost.trim(),
            sshPort = sPort,
            username = sshUsername.trim(),
            authMethod = sshAuthMethod,
            password = if (sshAuthMethod == SshAuthMethod.PASSWORD) sshPassword else "",
            privateKey = if (sshAuthMethod == SshAuthMethod.PRIVATE_KEY) sshPrivateKey else "",
            passphrase = if (sshAuthMethod == SshAuthMethod.PRIVATE_KEY) sshPassphrase else "",
            daemonPort = dPort,
            isTailscaleVpnActive = tailscaleStatus is TailscaleStatus.Active,
        )
    }

    bootstrapState.pendingHostKeyConfirmation?.let { pending ->
        ThemedAlertDialog(
            onDismissRequest = actions.onDismissUnknownHostKey,
            title = { Text(stringResource(R.string.ssh_verify_host_key_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text =
                            stringResource(
                                R.string.ssh_verify_host_key_body,
                                "${pending.host}:${pending.port}",
                            ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Surface(
                        shape = themedCorner(10.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = pending.fingerprint,
                            style = MaterialTheme.typography.labelMedium,
                            fontFamily = MonoFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier =
                                Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                                    .testTag("ssh_host_key_dialog_fingerprint"),
                        )
                    }
                }
            },
            confirmButton = {
                ThemedTextButton(
                    onClick = { actions.onConfirmUnknownHostKey(buildSshConfig()) },
                    modifier = Modifier.testTag("ssh_confirm_host_key_button"),
                ) {
                    Text(stringResource(R.string.ssh_verify_host_key_confirm))
                }
            },
            dismissButton = {
                ThemedTextButton(
                    onClick = actions.onDismissUnknownHostKey,
                    modifier = Modifier.testTag("ssh_cancel_host_key_button"),
                ) {
                    Text(stringResource(CoreUiR.string.action_cancel))
                }
            },
        )
    }

    Scaffold(
        modifier = Modifier.screenBackdrop(),
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onBackground,
        topBar = {
            TitleBarBackground {
                TopAppBar(
                    colors = titleBarColors(),
                    navigationIcon = {
                        if (canCancel) {
                            TitleBarIconButton(
                                onClick = {
                                    clearSshSecrets()
                                    actions.onCancel()
                                },
                                modifier = Modifier.testTag("connect_back_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                    contentDescription = stringResource(R.string.action_back),
                                )
                            }
                        }
                    },
                    title = {
                        Text(
                            text = stringResource(R.string.app_name),
                            style = titleBarTitleStyle(MaterialTheme.typography.titleLarge),
                        )
                    },
                    actions = {
                        TitleBarIconButton(
                            onClick = actions.onOpenAppSettings,
                            modifier = Modifier.testTag("connect_settings_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Settings,
                                contentDescription = stringResource(R.string.action_app_settings),
                            )
                        }
                    },
                )
            }
        },
    ) { padding ->
        Box(
            modifier = Modifier.fillMaxSize().padding(padding).navigationBarsPadding().imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            val screenScrollState = rememberScrollState()
            Column(
                modifier =
                    Modifier.fillMaxWidth()
                        .widthIn(max = 580.dp)
                        .verticalFadingEdges(screenScrollState)
                        .verticalScroll(screenScrollState)
                        .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                ThemedHeroCard(
                    title = stringResource(R.string.connect_title),
                    subtitle = stringResource(R.string.connect_subtitle),
                    badgeLabel = "AGENTSTERM · TAILSCALE",
                    badgeIcon = AppIcons.Hub,
                    bannerText = stringResource(R.string.comic_banner),
                    backdropImageRes = R.drawable.img_agentsterm_hero_1795442350136,
                    modifier = Modifier.fillMaxWidth().height(156.dp),
                )

                tailscaleStatus?.let { TailscaleStatusHint(it) }

                // Mode switcher: SSH + agy Auto-Setup vs Direct / Pairing URI
                ThemedSegmentedBar {
                    ThemedSegmentedTab(
                        selected = mode == ConnectMode.SSH_BOOTSTRAP,
                        icon = AppIcons.AutoAwesome,
                        label = stringResource(R.string.connect_mode_ssh_bootstrap),
                        onClick = { mode = ConnectMode.SSH_BOOTSTRAP },
                        modifier = Modifier.weight(1f).testTag("mode_ssh_bootstrap"),
                    )
                    ThemedSegmentedTab(
                        selected = mode == ConnectMode.DIRECT_URI,
                        icon = AppIcons.Link,
                        label = stringResource(R.string.connect_mode_direct),
                        onClick = { mode = ConnectMode.DIRECT_URI },
                        modifier = Modifier.weight(1f).testTag("mode_direct_uri"),
                    )
                }

                if (mode == ConnectMode.SSH_BOOTSTRAP) {
                    // SSH + Antigravity (agy) zero-touch setup card
                    Surface(
                        shape = themedCorner(18.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        border =
                            AppTheme.chat.inlineCardBorder
                                ?: BorderStroke(
                                    1.dp,
                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.35f),
                                ),
                        modifier = Modifier.fillMaxWidth().themedCalloutFrame(18.dp),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = AppIcons.AutoAwesome,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = stringResource(R.string.ssh_bootstrap_banner_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                            Text(
                                text = stringResource(R.string.ssh_bootstrap_banner_body),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (
                                sshProfile.isBootstrapped &&
                                    sshProfile.host.equals(sshHost.trim(), ignoreCase = true)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.CheckCircle,
                                        contentDescription = null,
                                        tint = AppTheme.colors.success,
                                        modifier = Modifier.size(15.dp),
                                    )
                                    Text(
                                        text = stringResource(R.string.ssh_already_bootstrapped),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = AppTheme.colors.success,
                                    )
                                }
                            }
                            ThemedOutlinedButton(
                                enabled = !bootstrapState.isRunning,
                                onClick = {
                                    val clip = clipboard.getText()?.text.orEmpty()
                                    val parsedSsh = parseSshSetupInput(clip)
                                    if (parsedSsh != null) {
                                        applySshAutofill(parsedSsh)
                                        sshAutofillFeedback = sshPasteSuccessMsg
                                    } else {
                                        val parsedPairing = ConnectionConfig.parsePairingUri(clip)
                                        if (parsedPairing != null) {
                                            mode = ConnectMode.DIRECT_URI
                                            host = parsedPairing.host
                                            portText = parsedPairing.port.toString()
                                            token = parsedPairing.token
                                            pasteFeedback = sshPasteSwitchedDirectMsg
                                            sshAutofillFeedback = null
                                        } else {
                                            sshAutofillFeedback = sshPasteInvalidMsg
                                        }
                                    }
                                },
                                modifier =
                                    Modifier.fillMaxWidth()
                                        .height(44.dp)
                                        .testTag("ssh_autofill_clipboard_button"),
                                shape = themedCorner(12.dp),
                            ) {
                                Icon(
                                    imageVector = AppIcons.ContentPaste,
                                    contentDescription = null,
                                    modifier = Modifier.size(17.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.ssh_paste_autofill))
                            }
                            if (!sshAutofillFeedback.isNullOrBlank()) {
                                Text(
                                    text = sshAutofillFeedback!!,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }

                    if (savedVms.isNotEmpty()) {
                        val cleanedSshHost = cleanHost(sshHost)
                        SavedVmAutofillSection(
                            savedVms = savedVms,
                            isSelected = { vm ->
                                cleanedSshHost.isNotBlank() &&
                                    (cleanedSshHost.equals(
                                        vm.preferredSshHost,
                                        ignoreCase = true,
                                    ) || cleanedSshHost.equals(vm.host, ignoreCase = true))
                            },
                            enabled = !bootstrapState.isRunning,
                            onSelect = ::applySavedVm,
                        )
                    }

                    val sshValidation =
                        validateSshForm(
                            host = sshHost,
                            username = sshUsername,
                            sshPortText = sshPortText,
                            daemonPortText = daemonPortText,
                            authMethod = sshAuthMethod,
                            password = sshPassword,
                            privateKey = sshPrivateKey,
                        )
                    val showSshMissingErrors =
                        sshFormInteracted ||
                            sshHost.isNotBlank() ||
                            sshUsername.isNotBlank() ||
                            sshPassword.isNotEmpty() ||
                            sshPrivateKey.isNotBlank()
                    val visibleSshHostError =
                        sshValidation.visibleError(sshValidation.hostError, showSshMissingErrors)
                    val visibleSshUsernameError =
                        sshValidation.visibleError(
                            sshValidation.usernameError,
                            showSshMissingErrors,
                        )
                    val visibleSshPortError =
                        sshValidation.visibleError(sshValidation.sshPortError, showSshMissingErrors)
                    val visibleDaemonPortError =
                        sshValidation.visibleError(
                            sshValidation.daemonPortError,
                            showSshMissingErrors,
                        )
                    val visibleSshPasswordError =
                        sshValidation.visibleError(
                            sshValidation.passwordError,
                            showSshMissingErrors,
                        )
                    val visibleSshPrivateKeyError =
                        sshValidation.visibleError(
                            sshValidation.privateKeyError,
                            showSshMissingErrors,
                        )

                    ThemedTextField(
                        value = sshHost,
                        onValueChange = { next ->
                            sshFormInteracted = true
                            val isSingleCharEdit =
                                kotlin.math.abs(next.length - sshHost.length) <= 1 &&
                                    (next.startsWith(sshHost) || sshHost.startsWith(next))
                            val parsed = if (!isSingleCharEdit) parseSshSetupInput(next) else null
                            if (parsed != null) {
                                applySshAutofill(parsed)
                                sshAutofillFeedback = sshInlineAutofilledMsg
                            } else {
                                sshHost = next
                            }
                        },
                        label = { Text(stringResource(R.string.connect_host_label)) },
                        placeholder = { Text(stringResource(R.string.connect_host_placeholder)) },
                        singleLine = true,
                        enabled = !bootstrapState.isRunning,
                        isError = visibleSshHostError != null,
                        supportingText =
                            visibleSshHostError?.let { err ->
                                {
                                    FieldErrorSupportingText(
                                        error = err,
                                        testTag = "ssh_host_input_error",
                                    )
                                }
                            },
                        textStyle =
                            MaterialTheme.typography.bodyMedium.copy(fontFamily = MonoFontFamily),
                        keyboardOptions =
                            KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                autoCorrectEnabled = false,
                                imeAction = ImeAction.Next,
                            ),
                        modifier =
                            Modifier.fillMaxWidth()
                                .semantics {
                                    contentType = ContentType("ssh_host") + ContentType("hostname")
                                }
                                .testTag("ssh_host_input"),
                        shape = themedCorner(14.dp),
                    )

                    ThemedTextField(
                        value = sshUsername,
                        onValueChange = {
                            sshFormInteracted = true
                            sshUsername = it
                        },
                        label = { Text(stringResource(R.string.ssh_username_label)) },
                        placeholder = { Text(stringResource(R.string.ssh_username_placeholder)) },
                        singleLine = true,
                        enabled = !bootstrapState.isRunning,
                        isError = visibleSshUsernameError != null,
                        supportingText =
                            visibleSshUsernameError?.let { err ->
                                {
                                    FieldErrorSupportingText(
                                        error = err,
                                        testTag = "ssh_username_input_error",
                                    )
                                }
                            },
                        textStyle =
                            MaterialTheme.typography.bodyMedium.copy(fontFamily = MonoFontFamily),
                        keyboardOptions =
                            KeyboardOptions(
                                keyboardType = KeyboardType.Ascii,
                                autoCorrectEnabled = false,
                                imeAction = ImeAction.Next,
                            ),
                        modifier =
                            Modifier.fillMaxWidth()
                                .semantics {
                                    contentType = ContentType.Username
                                }
                                .testTag("ssh_username_input"),
                        shape = themedCorner(14.dp),
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        ThemedTextField(
                            value = sshPortText,
                            onValueChange = {
                                sshFormInteracted = true
                                sshPortText = it.filter { ch -> ch.isDigit() }.take(5)
                            },
                            label = { Text(stringResource(R.string.ssh_port_label)) },
                            placeholder = { Text("22") },
                            singleLine = true,
                            enabled = !bootstrapState.isRunning,
                            isError = visibleSshPortError != null,
                            supportingText =
                                visibleSshPortError?.let { err ->
                                    {
                                        FieldErrorSupportingText(
                                            error = err,
                                            testTag = "ssh_port_input_error",
                                        )
                                    }
                                },
                            textStyle =
                                MaterialTheme.typography.bodyMedium.copy(
                                    fontFamily = MonoFontFamily,
                                ),
                            keyboardOptions =
                                KeyboardOptions(
                                    keyboardType = KeyboardType.Number,
                                    imeAction = ImeAction.Next,
                                ),
                            modifier = Modifier.weight(1f).testTag("ssh_port_input"),
                            shape = themedCorner(14.dp),
                        )
                        ThemedTextField(
                            value = daemonPortText,
                            onValueChange = { next ->
                                sshFormInteracted = true
                                daemonPortText = next.filter { ch -> ch.isDigit() }.take(5)
                            },
                            label = { Text(stringResource(R.string.ssh_daemon_port_label)) },
                            placeholder = { Text("7501") },
                            singleLine = true,
                            enabled = !bootstrapState.isRunning,
                            isError = visibleDaemonPortError != null,
                            supportingText =
                                visibleDaemonPortError?.let { err ->
                                    {
                                        FieldErrorSupportingText(
                                            error = err,
                                            testTag = "ssh_daemon_port_input_error",
                                        )
                                    }
                                },
                            textStyle =
                                MaterialTheme.typography.bodyMedium.copy(
                                    fontFamily = MonoFontFamily,
                                ),
                            keyboardOptions =
                                KeyboardOptions(
                                    keyboardType = KeyboardType.Number,
                                    imeAction =
                                        if (sshAuthMethod == SshAuthMethod.TAILSCALE_SSH) {
                                            ImeAction.Done
                                        } else {
                                            ImeAction.Next
                                        },
                                ),
                            modifier = Modifier.weight(1f).testTag("ssh_daemon_port_input"),
                            shape = themedCorner(14.dp),
                        )
                    }

                    // SSH Authentication Method selector
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = stringResource(R.string.ssh_auth_label),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ThemedFilterChip(
                                selected = sshAuthMethod == SshAuthMethod.TAILSCALE_SSH,
                                onClick = {
                                    if (!bootstrapState.isRunning) {
                                        sshAuthMethod = SshAuthMethod.TAILSCALE_SSH
                                        clearSshSecrets()
                                    }
                                },
                                label = { Text(stringResource(R.string.ssh_auth_tailscale)) },
                                leadingIcon = {
                                    Icon(
                                        AppIcons.Security,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                },
                                modifier = Modifier.testTag("auth_tailscale_ssh"),
                            )
                            ThemedFilterChip(
                                selected = sshAuthMethod == SshAuthMethod.PRIVATE_KEY,
                                onClick = {
                                    if (!bootstrapState.isRunning) {
                                        sshAuthMethod = SshAuthMethod.PRIVATE_KEY
                                        sshPassword = ""
                                        showSshPassword = false
                                    }
                                },
                                label = { Text(stringResource(R.string.ssh_auth_key)) },
                                leadingIcon = {
                                    Icon(
                                        AppIcons.Key,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                },
                                modifier = Modifier.testTag("auth_private_key"),
                            )
                            ThemedFilterChip(
                                selected = sshAuthMethod == SshAuthMethod.PASSWORD,
                                onClick = {
                                    if (!bootstrapState.isRunning) {
                                        sshAuthMethod = SshAuthMethod.PASSWORD
                                        sshPrivateKey = ""
                                        sshPassphrase = ""
                                        showSshPassphrase = false
                                    }
                                },
                                label = { Text(stringResource(R.string.ssh_auth_password)) },
                                modifier = Modifier.testTag("auth_password"),
                            )
                        }
                    }

                    if (sshAuthMethod == SshAuthMethod.PASSWORD) {
                        ThemedTextField(
                            value = sshPassword,
                            onValueChange = {
                                sshFormInteracted = true
                                sshPassword = it
                            },
                            label = { Text(stringResource(R.string.ssh_password_label)) },
                            singleLine = true,
                            enabled = !bootstrapState.isRunning,
                            isError = visibleSshPasswordError != null,
                            supportingText =
                                visibleSshPasswordError?.let { err ->
                                    {
                                        FieldErrorSupportingText(
                                            error = err,
                                            testTag = "ssh_password_input_error",
                                        )
                                    }
                                },
                            keyboardOptions =
                                KeyboardOptions(
                                    keyboardType = KeyboardType.Password,
                                    autoCorrectEnabled = false,
                                    imeAction = ImeAction.Done,
                                ),
                            visualTransformation =
                                if (showSshPassword) {
                                    VisualTransformation.None
                                } else {
                                    PasswordVisualTransformation()
                                },
                            trailingIcon = {
                                IconButton(
                                    onClick = { showSshPassword = !showSshPassword },
                                    modifier = Modifier.testTag("toggle_ssh_password_visibility"),
                                ) {
                                    Icon(
                                        imageVector =
                                            if (showSshPassword) AppIcons.VisibilityOff
                                            else AppIcons.Visibility,
                                        contentDescription =
                                            stringResource(R.string.action_toggle_token),
                                    )
                                }
                            },
                            modifier =
                                Modifier.fillMaxWidth()
                                    .semantics {
                                        password()
                                        contentType = ContentType.Password
                                    }
                                    .testTag("ssh_password_input"),
                            shape = themedCorner(14.dp),
                        )
                    } else if (sshAuthMethod == SshAuthMethod.PRIVATE_KEY) {
                        ThemedTextField(
                            value = sshPrivateKey,
                            onValueChange = {
                                sshFormInteracted = true
                                sshPrivateKey = it
                            },
                            label = { Text(stringResource(R.string.ssh_private_key_label)) },
                            placeholder = {
                                Text(stringResource(R.string.ssh_private_key_placeholder))
                            },
                            minLines = 3,
                            maxLines = 5,
                            enabled = !bootstrapState.isRunning,
                            isError = visibleSshPrivateKeyError != null,
                            supportingText =
                                visibleSshPrivateKeyError?.let { err ->
                                    {
                                        FieldErrorSupportingText(
                                            error = err,
                                            testTag = "ssh_private_key_input_error",
                                        )
                                    }
                                },
                            keyboardOptions =
                                KeyboardOptions(
                                    capitalization = KeyboardCapitalization.None,
                                    autoCorrectEnabled = false,
                                    keyboardType = KeyboardType.Password,
                                ),
                            textStyle =
                                MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = MonoFontFamily,
                                ),
                            modifier =
                                Modifier.fillMaxWidth()
                                    .semantics {
                                        password()
                                        contentType = ContentType.Password
                                    }
                                    .testTag("ssh_private_key_input"),
                            shape = themedCorner(14.dp),
                        )
                        ThemedTextField(
                            value = sshPassphrase,
                            onValueChange = { sshPassphrase = it },
                            label = { Text(stringResource(R.string.ssh_passphrase_label)) },
                            singleLine = true,
                            enabled = !bootstrapState.isRunning,
                            keyboardOptions =
                                KeyboardOptions(
                                    keyboardType = KeyboardType.Password,
                                    autoCorrectEnabled = false,
                                    imeAction = ImeAction.Done,
                                ),
                            visualTransformation =
                                if (showSshPassphrase) {
                                    VisualTransformation.None
                                } else {
                                    PasswordVisualTransformation()
                                },
                            trailingIcon = {
                                IconButton(
                                    onClick = { showSshPassphrase = !showSshPassphrase },
                                    modifier = Modifier.testTag("toggle_ssh_passphrase_visibility"),
                                ) {
                                    Icon(
                                        imageVector =
                                            if (showSshPassphrase) AppIcons.VisibilityOff
                                            else AppIcons.Visibility,
                                        contentDescription =
                                            stringResource(R.string.action_toggle_passphrase),
                                    )
                                }
                            },
                            modifier =
                                Modifier.fillMaxWidth()
                                    .semantics {
                                        password()
                                        contentType = ContentType.Password
                                    }
                                    .testTag("ssh_passphrase_input"),
                            shape = themedCorner(14.dp),
                        )
                    }

                    // Live streaming bootstrap console & status
                    if (
                        bootstrapState.phase != BootstrapPhase.IDLE ||
                            bootstrapState.logs.isNotEmpty()
                    ) {
                        BootstrapConsoleCard(
                            state = bootstrapState,
                            onTrustNewKeyAndRetry = {
                                actions.onTrustNewHostKeyAndRetry(buildSshConfig())
                            },
                        )
                    }

                    // Primary SSH Bootstrap CTA / Cancel button
                    if (bootstrapState.isRunning) {
                        ThemedOutlinedButton(
                            onClick = actions.onCancelSshBootstrap,
                            colors =
                                ButtonDefaults.outlinedButtonColors(
                                    contentColor = AppTheme.colors.danger,
                                ),
                            border = BorderStroke(1.dp, AppTheme.colors.danger.copy(alpha = 0.6f)),
                            modifier =
                                Modifier.fillMaxWidth()
                                    .height(54.dp)
                                    .testTag("cancel_bootstrap_button"),
                            shape = themedCorner(14.dp),
                        ) {
                            Icon(
                                AppIcons.Stop,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.ssh_bootstrap_cancel),
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    } else {
                        val candidateConfig = buildSshConfig()
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            ThemedButton(
                                onClick = {
                                    autofillManager?.commit()
                                    actions.onStartSshBootstrap(candidateConfig)
                                },
                                enabled = sshValidation.isValid,
                                modifier =
                                    Modifier.fillMaxWidth()
                                        .height(54.dp)
                                        .testTag("ssh_bootstrap_button"),
                                shape = themedCorner(14.dp),
                            ) {
                                Icon(
                                    imageVector = AppIcons.AutoAwesome,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.ssh_bootstrap_button),
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            if (!sshValidation.isValid) {
                                ConnectValidationHint(
                                    issues = sshValidation.blockingIssues,
                                    emphasizeError =
                                        showSshMissingErrors || sshValidation.hasInvalidValue,
                                    testTag = "ssh_bootstrap_validation_hint",
                                )
                            }
                        }
                    }
                } else {
                    // Direct / Pairing URI mode
                    Surface(
                        shape = themedCorner(18.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.connect_quick_setup),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = stringResource(R.string.connect_quick_setup_steps),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            ThemedOutlinedButton(
                                onClick = {
                                    val clip = clipboard.getText()?.text.orEmpty()
                                    val parsed = ConnectionConfig.parsePairingUri(clip)
                                    if (parsed != null) {
                                        host = parsed.host
                                        portText = parsed.port.toString()
                                        token = parsed.token
                                        pasteFeedback = pasteSuccessMsg
                                    } else {
                                        pasteFeedback = pasteInvalidMsg
                                    }
                                },
                                modifier =
                                    Modifier.fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("paste_uri_button"),
                                shape = themedCorner(12.dp),
                            ) {
                                Icon(
                                    imageVector = AppIcons.ContentPaste,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.connect_paste_uri))
                            }
                            if (pasteFeedback != null) {
                                Text(
                                    text = pasteFeedback!!,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }

                    if (savedVms.isNotEmpty()) {
                        val currentDirectPort = parseDirectConnectPort(portText) ?: 7501
                        val currentDirectKey = savedVmHostKey(host, currentDirectPort)
                        SavedVmAutofillSection(
                            savedVms = savedVms,
                            isSelected = { vm ->
                                host.isNotBlank() && currentDirectKey == vm.key
                            },
                            enabled = !isTesting,
                            onSelect = ::applySavedVm,
                        )
                    }

                    val directValidation =
                        validateDirectForm(host = host, portText = portText, token = token)
                    val showDirectMissingErrors =
                        directFormInteracted || host.isNotBlank() || token.isNotBlank()
                    val visibleDirectHostError =
                        directValidation.visibleError(
                            directValidation.hostError,
                            showDirectMissingErrors,
                        )
                    val visibleDirectPortError =
                        directValidation.visibleError(
                            directValidation.portError,
                            showDirectMissingErrors,
                        )
                    val visibleDirectTokenError =
                        directValidation.visibleError(
                            directValidation.tokenError,
                            showDirectMissingErrors,
                        )

                    ThemedTextField(
                        value = host,
                        onValueChange = { next ->
                            directFormInteracted = true
                            val isSingleCharEdit =
                                kotlin.math.abs(next.length - host.length) <= 1 &&
                                    (next.startsWith(host) || host.startsWith(next))
                            val parsed =
                                if (!isSingleCharEdit) ConnectionConfig.parsePairingUri(next)
                                else null
                            if (parsed != null) {
                                host = parsed.host
                                portText = parsed.port.toString()
                                token = parsed.token
                                pasteFeedback = pasteSuccessMsg
                            } else {
                                host = next
                            }
                        },
                        label = { Text(stringResource(R.string.connect_host_label)) },
                        placeholder = { Text(stringResource(R.string.connect_host_placeholder)) },
                        singleLine = true,
                        isError = visibleDirectHostError != null,
                        supportingText =
                            visibleDirectHostError?.let { err ->
                                {
                                    FieldErrorSupportingText(
                                        error = err,
                                        testTag = "host_input_error",
                                    )
                                }
                            },
                        textStyle =
                            MaterialTheme.typography.bodyMedium.copy(fontFamily = MonoFontFamily),
                        keyboardOptions =
                            KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                autoCorrectEnabled = false,
                                imeAction = ImeAction.Next,
                            ),
                        modifier =
                            Modifier.fillMaxWidth()
                                .semantics {
                                    contentType = ContentType("vm_host") + ContentType("hostname")
                                }
                                .testTag("host_input"),
                        shape = themedCorner(14.dp),
                    )

                    ThemedTextField(
                        value = portText,
                        onValueChange = {
                            directFormInteracted = true
                            portText = it.filter { ch -> ch.isDigit() }.take(5)
                        },
                        label = { Text(stringResource(R.string.connect_port_label)) },
                        placeholder = { Text("7501") },
                        singleLine = true,
                        isError = visibleDirectPortError != null,
                        supportingText =
                            visibleDirectPortError?.let { err ->
                                {
                                    FieldErrorSupportingText(
                                        error = err,
                                        testTag = "port_input_error",
                                    )
                                }
                            },
                        textStyle =
                            MaterialTheme.typography.bodyMedium.copy(fontFamily = MonoFontFamily),
                        keyboardOptions =
                            KeyboardOptions(
                                keyboardType = KeyboardType.Number,
                                imeAction = ImeAction.Next,
                            ),
                        modifier = Modifier.fillMaxWidth().testTag("port_input"),
                        shape = themedCorner(14.dp),
                    )

                    ThemedTextField(
                        value = token,
                        onValueChange = {
                            directFormInteracted = true
                            token = it
                        },
                        label = { Text(stringResource(R.string.connect_token_label)) },
                        singleLine = true,
                        isError = visibleDirectTokenError != null,
                        supportingText =
                            visibleDirectTokenError?.let { err ->
                                {
                                    FieldErrorSupportingText(
                                        error = err,
                                        testTag = "token_input_error",
                                    )
                                }
                            },
                        textStyle =
                            MaterialTheme.typography.bodyMedium.copy(fontFamily = MonoFontFamily),
                        keyboardOptions =
                            KeyboardOptions(
                                keyboardType = KeyboardType.Password,
                                autoCorrectEnabled = false,
                                imeAction = ImeAction.Done,
                            ),
                        visualTransformation =
                            if (showToken) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                        trailingIcon = {
                            IconButton(
                                onClick = { showToken = !showToken },
                                modifier = Modifier.testTag("toggle_token_visibility"),
                            ) {
                                Icon(
                                    imageVector =
                                        if (showToken) {
                                            AppIcons.VisibilityOff
                                        } else {
                                            AppIcons.Visibility
                                        },
                                    contentDescription =
                                        stringResource(R.string.action_toggle_token),
                                )
                            }
                        },
                        modifier =
                            Modifier.fillMaxWidth()
                                .semantics {
                                    password()
                                    contentType = ContentType.Password
                                }
                                .testTag("token_input"),
                        shape = themedCorner(14.dp),
                    )

                    if (!errorMessage.isNullOrBlank()) {
                        Surface(
                            shape = themedCorner(12.dp),
                            color = MaterialTheme.colorScheme.errorContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = errorMessage,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(14.dp),
                            )
                        }
                    }

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        ThemedButton(
                            onClick = {
                                val port = directValidation.parsedPort ?: return@ThemedButton
                                autofillManager?.commit()
                                actions.onConnect(
                                    ConnectionConfig(
                                        host = host.trim(),
                                        port = port,
                                        token = token.trim(),
                                    ),
                                )
                            },
                            enabled = directValidation.isValid && !isTesting,
                            modifier =
                                Modifier.fillMaxWidth().height(54.dp).testTag("connect_button"),
                            shape = themedCorner(14.dp),
                        ) {
                            if (isTesting) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                                Spacer(Modifier.width(10.dp))
                                Text(stringResource(R.string.connect_button_testing))
                            } else {
                                Text(
                                    text = stringResource(R.string.connect_button),
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                        if (!directValidation.isValid && !isTesting) {
                            ConnectValidationHint(
                                issues = directValidation.blockingIssues,
                                emphasizeError =
                                    showDirectMissingErrors || directValidation.hasInvalidValue,
                                testTag = "connect_validation_hint",
                            )
                        }
                    }

                    Surface(
                        shape = themedCorner(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = AppIcons.Terminal,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = stringResource(R.string.connect_vm_hint),
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = MonoFontFamily,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SavedVmAutofillSection(
    savedVms: List<SavedVmHost>,
    isSelected: (SavedVmHost) -> Boolean,
    enabled: Boolean,
    onSelect: (SavedVmHost) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().testTag("connect_recent_vms_section"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = stringResource(R.string.connect_recent_vms_label),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            for (vm in savedVms) {
                ThemedFilterChip(
                    selected = isSelected(vm),
                    onClick = { if (enabled) onSelect(vm) },
                    label = {
                        Text(
                            text = vm.displayName,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    modifier = Modifier.testTag("recent_vm_chip_${vm.key}"),
                )
            }
        }
    }
}

@Composable
private fun BootstrapConsoleCard(
    state: BootstrapUiState,
    onTrustNewKeyAndRetry: () -> Unit,
) {
    val logScrollState = rememberScrollState()
    val clipboard = LocalClipboardManager.current
    var copiedLogs by remember { mutableStateOf(false) }
    var elapsedSeconds by remember { mutableIntStateOf(0) }

    LaunchedEffect(state.logs.size) {
        logScrollState.animateScrollTo(logScrollState.maxValue)
    }

    LaunchedEffect(state.isRunning) {
        if (state.isRunning) {
            elapsedSeconds = 0
            while (true) {
                delay(1_000)
                elapsedSeconds++
            }
        }
    }

    LaunchedEffect(copiedLogs) {
        if (copiedLogs) {
            delay(1_800)
            copiedLogs = false
        }
    }

    val phaseText =
        when (state.phase) {
            BootstrapPhase.CONNECTING_SSH -> stringResource(R.string.ssh_phase_connecting)
            BootstrapPhase.INSTALLING_DAEMON -> stringResource(R.string.ssh_phase_installing_daemon)
            BootstrapPhase.VERIFYING_DAEMON -> stringResource(R.string.ssh_phase_verifying)
            BootstrapPhase.SUCCEEDED -> stringResource(R.string.ssh_phase_succeeded)
            BootstrapPhase.ERROR -> state.errorMessage ?: "Bootstrap failed"
            BootstrapPhase.IDLE -> ""
        }

    Surface(
        shape = themedCorner(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        border =
            BorderStroke(
                width = 1.dp,
                color =
                    when (state.phase) {
                        BootstrapPhase.ERROR -> AppTheme.colors.danger.copy(alpha = 0.6f)
                        BootstrapPhase.SUCCEEDED -> AppTheme.colors.success.copy(alpha = 0.6f)
                        else -> MaterialTheme.colorScheme.outlineVariant
                    },
            ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (state.isRunning) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(15.dp),
                        strokeWidth = 2.dp,
                        color = AppTheme.colors.info,
                    )
                }
                Text(
                    text = stringResource(R.string.ssh_console_title),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = MonoFontFamily,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                if (state.isRunning) {
                    val mins = elapsedSeconds / 60
                    val secs = elapsedSeconds % 60
                    Text(
                        text = String.format(Locale.US, "%d:%02d", mins, secs),
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = MonoFontFamily,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (state.logs.isNotEmpty() || !state.errorMessage.isNullOrBlank()) {
                    IconButton(
                        onClick = {
                            val dump = buildString {
                                if (!state.errorMessage.isNullOrBlank()) {
                                    appendLine("ERROR: ${sanitizeDebugText(state.errorMessage)}")
                                }
                                state.logs.forEach { appendLine(sanitizeDebugText(it)) }
                            }
                                .trim()
                            clipboard.setText(AnnotatedString(dump))
                            copiedLogs = true
                        },
                        modifier = Modifier.size(32.dp).testTag("copy_bootstrap_logs_button"),
                    ) {
                        Icon(
                            imageVector =
                                if (copiedLogs) Icons.Rounded.Check else AppIcons.ContentCopy,
                            contentDescription = stringResource(R.string.ssh_copy_logs),
                            tint =
                                if (copiedLogs) AppTheme.colors.success
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }

            if (phaseText.isNotBlank()) {
                Text(
                    text = phaseText,
                    style = MaterialTheme.typography.bodySmall,
                    color =
                        when (state.phase) {
                            BootstrapPhase.ERROR -> MaterialTheme.colorScheme.error
                            BootstrapPhase.SUCCEEDED -> AppTheme.colors.success
                            else -> MaterialTheme.colorScheme.onSurface
                        },
                )
            }

            if (state.isRunning) {
                Text(
                    text = stringResource(R.string.ssh_keep_screen_on_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (state.logs.isNotEmpty()) {
                val logsShape = themedCorner(10.dp)
                Column(
                    modifier =
                        Modifier.fillMaxWidth()
                            .heightIn(max = 280.dp)
                            .clip(logsShape)
                            .background(
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                shape = logsShape,
                            )
                            .verticalFadingEdges(logScrollState, CompactFadeLength)
                            .verticalScroll(logScrollState)
                            .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    for (rawLine in state.logs) {
                        val line = sanitizeDebugText(rawLine)
                        Text(
                            text = line,
                            style =
                                MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = MonoFontFamily,
                                    fontSize = 11.5.sp,
                                    lineHeight = 16.sp,
                                ),
                            color =
                                when {
                                    line.startsWith("[stderr]") -> AppTheme.colors.warning
                                    line.startsWith(">>>") -> MaterialTheme.colorScheme.primary
                                    else -> MaterialTheme.colorScheme.onSurface
                                },
                        )
                    }
                }
            }

            if (state.isHostKeyMismatch) {
                ThemedButton(
                    onClick = onTrustNewKeyAndRetry,
                    colors =
                        ButtonDefaults.buttonColors(
                            containerColor = AppTheme.colors.warning,
                            contentColor = AppTheme.colors.onWarning,
                        ),
                    shape = themedCorner(10.dp),
                    modifier =
                        Modifier.fillMaxWidth().height(48.dp).testTag("trust_new_host_key_button"),
                ) {
                    Text(
                        text = stringResource(R.string.ssh_trust_new_key),
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

@Composable
private fun FieldErrorSupportingText(error: ConnectFieldError, testTag: String) {
    Text(
        text = connectFieldErrorMessage(error),
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.testTag(testTag),
    )
}

@Composable
private fun ConnectValidationHint(
    issues: List<ConnectFieldError>,
    emphasizeError: Boolean,
    testTag: String,
) {
    val fieldNames = issues.map { connectFieldShortLabel(it) }.distinct().joinToString(", ")
    val message =
        if (emphasizeError) {
            stringResource(R.string.connect_cta_fix_fields, fieldNames)
        } else {
            stringResource(R.string.connect_cta_required_fields, fieldNames)
        }
    val tint =
        if (emphasizeError) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp).testTag(testTag),
    ) {
        Icon(
            imageVector = AppIcons.ErrorOutline,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(15.dp),
        )
        Text(
            text = message,
            style = MaterialTheme.typography.labelMedium,
            color = tint,
        )
    }
}

@Composable
private fun connectFieldErrorMessage(error: ConnectFieldError): String =
    when (error) {
        ConnectFieldError.HOST_REQUIRED -> stringResource(R.string.connect_error_host_required)
        ConnectFieldError.HOST_INVALID -> stringResource(R.string.connect_error_host_invalid)
        ConnectFieldError.USERNAME_REQUIRED ->
            stringResource(R.string.connect_error_username_required)
        ConnectFieldError.USERNAME_INVALID ->
            stringResource(R.string.connect_error_username_invalid)
        ConnectFieldError.SSH_PORT_INVALID,
        ConnectFieldError.DAEMON_PORT_INVALID,
        ConnectFieldError.PORT_INVALID -> stringResource(R.string.connect_port_error)
        ConnectFieldError.PASSWORD_REQUIRED ->
            stringResource(R.string.connect_error_password_required)
        ConnectFieldError.PRIVATE_KEY_REQUIRED ->
            stringResource(R.string.connect_error_private_key_required)
        ConnectFieldError.TOKEN_REQUIRED -> stringResource(R.string.connect_error_token_required)
    }

@Composable
private fun connectFieldShortLabel(error: ConnectFieldError): String =
    when (error) {
        ConnectFieldError.HOST_REQUIRED,
        ConnectFieldError.HOST_INVALID -> stringResource(R.string.connect_field_short_host)
        ConnectFieldError.USERNAME_REQUIRED,
        ConnectFieldError.USERNAME_INVALID -> stringResource(R.string.connect_field_short_username)
        ConnectFieldError.SSH_PORT_INVALID -> stringResource(R.string.connect_field_short_ssh_port)
        ConnectFieldError.DAEMON_PORT_INVALID ->
            stringResource(R.string.connect_field_short_daemon_port)
        ConnectFieldError.PORT_INVALID -> stringResource(R.string.connect_field_short_port)
        ConnectFieldError.PASSWORD_REQUIRED -> stringResource(R.string.connect_field_short_password)
        ConnectFieldError.PRIVATE_KEY_REQUIRED ->
            stringResource(R.string.connect_field_short_private_key)
        ConnectFieldError.TOKEN_REQUIRED -> stringResource(R.string.connect_field_short_token)
    }
