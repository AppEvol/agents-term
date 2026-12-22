package com.appevol.agentsterm.debug

import com.appevol.agentsterm.artifacts.ArtifactPreviewCommands
import com.appevol.agentsterm.data.AgentsTermMoshi
import com.appevol.agentsterm.data.AppHelloReporter
import com.appevol.agentsterm.data.RawJson
import com.appevol.agentsterm.data.WsClientMessage
import com.appevol.agentsterm.data.debug.AppStateRequestHandler
import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.data.debug.sanitizeDebugText
import com.appevol.agentsterm.data.encodeAgentsTermJson
import kotlinx.coroutines.CancellationException

/**
 * App state reporter: answers inspection commands that agents on the VM send through the daemon.
 *
 * Wire protocol (over the existing daemon WebSocket):
 * - app -> daemon, after every connect and whenever the setting changes:
 *   {"type":"app_hello","reporter":{"enabled":true,"appVersion":"…","device":"…","commands":[…]}}
 * - daemon -> app: {"type":"app_state_request","requestId":"…","command":"logs","args":{…}}
 * - app -> daemon: {"type":"app_state_response","requestId":"…","ok":true,"result":{…}} or
 *   {"type":"app_state_response","requestId":"…","ok":false,"error":"…"}
 *
 * Inspection commands are read-only and gated on the user's "Allow VM agents to inspect the app"
 * setting. Control commands ([AppUiController.CONTROL_COMMANDS]: tap, swipe, type…) also need
 * "Allow VM agents to control the app". Every text returned goes through [sanitizeDebugText].
 */

