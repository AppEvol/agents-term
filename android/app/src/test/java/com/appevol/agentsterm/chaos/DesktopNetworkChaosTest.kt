package com.appevol.agentsterm.chaos

import android.graphics.Bitmap
import android.graphics.Color
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.desktop.DESKTOP_STREAM_ACK
import com.appevol.agentsterm.desktop.DesktopStreamSession
import com.appevol.agentsterm.desktop.DesktopStreamState
import com.appevol.agentsterm.desktop.OkHttpDesktopSocketClient
import java.io.ByteArrayOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class DesktopNetworkChaosTest {
    private class ServerSide : WebSocketListener() {
        val opened = LinkedBlockingQueue<WebSocket>()
        val received = LinkedBlockingQueue<ByteString>()

        override fun onOpen(webSocket: WebSocket, response: Response) {
            opened.put(webSocket)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            received.put(bytes)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        fun socket(): WebSocket = checkNotNull(opened.poll(5, TimeUnit.SECONDS)) { "no connection" }
    }

    private lateinit var server: MockWebServer
    private lateinit var proxy: TcpChaosProxy
    private lateinit var okHttpClient: OkHttpClient
    private lateinit var session: DesktopStreamSession

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        proxy = TcpChaosProxy(server.hostName, server.port)
        okHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(1, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .writeTimeout(1, TimeUnit.SECONDS)
                .pingInterval(250, TimeUnit.MILLISECONDS)
                .build()
        session =
            DesktopStreamSession(
                socketClient = OkHttpDesktopSocketClient(okHttpClient),
                ioDispatcher = Dispatchers.IO,
                presentDispatcher = Dispatchers.Unconfined,
                reconnectBaseDelayMs = 40L,
                reconnectMaxDelayMs = 320L,
            )
    }

    @After
    fun tearDown() {
        session.close()
        okHttpClient.dispatcher.executorService.shutdown()
        okHttpClient.connectionPool.evictAll()
        proxy.close()
        server.shutdown()
    }

    private val config
        get() = ConnectionConfig(host = proxy.host, port = proxy.port, token = "tok_desktop_chaos")

    private fun expectConnection(): ServerSide =
        ServerSide().also { server.enqueue(MockResponse().withWebSocketUpgrade(it)) }

    private fun tile(
        color: Int,
        rect: List<Int>,
        last: Boolean = true,
        screen: Pair<Int, Int> = 64 to 48,
    ): ByteString {
        val image = Bitmap.createBitmap(rect[2], rect[3], Bitmap.Config.ARGB_8888)
        image.eraseColor(color)
        val jpeg = ByteArrayOutputStream()
        image.compress(Bitmap.CompressFormat.JPEG, 95, jpeg)
        val fields = listOf(screen.first, screen.second) + rect
        val header =
            byteArrayOf(1, if (last) 1 else 0) +
                fields.flatMap { listOf((it shr 8).toByte(), it.toByte()) }
        return (header + jpeg.toByteArray()).toByteString()
    }

    private fun waitUntil(timeoutMs: Long = 6_000L, what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(15L)
        }
        assertTrue("Timed out after ${timeoutMs}ms waiting for: $what", condition())
    }

    private fun assertColor(expected: Int, bitmap: Bitmap, x: Int, y: Int) {
        val actual = bitmap.getPixel(x, y)
        val distance =
            abs(Color.red(actual) - Color.red(expected)) +
                abs(Color.green(actual) - Color.green(expected)) +
                abs(Color.blue(actual) - Color.blue(expected))
        assertTrue("pixel ($x, $y) is ${Integer.toHexString(actual)}", distance < 24)
    }

    @Test
    fun desktopSilentBlackholePreservesLastFrameAndRecoversOnReconnect() {
        val conn1 = expectConnection()
        val conn2 = expectConnection()
        val watch = session.watch()
        try {
            session.setSource(config)
            val ws1 = conn1.socket()
            ws1.send(tile(Color.RED, listOf(0, 0, 64, 48), last = true))

            waitUntil(what = "initial desktop frame LIVE") {
                session.state.value == DesktopStreamState.LIVE &&
                    session.frame.value?.revision == 1L
            }
            assertEquals(DESKTOP_STREAM_ACK, conn1.received.poll(5, TimeUnit.SECONDS))
            assertColor(Color.RED, session.frame.value!!.bitmap, 10, 10)

            // Silent blackhole -> OkHttp ping timeout puts stream into RECONNECTING while keeping
            // last frame.
            proxy.setBlackhole(true)
            waitUntil(what = "desktop stream ping timeout to RECONNECTING") {
                session.state.value == DesktopStreamState.RECONNECTING
            }
            assertNotNull(
                "Last rendered frame must remain visible during RECONNECTING",
                session.frame.value,
            )
            assertEquals(1L, session.frame.value?.revision)

            // Lift blackhole -> reconnect delivers green tile and acknowledges it.
            proxy.clearFaults()
            val ws2 = conn2.socket()
            ws2.send(tile(Color.GREEN, listOf(0, 0, 64, 48), last = true))

            waitUntil(what = "desktop stream recovery to LIVE with green tile") {
                session.state.value == DesktopStreamState.LIVE &&
                    session.frame.value?.revision == 2L
            }
            assertColor(Color.GREEN, session.frame.value!!.bitmap, 10, 10)
            assertEquals(DESKTOP_STREAM_ACK, conn2.received.poll(5, TimeUnit.SECONDS))
        } finally {
            watch.close()
        }
    }

    @Test
    fun desktopMidMultiTileResetDiscardsPartialUpdateAndRecovers() {
        val conn1 = expectConnection()
        val conn2 = expectConnection()
        val watch = session.watch()
        try {
            session.setSource(config)
            val ws1 = conn1.socket()
            ws1.send(tile(Color.BLUE, listOf(0, 0, 64, 48), last = true))
            waitUntil(what = "initial blue frame LIVE") {
                session.state.value == DesktopStreamState.LIVE &&
                    session.frame.value?.revision == 1L
            }
            assertEquals(DESKTOP_STREAM_ACK, conn1.received.poll(5, TimeUnit.SECONDS))

            // Start a 2-tile update (first tile has last=false), then inject TCP RST before second
            // tile arrives.
            val beforeBytes = proxy.stats().bytesServerToClient
            ws1.send(tile(Color.YELLOW, listOf(0, 0, 32, 48), last = false))
            waitUntil(what = "first partial tile forwarded by proxy") {
                proxy.stats().bytesServerToClient > beforeBytes
            }
            Thread.sleep(30L)
            proxy.resetAllActive()

            waitUntil(what = "desktop stream enters RECONNECTING after RST") {
                session.state.value == DesktopStreamState.RECONNECTING || server.requestCount >= 2
            }
            // Partial update must never have been presented.
            assertEquals(1L, session.frame.value?.revision)
            assertColor(Color.BLUE, session.frame.value!!.bitmap, 10, 10)

            val ws2 = conn2.socket()
            ws2.send(tile(Color.CYAN, listOf(0, 0, 64, 48), last = true))
            waitUntil(what = "recovered cyan frame LIVE") {
                session.state.value == DesktopStreamState.LIVE &&
                    session.frame.value?.revision == 2L
            }
            assertColor(Color.CYAN, session.frame.value!!.bitmap, 10, 10)
            assertEquals(DESKTOP_STREAM_ACK, conn2.received.poll(5, TimeUnit.SECONDS))
        } finally {
            watch.close()
        }
    }
}
