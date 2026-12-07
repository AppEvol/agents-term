package com.appevol.agentsterm.data

data class AgentUsageUiState(
    val isLoading: Boolean = false,
    val response: AgentUsageResponse? = null,
    val error: String? = null,
    val needsDaemonUpdate: Boolean = false,
)
