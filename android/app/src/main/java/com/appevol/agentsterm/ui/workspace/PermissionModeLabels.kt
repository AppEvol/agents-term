package com.appevol.agentsterm.ui.workspace

import com.appevol.agentsterm.data.PermissionMode

internal val ORDERED_PERMISSION_MODES: List<PermissionMode> =
    listOf(
        PermissionMode.FULL_ACCESS,
        PermissionMode.ACCEPT_EDITS,
        PermissionMode.PLAN,
        PermissionMode.DEFAULT,
    )

internal fun PermissionMode.displayLabel(): String =
    when (this) {
        PermissionMode.FULL_ACCESS -> "Full Access"
        PermissionMode.ACCEPT_EDITS -> "Accept Edits"
        PermissionMode.PLAN -> "Plan Only"
        PermissionMode.DEFAULT -> "Ask / Safe"
    }

internal fun PermissionMode.displayDescription(): String =
    when (this) {
        PermissionMode.FULL_ACCESS -> "Auto-approve tools"
        PermissionMode.ACCEPT_EDITS -> "Auto-approve file edits"
        PermissionMode.PLAN -> "Read-only"
        PermissionMode.DEFAULT -> "Ask before running tools"
    }

internal fun formatPermissionModeMenuLabel(mode: PermissionMode): String =
    "Permission mode (${mode.displayLabel()})"
