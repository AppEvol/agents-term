package com.appevol.agentsterm.data.debug

/** Handles remote app-state inspection/control requests arriving over the daemon WebSocket. */
interface AppStateRequestHandler {
    /** JSON text of the `app_hello` frame announcing the reporter's current status. */
    fun helloJson(): String

    /** Handles one request and returns the JSON text of its `app_state_response` frame. */
    suspend fun handleRequest(requestId: String, command: String, args: Map<String, Any?>): String
}
