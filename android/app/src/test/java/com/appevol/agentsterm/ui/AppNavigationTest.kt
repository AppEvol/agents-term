package com.appevol.agentsterm.ui

import com.appevol.agentsterm.connect.SshAuthMethod
import com.appevol.agentsterm.connect.SshProfile
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.updates.buildAutoBreakglassRollbackConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppNavigationTest {

    @Test
    fun appRoutePreservesConnectReturnPathAcrossSettings() {
        val initial: AppRoute = AppRoute.Connect(preferSsh = true)
        assertEquals("connect", initial.screenName)

        val settings = initial.openSettings()
        assertEquals(AppRoute.Settings(returnTo = AppRoute.Connect(preferSsh = true)), settings)
        assertEquals("settings", settings.screenName)

        // Opening settings again keeps the original returnTo route.
        assertEquals(settings, settings.openSettings())

        // Closing settings returns to Connect with preferSsh preserved.
        assertEquals(AppRoute.Connect(preferSsh = true), settings.closeSettings())
    }

    @Test
    fun appRouteWorkspaceAndConnectTransitionsWork() {
        val workspace: AppRoute = AppRoute.Workspace
        assertEquals("workspace", workspace.screenName)
        assertEquals(AppRoute.Workspace, workspace.closeSettings())
        assertEquals(AppRoute.Workspace, workspace.closeConnect())

        val fromWorkspaceSettings = workspace.openSettings()
        assertEquals(AppRoute.Settings(returnTo = AppRoute.Workspace), fromWorkspaceSettings)
        assertEquals(AppRoute.Workspace, fromWorkspaceSettings.closeSettings())

        // Opening Connect from Settings drops Settings and navigates straight to Connect.
        val toConnect = fromWorkspaceSettings.openConnect(preferSsh = false)
        assertEquals(AppRoute.Connect(preferSsh = false), toConnect)
        assertEquals(AppRoute.Workspace, toConnect.closeConnect())

        // Completing a connection while Settings is over Connect updates returnTo to Workspace.
        val settingsOverConnect = AppRoute.Connect(preferSsh = true).openSettings()
        val afterConnectSuccess = settingsOverConnect.closeConnect()
        assertEquals(AppRoute.Settings(returnTo = AppRoute.Workspace), afterConnectSuccess)
        assertEquals(AppRoute.Workspace, afterConnectSuccess.closeSettings())
    }

    @Test
    fun appRoutePreservesReturnPathAcrossAppearance() {
        val connect = AppRoute.Connect(preferSsh = true)
        val settings = connect.openSettings() as AppRoute.Settings
        val appearance = settings.openAppearance()
        assertEquals(AppRoute.Appearance(returnTo = settings), appearance)
        assertEquals("appearance", appearance.screenName)

        // Opening Appearance again keeps the same route.
        assertEquals(appearance, appearance.openAppearance())

        // Opening Appearance directly from Workspace or Connect wraps it in Settings.
        assertEquals(
            AppRoute.Appearance(returnTo = AppRoute.Settings(returnTo = connect)),
            connect.openAppearance(),
        )

        // Navigating back from Appearance returns to Settings; closing Settings returns to Connect.
        assertEquals(settings, appearance.closeAppearance())
        assertEquals(settings, appearance.openSettings())
        assertEquals(connect, appearance.closeSettings())

        // Completing a connection while on Appearance updates the inner Settings returnTo.
        val afterConnectSuccess = appearance.closeConnect()
        assertEquals(
            AppRoute.Appearance(returnTo = AppRoute.Settings(returnTo = AppRoute.Workspace)),
            afterConnectSuccess,
        )
        assertEquals(
            AppRoute.Settings(returnTo = AppRoute.Workspace),
            afterConnectSuccess.closeAppearance(),
        )
    }

    @Test
    fun buildAutoBreakglassRollbackConfigMatchesTailscaleSshProfilesOnly() {
        val conn = ConnectionConfig(host = "100.71.219.26", port = 7501)
        val tailscaleProfile =
            SshProfile(
                host = "  ",
                sshPort = 2222,
                username = " ned ",
                authMethod = SshAuthMethod.TAILSCALE_SSH,
                daemonPort = 7599,
            )
        val built = buildAutoBreakglassRollbackConfig(tailscaleProfile, conn)
        assertEquals("100.71.219.26", built?.host)
        assertEquals(2222, built?.sshPort)
        assertEquals("ned", built?.username)
        assertEquals(SshAuthMethod.TAILSCALE_SSH, built?.authMethod)
        assertEquals(7501, built?.daemonPort)
        assertFalse(built!!.isTailscaleVpnActive)

        // Falls back to sshProfile.daemonPort when connection port is out of range.
        val fallbackPort =
            buildAutoBreakglassRollbackConfig(
                tailscaleProfile.copy(host = "dev-vm"),
                ConnectionConfig(host = "", port = 0),
            )
        assertEquals("dev-vm", fallbackPort?.host)
        assertEquals(7599, fallbackPort?.daemonPort)

        // Requires Tailscale SSH + non-blank host + non-blank username.
        assertNull(
            buildAutoBreakglassRollbackConfig(
                tailscaleProfile.copy(authMethod = SshAuthMethod.PASSWORD),
                conn,
            ),
        )
        assertNull(
            buildAutoBreakglassRollbackConfig(
                tailscaleProfile.copy(username = "  "),
                conn,
            ),
        )
        assertNull(
            buildAutoBreakglassRollbackConfig(
                tailscaleProfile.copy(host = ""),
                ConnectionConfig(host = "", port = 7501),
            ),
        )
    }

    @Test
    fun workspaceModalsExposeUniqueSnakeCaseDebugNames() {
        val sampleArtifact = HtmlArtifact(id = "art_1", tabId = "tab_1", title = "Demo")
        val modals =
            listOf(
                WorkspaceModal.NewTab to "new_tab",
                WorkspaceModal.RecentlyClosed to "recently_closed",
                WorkspaceModal.TabOptions("tab_1") to "tab_options",
                WorkspaceModal.ModelPicker("tab_1") to "model_picker",
                WorkspaceModal.RenameTab("tab_1") to "rename_tab",
                WorkspaceModal.ChangeTabFolder("tab_1") to "change_tab_folder",
                WorkspaceModal.ConfirmCloseWorkingTab("tab_1") to "confirm_close_working_tab",
                WorkspaceModal.PermissionMode("tab_1") to "permission_mode",
                WorkspaceModal.QuickDebugDump(screenshotBase64 = null) to "quick_debug_dump",
                WorkspaceModal.AppUpdate to "app_update",
                WorkspaceModal.ArtifactViewer(sampleArtifact) to "artifact_viewer",
                WorkspaceModal.ArtifactShare(sampleArtifact) to "artifact_share",
                WorkspaceModal.DesktopViewer to "desktop_viewer",
            )
        for ((modal, expected) in modals) {
            assertEquals(expected, modal.debugName)
        }
        assertEquals(modals.size, modals.map { it.first.debugName }.toSet().size)
        assertTrue(modals.all { it.first.debugName.matches(Regex("[a-z][a-z0-9_]*")) })
    }
}
