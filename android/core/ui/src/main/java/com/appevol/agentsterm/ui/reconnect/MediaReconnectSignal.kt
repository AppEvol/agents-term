package com.appevol.agentsterm.ui.reconnect

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

/**
 * Monotonic counter incremented whenever the app transitions back to a connected state after being
 * disconnected (or offline). Composables that lazily load VM media or details (sent attachments,
 * inline VM images, HTML artifacts, expanded tool call details) observe this nonce so transient
 * offline/network failures recover automatically on reconnect without flickering already-loaded
 * items.
 *
 * `null` indicates no ancestor manages the signal, allowing standalone callers such as
 * `ChatWorkspace` to derive a local nonce from their own `isConnected` flag without
 * double-incrementing when hosted inside the full workspace.
 */
val LocalMediaReconnectNonce = compositionLocalOf<Int?> { null }

/**
 * Tracks `false -> true` transitions of [isConnected] and returns a monotonic reconnect counter.
 * Stays at `0` while initially connected and never increments during steady-state recompositions.
 */
@Composable
fun rememberMediaReconnectNonce(isConnected: Boolean): Int {
    var nonce by remember { mutableIntStateOf(0) }
    var wasDisconnected by remember { mutableStateOf(!isConnected) }
    LaunchedEffect(isConnected) {
        if (!isConnected) {
            wasDisconnected = true
        } else if (wasDisconnected) {
            wasDisconnected = false
            nonce += 1
        }
    }
    return nonce
}
