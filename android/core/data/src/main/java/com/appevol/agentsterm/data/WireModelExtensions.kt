package com.appevol.agentsterm.data

// What the app adds on top of the wire models. The models themselves (ServerInfo, TabRecord,
// ChatMessage, the request and response bodies, WsServerEvent, ...) are generated from the
// daemon's Rust types into WireModels.kt, so properties the app computes from them live here.

/** Limits used before the daemon has reported its own in [ServerInfo]. */
const val DEFAULT_MAX_SKILLS_PER_MESSAGE = 5
const val DEFAULT_MAX_ATTACHMENTS_PER_MESSAGE = 8

val AgentKind.isShell: Boolean
    get() = this == AgentKind.Shell

val AvailableAgentInfo.displayLabel: String
    get() = label.trim().ifEmpty { name.trim() }.ifEmpty { type.wireValue }

val ServerInfo.supportsSelfUpdate: Boolean
    get() = selfUpdate.supported

val ServerInfo.supportsGistPublish: Boolean
    get() = artifacts.gistPublishAvailable

val DaemonUpdateStatus.effectiveActiveTurnCount: Int
    get() = if (activeTabIds.isNotEmpty()) activeTabIds.size else activeTurnsCount

val DaemonUpdateStatus.isCheckingOrApplying: Boolean
    get() =
        state == DaemonUpdatePhase.Checking ||
            state == DaemonUpdatePhase.Downloading ||
            state == DaemonUpdatePhase.Verifying

val DaemonUpdateStatus.isPendingRestart: Boolean
    get() = state == DaemonUpdatePhase.PendingRestart

val DaemonUpdateStatus.isRestarting: Boolean
    get() = state == DaemonUpdatePhase.Restarting

val DaemonUpdateStatus.isError: Boolean
    get() = state == DaemonUpdatePhase.Error

val DaemonUpdateStatus.isUpToDate: Boolean
    get() = state == DaemonUpdatePhase.UpToDate

val DaemonUpdateStatus.isActiveOverlay: Boolean
    get() = isCheckingOrApplying || isPendingRestart || isRestarting || isError

val DaemonUpdateStatus.isDismissibleTerminal: Boolean
    get() =
        isError ||
            isUpToDate ||
            state == DaemonUpdatePhase.Idle ||
            state is DaemonUpdatePhase.Unknown

val TabRecord.isPtyShell: Boolean
    get() = agent.isShell && shellMode == ShellMode.PTY

val TabRecord.isCommandShell: Boolean
    get() = agent.isShell && !isPtyShell

/**
 * True when this tab's working directory can still be changed (non-PTY tabs before their first
 * message).
 */
val TabRecord.canChangeFolder: Boolean
    get() =
        !isPtyShell &&
            messageCount == 0 &&
            sessionRef == null &&
            status != TabStatus.WORKING &&
            queuedMessages.isEmpty()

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
            status == TabStatus.IDLE &&
            lastMessagePreview.isNullOrBlank() &&
            taskSummary.isNullOrBlank() &&
            sessionRef == null &&
            queuedMessages.isEmpty()

/** True when daemon metadata indicates this tab has stored messages on the VM. */
val TabRecord.hasServerHistory: Boolean
    get() = messageCount > 0 || !lastMessageId.isNullOrBlank() || seq > 0L || !isLikelyEmpty

val TabRecord.folderName: String
    get() = cwd.trimEnd('/').substringAfterLast('/').ifBlank { cwd }

fun TabRecord.agentLabel(availableAgents: List<AvailableAgentInfo>): String {
    if (isPtyShell) return "Terminal"
    val info = availableAgents.firstOrNull { it.type == agent }
    return info?.displayLabel ?: agent.wireValue
}

fun TabRecord.agentLabel(serverInfo: ServerInfo?): String = agentLabel(serverInfo?.agents.orEmpty())

/**
 * True when [query] is blank or matches any user-visible metadata field of this tab (title, agent
 * label, folder name, model, task summary, or last message preview).
 */
fun TabRecord.matchesSearchQuery(
    query: String,
    availableAgents: List<AvailableAgentInfo> = emptyList(),
): Boolean {
    val q = query.trim()
    if (q.isEmpty()) return true
    return title.contains(q, ignoreCase = true) ||
        agentLabel(availableAgents).contains(q, ignoreCase = true) ||
        (!isPtyShell && folderName.contains(q, ignoreCase = true)) ||
        (!agent.isShell && model?.contains(q, ignoreCase = true) == true) ||
        taskSummary?.contains(q, ignoreCase = true) == true ||
        lastMessagePreview?.contains(q, ignoreCase = true) == true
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

/** Verified image MIME types that the Android app decodes into thumbnails and zoomable previews. */
val PREVIEWABLE_IMAGE_MIME_TYPES: Set<String> =
    setOf("image/png", "image/jpeg", "image/gif", "image/webp", "image/bmp")

private val PREVIEWABLE_IMAGE_EXTENSIONS: Set<String> =
    setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")

/**
 * True when this attachment should render as an image thumbnail and open in the image viewer.
 * Legacy fixtures or records with blank `mimeType` and blank/image `name` still render as images.
 */
val MessageAttachment.isPreviewableImage: Boolean
    get() {
        val mime = mimeType.trim().lowercase()
        if (mime.isNotEmpty()) return mime in PREVIEWABLE_IMAGE_MIME_TYPES
        val trimmedName = name.trim()
        if (trimmedName.isEmpty()) return true
        val ext = trimmedName.substringAfterLast('.', "").lowercase()
        return ext in PREVIEWABLE_IMAGE_EXTENSIONS
    }

val MessageAttachment.displayName: String
    get() = name.trim().ifEmpty { id }

val MessageAttachment.fileExtensionBadge: String
    get() =
        displayName
            .substringAfterLast('.', "")
            .trim()
            .takeIf { it.isNotEmpty() && it.length <= 6 && it.all(Char::isLetterOrDigit) }
            ?.uppercase() ?: "FILE"
