package com.appevol.agentsterm.data

fun resolveModelIdFromQuery(query: String, availableModels: List<AgentModelOption>): String {
    val trimmed = query.trim()
    availableModels
        .firstOrNull { it.id.equals(trimmed, ignoreCase = true) }
        ?.let {
            return it.id
        }
    availableModels
        .firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
        ?.let {
            return it.id
        }
    return trimmed
}

fun resolveAgentModelCatalog(
    agentType: AgentKind,
    agents: List<AvailableAgentInfo>,
): Pair<List<AgentModelOption>, String?> {
    if (agentType.isShell) return emptyList<AgentModelOption>() to null
    val info = agents.firstOrNull { it.type == agentType }
    return info?.models.orEmpty() to info?.defaultModel
}

fun formatModelChipLabel(
    modelId: String?,
    availableModels: List<AgentModelOption>,
    defaultModel: String? = null,
): String {
    val trimmed = modelId?.trim().orEmpty()
    if (trimmed.isEmpty()) {
        val defaultName = defaultModel?.let { defId ->
            availableModels.firstOrNull { it.id == defId }?.name ?: defId
        }
        return if (defaultName != null) "Default · $defaultName" else "Default model"
    }
    return availableModels.firstOrNull { it.id == trimmed }?.name ?: trimmed
}
