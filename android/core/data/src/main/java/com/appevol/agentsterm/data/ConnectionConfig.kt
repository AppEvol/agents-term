package com.appevol.agentsterm.data

import com.squareup.moshi.JsonClass
import java.net.URLDecoder
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@JsonClass(generateAdapter = true)
data class ConnectionConfig(
    val host: String = "",
    val port: Int = 7501,
    val token: String = "",
) {
    val isValid: Boolean
        get() = host.isNotBlank() && port in 1..65535

    fun httpBaseUrl(): String {
        val cleanHost = host.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')
        return "http://$cleanHost:$port"
    }

    fun wsUrl(): String {
        val cleanHost = host.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')
        return "ws://$cleanHost:$port/ws"
    }

    /** Address of the live picture of the VM's virtual desktop. */
    fun desktopStreamWsUrl(): String {
        val base =
            httpBaseUrl().toHttpUrlOrNull()
                ?: throw IllegalArgumentException("Invalid host URL: ${httpBaseUrl()}")
        val httpUrl =
            base
                .newBuilder()
                .addPathSegment("api")
                .addPathSegment("desktop")
                .addPathSegment("stream")
                .build()
        return httpUrl.toString().replaceFirst("http://", "ws://")
    }

    fun ptyWsUrl(
        tabId: String,
        afterSeq: Long = 0L,
        sessionId: String? = null,
        cols: Int = 80,
        rows: Int = 24,
    ): String {
        val base =
            httpBaseUrl().toHttpUrlOrNull()
                ?: throw IllegalArgumentException("Invalid host URL: ${httpBaseUrl()}")
        val httpUrl =
            base
                .newBuilder()
                .addPathSegment("api")
                .addPathSegment("tabs")
                .addPathSegment(tabId)
                .addPathSegment("pty")
                .addQueryParameter("afterSeq", afterSeq.coerceAtLeast(0L).toString())
                .addQueryParameter("cols", cols.toString())
                .addQueryParameter("rows", rows.toString())
                .apply {
                    val cleanSession = sessionId?.trim().orEmpty()
                    if (cleanSession.isNotEmpty()) {
                        addQueryParameter("sessionId", cleanSession)
                    }
                }
                .build()
        return httpUrl.toString().replaceFirst("http://", "ws://")
    }

    companion object {
        /** Parses `agentsterm://connect?host=100.x.y.z&port=7501&token=...` pairing URIs. */
        fun parsePairingUri(raw: String): ConnectionConfig? {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("agentsterm://connect?", ignoreCase = true)) return null
            val queryIdx = trimmed.indexOf('?')
            if (queryIdx < 0) return null
            val query = trimmed.substring(queryIdx + 1)
            val params = mutableMapOf<String, String>()
            for (part in query.split('&')) {
                val eq = part.indexOf('=')
                if (eq > 0) {
                    // Malformed percent-encoding must reject the link, not crash the app.
                    val k = decodeUriComponent(part.substring(0, eq)) ?: return null
                    val v = decodeUriComponent(part.substring(eq + 1)) ?: return null
                    params[k] = v
                }
            }
            val host = cleanPairingHost(params["host"].orEmpty())
            if (!isValidPairingHost(host)) return null
            val port = params["port"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 7501
            val token = params["token"]?.trim().orEmpty()
            val config = ConnectionConfig(host = host, port = port, token = token)
            // The host must be a bare host name or address: reject anything that would smuggle a
            // port, path or query into the URLs built from it.
            val url = config.httpBaseUrl().toHttpUrlOrNull() ?: return null
            if (!url.host.equals(host, ignoreCase = true) || url.port != port) return null
            return config
        }
    }
}

private val PAIRING_HOST_ALLOWED_REGEX = Regex("^[A-Za-z0-9._:\\-]+$")

private fun cleanPairingHost(raw: String): String =
    raw.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')

private fun isValidPairingHost(raw: String): Boolean {
    val clean = cleanPairingHost(raw)
    return clean.isNotBlank() && PAIRING_HOST_ALLOWED_REGEX.matches(clean)
}

private fun decodeUriComponent(raw: String): String? = runCatching {
    URLDecoder.decode(raw, "UTF-8")
}
    .getOrNull()

enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    ERROR,
    AUTH_ERROR,
}