/** Thrown by [AppStateSources] to send a readable error back to the agent. */
class AppStateCommandException(
    message: String,
    /**
     * Machine-readable reason (e.g. `recording_disabled`) passed on to the CLI; null for a plain
     * error.
     */
    val code: String? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

/** Android-dependent data sources, injected so the reporter stays unit-testable on the JVM. */
interface AppStateSources {
    /**
     * UI/navigation flags and non-secret settings. Values must be JSON-encodable by [toJsonText].
     */
    fun uiState(): Map<String, Any?>

    /**
     * Live UI state enriched with foreground IME / focus info when available. Defaults to [uiState]
     * so synchronous fakes need no changes.
     */
    suspend fun uiStateLive(): Map<String, Any?> = uiState()

    /** Sanitized JSON text of the workspace (connection, tabs, recent messages). */
    fun workspaceJson(): String

    suspend fun logcat(lines: Int): String

    fun lastCrash(): String?

    /** PNG of the current app window, Base64. Throws [AppStateCommandException] if unavailable. */
    suspend fun screenshotPngBase64(): String

    /** Uploads a full debug bundle to the VM and returns details about where it landed. */
    suspend fun uploadDump(note: String?, includeScreenshot: Boolean): Map<String, Any?>
}

class AppStateReporter(
    private val recorder: DebugRecorder,
    private val sources: AppStateSources,
    private val isEnabled: () -> Boolean,
    private val appVersion: String,
    private val device: String,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    /** Reads and drives the on-screen UI; null leaves the UI commands out. */
    private val ui: AppUiController? = null,
    private val isControlEnabled: () -> Boolean = { false },
    /** Records the screen; null leaves the recording commands out. */
    private val recording: ScreenRecordingCommands? = null,
    private val isRecordingEnabled: () -> Boolean = { false },
    /** Renders an agent's HTML artifact off screen; null leaves the preview command out. */
    private val artifactPreview: ArtifactPreviewCommands? = null,
) : AppStateRequestHandler {

    private val commands: List<String> =
        COMMANDS +
            (if (ui == null) emptyList()
            else AppUiController.READ_COMMANDS + AppUiController.CONTROL_COMMANDS) +
            (if (recording == null) emptyList() else ScreenRecordingCommands.COMMANDS) +
            listOfNotNull(ArtifactPreviewCommands.COMMAND.takeIf { artifactPreview != null })

    override fun helloJson(): String =
        encodeAgentsTermJson(
            WsClientMessage.AppHello(
                reporter =
                    AppHelloReporter(
                        enabled = isEnabled(),
                        appVersion = appVersion,
                        device = device,
                        commands = commands,
                        controlEnabled = ui != null && isEnabled() && isControlEnabled(),
                        controlCommands =
                            if (ui == null) emptyList() else AppUiController.CONTROL_COMMANDS,
                        recordingEnabled = recording != null && isEnabled() && isRecordingEnabled(),
                    ),
            ),
        )

    override suspend fun handleRequest(
        requestId: String,
        command: String,
        args: Map<String, Any?>,
    ): String {
        val startedAt = clockMs()
        val outcome: Result<Any?> =
            try {
                checkAllowed(command)
                Result.success(dispatch(command, args))
            } catch (e: CancellationException) {
                throw e
            } catch (e: AppStateCommandException) {
                Result.failure(e)
            } catch (
                // Intentional catch-all RPC boundary: report any command failure back to the VM
                // agent as a JSON error response rather than crashing the WebSocket listener.
                @Suppress("TooGenericExceptionCaught") e: Throwable,) {
                Result.failure(
                    AppStateCommandException(
                        "${e::class.java.simpleName}: ${e.message ?: "no message"}",
                    ),
                )
            }

        // Polling commands are not recorded: `logs --follow` would otherwise log its own polls
        // forever.
        if (command !in UNRECORDED_COMMANDS) {
            recorder.record(
                category = "app_state",
                event = if (outcome.isSuccess) "app_state_command" else "app_state_command_failed",
                detail =
                    buildString {
                        append(
                            "VM agent ran '$command' (${clockMs() - startedAt}ms, req=$requestId)",
                        )
                        outcome.exceptionOrNull()?.let { append(": ${it.message}") }
                    },
                requestId = requestId,
            )
        }

        return outcome.fold(
            onSuccess = { result ->
                encodeAgentsTermJson(
                    WsClientMessage.AppStateResponse(
                        requestId = requestId,
                        ok = true,
                        result = RawJson(toJsonText(result)),
                    ),
                )
            },
            onFailure = { err ->
                encodeAgentsTermJson(
                    WsClientMessage.AppStateResponse(
                        requestId = requestId,
                        ok = false,
                        error = sanitizeDebugText(err.message ?: "Unknown error"),
                        code = (err as? AppStateCommandException)?.code,
                    ),
                )
            },
        )
    }

    /** Throws unless the user's debug sharing settings allow [command]. */
    private fun checkAllowed(command: String) {
        val refusal =
            when {
                !isEnabled() ->
                    AppStateCommandException(
                        "Remote inspection is disabled in the app (Settings > Debug sharing).",
                    )

                ui != null && command in AppUiController.CONTROL_COMMANDS && !isControlEnabled() ->
                    AppStateCommandException(
                        "Remote control is disabled in the app (Settings > Debug sharing > Allow VM agents to control the app).",
                    )

                recording != null &&
                    command in ScreenRecordingCommands.COMMANDS &&
                    !isRecordingEnabled() ->
                    AppStateCommandException(
                        "Screen recording is disabled in the app " +
                            "(Settings > Debug sharing > Allow VM agents to record the screen).",
                        code = "recording_disabled",
                    )

                else -> null
            }
        if (refusal != null) throw refusal
    }

    private suspend fun dispatch(command: String, args: Map<String, Any?>): Any? =
        when (command) {
            "ping" -> mapOf("pong" to true, "ts" to clockMs(), "appVersion" to appVersion)

            "state" ->
                mapOf(
                    "capturedAt" to clockMs(),
                    "appVersion" to appVersion,
                    "device" to device,
                    "ui" to sources.uiStateLive(),
                    "workspace" to RawJson(sources.workspaceJson()),
                )

            "logs" -> logs(args)

            "logcat" -> {
                val lines = args.intArg("lines", default = 400).coerceIn(50, 2000)
                mapOf("lines" to lines, "text" to sources.logcat(lines))
            }

            "crash" -> {
                val text = sources.lastCrash()?.let { sanitizeDebugText(it) }
                mapOf("hasCrash" to (text != null), "text" to text)
            }

            "screenshot" ->
                mapOf("capturedAt" to clockMs(), "pngBase64" to sources.screenshotPngBase64())

            "dump" ->
                sources.uploadDump(
                    note = args["note"] as? String,
                    includeScreenshot = args["includeScreenshot"] as? Boolean ?: true,
                )

            else ->
                if (artifactPreview != null && command == ArtifactPreviewCommands.COMMAND) {
                    artifactPreview.handle(args)
                } else if (recording != null && command in ScreenRecordingCommands.COMMANDS) {
                    recording.handle(command, args)
                } else if (ui != null && command in commands) {
                    ui.handle(command, args)
                } else {
                    throw AppStateCommandException(
                        "Unknown command '$command'. Supported: ${commands.joinToString(", ")}",
                    )
                }
        }

    private fun logs(args: Map<String, Any?>): Map<String, Any?> {
        val all = recorder.snapshot()
        val limit = args.intArg("limit", default = 100).coerceIn(1, 600)
        val sinceTs = (args["sinceTs"] as? Number)?.toLong()
        val categories =
            (args["categories"] as? List<*>)
                ?.mapNotNull { it as? String }
                ?.toSet()
                ?.takeIf { it.isNotEmpty() }
        val contains = (args["contains"] as? String)?.takeIf { it.isNotBlank() }
        val matching = all.filter { ev ->
            (sinceTs == null || ev.ts >= sinceTs) &&
                (categories == null || ev.category in categories) &&
                (contains == null ||
                    ev.event.contains(contains, ignoreCase = true) ||
                    ev.detail.contains(contains, ignoreCase = true) ||
                    (ev.requestId?.contains(contains, ignoreCase = true) ?: false) ||
                    (ev.payload?.contains(contains, ignoreCase = true) ?: false))
        }
        val returned = matching.takeLast(limit)
        return mapOf(
            "bufferedCount" to all.size,
            "matchedCount" to matching.size,
            "returnedCount" to returned.size,
            "events" to returned.map { RawJson(encodeAgentsTermJson(it)) },
        )
    }

    private fun Map<String, Any?>.intArg(name: String, default: Int): Int =
        (this[name] as? Number)?.toInt() ?: default

    companion object {
        /**
         * Inspection commands; the UI commands of [AppUiController] are added when it is present.
         */
        val COMMANDS = listOf("ping", "state", "logs", "logcat", "crash", "screenshot", "dump")

        // `ui` is polled too (agents_term_app_cli wait), and `record_read` runs once per chunk.
        private val UNRECORDED_COMMANDS = setOf("ping", "logs", "ui", "record_read")
    }
}

private val jsonStringAdapter = AgentsTermMoshi.adapter(String::class.java)

/**
 * Encodes maps, lists, strings, numbers, booleans, null and [RawJson] to JSON text.
 *
 * Moshi's untyped (`Any`) adapters read every number as a Double (timestamps come back as 1.7E12),
 * so app-state payloads are put together here and existing typed encoders are embedded via
 * [RawJson].
 */
fun toJsonText(value: Any?): String = buildString { appendJson(value) }

private fun StringBuilder.appendJson(value: Any?) {
    when (value) {
        null -> append("null")

        is RawJson -> append(value.json)

        is String -> append(jsonStringAdapter.toJson(value))

        is Boolean,
        is Int,
        is Long,
        is Short,
        is Byte -> append(value.toString())

        is Double,
        is Float -> {
            val d = value.toDouble()
            when {
                !d.isFinite() -> append("null")
                d == Math.rint(d) && kotlin.math.abs(d) < 9.0e15 -> append(d.toLong().toString())
                else -> append(d.toString())
            }
        }

        is Number -> append(value.toString())

        is Map<*, *> -> {
            append('{')
            var first = true
            for ((k, v) in value) {
                if (!first) append(',')
                first = false
                append(jsonStringAdapter.toJson(k.toString()))
                append(':')
                appendJson(v)
            }
            append('}')
        }

        is Iterable<*> -> {
            append('[')
            var first = true
            for (item in value) {
                if (!first) append(',')
                first = false
                appendJson(item)
            }
            append(']')
        }

        is Array<*> -> appendJson(value.asList())

        is Enum<*> -> append(jsonStringAdapter.toJson(value.name))

        else -> append(jsonStringAdapter.toJson(value.toString()))
    }
}
