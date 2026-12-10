package com.appevol.agentsterm.ui

import com.appevol.agentsterm.data.HtmlArtifact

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
}

internal fun AppRoute.openConnect(preferSsh: Boolean = false): AppRoute =
    AppRoute.Connect(preferSsh = preferSsh)

internal fun AppRoute.openSettings(): AppRoute =
    if (this is AppRoute.Settings) {
        this
    } else {
        AppRoute.Settings(returnTo = this)
    }

internal fun AppRoute.closeSettings(): AppRoute = if (this is AppRoute.Settings) returnTo else this

internal fun AppRoute.closeConnect(): AppRoute =
    when (this) {
        is AppRoute.Connect -> AppRoute.Workspace

        is AppRoute.Settings ->
            if (returnTo is AppRoute.Connect) {
                copy(returnTo = AppRoute.Workspace)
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
    data object NewTab : WorkspaceModal

    data object RecentlyClosed : WorkspaceModal

    data object ModelPicker : WorkspaceModal

    data object RenameTab : WorkspaceModal

    data object PermissionMode : WorkspaceModal

    data object SystemPrompt : WorkspaceModal

    data class QuickDebugDump(val screenshotBase64: String?) : WorkspaceModal

    data object AppUpdate : WorkspaceModal

    data class ArtifactViewer(val artifact: HtmlArtifact) : WorkspaceModal

    data class ArtifactShare(val artifact: HtmlArtifact) : WorkspaceModal

    /** The VM's virtual desktop on the whole screen. */
    data object DesktopViewer : WorkspaceModal
}
