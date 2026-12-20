package com.appevol.agentsterm.desktop

import android.graphics.Bitmap
import android.graphics.Color
import com.appevol.agentsterm.data.ConnectionConfig
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Request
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
    private lateinit var okHttpClient: OkHttpClient
    private lateinit var session: DesktopStreamSession
    private val serverSides = CopyOnWriteArrayList<ServerSide>()

    /** One connection the session made, as the daemon's end sees it. */
    private class ServerSide : WebSocketListener() {
        val opened = LinkedBlockingQueue<WebSocket>()
        val received = LinkedBlockingQueue<ByteString>()
        val ended = LinkedBlockingQueue<String>()
        val hasOpened = AtomicBoolean(false)
        val closed = CountDownLatch(1)
        @Volatile private var activeSocket: WebSocket? = null

        override fun onOpen(webSocket: WebSocket, response: Response) {
            activeSocket = webSocket
            hasOpened.set(true)
            opened.put(webSocket)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            received.put(bytes)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            ended.put("closed")
            webSocket.close(code, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            closed.countDown()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            ended.put("failed")
            closed.countDown()
        }

        fun awaitClosed() {
            if (!hasOpened.get()) return
            if (!closed.await(2, TimeUnit.SECONDS)) {
                activeSocket?.cancel()
                closed.await(1, TimeUnit.SECONDS)
            }
        }

        fun socket(): WebSocket = checkNotNull(opened.poll(5, TimeUnit.SECONDS)) { "no connection" }
    }

    @Before
    fun setUp() {
        serverSides.clear()
        server = MockWebServer()
        server.start()
        okHttpClient = OkHttpClient()
        session =
            DesktopStreamSession(
                socketClient = OkHttpDesktopSocketClient.fromBaseClient(okHttpClient),
                ioDispatcher = Dispatchers.IO,
                presentDispatcher = Dispatchers.Unconfined,
                reconnectBaseDelayMs = 20L,
                reconnectMaxDelayMs = 100L,
            )
    }

    @After
    fun tearDown() {
        session.close()
        serverSides.forEach(ServerSide::awaitClosed)
        okHttpClient.dispatcher.executorService.shutdown()
        okHttpClient.connectionPool.evictAll()
        server.shutdown()
    }

    private val config
        get() = ConnectionConfig(host = server.hostName, port = server.port, token = "secret-token")

    private fun expectConnection(): ServerSide =
        ServerSide().also {
            serverSides.add(it)
            server.enqueue(MockResponse().withWebSocketUpgrade(it))
        }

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

    private class FakeDesktopWebSocket(
        private val config: ConnectionConfig,
        val listener: WebSocketListener,
    ) : WebSocket {
        val cancelCount = AtomicInteger(0)
        @Volatile var isClosedOrCanceled = false

        override fun request(): Request = Request.Builder().url(config.desktopStreamWsUrl()).build()

        override fun queueSize(): Long = 0L

        override fun send(text: String): Boolean = !isClosedOrCanceled

        override fun send(bytes: ByteString): Boolean = !isClosedOrCanceled

        override fun close(code: Int, reason: String?): Boolean {
            if (isClosedOrCanceled) return false
            isClosedOrCanceled = true
            listener.onClosed(this, code, reason.orEmpty())
            return true
        }

        override fun cancel() {
            cancelCount.incrementAndGet()
            if (isClosedOrCanceled) return
            isClosedOrCanceled = true
            listener.onFailure(this, IOException("canceled"), null)
        }

        fun sendTile(bytes: ByteString) {
            listener.onMessage(this, bytes)
        }

        fun dropFromServer() {
            if (isClosedOrCanceled) return
            isClosedOrCanceled = true
            listener.onClosed(this, 1011, "dropped")
        }
    }

    private class FakeDesktopSocketClient : DesktopSocketClient {
        val sockets = CopyOnWriteArrayList<FakeDesktopWebSocket>()

        override fun openDesktopStream(
            config: ConnectionConfig,
            listener: WebSocketListener,
        ): WebSocket = FakeDesktopWebSocket(config, listener).also { sockets.add(it) }
    }

    @Test
    fun pingIntervalAlignedTo25SecondsAndZeroReadTimeout() {
        assertEquals(25L, OkHttpDesktopSocketClient.PING_INTERVAL_SECONDS)
        val wrapper = OkHttpDesktopSocketClient.fromBaseClient(OkHttpClient())
        val clientField = OkHttpDesktopSocketClient::class.java.getDeclaredField("client")
        clientField.isAccessible = true
        val client = clientField.get(wrapper) as OkHttpClient
        assertEquals(25_000, client.pingIntervalMillis)
        assertEquals(0, client.readTimeoutMillis)
    }

    @Test
    fun jitteredBackoffAndWatchdogBackoffBoundsAndCaps() {
        assertEquals(225L, computeDesktopReconnectDelayMs(0, 300L, 15_000L) { 0.0 })
        assertEquals(300L, computeDesktopReconnectDelayMs(0, 300L, 15_000L) { 0.5 })
        assertEquals(375L, computeDesktopReconnectDelayMs(0, 300L, 15_000L) { 1.0 })
        assertEquals(1_200L, computeDesktopReconnectDelayMs(2, 300L, 15_000L) { 0.5 })
        assertEquals(11_250L, computeDesktopReconnectDelayMs(10, 300L, 15_000L) { 0.0 })
        assertEquals(15_000L, computeDesktopReconnectDelayMs(10, 300L, 15_000L) { 1.0 })
        assertEquals(
            15_000L,
            computeDesktopReconnectDelayMs(20, Long.MAX_VALUE / 2, 15_000L) { 1.0 },
        )
        assertEquals(0L, computeDesktopReconnectDelayMs(0, 0L, 15_000L) { 0.5 })

        assertEquals(10_000L, computeDesktopWatchdogTimeoutMs(10_000L, 0))
        assertEquals(20_000L, computeDesktopWatchdogTimeoutMs(10_000L, 1))
        assertEquals(30_000L, computeDesktopWatchdogTimeoutMs(10_000L, 2))
        assertEquals(30_000L, computeDesktopWatchdogTimeoutMs(10_000L, 5))
        assertEquals(0L, computeDesktopWatchdogTimeoutMs(0L, 2))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun networkRoamingPreservesLiveSocketAcceleratesConnectingAndExemptsLoopback() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fakeClient = FakeDesktopSocketClient()
        val remoteConfig = ConnectionConfig(host = "vm.example.com", port = 7501, token = "tok")
        val wsSession =
            DesktopStreamSession(
                socketClient = fakeClient,
                ioDispatcher = dispatcher,
                presentDispatcher = dispatcher,
                reconnectBaseDelayMs = 300L,
                reconnectMaxDelayMs = 15_000L,
                connectWatchdogTimeoutMs = 10_000L,
                randomUnit = { 0.5 },
                clockMs = { testScheduler.currentTime },
            )
        val watch = wsSession.watch()
        try {
            wsSession.setSource(remoteConfig)
            runCurrent()
            val ws1 = fakeClient.sockets[0]

            // While CONNECTING (no frame yet), networkChanged replaces stalled handshake.
            wsSession.onNetworkChanged(isOnline = true, networkChanged = true)
            runCurrent()
            assertEquals(1, ws1.cancelCount.get())
            assertEquals(2, fakeClient.sockets.size)

            // Once LIVE, networkChanged causes ZERO socket.cancel() calls.
            val ws2 = fakeClient.sockets[1]
            ws2.sendTile(tile(Color.RED, rect = listOf(0, 0, 64, 48)))
            runCurrent()
            assertEquals(DesktopStreamState.LIVE, wsSession.state.value)
            wsSession.onNetworkChanged(isOnline = true, networkChanged = true)
            wsSession.onNetworkChanged(isOnline = false, networkChanged = false)
            wsSession.onNetworkChanged(isOnline = true, networkChanged = true)
            runCurrent()
            assertEquals(0, ws2.cancelCount.get())
            assertEquals(2, fakeClient.sockets.size)

            // Non-loopback offline pauses retries when socket drops.
            wsSession.onNetworkChanged(isOnline = false, networkChanged = false)
            ws2.dropFromServer()
            testScheduler.advanceTimeBy(30_000L)
            runCurrent()
            assertEquals(2, fakeClient.sockets.size)
            assertEquals(DesktopStreamState.RECONNECTING, wsSession.state.value)

            // Online wakes immediately; subsequent drop + networkChanged cancels backoff.
            wsSession.onNetworkChanged(isOnline = true, networkChanged = false)
            runCurrent()
            assertEquals(3, fakeClient.sockets.size)
            fakeClient.sockets[2].dropFromServer()
            runCurrent()
            wsSession.onNetworkChanged(isOnline = true, networkChanged = true)
            runCurrent()
            assertEquals(4, fakeClient.sockets.size)
        } finally {
            watch.close()
            wsSession.close()
        }

        // Loopback hosts are exempt from offline pause.
        for (host in listOf("127.0.0.1", "127.0.1.1", "::1", "[::1]", "localhost")) {
            val lbClient = FakeDesktopSocketClient()
            val lbSession =
                DesktopStreamSession(
                    socketClient = lbClient,
                    ioDispatcher = dispatcher,
                    presentDispatcher = dispatcher,
                    reconnectBaseDelayMs = 300L,
                    randomUnit = { 0.5 },
                    clockMs = { testScheduler.currentTime },
                )
            val lbWatch = lbSession.watch()
            try {
                lbSession.setSource(ConnectionConfig(host = host, port = 7501, token = "tok"))
                runCurrent()
                lbSession.onNetworkChanged(isOnline = false, networkChanged = false)
                lbClient.sockets[0].dropFromServer()
                testScheduler.advanceTimeBy(300L)
                runCurrent()
                assertEquals("Expected loopback $host to keep retrying", 2, lbClient.sockets.size)
            } finally {
                lbWatch.close()
                lbSession.close()
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun connectWatchdogResetsOnTilesBacksOff10s20s30sAndResetsAfterPresent() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fakeClient = FakeDesktopSocketClient()
        val remoteConfig = ConnectionConfig(host = "vm.example.com", port = 7501, token = "tok")
        val wsSession =
            DesktopStreamSession(
                socketClient = fakeClient,
                ioDispatcher = dispatcher,
                presentDispatcher = dispatcher,
                reconnectBaseDelayMs = 300L,
                reconnectMaxDelayMs = 15_000L,
                connectWatchdogTimeoutMs = 10_000L,
                randomUnit = { 0.5 },
                clockMs = { testScheduler.currentTime },
            )
        val watch = wsSession.watch()
        try {
            wsSession.setSource(remoteConfig)
            runCurrent()
            val ws0 = fakeClient.sockets[0]

            // Multi-tile update arriving at 6s, 12s, 18s, final at 24s never trips watchdog.
            testScheduler.advanceTimeBy(6_000L)
            runCurrent()
            ws0.sendTile(tile(Color.RED, rect = listOf(0, 0, 16, 48), last = false))
            testScheduler.advanceTimeBy(6_000L)
            runCurrent()
            ws0.sendTile(tile(Color.GREEN, rect = listOf(16, 0, 16, 48), last = false))
            testScheduler.advanceTimeBy(6_000L)
            runCurrent()
            ws0.sendTile(tile(Color.BLUE, rect = listOf(32, 0, 16, 48), last = false))
            testScheduler.advanceTimeBy(6_000L)
            runCurrent()
            assertEquals(0, ws0.cancelCount.get())
            ws0.sendTile(tile(Color.YELLOW, rect = listOf(48, 0, 16, 48), last = true))
            runCurrent()
            assertEquals(DesktopStreamState.LIVE, wsSession.state.value)
            testScheduler.advanceTimeBy(60_000L)
            runCurrent()
            assertEquals(0, ws0.cancelCount.get())

            // Consecutive blackhole timeouts back off 10s -> 20s -> 30s -> 30s cap.
            ws0.dropFromServer()
            runCurrent()
            testScheduler.advanceTimeBy(300L)
            runCurrent()
            val ws1 = fakeClient.sockets[1]
            testScheduler.advanceTimeBy(9_999L)
            runCurrent()
            assertEquals(0, ws1.cancelCount.get())
            testScheduler.advanceTimeBy(1L)
            runCurrent()
            assertEquals("1st timeout at 10s", 1, ws1.cancelCount.get())

            testScheduler.advanceTimeBy(600L)
            runCurrent()
            val ws2 = fakeClient.sockets[2]
            testScheduler.advanceTimeBy(19_999L)
            runCurrent()
            assertEquals(0, ws2.cancelCount.get())
            testScheduler.advanceTimeBy(1L)
            runCurrent()
            assertEquals("2nd timeout at 20s", 1, ws2.cancelCount.get())

            testScheduler.advanceTimeBy(1_200L)
            runCurrent()
            val ws3 = fakeClient.sockets[3]
            testScheduler.advanceTimeBy(29_999L)
            runCurrent()
            assertEquals(0, ws3.cancelCount.get())
            testScheduler.advanceTimeBy(1L)
            runCurrent()
            assertEquals("3rd timeout capped at 30s", 1, ws3.cancelCount.get())

            testScheduler.advanceTimeBy(2_400L)
            runCurrent()
            val ws4 = fakeClient.sockets[4]
            testScheduler.advanceTimeBy(29_999L)
            runCurrent()
            assertEquals(0, ws4.cancelCount.get())
            testScheduler.advanceTimeBy(1L)
            runCurrent()
            assertEquals("4th timeout stays capped at 30s", 1, ws4.cancelCount.get())

            // Complete frame renders -> resets backoff back to 10s.
            testScheduler.advanceTimeBy(4_800L)
            runCurrent()
            val ws5 = fakeClient.sockets[5]
            ws5.sendTile(tile(Color.CYAN, rect = listOf(0, 0, 64, 48), last = true))
            runCurrent()
            assertEquals(DesktopStreamState.LIVE, wsSession.state.value)
            ws5.dropFromServer()
            runCurrent()
            testScheduler.advanceTimeBy(300L)
            runCurrent()
            val ws6 = fakeClient.sockets[6]
            testScheduler.advanceTimeBy(9_999L)
            runCurrent()
            assertEquals(0, ws6.cancelCount.get())
            testScheduler.advanceTimeBy(1L)
            runCurrent()
            assertEquals("Reset back to 10s after render", 1, ws6.cancelCount.get())
        } finally {
            watch.close()
            wsSession.close()
        }
    }

    @Test
    fun pipelinedUpdatesPresentInStrictFifoOrderAndDiscardCleanlyOnClose() {
        val queued = LinkedBlockingQueue<Runnable>()
        val manualPresentDispatcher =
            object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    queued.put(block)
                }
            }
        val localClient = OkHttpClient()
        val pipelinedSession =
            DesktopStreamSession(
                socketClient = OkHttpDesktopSocketClient.fromBaseClient(localClient),
                ioDispatcher = Dispatchers.IO,
                presentDispatcher = manualPresentDispatcher,
                reconnectBaseDelayMs = 20L,
                reconnectMaxDelayMs = 100L,
            )
        val observed = CopyOnWriteArrayList<Pair<Long, Int>>()
        val collectorScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        collectorScope.launch(start = CoroutineStart.UNDISPATCHED) {
            pipelinedSession.frame.collect { frame ->
                if (frame != null) {
                    observed.add(frame.revision to frame.bitmap.getPixel(10, 10))
                }
            }
        }
        val daemon = expectConnection()
        val watch = pipelinedSession.watch()
        try {
            pipelinedSession.setSource(config)
            val ws = daemon.socket()
            // Send two back-to-back updates before the presenter runs.
            ws.send(tile(Color.RED, rect = listOf(0, 0, 64, 48)))
            ws.send(tile(Color.GREEN, rect = listOf(0, 0, 64, 48)))
            waitUntil("presenter drain task queued") { queued.isNotEmpty() }
            Thread.sleep(60L)
            assertEquals("Only one serialized drain task should be scheduled", 1, queued.size)
            assertNull(daemon.received.poll(100, TimeUnit.MILLISECONDS))

            // Drain once -> presents RED (rev 1) then GREEN (rev 2), ACKing both in order.
            queued.poll()!!.run()
            assertEquals(2, observed.size)
            assertEquals(1L, observed[0].first)
            assertTrue(Color.red(observed[0].second) > 200 && Color.green(observed[0].second) < 40)
            assertEquals(2L, observed[1].first)
            assertTrue(Color.green(observed[1].second) > 200 && Color.red(observed[1].second) < 40)
            assertEquals(DESKTOP_STREAM_ACK, daemon.received.poll(5, TimeUnit.SECONDS))
            assertEquals(DESKTOP_STREAM_ACK, daemon.received.poll(5, TimeUnit.SECONDS))
            assertNull(daemon.received.poll(100, TimeUnit.MILLISECONDS))

            // Queue two more updates while presenter is paused, then close before draining.
            ws.send(tile(Color.YELLOW, rect = listOf(0, 0, 64, 48)))
            ws.send(tile(Color.CYAN, rect = listOf(0, 0, 64, 48)))
            waitUntil("second drain task queued") { queued.isNotEmpty() }
            Thread.sleep(60L)
            pipelinedSession.close()

            // Running the queued drain after close must publish no stale frame and send no ACK.
            queued.poll()?.run()
            assertEquals(2L, pipelinedSession.frame.value?.revision)
            assertNull(daemon.received.poll(100, TimeUnit.MILLISECONDS))
        } finally {
            collectorScope.cancel()
            watch.close()
            pipelinedSession.close()
            daemon.awaitClosed()
            localClient.dispatcher.executorService.shutdown()
            localClient.connectionPool.evictAll()
        }
    }
}
