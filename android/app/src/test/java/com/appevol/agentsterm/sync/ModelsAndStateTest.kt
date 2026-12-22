package com.appevol.agentsterm.sync

import com.appevol.agentsterm.connect.SshAuthMethod
import com.appevol.agentsterm.connect.SshBootstrapConfig
import com.appevol.agentsterm.connect.SshProfile
import com.appevol.agentsterm.connect.bootstrapExitIsFailure
import com.appevol.agentsterm.connect.buildDaemonBootstrapCommand
import com.appevol.agentsterm.connect.extractPairingUriFromOutput
import com.appevol.agentsterm.connect.parseSshSetupInput
import com.appevol.agentsterm.connect.parseSshSetupUri
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import com.appevol.agentsterm.data.DebugDumpUploadResponse
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.data.debug.sanitizeDebugText
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.encodeAgentsTermJson
import com.appevol.agentsterm.debug.DebugSharingSettings
import com.appevol.agentsterm.debug.buildSanitizedWorkspaceJson
import com.appevol.agentsterm.debug.isDifferentVmHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelsAndStateTest {
    @Test
    fun debugSharingGrantsAreRevokedForADifferentVm() {
        val granted =
            DebugSharingSettings(
                enabled = true,
                includeScreenshot = true,
                includeLogcat = false,
                autoUploadOnError = true,
                remoteInspectionEnabled = true,
                remoteControlEnabled = true,
                remoteRecordingEnabled = true,
            )
        val revoked = granted.revokedForNewVm()
        assertFalse(revoked.remoteInspectionActive)
        assertFalse(revoked.remoteControlActive)
        assertFalse(revoked.remoteRecordingActive)
        assertFalse(revoked.autoUploadOnError)
        // Local-only preferences are kept.
        assertTrue(revoked.enabled)
        assertFalse(revoked.includeLogcat)

        assertFalse(isDifferentVmHost("100.1.2.3", " 100.1.2.3 "))
        assertFalse(isDifferentVmHost("My-VM.ts.net", "http://my-vm.ts.net/"))
        assertTrue(isDifferentVmHost("100.1.2.3", "100.1.2.4"))
        assertTrue(isDifferentVmHost("", "100.1.2.3"))
    }

    @Test
    fun extractPairingUriHandlesAnsiAndMarkdownOutput() {
        val esc = '\u001B'
        val rawOutput =
            """
            >>> Invoking Antigravity (agy --dangerously-skip-permissions) on dev-vm...
            Setup complete! Connect using:
            $esc[32m`agentsterm://connect?host=100.88.12.4&port=7501&token=tok_xyz99`.$esc[0m
        """
                .trimIndent()

        val extracted = extractPairingUriFromOutput(rawOutput)
        assertNotNull(extracted)
        val (uri, cfg) = extracted!!
        assertEquals("agentsterm://connect?host=100.88.12.4&port=7501&token=tok_xyz99", uri)
        assertEquals("100.88.12.4", cfg.host)
        assertEquals(7501, cfg.port)
        assertEquals("tok_xyz99", cfg.token)
    }

    @Test
    fun bootstrapRejectsUnsafeReleaseUrlAndTreatsNonZeroExitAsFailure() {
        for (bad in
            listOf(
                "https://a; rm -rf ~",
                "\$(whoami)",
                "a b",
                "x'y",
                "",
                "http://127.0.0.1:18080/releases/v0.3.1",
                "http://example.com/releases",
                "file:///tmp/releases",
                "https://user@evil.example/releases",
            )) {
            assertTrue(
                "Expected URL '$bad' to be rejected by default",
                runCatching { buildDaemonBootstrapCommand(releaseBaseUrl = bad) }.isFailure,
            )
        }
        // Non-loopback HTTP and userinfo tricks remain rejected even with test opt-in.
        for (badLoopback in
            listOf(
                "http://example.com/releases",
                "http://127.0.0.1:80@evil.example/releases",
                "http://127.0.0.1.evil.example/releases",
                "file:///tmp/releases",
            )) {
            assertTrue(
                "Expected URL '$badLoopback' to be rejected even with test opt-in",
                runCatching {
                    buildDaemonBootstrapCommand(
                        releaseBaseUrl = badLoopback,
                        allowInsecureHttpForTests = true,
                    )
                }
                    .isFailure,
            )
        }
        // Loopback HTTP is allowed only when allowInsecureHttpForTests = true.
        buildDaemonBootstrapCommand(
            releaseBaseUrl = "http://127.0.0.1:18080/releases/v0.3.1",
            allowInsecureHttpForTests = true,
        )
        buildDaemonBootstrapCommand(
            releaseBaseUrl = "http://[::1]:18080/releases/v0.3.1",
            allowInsecureHttpForTests = true,
        )
        // Invalid expected build hash is rejected.
        assertTrue(
            runCatching {
                buildDaemonBootstrapCommand(
                    releaseBaseUrl = "https://example.invalid/releases",
                    expectedBuildHash = "not-a-hash",
                )
            }
                .isFailure,
        )

        assertFalse(bootstrapExitIsFailure(0))
        assertFalse(
            bootstrapExitIsFailure(-1),
        ) // dropped connection: handled separately
        assertTrue(bootstrapExitIsFailure(3))
        assertTrue(bootstrapExitIsFailure(4))
        assertTrue(bootstrapExitIsFailure(127))
    }

    @Test
    fun sshBootstrapConfigValidatesHostAndUsername() {
        assertTrue(
            SshBootstrapConfig(host = "100.71.219.26", username = "ned").isValid,
        )
        assertTrue(
            SshBootstrapConfig(host = "dev-vm.tail1234.ts.net", username = "ubuntu").isValid,
        )
        assertFalse(
            SshBootstrapConfig(host = "100.71.219.26; rm -rf /", username = "ned").isValid,
        )
        assertFalse(
            SshBootstrapConfig(host = "100.71.219.26", username = "ned && id").isValid,
        )
    }

    @Test
    fun debugRecorderRedactsSecretsEnforcesRingLimitAndSerializesNdjson() {
        val rawSecret =
            "Authorization: Bearer super_secret_tok_99 and ws://100.1.2.3:7501/ws?token=abc_secret_2 and Token: -PpQT9y2xIYJ0u9U"
        val cleaned = sanitizeDebugText(rawSecret)
        assertFalse(cleaned.contains("super_secret_tok_99"))
        assertFalse(cleaned.contains("abc_secret_2"))
        assertFalse(cleaned.contains("-PpQT9y2xIYJ0u9U"))
        assertTrue(cleaned.contains("Bearer [REDACTED]"))
        assertTrue(cleaned.contains("token=[REDACTED]"))
        assertTrue(cleaned.contains("Token: [REDACTED]"))

        val recorder = DebugRecorder(maxEvents = 3)
        for (i in 1..5) {
            recorder.record(
                category = "ws",
                event = "evt_$i",
                detail = "detail $i token=secret_$i",
            )
        }
        assertEquals(3, recorder.count)
        val events = recorder.snapshot()
        assertEquals(listOf("evt_3", "evt_4", "evt_5"), events.map { it.event })
        assertFalse(events.any { it.detail.contains("secret_") })

        val ndjsonLines = recorder.toNdjson().trim().lines()
        assertEquals(3, ndjsonLines.size)
        assertTrue(ndjsonLines.first().contains("evt_3"))
    }

    @Test
    fun debugDumpUploadSerializationAndWorkspaceRedaction() {
        val state =
            WorkspaceState(
                config =
                    ConnectionConfig(
                        host = "100.71.219.26",
                        port = 7501,
                        token = "my_private_bearer_token",
                    ),
                serverInfo =
                    ServerInfo(
                        version = "0.4.0",
                        protocolVersion = 1,
                        hostname = "dev-vm",
                    ),
                tabs =
                    listOf(
                        TabRecord(
                            id = "t1",
                            title = "Agy",
                            agent = AgentKind.Agy,
                            cwd = "/home/ned/app",
                            status = TabStatus.WORKING,
                        ),
                    ),
                selectedTabId = "t1",
            )
        val stateJson = buildSanitizedWorkspaceJson(state)
        assertFalse(stateJson.contains("my_private_bearer_token"))
        assertTrue(stateJson.contains("100.71.219.26"))
        assertTrue(stateJson.contains(""""serverProtocolVersion":1"""))

        val req =
            DebugDumpUploadRequest(
                dumpId = "abcd1234",
                createdAt = 1700000000000L,
                note = "agy agent mode glitched",
                appVersion = "1.0",
                deviceInfo = "Pixel 8",
                connectionSummary = "100.71.219.26:7501 (CONNECTED)",
                workspaceStateJson = stateJson,
                eventsNdjson = "",
            )
        val encoded = encodeAgentsTermJson(req)
        val decoded = decodeAgentsTermJson<DebugDumpUploadRequest>(encoded)
        assertEquals("abcd1234", decoded.dumpId)
        assertEquals("agy agent mode glitched", decoded.note)

        val resp =
            decodeAgentsTermJson<DebugDumpUploadResponse>(
                """{"ok":true,"dumpId":"abcd1234","remoteDir":"/home/ned/.agents-term/debug-dumps/latest",""" +
                    """"latestSymlink":"/home/ned/.agents-term/debug-dumps/latest","files":["summary.md","events.ndjson"]}""",
            )
        assertTrue(resp.ok)
        assertEquals("abcd1234", resp.dumpId)
        assertEquals(2, resp.files.size)
    }

    @Test
    fun sshSetupUriRoundTripAndDoesNotCollideWithPairingUri() {
        val profile =
            SshProfile(
                host = "100.71.219.26",
                sshPort = 2222,
                username = "ned",
                authMethod = SshAuthMethod.PRIVATE_KEY,
                daemonPort = 7502,
            )
        val uri = profile.toSetupUri()
        assertNotNull(uri)
        assertTrue(uri!!.startsWith("agentsterm://ssh?"))
        assertNull(ConnectionConfig.parsePairingUri(uri))

        val parsed = parseSshSetupUri(uri)
        assertNotNull(parsed)
        assertEquals("100.71.219.26", parsed!!.host)
        assertEquals("ned", parsed.username)
        assertEquals(2222, parsed.sshPort)
        assertEquals(7502, parsed.daemonPort)
        assertEquals(SshAuthMethod.PRIVATE_KEY, parsed.authMethod)

        val aliasUri =
            parseSshSetupUri(
                "agentsterm://ssh?host=example-vm&username=ubuntu&port=2200&daemonPort=7505&authMethod=password",
            )
        assertNotNull(aliasUri)
        assertEquals("example-vm", aliasUri!!.host)
        assertEquals("ubuntu", aliasUri.username)
        assertEquals(2200, aliasUri.sshPort)
        assertEquals(7505, aliasUri.daemonPort)
        assertEquals(SshAuthMethod.PASSWORD, aliasUri.authMethod)

        // Reject shell-injection payloads and non-SSH schemes
        assertNull(parseSshSetupUri("agentsterm://ssh?host=100.1.2.3;rm&user=ned"))
        assertNull(parseSshSetupUri("agentsterm://ssh?host=100.1.2.3&user=ned%20%26%26%20id"))
        assertNull(parseSshSetupUri("agentsterm://connect?host=100.1.2.3&port=7501&token=abc"))
        assertNull(parseSshSetupUri("herdr://ssh?host=100.1.2.3&user=ned"))
    }

    @Test
    fun parseSshSetupInputHandlesCliCommandsSshUriAndUserAtHost() {
        val cliSimple = parseSshSetupInput("ssh ned@100.71.219.26")
        assertNotNull(cliSimple)
        assertEquals("100.71.219.26", cliSimple!!.host)
        assertEquals("ned", cliSimple.username)
        assertNull(cliSimple.sshPort)

        val cliWithFlags =
            parseSshSetupInput("ssh -p 2222 -i ~/.ssh/id_ed25519 ned@example-vm.tail1234.ts.net")
        assertNotNull(cliWithFlags)
        assertEquals("example-vm.tail1234.ts.net", cliWithFlags!!.host)
        assertEquals("ned", cliWithFlags.username)
        assertEquals(2222, cliWithFlags.sshPort)

        val cliCompactFlags = parseSshSetupInput("ssh -p2200 -l ubuntu 100.71.219.26")
        assertNotNull(cliCompactFlags)
        assertEquals("100.71.219.26", cliCompactFlags!!.host)
        assertEquals("ubuntu", cliCompactFlags.username)
        assertEquals(2200, cliCompactFlags.sshPort)

        val sshScheme = parseSshSetupInput("ssh://ned@100.71.219.26:2222")
        assertNotNull(sshScheme)
        assertEquals("100.71.219.26", sshScheme!!.host)
        assertEquals("ned", sshScheme.username)
        assertEquals(2222, sshScheme.sshPort)

        val shorthand = parseSshSetupInput("ned@100.71.219.26:2201")
        assertNotNull(shorthand)
        assertEquals("100.71.219.26", shorthand!!.host)
        assertEquals("ned", shorthand.username)
        assertEquals(2201, shorthand.sshPort)

        // Plain hostname/IP without user@ or ssh prefix should not trigger false autofill
        assertNull(parseSshSetupInput("100.71.219.26"))
        assertNull(parseSshSetupInput("example-vm"))
    }
}
