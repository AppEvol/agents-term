package com.appevol.agentsterm.ui

import androidx.annotation.DrawableRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import com.appevol.agentsterm.R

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
        null -> if (agent == "shell") Icons.Rounded.Terminal else Icons.Rounded.AutoAwesome
        else -> ImageVector.vectorResource(drawableRes)
    }
