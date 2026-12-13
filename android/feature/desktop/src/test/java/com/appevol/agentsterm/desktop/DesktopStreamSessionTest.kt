package com.appevol.agentsterm.desktop

import android.graphics.Bitmap
import android.graphics.Color
import com.appevol.agentsterm.data.ConnectionConfig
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Runs against a real WebSocket server and real JPEG decoding, with no fakes in between. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class DesktopStreamSessionTest {
    private lateinit var server: MockWebServer
    private lateinit var session: DesktopStreamSession

    /** One connection the session made, as the daemon's end sees it. */
    private class ServerSide : WebSocketListener() {
        val opened = LinkedBlockingQueue<WebSocket>()
        val received = LinkedBlockingQueue<ByteString>()
        val ended = LinkedBlockingQueue<String>()

        override fun onOpen(webSocket: WebSocket, response: Response) {
            opened.put(webSocket)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            received.put(bytes)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            ended.put("closed")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            ended.put("failed")
        }

        fun socket(): WebSocket = checkNotNull(opened.poll(5, TimeUnit.SECONDS)) { "no connection" }
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        session =
            DesktopStreamSession(
                socketClient = OkHttpDesktopSocketClient.fromBaseClient(OkHttpClient()),
                ioDispatcher = Dispatchers.IO,
                presentDispatcher = Dispatchers.Unconfined,
                reconnectBaseDelayMs = 20L,
                reconnectMaxDelayMs = 100L,
            )
    }

    @After
    fun tearDown() {
        session.close()
        server.shutdown()
    }

    private val config
        get() = ConnectionConfig(host = server.hostName, port = server.port, token = "secret-token")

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

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out waiting until $what" }
            Thread.sleep(10)
        }
    }

    private fun assertColor(expected: Int, bitmap: Bitmap, x: Int, y: Int) {
        val actual = bitmap.getPixel(x, y)
        val distance =
            abs(Color.red(actual) - Color.red(expected)) +
                abs(Color.green(actual) - Color.green(expected)) +
                abs(Color.blue(actual) - Color.blue(expected))
        // JPEG is lossy, so the colour only has to be close.
        assertTrue("pixel ($x, $y) is ${Integer.toHexString(actual)}", distance < 24)
    }

    @Test
    fun drawsTilesIntoOnePictureAndAcknowledgesEachUpdateOnce() {
        val daemon = expectConnection()
        session.setSource(config)
        assertEquals(0, server.requestCount)
        val watching = session.watch()
        val socket = daemon.socket()
        val request = server.takeRequest()
        assertEquals("/api/desktop/stream", request.path)
        assertEquals("Bearer secret-token", request.getHeader("Authorization"))
        assertEquals(DesktopStreamState.CONNECTING, session.state.value)

        socket.send(tile(Color.RED, rect = listOf(0, 0, 64, 48)))
        assertEquals(DESKTOP_STREAM_ACK, daemon.received.poll(5, TimeUnit.SECONDS))
        val first = checkNotNull(session.frame.value)
        assertEquals(64 to 48, first.bitmap.width to first.bitmap.height)
        assertColor(Color.RED, first.bitmap, 40, 30)
        assertEquals(DesktopStreamState.LIVE, session.state.value)

        // An update of two tiles is shown, and acknowledged, as a whole.
        socket.send(tile(Color.BLUE, rect = listOf(8, 8, 16, 16), last = false))
        assertNull(daemon.received.poll(200, TimeUnit.MILLISECONDS))
        assertSame("half an update must not be shown", first, session.frame.value)
        socket.send(tile(Color.GREEN, rect = listOf(40, 24, 16, 16)))
        assertEquals(DESKTOP_STREAM_ACK, daemon.received.poll(5, TimeUnit.SECONDS))
        val second = checkNotNull(session.frame.value)
        assertTrue(second.revision > first.revision)
        assertColor(Color.BLUE, second.bitmap, 16, 16)
        assertColor(Color.GREEN, second.bitmap, 48, 32)
        assertColor(Color.RED, second.bitmap, 2, 2)
        assertNull(
            "one acknowledgement per update",
            daemon.received.poll(200, TimeUnit.MILLISECONDS),
        )

        watching.close()
        assertNotNull(
            "the socket must close with the last watcher",
            daemon.ended.poll(5, TimeUnit.SECONDS),
        )
        assertEquals(DesktopStreamState.IDLE, session.state.value)
        // Closing the handle twice must not close a stream that someone else is watching.
        watching.close()
        val again = expectConnection()
        val rewatching = session.watch()
        again.socket()
        watching.close()
        assertNull(again.ended.poll(200, TimeUnit.MILLISECONDS))
        rewatching.close()
    }

    @Test
    fun tapsAndTextReachTheDaemonInOrderAndOnlyWhileConnected() {
        // With no stream there is no picture to act on, so input goes nowhere.
        session.tap(1, 1)
        session.typeText("x")

        val daemon = expectConnection()
        session.setSource(config)
        val watching = session.watch()
        daemon.socket()
        session.tap(300, 2)
        // The bell character has no key and is left out; the euro sign needs a Unicode keysym.
        session.typeText("a\u0007€")
        session.pressKey(DesktopKey.ENTER)
        val received = List(8) { daemon.received.poll(5, TimeUnit.SECONDS)?.hex() }
        assertEquals(
            listOf(
                "0201012c0002",
                "0200012c0002",
                "030100000061",
                "030000000061",
                "0301010020ac",
                "0300010020ac",
                "03010000ff0d",
                "03000000ff0d",
            ),
            received,
        )
        assertNull(daemon.received.poll(200, TimeUnit.MILLISECONDS))
        watching.close()
    }

    @Test
    fun connectsOnlyWhileWatchedInTheForegroundWithARunningDesktop() {
        // Nothing to watch yet: the desktop is not running.
        val watching = session.watch()
        assertEquals(DesktopStreamState.IDLE, session.state.value)
        assertEquals(0, server.requestCount)

        val first = expectConnection()
        session.setSource(config)
        val socket = first.socket()
        socket.send(tile(Color.RED, rect = listOf(0, 0, 64, 48)))
        waitUntil("the picture arrived") { session.frame.value != null }

        // In the background the picture stays for the way back, but the traffic stops.
        session.onForegroundChanged(false)
        assertNotNull(first.ended.poll(5, TimeUnit.SECONDS))
        assertEquals(DesktopStreamState.IDLE, session.state.value)
        assertNotNull(session.frame.value)

        val second = expectConnection()
        session.onForegroundChanged(true)
        second.socket()

        // A stopped desktop leaves nothing to show.
        session.setSource(null)
        assertNotNull(second.ended.poll(5, TimeUnit.SECONDS))
        assertNull(session.frame.value)
        assertEquals(DesktopStreamState.IDLE, session.state.value)
        watching.close()
        assertEquals(2, server.requestCount)
    }

    @Test
    fun reconnectsAfterTheDaemonDropsTheStreamAndAfterAnUnreadableImage() {
        val first = expectConnection()
        session.setSource(config)
        val watching = session.watch()
        val firstSocket = first.socket()
        firstSocket.send(tile(Color.RED, rect = listOf(0, 0, 64, 48)))
        waitUntil("the picture arrived") { session.state.value == DesktopStreamState.LIVE }

        // The daemon restarts, for example.
        val second = expectConnection()
        firstSocket.close(1001, "going away")
        val secondSocket = second.socket()
        assertNotNull("the last picture stays while reconnecting", session.frame.value)

        // A tile whose image does not decode means the stream is out of step. The session
        // starts over instead of drawing garbage.
        val third = expectConnection()
        val broken = tile(Color.BLUE, rect = listOf(0, 0, 8, 8)).substring(0, 20)
        secondSocket.send(broken)
        val thirdSocket = third.socket()

        // So does a tile that reaches past its screen. Skipping it would wait forever for an
        // update that never ends.
        val fourth = expectConnection()
        thirdSocket.send(tile(Color.BLUE, rect = listOf(60, 0, 8, 8)))
        fourth.socket().send(tile(Color.BLUE, rect = listOf(0, 0, 64, 48)))
        waitUntil("the fresh picture arrived") {
            session.state.value == DesktopStreamState.LIVE &&
                Color.blue(checkNotNull(session.frame.value).bitmap.getPixel(5, 5)) > 200
        }
        watching.close()
    }
}
