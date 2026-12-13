package com.appevol.agentsterm.sync

const val OUTDATED_DAEMON_ENDPOINT_ERROR =
    "Your VM daemon is out of date and does not support this feature. " +
        "Update it via Settings > Edit VM Connection > SSH Auto-Setup, " +
        "or run `sh daemon/installer/install.sh` on your VM."

/**
 * True when an HTTP 404 response indicates the VM daemon does not recognize the requested route (as
 * opposed to a valid resource-not-found error like `"Tab not found"`).
 */
fun isUnknownEndpointResponse(statusCode: Int, rawError: String?): Boolean {
    if (statusCode != HTTP_NOT_FOUND) return false
    val normalized = rawError?.trim().orEmpty()
    return normalized.contains("unknown endpoint", ignoreCase = true) ||
        normalized.equals("HTTP 404: Not Found", ignoreCase = true)
}
