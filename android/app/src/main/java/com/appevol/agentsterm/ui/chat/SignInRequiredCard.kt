package com.appevol.agentsterm.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.core.ui.R as CoreUiR
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.ThemedButton
import com.appevol.agentsterm.ui.theme.ThemedOutlinedButton
import com.appevol.agentsterm.ui.theme.themedCorner

/**
 * Shown instead of the error when a turn failed because the agent's CLI is not signed in. Sign in
 * opens a terminal tab running [command]; Retry sends the last prompt again.
 */
@Composable
internal fun SignInRequiredCard(
    agentName: String,
    command: String,
    canAct: Boolean,
    onSignIn: () -> Unit,
    onRetry: () -> Unit,
) {
    val accent = MaterialTheme.colorScheme.primary
    Surface(
        shape = themedCorner(14.dp),
        color = accent.copy(alpha = 0.10f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth().testTag("sign_in_required_card"),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = AppIcons.Key,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = stringResource(R.string.sign_in_required_title, agentName),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Text(
                text = stringResource(R.string.sign_in_required_body, agentName),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = command,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = MonoFontFamily,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (canAct) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ThemedButton(
                        onClick = onSignIn,
                        shape = themedCorner(10.dp),
                        modifier = Modifier.height(48.dp).testTag("sign_in_button"),
                    ) {
                        Text(
                            text = stringResource(R.string.action_sign_in),
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    ThemedOutlinedButton(
                        onClick = onRetry,
                        shape = themedCorner(10.dp),
                        modifier = Modifier.height(48.dp).testTag("sign_in_retry_button"),
                    ) {
                        Text(text = stringResource(CoreUiR.string.action_retry))
                    }
                }
            }
        }
    }
}
