package com.appevol.agentsterm.data

// What the app adds on top of the wire models. The models themselves (ServerInfo, TabRecord,
// ChatMessage, the request and response bodies, WsServerEnvelope, ...) are generated from the
// daemon's Rust types into WireModels.kt, so properties the app computes from them live here.

/** Limits used before the daemon has reported its own in [ServerInfo]. */
const val DEFAULT_MAX_SKILLS_PER_MESSAGE = 5
const val DEFAULT_MAX_ATTACHMENTS_PER_MESSAGE = 8

val ServerInfo.supportsSelfUpdate: Boolean
    get() = selfUpdate.supported

val ServerInfo.supportsGistPublish: Boolean
    get() = artifacts.gistPublishAvailable

val DaemonUpdateStatus.effectiveActiveTurnCount: Int
    get() = if (activeTabIds.isNotEmpty()) activeTabIds.size else activeTurnsCount

val DaemonUpdateStatus.isCheckingOrApplying: Boolean
    get() = state == "checking" || state == "downloading" || state == "verifying"

val DaemonUpdateStatus.isPendingRestart: Boolean
    get() = state == "pending_restart"

val DaemonUpdateStatus.isRestarting: Boolean
    get() = state == "restarting"

val DaemonUpdateStatus.isError: Boolean
    get() = state == "error"

val DaemonUpdateStatus.isUpToDate: Boolean
    get() = state == "up_to_date"

val DaemonUpdateStatus.isActiveOverlay: Boolean
    get() = isCheckingOrApplying || isPendingRestart || isRestarting || isError

val DaemonUpdateStatus.isDismissibleTerminal: Boolean
    get() = isError || isUpToDate || state == "idle"

val TabRecord.isPtyShell: Boolean
    get() = agent == "shell" && shellMode == SHELL_MODE_PTY

val TabRecord.isCommandShell: Boolean
    get() = agent == "shell" && !isPtyShell

/**
 * True when tab metadata indicates a freshly created tab with no conversation history yet. Used to
 * render the empty chat state immediately instead of a blocking loading spinner while an initial
 * background sync runs.
 */
val TabRecord.isLikelyEmpty: Boolean
    get() =
        messageCount == 0 &&
            lastMessageId.isNullOrBlank() &&
            seq == 0L &&
            status == "idle" &&
            lastMessagePreview.isNullOrBlank() &&
            taskSummary.isNullOrBlank() &&
            sessionRef == null &&
            queuedMessages.isEmpty()

/** True when daemon metadata indicates this tab has stored messages on the VM. */
val TabRecord.hasServerHistory: Boolean
    get() = messageCount > 0 || !lastMessageId.isNullOrBlank() || seq > 0L || !isLikelyEmpty

val TabRecord.folderName: String
    get() = cwd.trimEnd('/').substringAfterLast('/').ifBlank { cwd }

val TabRecord.agentLabel: String
    get() =
        when {
            isPtyShell -> "Terminal"
            agent == "agy" -> "Antigravity"
            agent == "claude" -> "Claude"
            agent == "codex" -> "Codex"
            agent == "shell" -> "Shell"
            else -> agent
        }

/**
 * True when every chrome-relevant field matches [other], ignoring ephemeral `statusDetail` progress
 * text and `updatedAt` timestamps that do not affect the drawer, header, or tab strip.
 */
fun TabRecord.hasSameChromeAs(other: TabRecord): Boolean =
    this === other ||
        copy(statusDetail = other.statusDetail, updatedAt = other.updatedAt, seq = other.seq) ==
            other

/** The daemon lists a closed tab as a summary; the app shows it with the same UI as an open tab. */
fun ClosedTabSummary.toTabRecord(): TabRecord =
    TabRecord(
        id = id,
        title = title,
        agent = agent,
        cwd = cwd,
        model = model,
        shellMode = shellMode,
        lastMessagePreview = lastMessagePreview,
        taskSummary = taskSummary,
        closedAt = closedAt,
    )

/** What the daemon keeps of a tab once it is closed. */
fun TabRecord.toClosedTabSummary(): ClosedTabSummary =
    ClosedTabSummary(
        id = id,
        title = title,
        agent = agent,
        cwd = cwd,
        model = model,
        shellMode = shellMode,
        lastMessagePreview = lastMessagePreview,
        taskSummary = taskSummary,
        closedAt = closedAt,
    )

val ToolCallItem.hasExpandableDetails: Boolean
    get() = hasDetails || !inputJson.isNullOrBlank() || !output.isNullOrBlank()
