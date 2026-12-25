package com.appevol.agentsterm.ui

import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.NoteMediaItem

/**
 * Top-level screen route driven by [MainViewModel].
 *
 * [Settings] carries its [returnTo] route so opening Settings from [Connect] returns to [Connect]
 * on Back while preserving the `preferSsh` flag.
 */
sealed interface AppRoute {
    val screenName: String

    data object Workspace : AppRoute {
        override val screenName: String = "workspace"
    }

    data class Connect(val preferSsh: Boolean = false) : AppRoute {
        override val screenName: String = "connect"
    }

    data class Settings(val returnTo: AppRoute = Workspace) : AppRoute {
        override val screenName: String = "settings"
    }

    data class Appearance(val returnTo: Settings = Settings()) : AppRoute {
        override val screenName: String = "appearance"
    }
}

internal fun AppRoute.openConnect(preferSsh: Boolean = false): AppRoute =
    AppRoute.Connect(preferSsh = preferSsh)

internal fun AppRoute.openSettings(): AppRoute =
    when (this) {
        is AppRoute.Appearance -> returnTo
        is AppRoute.Settings -> this
        else -> AppRoute.Settings(returnTo = this)
    }

internal fun AppRoute.closeSettings(): AppRoute =
    when (this) {
        is AppRoute.Appearance -> returnTo.returnTo
        is AppRoute.Settings -> returnTo
        else -> this
    }

internal fun AppRoute.openAppearance(): AppRoute =
    when (this) {
        is AppRoute.Appearance -> this
        is AppRoute.Settings -> AppRoute.Appearance(returnTo = this)
        else -> AppRoute.Appearance(returnTo = AppRoute.Settings(returnTo = this))
    }

internal fun AppRoute.closeAppearance(): AppRoute =
    if (this is AppRoute.Appearance) returnTo else this

internal fun AppRoute.closeConnect(): AppRoute =
    when (this) {
        is AppRoute.Connect -> AppRoute.Workspace

        is AppRoute.Settings ->
            if (returnTo is AppRoute.Connect) {
                copy(returnTo = AppRoute.Workspace)
            } else {
                this
            }

        is AppRoute.Appearance ->
            if (returnTo.returnTo is AppRoute.Connect) {
                copy(returnTo = returnTo.copy(returnTo = AppRoute.Workspace))
            } else {
                this
            }

        AppRoute.Workspace -> AppRoute.Workspace
    }

/**
 * Mutually-exclusive blocking sheets and dialogs hosted by [AgentsTermApp].
 *
 * Non-blocking inline/anchored UI (the top-bar overflow menu and inline task summary banner)
 * intentionally stays outside this state machine.
 */
sealed interface WorkspaceModal {
    val debugName: String

    data object NewTab : WorkspaceModal {
        override val debugName: String = "new_tab"
    }

    data class ForkTabWithNotes(val preselectedNoteIds: List<String>) : WorkspaceModal {
        override val debugName: String = "fork_tab_with_notes"
    }

    data object RecentlyClosed : WorkspaceModal {
        override val debugName: String = "recently_closed"
    }

    data class TabOptions(val tabId: String) : WorkspaceModal {
        override val debugName: String = "tab_options"
    }

    data class ModelPicker(val tabId: String) : WorkspaceModal {
        override val debugName: String = "model_picker"
    }

    data class RenameTab(val tabId: String) : WorkspaceModal {
        override val debugName: String = "rename_tab"
    }

    data class ChangeTabFolder(val tabId: String) : WorkspaceModal {
        override val debugName: String = "change_tab_folder"
    }

    data class ConfirmCloseWorkingTab(val tabId: String) : WorkspaceModal {
        override val debugName: String = "confirm_close_working_tab"
    }

    data class PermissionMode(val tabId: String) : WorkspaceModal {
        override val debugName: String = "permission_mode"
    }

    data class QuickDebugDump(val screenshotBase64: String?) : WorkspaceModal {
        override val debugName: String = "quick_debug_dump"
    }

    data object AppUpdate : WorkspaceModal {
        override val debugName: String = "app_update"
    }

    data class ArtifactViewer(val artifact: HtmlArtifact) : WorkspaceModal {
        override val debugName: String = "artifact_viewer"
    }

    data class ArtifactShare(val artifact: HtmlArtifact) : WorkspaceModal {
        override val debugName: String = "artifact_share"
    }

    /** The VM's virtual desktop on the whole screen. */
    data object DesktopViewer : WorkspaceModal {
        override val debugName: String = "desktop_viewer"
    }

    /** Shared note picker opened from an existing agent tab's composer `+ -> Notes` menu. */
    data class TabNotesPicker(val tabId: String) : WorkspaceModal {
        override val debugName: String = "tab_notes_picker"
    }

    /** Saved VM quick-switcher sheet opened from the workspace drawer header. */
    data object VmSwitcher : WorkspaceModal {
        override val debugName: String = "vm_switcher"
    }

    /** Host CPU/RAM details and top processes sheet opened from the drawer health strip. */
    data object HostHealthDetails : WorkspaceModal {
        override val debugName: String = "host_health_details"
    }

    /** Sandboxed HTML preview for an HTML artifact attached to a note. */
    data class NoteHtmlViewer(val noteId: String, val media: NoteMediaItem) : WorkspaceModal {
        override val debugName: String = "note_html_viewer"
    }
}

/** Which note (if any) is open in Full Mode inside the persistent Notes tab. */
sealed interface NoteFullModeTarget {
    data object New : NoteFullModeTarget

    data class Existing(val noteId: String) : NoteFullModeTarget
}
