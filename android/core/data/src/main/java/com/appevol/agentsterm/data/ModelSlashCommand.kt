package com.appevol.agentsterm.data

sealed class ModelSlashCommand {
    data object OpenPicker : ModelSlashCommand()

    data object ResetToDefault : ModelSlashCommand()

    data class SetModel(val modelQuery: String) : ModelSlashCommand()
}

fun parseModelSlashCommand(rawText: String): ModelSlashCommand? {
    val trimmed = rawText.trim()
    if (!trimmed.startsWith("/model", ignoreCase = true)) return null
    val rest = trimmed.substring(6)
    if (rest.isNotEmpty() && !rest[0].isWhitespace()) return null
    val arg = rest.trim()
    if (arg.isEmpty()) return ModelSlashCommand.OpenPicker
    if (
        arg.equals("default", ignoreCase = true) ||
            arg.equals("reset", ignoreCase = true) ||
            arg.equals("auto", ignoreCase = true)
    ) {
        return ModelSlashCommand.ResetToDefault
    }
    return ModelSlashCommand.SetModel(arg)
}
