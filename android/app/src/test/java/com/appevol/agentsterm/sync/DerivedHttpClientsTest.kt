package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.desktop.OkHttpDesktopSocketClient
import com.appevol.agentsterm.terminal.OkHttpPtySocketClient
import com.appevol.agentsterm.updates.GitHubAppReleaseFetcher
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * HTTP clients that `:feature-terminal`, `:feature-desktop` and the app updater derive from
 * [AgentsTermApiClient]. The client's own tests are in `:core-sync`.
 */
class DerivedHttpClientsTest {

    private val server = MockWebServer()

    @Before
    fun setUp() {
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun derivedHttpClientsShareDispatcherAndConnectionPool() {
        val api = AgentsTermApiClient()
        val ptyClient = OkHttpPtySocketClient.fromBaseClient(api.wsClient)
        val desktopWrapper = OkHttpDesktopSocketClient.fromBaseClient(api.wsClient)
        val desktopClientField =
            OkHttpDesktopSocketClient::class.java.getDeclaredField("client").apply {
                isAccessible = true
            }
        val desktopClient = desktopClientField.get(desktopWrapper) as OkHttpClient
        val releaseClient = GitHubAppReleaseFetcher.defaultClient(api.httpClient)

        assertEquals(0, api.httpClient.pingIntervalMillis)
        assertEquals(25_000, api.wsClient.pingIntervalMillis)
        assertSame(api.httpClient.dispatcher, api.wsClient.dispatcher)
        assertNotSame(api.httpClient.connectionPool, api.wsClient.connectionPool)

        assertSame(api.wsClient.dispatcher, ptyClient.client.dispatcher)
        assertSame(api.wsClient.connectionPool, ptyClient.client.connectionPool)
        assertEquals(0, ptyClient.client.readTimeoutMillis)
        assertEquals(25_000, ptyClient.client.pingIntervalMillis)

        assertSame(api.wsClient.dispatcher, desktopClient.dispatcher)
        assertSame(api.wsClient.connectionPool, desktopClient.connectionPool)
        assertEquals(0, desktopClient.readTimeoutMillis)
        assertEquals(25_000, desktopClient.pingIntervalMillis)

        assertSame(api.httpClient.dispatcher, releaseClient.dispatcher)
        assertSame(api.httpClient.connectionPool, releaseClient.connectionPool)
        assertFalse(releaseClient.followRedirects)
        assertFalse(releaseClient.followSslRedirects)
        assertEquals(0, releaseClient.pingIntervalMillis)
        assertTrue(releaseClient.interceptors.isEmpty())
    }

    @Test
    fun releaseFetcherCancelsInFlightRequestWithoutLoggingFailure() = runBlocking {
        val recorder = DebugRecorder()
        val fetcher =
            GitHubAppReleaseFetcher(
                latestReleaseUrl = server.url("/releases/latest").toString(),
                debugRecorder = recorder,
            )
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

        var caughtCancellation = false
        withTimeout(3_000L) {
            val job =
                launch(Dispatchers.IO) {
                    try {
                        fetcher.fetchLatestRelease()
                    } catch (err: CancellationException) {
                        caughtCancellation = true
                        throw err
                    }
                }
            val req = server.takeRequest(2, TimeUnit.SECONDS)
            assertEquals("/releases/latest", req?.path)
            job.cancel()
            job.join()
        }

        delay(100L)
        assertTrue("Expected coroutine CancellationException", caughtCancellation)
        val events = recorder.snapshot()
        assertTrue(
            "Cancelled release checks should not log failure: $events",
            events.none { it.event == "app_release_check_failed" },
        )
    }
}
