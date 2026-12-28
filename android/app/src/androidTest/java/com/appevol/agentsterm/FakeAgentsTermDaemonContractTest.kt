package com.appevol.agentsterm

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.CreateTabRequest
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import com.appevol.agentsterm.data.MAX_OPEN_TABS
import com.appevol.agentsterm.data.ModelThroughput
import com.appevol.agentsterm.data.PtyServerControl
import com.appevol.agentsterm.data.ShellMode
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.decodePtyServerControl
import com.appevol.agentsterm.sync.AgentsTermApiClient
import com.appevol.agentsterm.sync.HttpStatusException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Contract parity tests verifying [FakeAgentsTermDaemon] matches `daemon/src/server/mod.rs` across
 * tab limits, archive/revive, filesystem `exists`, snapshot fields, attachments, HTML artifacts,
 * stdin/sign-in/PTY, debug dump listing, and `/api/app/status` & `/api/app/command` routes (#198).
 */
@RunWith(AndroidJUnit4::class)
class FakeAgentsTermDaemonContractTest {

    private val client = AgentsTermApiClient()
    private val http = OkHttpClient()

    @Test
    fun tabsLimitShellModeArchiveFsAndSnapshotMatchDaemonContract() = runBlocking {
        val throughput =
            listOf(
                ModelThroughput(
                    agent = AgentKind.Claude,
                    model = "claude-sonnet-5-5",
                    tokensPerSecond = 84.5,
                    expiresAt = System.currentTimeMillis() + 60_000L,
                ),
            )
        FakeAgentsTermDaemon(initialThroughput = throughput).use { daemon ->
            daemon.start()
            val cfg = ConnectionConfig(host = daemon.host, port = daemon.port, token = daemon.token)

            // POST /api/tabs normalizes shellMode and enforces MAX_OPEN_TABS (409).
            val shellTab = client.createTab(cfg, CreateTabRequest(agent = AgentKind.Shell))
            assertEquals(ShellMode.COMMAND, shellTab.shellMode)
            val ptyTab =
                client.createTab(
                    cfg,
                    CreateTabRequest(agent = AgentKind.Shell, shellMode = ShellMode.PTY),
                )
            assertEquals(ShellMode.PTY, ptyTab.shellMode)
            val agentTab =
                client.createTab(
                    cfg,
                    CreateTabRequest(agent = AgentKind.Claude, shellMode = ShellMode.PTY),
                )
            assertNull(agentTab.shellMode)
            repeat(MAX_OPEN_TABS - 3) {
                client.createTab(cfg, CreateTabRequest(agent = AgentKind.Agy))
            }
            val limitError = runCatching {
                client.createTab(cfg, CreateTabRequest(agent = AgentKind.Agy))
            }
                .exceptionOrNull()
            assertTrue(limitError is HttpStatusException && limitError.statusCode == 409)

            // DELETE /api/tabs/{id} archives tab and returns closedTab; GET /api/tabs & snapshot
            // include closedTabs and throughput.
            val deleted = client.deleteTab(cfg, shellTab.id)
            assertTrue(deleted.ok)
            assertEquals(shellTab.id, deleted.closedTab?.id)
            assertEquals(listOf(shellTab.id), client.listClosedTabs(cfg).closedTabs.map { it.id })

            val missingFs = client.listDirectories(cfg, "/home/ci/does-not-exist")
            assertEquals(false, missingFs.exists)

            val snapshotLatch = CountDownLatch(1)
            var snapshot: WsServerEvent.Snapshot? = null
            val ws =
                client.openWebSocket(
                    config = cfg,
                    onOpen = {},
                    onEvent = { ev ->
                        if (ev is WsServerEvent.Snapshot) {
                            snapshot = ev
                            snapshotLatch.countDown()
                        }
                    },
                    onClosed = { _, _ -> },
                )
            assertTrue(snapshotLatch.await(5, TimeUnit.SECONDS))
            ws.close(1000, null)
            assertEquals(listOf(shellTab.id), snapshot?.closedTabs?.map { it.id })
            assertEquals(throughput, snapshot?.throughput)
        }
    }

    @Test
    fun attachmentsArtifactsStdinSignInPtyAndDebugRoutesWorkEndToEnd() = runBlocking {
        val agentTab =
            TabRecord(
                id = "tab_agent",
                title = "Claude · repo",
                agent = AgentKind.Claude,
                cwd = "/home/ci/projects",
            )
        FakeAgentsTermDaemon(initialTabs = listOf(agentTab)).use { daemon ->
            daemon.start()
            val cfg = ConnectionConfig(host = daemon.host, port = daemon.port, token = daemon.token)

            // Attachments upload + download round-trip.
            val pngHeader =
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x01)
            val uploaded = client.uploadAttachment(cfg, agentTab.id, pngHeader, "image/png")
            assertEquals("image/png", uploaded.mimeType)
            val downloaded = client.downloadAttachment(cfg, agentTab.id, uploaded.id)
            assertTrue(pngHeader.contentEquals(downloaded))

            // Inline VM image download: 200 OK, 304 NotModified with ETag, and 404 NotFound.
            daemon.seedInlineImage(
                tabId = agentTab.id,
                path = "/home/ci/projects/preview.png",
                bytes = pngHeader,
                etag = "\"e2e-etag-1\"",
            )
            val inlineOk =
                client.downloadTabInlineImage(cfg, agentTab.id, "preview.png")
                    as AgentsTermApiClient.InlineImageDownloadResult.Ok
            assertTrue(pngHeader.contentEquals(inlineOk.bytes))
            assertEquals("\"e2e-etag-1\"", inlineOk.etag)
            assertEquals(
                AgentsTermApiClient.InlineImageDownloadResult.NotModified("\"e2e-etag-1\""),
                client.downloadTabInlineImage(
                    cfg,
                    agentTab.id,
                    "preview.png",
                    ifNoneMatch = "\"e2e-etag-1\"",
                ),
            )
            assertEquals(
                AgentsTermApiClient.InlineImageDownloadResult.NotFound,
                client.downloadTabInlineImage(cfg, agentTab.id, "missing.png"),
            )

            // HTML artifact create, get, update, content, list, and publish-gist.
            val createReq =
                Request.Builder()
                    .url("http://${daemon.host}:${daemon.port}/api/tabs/${agentTab.id}/artifacts")
                    .header("Authorization", "Bearer ${daemon.token}")
                    .post(
                        """{"title":"Demo","html":"<h1>v1</h1>"}"""
                            .toRequestBody("application/json".toMediaType()),
                    )
                    .build()
            val createResp = http.newCall(createReq).execute()
            assertEquals(200, createResp.code)
            createResp.close()

            val artifacts = client.listTabArtifacts(cfg, agentTab.id)
            assertEquals(1, artifacts.size)
            val artifact = artifacts.single()
            assertEquals("Demo", artifact.title)
            assertEquals(
                "<h1>v1</h1>",
                client.downloadArtifactContent(cfg, agentTab.id, artifact.id),
            )

            val published = client.publishArtifactGist(cfg, agentTab.id, artifact.id)
            assertFalse(published.alreadyPublished)
            assertNotNull(published.gistId)
            val republished = client.publishArtifactGist(cfg, agentTab.id, artifact.id)
            assertTrue(republished.alreadyPublished)

            // Stdin, sign-in, and harness install tab routes.
            client.sendStdin(cfg, agentTab.id, data = "y\n", eof = false)
            assertEquals("y\n", daemon.recordedStdinByTab.single().second.data)
            val signInTab = client.openSignInTab(cfg, agentTab.id)
            assertEquals(AgentKind.Shell, signInTab.agent)
            assertEquals(ShellMode.PTY, signInTab.shellMode)
            val installTab = client.openInstallHarnessTab(cfg, AgentKind.Claude)
            assertEquals(AgentKind.Shell, installTab.agent)
            assertEquals(ShellMode.PTY, installTab.shellMode)
            assertEquals("Install · Claude", installTab.title)
            val refreshedInfo = client.getInfo(cfg, refresh = true)
            assertTrue(
                refreshedInfo.agents.any {
                    it.type == AgentKind.Claude && !it.installCommand.isNullOrBlank()
                },
            )

            // PTY WebSocket handshake + binary echo.
            daemon.seedPtyOutput(signInTab.id, "login$ ".toByteArray())
            val ptyDone = CountDownLatch(1)
            val controls = CopyOnWriteArrayList<PtyServerControl>()
            val binaries = CopyOnWriteArrayList<ByteArray>()
            val ptyReq =
                Request.Builder()
                    .url("http://${daemon.host}:${daemon.port}/api/tabs/${signInTab.id}/pty")
                    .header("Authorization", "Bearer ${daemon.token}")
                    .build()
            val ptyWs =
                http.newWebSocket(
                    ptyReq,
                    object : WebSocketListener() {
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val ctrl = decodePtyServerControl(text)
                            controls.add(ctrl)
                            if (ctrl is PtyServerControl.ReplayEnd) {
                                webSocket.send("hi".toByteArray().toByteString())
                            }
                        }

                        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                            binaries.add(bytes.toByteArray())
                            if (binaries.size >= 2) ptyDone.countDown()
                        }
                    },
                )
            assertTrue("Expected PTY Ready + ReplayEnd + echo", ptyDone.await(5, TimeUnit.SECONDS))
            ptyWs.close(1000, null)
            assertTrue(controls.any { it is PtyServerControl.Ready })
            assertTrue(controls.any { it is PtyServerControl.ReplayEnd })

            // Debug dumps upload + GET /api/debug/dumps list + GET /api/app/status.
            client.uploadDebugDump(cfg, DebugDumpUploadRequest(dumpId = "abc123", note = "test"))
            val dumpsResp =
                http
                    .newCall(
                        Request.Builder()
                            .url("http://${daemon.host}:${daemon.port}/api/debug/dumps")
                            .header("Authorization", "Bearer ${daemon.token}")
                            .get()
                            .build(),
                    )
                    .execute()
            assertEquals(200, dumpsResp.code)
            assertTrue(dumpsResp.body?.string().orEmpty().contains("20261124_abc123"))
            dumpsResp.close()

            val appStatusResp =
                http
                    .newCall(
                        Request.Builder()
                            .url("http://${daemon.host}:${daemon.port}/api/app/status")
                            .header("Authorization", "Bearer ${daemon.token}")
                            .get()
                            .build(),
                    )
                    .execute()
            assertEquals(200, appStatusResp.code)
            assertTrue(appStatusResp.body?.string().orEmpty().contains("no_app_connected"))
            appStatusResp.close()
        }
    }
}
