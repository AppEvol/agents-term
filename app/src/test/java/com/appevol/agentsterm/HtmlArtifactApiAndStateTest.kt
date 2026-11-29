package com.appevol.agentsterm

import com.appevol.agentsterm.data.AgentsTermApiClient
import com.appevol.agentsterm.data.ArtifactCapabilities
import com.appevol.agentsterm.data.ArtifactContentStore
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.HttpStatusException
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.TabMessagesResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.WsServerEnvelope
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.reduceWorkspaceEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Wire format, API client, cache store, and WebSocket reducer tests for HTML artifacts. */
class HtmlArtifactApiAndStateTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val server = MockWebServer()
    private val api = AgentsTermApiClient()
    private lateinit var config: ConnectionConfig

    @Before
    fun setUp() {
        server.start()
        config =
            ConnectionConfig(host = server.hostName, port = server.port, token = "secret-token")
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun serverInfoParsesArtifactCapabilitiesAndRemainsBackwardCompatible() {
        val withArtifacts =
            decodeAgentsTermJson<ServerInfo>(
                """
                {
                  "version": "0.3.1",
                  "artifacts": {
                    "maxBytes": 2097152,
                    "maxPerTab": 50,
                    "mimeTypes": ["text/html"],
                    "gistPublishAvailable": true
                  }
                }
                """
                    .trimIndent(),
            )
        assertTrue(withArtifacts.supportsArtifacts)
        assertTrue(withArtifacts.supportsGistPublish)
        assertEquals(
            ArtifactCapabilities(
                maxBytes = 2_097_152,
                maxPerTab = 50,
                mimeTypes = listOf("text/html"),
                gistPublishAvailable = true,
            ),
            withArtifacts.artifacts,
        )

        val olderDaemon = decodeAgentsTermJson<ServerInfo>("""{"version":"0.3.0"}""")
        assertFalse(olderDaemon.supportsArtifacts)
        assertFalse(olderDaemon.supportsGistPublish)
        assertNull(olderDaemon.artifacts)
    }

    @Test
    fun listsAndDownloadsArtifactContentWithRetry() = runBlocking {
        server.enqueue(
            MockResponse()
                .setBody(
                    """
                    {
                      "artifacts": [
                        {
                          "id": "art_0123456789abcdef",
                          "tabId": "tab_1",
                          "messageId": "msg_1",
                          "title": "Sales Chart",
                          "mimeType": "text/html",
                          "bytes": 128,
                          "sha256": "deadbeef",
                          "createdAt": 1732800000000,
                          "gistId": null,
                          "gistUrl": null
                        }
                      ]
                    }
                    """
                        .trimIndent(),
                ),
        )
        val listed = api.listTabArtifacts(config, "tab_1")
        assertEquals(1, listed.size)
        assertEquals("art_0123456789abcdef", listed.single().id)
        assertEquals("Sales Chart", listed.single().title)
        val listReq = server.takeRequest()
        assertEquals("GET", listReq.method)
        assertEquals("/api/tabs/tab_1/artifacts", listReq.path)
        assertEquals("Bearer secret-token", listReq.getHeader("Authorization"))

        val fastApi = AgentsTermApiClient(attachmentReadTimeoutMs = 200L)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/html; charset=utf-8")
                .setBody("<!doctype html><h1>Hello Artifact</h1>"),
        )
        val html = fastApi.downloadArtifactContent(config, "tab_1", "art_0123456789abcdef")
        assertEquals("<!doctype html><h1>Hello Artifact</h1>", html)
        assertEquals(
            "/api/tabs/tab_1/artifacts/art_0123456789abcdef/content",
            server.takeRequest().path,
        )
        val retryReq = server.takeRequest()
        assertEquals("/api/tabs/tab_1/artifacts/art_0123456789abcdef/content", retryReq.path)
        assertEquals("close", retryReq.getHeader("Connection"))
    }

    @Test
    fun publishesArtifactSecretGist() = runBlocking {
        server.enqueue(
            MockResponse()
                .setBody(
                    """
                    {
                      "artifact": {
                        "id": "art_0123456789abcdef",
                        "tabId": "tab_1",
                        "messageId": "msg_1",
                        "title": "Sales Chart",
                        "mimeType": "text/html",
                        "bytes": 128,
                        "createdAt": 1732800000000,
                        "gistId": "abcdef0123456789",
                        "gistUrl": "https://gist.github.com/user/abcdef0123456789"
                      },
                      "gistId": "abcdef0123456789",
                      "gistUrl": "https://gist.github.com/user/abcdef0123456789",
                      "alreadyPublished": false
                    }
                    """
                        .trimIndent(),
                ),
        )
        val published = api.publishArtifactGist(config, "tab_1", "art_0123456789abcdef")
        assertEquals("abcdef0123456789", published.gistId)
        assertEquals("https://gist.github.com/user/abcdef0123456789", published.gistUrl)
        assertFalse(published.alreadyPublished)
        val gistReq = server.takeRequest()
        assertEquals("POST", gistReq.method)
        assertEquals("/api/tabs/tab_1/artifacts/art_0123456789abcdef/publish-gist", gistReq.path)
    }

    @Test
    fun publishGistSurfacesDaemonErrorCodeAndMessage() {
        server.enqueue(
            MockResponse()
                .setResponseCode(503)
                .setBody(
                    """{"error":"GitHub CLI is not authenticated","code":"gh_not_authenticated"}""",
                ),
        )
        val err =
            assertThrows(HttpStatusException::class.java) {
                runBlocking { api.publishArtifactGist(config, "tab_1", "art_1234") }
            }
        assertEquals(503, err.statusCode)
        assertEquals("GitHub CLI is not authenticated", err.message)
        assertEquals("gh_not_authenticated", err.errorCode)
    }

    @Test
    fun wsReducerUpsertsArtifactsIntoTabAndLinkedMessageAndCleansUpOnTabDelete() {
        val tab = TabRecord(id = "tab_1", title = "Claude", agent = "claude", cwd = "/home")
        val msg =
            ChatMessage(
                id = "msg_1",
                tabId = "tab_1",
                role = "assistant",
                text = "Built your chart.",
            )
        val initial =
            WorkspaceState(
                tabs = listOf(tab),
                selectedTabId = "tab_1",
                messagesByTab = mapOf("tab_1" to listOf(msg)),
            )

        val art1 =
            HtmlArtifact(
                id = "art_1",
                tabId = "tab_1",
                messageId = "msg_1",
                title = "Chart v1",
                bytes = 2048,
                createdAt = 1000L,
            )
        val afterCreate =
            reduceWorkspaceEvent(
                initial,
                WsServerEnvelope(type = "artifact_created", tabId = "tab_1", artifact = art1),
            )
        assertEquals(listOf(art1), afterCreate.activeArtifacts)
        assertEquals(listOf(art1), afterCreate.activeMessages.single().artifacts)

        // Update with published Gist ID.
        val art1Published =
            art1.copy(
                gistId = "0123456789abcdef",
                gistUrl = "https://gist.github.com/u/0123456789abcdef",
            )
        val afterUpdate =
            reduceWorkspaceEvent(
                afterCreate,
                WsServerEnvelope(
                    type = "artifact_updated",
                    tabId = "tab_1",
                    artifact = art1Published,
                ),
            )
        assertEquals("0123456789abcdef", afterUpdate.activeArtifacts.single().gistId)
        assertEquals(
            "0123456789abcdef",
            afterUpdate.activeMessages.single().artifacts.single().gistId,
        )

        // A later reply that replaced the HTML shows the artifact too. Both copies follow updates.
        val fixReply =
            ChatMessage(
                id = "msg_2",
                tabId = "tab_1",
                role = "assistant",
                text = "Fixed.",
                artifacts = listOf(art1Published),
            )
        val withFixReply =
            afterUpdate.copy(
                messagesByTab = mapOf("tab_1" to afterUpdate.activeMessages + fixReply),
            )
        val art1Replaced = art1.copy(sha256 = "bb", bytes = 4096, updatedAt = 2000L)
        val afterReplace =
            reduceWorkspaceEvent(
                withFixReply,
                WsServerEnvelope(
                    type = "artifact_updated",
                    tabId = "tab_1",
                    artifact = art1Replaced,
                ),
            )
        assertEquals(listOf(art1Replaced), afterReplace.activeArtifacts)
        assertEquals(
            listOf(listOf(art1Replaced), listOf(art1Replaced)),
            afterReplace.activeMessages.map { it.artifacts },
        )

        // Deleting tab removes its artifacts too.
        val afterDelete =
            reduceWorkspaceEvent(
                afterUpdate,
                WsServerEnvelope(type = "tab_deleted", tabId = "tab_1"),
            )
        assertTrue(afterDelete.artifactsByTab.isEmpty())
    }

    @Test
    fun messagesResponseParsesInlineAndTopLevelArtifacts() {
        val resp =
            decodeAgentsTermJson<TabMessagesResponse>(
                """
                {
                  "tab": {"id": "t1", "title": "Claude", "agent": "claude", "cwd": "/home"},
                  "messages": [
                    {
                      "id": "m1",
                      "tabId": "t1",
                      "role": "assistant",
                      "text": "Here you go",
                      "artifacts": [
                        {"id": "art_a", "tabId": "t1", "messageId": "m1", "title": "Report", "bytes": 500}
                      ]
                    }
                  ],
                  "artifacts": [
                    {"id": "art_a", "tabId": "t1", "messageId": "m1", "title": "Report", "bytes": 500},
                    {"id": "art_b", "tabId": "t1", "messageId": null, "title": "Standalone", "bytes": 300}
                  ]
                }
                """
                    .trimIndent(),
            )
        assertEquals(listOf("art_a"), resp.messages.single().artifacts.map { it.id })
        assertEquals(listOf("art_a", "art_b"), resp.artifacts.map { it.id })
    }

    @Test
    fun contentStoreCachesHtmlInMemoryAndOnDisk() = runBlocking {
        var downloads = 0
        val cacheDir = tempFolder.newFolder("cache")
        val store1 =
            ArtifactContentStore(cacheDir, Dispatchers.Unconfined) { _, _ ->
                downloads += 1
                Result.success("<h1>Cached HTML</h1>")
            }

        val first = store1.loadContent("tab_1", "art_cache_1")
        assertEquals("<h1>Cached HTML</h1>", first.getOrThrow())
        assertEquals(1, downloads)

        // Second load hits memory cache.
        val second = store1.loadContent("tab_1", "art_cache_1")
        assertEquals("<h1>Cached HTML</h1>", second.getOrThrow())
        assertEquals(1, downloads)

        // Fresh store instance hits disk cache without re-downloading.
        val store2 =
            ArtifactContentStore(cacheDir, Dispatchers.Unconfined) { _, _ ->
                downloads += 1
                Result.failure(AssertionError("Should have loaded from disk cache"))
            }
        val fromDisk = store2.loadContent("tab_1", "art_cache_1")
        assertEquals("<h1>Cached HTML</h1>", fromDisk.getOrThrow())
        assertEquals(1, downloads)
    }

    @Test
    fun contentStoreDownloadsAgainWhenTheArtifactHashChanges() = runBlocking {
        fun sha256(text: String): String =
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(text.toByteArray())
                .joinToString("") { "%02x".format(it) }

        val versionOne = "<h1>Version one</h1>"
        val versionTwo = "<h1>Version two</h1>"
        var current = versionOne
        var downloads = 0
        val cacheDir = tempFolder.newFolder("cache-versions")
        val download: suspend (String, String) -> Result<String> = { _, _ ->
            downloads += 1
            Result.success(current)
        }
        val store = ArtifactContentStore(cacheDir, Dispatchers.Unconfined, download)

        assertEquals(
            versionOne,
            store.loadContent("tab_1", "art_v", sha256(versionOne)).getOrThrow(),
        )
        assertEquals(
            versionOne,
            store.loadContent("tab_1", "art_v", sha256(versionOne)).getOrThrow(),
        )
        assertEquals(1, downloads)

        // The agent replaced the HTML: neither the memory nor the disk copy may be reused.
        current = versionTwo
        assertEquals(
            versionTwo,
            store.loadContent("tab_1", "art_v", sha256(versionTwo)).getOrThrow(),
        )
        assertEquals(2, downloads)

        // A fresh store reuses the disk copy only for the hash it was saved under.
        val restarted = ArtifactContentStore(cacheDir, Dispatchers.Unconfined, download)
        assertEquals(
            versionTwo,
            restarted.loadContent("tab_1", "art_v", sha256(versionTwo)).getOrThrow(),
        )
        assertEquals(2, downloads)
        current = versionOne
        assertEquals(
            versionOne,
            restarted.loadContent("tab_1", "art_v", sha256(versionOne)).getOrThrow(),
        )
        assertEquals(3, downloads)
    }
}
