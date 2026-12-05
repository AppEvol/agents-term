package com.appevol.agentsterm.ui

import androidx.annotation.DrawableRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import com.appevol.agentsterm.R
import com.appevol.agentsterm.ui.icons.AppIcons

@DrawableRes
internal fun agentIconRes(agent: String): Int? =
    when (agent) {
        "agy" -> R.drawable.ic_antigravity
        "claude" -> R.drawable.ic_claudecode
        "codex" -> R.drawable.ic_codex
        else -> null
    }

@Composable
internal fun agentIcon(agent: String): ImageVector =
    when (val drawableRes = agentIconRes(agent)) {
        null -> if (agent == "shell") AppIcons.Terminal else AppIcons.AutoAwesome
        else -> ImageVector.vectorResource(drawableRes)
    }
