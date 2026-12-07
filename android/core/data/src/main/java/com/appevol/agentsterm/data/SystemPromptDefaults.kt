package com.appevol.agentsterm.data

fun resolveDefaultSystemPrompt(
    serverInfo: ServerInfo?,
    permissionMode: PermissionMode = PermissionMode.DEFAULT,
): String {
    if (permissionMode == PermissionMode.FULL_ACCESS) {
        serverInfo
            ?.defaultSystemPromptFullAccess
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let {
                return it
            }
    }
    return serverInfo?.defaultSystemPrompt?.trim().orEmpty()
}
