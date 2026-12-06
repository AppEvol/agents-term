package com.appevol.agentsterm.ui

import com.appevol.agentsterm.connect.SshAuthMethod
import com.appevol.agentsterm.connect.SshProfile
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.updates.buildAutoBreakglassRollbackConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
}
