package com.appevol.agentsterm.ui

import androidx.annotation.DrawableRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.ui.icons.AppIcons

@DrawableRes
internal fun agentIconRes(agent: AgentKind): Int? =
    when (agent) {
        AgentKind.Agy -> R.drawable.ic_antigravity
        AgentKind.Claude -> R.drawable.ic_claudecode
        AgentKind.Codex -> R.drawable.ic_codex
        AgentKind.Shell,
        is AgentKind.Other -> null
    }

@Composable
internal fun agentIcon(agent: AgentKind): ImageVector =
    when (val drawableRes = agentIconRes(agent)) {
        null -> if (agent == AgentKind.Shell) AppIcons.Terminal else AppIcons.AutoAwesome
        else -> ImageVector.vectorResource(drawableRes)
    }
