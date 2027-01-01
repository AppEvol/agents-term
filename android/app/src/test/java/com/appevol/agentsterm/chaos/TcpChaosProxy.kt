package com.appevol.agentsterm.chaos

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class DirectionFault(
    val blackhole: Boolean = false,
    val bytesPerSec: Long? = null,
    val resetAfterBytes: Long? = null,
    val resetClientOnly: Boolean = false,
    val oneShotReset: Boolean = false,
    /**
     * When non-null, [resetAfterBytes] only applies to connections whose latest HTTP request line
     * starts with this prefix (e.g. `"POST /api/tabs/tab_1/messages "`), preventing background
     * WebSocket traffic or unrelated HTTP calls from consuming a [oneShotReset].
     */
    val matchRequestPrefix: String? = null,
    val maxChunkBytes: Int? = null,
    val minJitterMs: Long = 0L,
    val maxJitterMs: Long = 0L,
)

data class ChaosProfile(
    val clientToServer: DirectionFault = DirectionFault(),
    val serverToClient: DirectionFault = DirectionFault(),
    val seed: Long = 0x5EED_CAFE_1234_5678L,
)

data class ProxyStats(
    val accepted: Long,
    val active: Long,
    val upstreamEof: Long,
    val clientEof: Long,
    val resetsInjected: Long,
    val bytesClientToServer: Long,
    val bytesServerToClient: Long,
)

/**
 * In-process TCP fault-injection proxy for testing real OkHttp HTTP and WebSocket resilience under
 * silent half-open blackholes, throttling, mid-stream TCP resets, fragmentation, and jitter.
 */
class TcpChaosProxy(
    private val upstreamHost: String,
    private val upstreamPort: Int,
) : Closeable {
    private enum class Direction {
        CLIENT_TO_SERVER,
        SERVER_TO_CLIENT,
    }

    private class ActiveConnection(
        val id: Long,
        val client: Socket,
        val upstream: Socket,
        val aborted: AtomicBoolean = AtomicBoolean(false),
        val currentRequestLine: AtomicReference<String?> = AtomicReference(null),
        val upgradedToWebSocket: AtomicBoolean = AtomicBoolean(false),
    )

    private class PumpChannel(
        val dir: Direction,
        val input: InputStream,
        val output: OutputStream,
        val conn: ActiveConnection,
        val startNs: Long = System.nanoTime(),
    )

    private val serverSocket = ServerSocket(0, 64, InetAddress.getLoopbackAddress())
    private val controlLock = ReentrantLock()
    private val controlCondition = controlLock.newCondition()
    private val closed = AtomicBoolean(false)
    private val nextConnId = AtomicLong(0L)
    private val activeConnections = ConcurrentHashMap<Long, ActiveConnection>()
    private val rngState = AtomicLong(0x5EED_CAFE_1234_5678L)

    @Volatile private var profile = ChaosProfile()

    private val accepted = AtomicLong(0L)
    private val active = AtomicLong(0L)
    private val upstreamEof = AtomicLong(0L)
    private val clientEof = AtomicLong(0L)
    private val resetsInjected = AtomicLong(0L)
    private val bytesC2S = AtomicLong(0L)
    private val bytesS2C = AtomicLong(0L)

    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "tcp-chaos-proxy").apply { isDaemon = true }
    }

    val port: Int
        get() = serverSocket.localPort

    val host: String
        get() = "127.0.0.1"

    init {
        executor.execute { acceptLoop() }
    }

    fun setProfile(next: ChaosProfile) {
        controlLock.withLock {
            rngState.set(if (next.seed == 0L) 1L else next.seed)
            profile = next
            controlCondition.signalAll()
        }
    }

    fun clearFaults() {
        setProfile(ChaosProfile())
    }

    fun setBlackhole(enabled: Boolean) {
        controlLock.withLock {
            profile =
                profile.copy(
                    clientToServer = profile.clientToServer.copy(blackhole = enabled),
                    serverToClient = profile.serverToClient.copy(blackhole = enabled),
                )
            controlCondition.signalAll()
        }
    }

    fun resetAllActive() {
        val snapshot = activeConnections.values.toList()
        for (conn in snapshot) {
            if (conn.aborted.compareAndSet(false, true)) {
                resetsInjected.incrementAndGet()
            }
            forceReset(conn.client)
            forceReset(conn.upstream)
        }
        controlLock.withLock { controlCondition.signalAll() }
    }

    fun stats(): ProxyStats =
        ProxyStats(
            accepted = accepted.get(),
            active = active.get(),
            upstreamEof = upstreamEof.get(),
            clientEof = clientEof.get(),
            resetsInjected = resetsInjected.get(),
            bytesClientToServer = bytesC2S.get(),
            bytesServerToClient = bytesS2C.get(),
        )

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { serverSocket.close() }
        controlLock.withLock { controlCondition.signalAll() }
        for (conn in activeConnections.values) {
            conn.aborted.set(true)
            runCatching { conn.client.close() }
            runCatching { conn.upstream.close() }
        }
        activeConnections.clear()
        executor.shutdownNow()
        runCatching { executor.awaitTermination(2, TimeUnit.SECONDS) }
    }

    private fun acceptLoop() {
        while (!closed.get()) {
            val client =
                try {
                    serverSocket.accept()
                } catch (_: IOException) {
                    break
                }
            if (closed.get()) {
                runCatching { client.close() }
                break
            }
            executor.execute { handleConnection(client) }
        }
    }

    private fun handleConnection(client: Socket) {
        val upstream =
            try {
                Socket(upstreamHost, upstreamPort).apply { tcpNoDelay = true }
            } catch (_: IOException) {
                runCatching { client.close() }
                return
            }
        runCatching { client.tcpNoDelay = true }

        val conn =
            ActiveConnection(
                id = nextConnId.incrementAndGet(),
                client = client,
                upstream = upstream,
            )
        activeConnections[conn.id] = conn
        accepted.incrementAndGet()
        active.incrementAndGet()

        val s2cFuture = executor.submit {
            pump(
                PumpChannel(
                    dir = Direction.SERVER_TO_CLIENT,
                    input = upstream.getInputStream(),
                    output = client.getOutputStream(),
                    conn = conn,
                ),
            )
        }
        try {
            pump(
                PumpChannel(
                    dir = Direction.CLIENT_TO_SERVER,
                    input = client.getInputStream(),
                    output = upstream.getOutputStream(),
                    conn = conn,
                ),
            )
            s2cFuture.get()
        } catch (_: Exception) {
            // Connection terminated via fault or close.
        } finally {
            activeConnections.remove(conn.id)
            active.decrementAndGet()
            runCatching { client.close() }
            runCatching { upstream.close() }
        }
    }

    private fun faultFor(dir: Direction): DirectionFault =
        when (dir) {
            Direction.CLIENT_TO_SERVER -> profile.clientToServer
            Direction.SERVER_TO_CLIENT -> profile.serverToClient
        }

    private fun matchesRequestFilter(fault: DirectionFault, conn: ActiveConnection): Boolean {
        val prefix = fault.matchRequestPrefix ?: return true
        val requestLine = conn.currentRequestLine.get() ?: return false
        return requestLine.startsWith(prefix)
    }

    private fun recordRequestLineIfPresent(conn: ActiveConnection, buf: ByteArray, length: Int) {
        if (conn.upgradedToWebSocket.get() || length < MIN_HTTP_REQUEST_LINE_BYTES) return
        val scanLimit = minOf(length, MAX_REQUEST_LINE_SCAN_BYTES)
        var lineEnd = -1
        for (i in 0 until scanLimit) {
            val b = buf[i].toInt()
            if (b == '\r'.code || b == '\n'.code) {
                lineEnd = i
                break
            }
        }
        if (lineEnd <= 0) return
        val line = String(buf, 0, lineEnd, Charsets.ISO_8859_1)
        if (
            HTTP_METHODS.any { line.startsWith(it) } &&
                (line.endsWith(" HTTP/1.1") || line.endsWith(" HTTP/1.0"))
        ) {
            conn.currentRequestLine.set(line)
            if (line.startsWith("GET /ws ")) {
                conn.upgradedToWebSocket.set(true)
            }
        }
    }

    private fun tryConsumeOneShotReset(dir: Direction, expected: DirectionFault): Boolean {
        controlLock.withLock {
            val current = faultFor(dir)
            if (
                current.oneShotReset &&
                    current.resetAfterBytes != null &&
                    current.matchRequestPrefix == expected.matchRequestPrefix
            ) {
                val cleared =
                    current.copy(
                        resetAfterBytes = null,
                        oneShotReset = false,
                        matchRequestPrefix = null,
                    )
                profile =
                    when (dir) {
                        Direction.CLIENT_TO_SERVER -> profile.copy(clientToServer = cleared)
                        Direction.SERVER_TO_CLIENT -> profile.copy(serverToClient = cleared)
                    }
                controlCondition.signalAll()
                return true
            }
            return false
        }
    }

    private fun pump(channel: PumpChannel) {
        val buf = ByteArray(8_192)
        var forwarded = 0L

        while (!closed.get() && !channel.conn.aborted.get()) {
            val n = readOrNull(channel.input, buf) ?: break
            if (n < 0) {
                handleEof(channel.dir, channel.conn)
                break
            }
            if (channel.dir == Direction.CLIENT_TO_SERVER) {
                // Record before forwarding so serverToClient sees the request line before any
                // response bytes can arrive on this connection.
                recordRequestLineIfPresent(channel.conn, buf, n)
            }
            if (faultFor(channel.dir).blackhole) continue
            forwarded = forwardBuffer(channel, buf, n, forwarded) ?: return
        }
    }

    private fun readOrNull(input: InputStream, buf: ByteArray): Int? =
        try {
            input.read(buf)
        } catch (_: IOException) {
            null
        }

    private fun handleEof(dir: Direction, conn: ActiveConnection) {
        when (dir) {
            Direction.CLIENT_TO_SERVER -> clientEof.incrementAndGet()
            Direction.SERVER_TO_CLIENT -> upstreamEof.incrementAndGet()
        }
        if (faultFor(dir).blackhole) {
            waitWhileBlackholed(dir, conn)
        } else {
            shutdownOutput(dir, conn)
        }
    }

    private fun forwardBuffer(
        channel: PumpChannel,
        buf: ByteArray,
        length: Int,
        initialForwarded: Long,
    ): Long? {
        var forwarded = initialForwarded
        var offset = 0
        while (offset < length && !closed.get() && !channel.conn.aborted.get()) {
            val fault = faultFor(channel.dir)
            if (fault.blackhole) break

            val limit = fault.resetAfterBytes
            if (limit != null && matchesRequestFilter(fault, channel.conn)) {
                if (fault.oneShotReset && !tryConsumeOneShotReset(channel.dir, fault)) {
                    continue
                }
                flushUpToLimitAndReset(
                    channel,
                    fault,
                    buf,
                    offset,
                    length - offset,
                    forwarded,
                    limit,
                )
                return null
            }

            val defaultChunk = if (fault.bytesPerSec != null) 512 else 8_192
            val step =
                (fault.maxChunkBytes ?: defaultChunk).coerceAtLeast(1).coerceAtMost(length - offset)
            if (!writePaced(channel, fault, buf, offset, step, forwarded)) {
                return null
            }
            forwarded += step
            offset += step
        }
        return forwarded
    }

    private fun flushUpToLimitAndReset(
        channel: PumpChannel,
        fault: DirectionFault,
        buf: ByteArray,
        offset: Int,
        available: Int,
        forwarded: Long,
        limit: Long,
    ) {
        val remaining = (limit - forwarded).toInt().coerceIn(0, available)
        if (remaining > 0 && !writePaced(channel, fault, buf, offset, remaining, forwarded)) {
            return
        }
        triggerReset(fault, channel.conn)
    }

    private fun waitWhileBlackholed(dir: Direction, conn: ActiveConnection) {
        controlLock.withLock {
            while (!closed.get() && !conn.aborted.get() && faultFor(dir).blackhole) {
                try {
                    controlCondition.await(25L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
        if (!closed.get() && !conn.aborted.get()) {
            shutdownOutput(dir, conn)
        }
    }

    private fun shutdownOutput(dir: Direction, conn: ActiveConnection) {
        val target = if (dir == Direction.CLIENT_TO_SERVER) conn.upstream else conn.client
        runCatching { target.shutdownOutput() }
    }

    private fun triggerReset(fault: DirectionFault, conn: ActiveConnection) {
        if (conn.aborted.compareAndSet(false, true)) {
            resetsInjected.incrementAndGet()
        }
        forceReset(conn.client)
        if (!fault.resetClientOnly) {
            forceReset(conn.upstream)
        } else {
            // Close upstream gracefully after it already produced its response so server commits
            // cleanly.
            runCatching { conn.upstream.close() }
        }
        controlLock.withLock { controlCondition.signalAll() }
    }

    private fun writePaced(
        channel: PumpChannel,
        fault: DirectionFault,
        buf: ByteArray,
        offset: Int,
        len: Int,
        forwardedSoFar: Long,
    ): Boolean {
        val jitterMs = nextJitterMs(fault.minJitterMs, fault.maxJitterMs)
        if (jitterMs > 0L && !sleepInterruptibly(jitterMs, channel.conn)) return false

        val bps = fault.bytesPerSec
        if (bps != null && bps > 0L) {
            val projected = forwardedSoFar + len
            val expectedMs = (projected * 1_000L) / bps
            val elapsedMs = (System.nanoTime() - channel.startNs) / 1_000_000L
            if (expectedMs > elapsedMs) {
                if (!sleepInterruptibly(expectedMs - elapsedMs, channel.conn)) return false
            }
        }
        if (closed.get() || channel.conn.aborted.get()) return false
        return try {
            channel.output.write(buf, offset, len)
            channel.output.flush()
            when (channel.dir) {
                Direction.CLIENT_TO_SERVER -> bytesC2S.addAndGet(len.toLong())
                Direction.SERVER_TO_CLIENT -> bytesS2C.addAndGet(len.toLong())
            }
            true
        } catch (_: IOException) {
            false
        }
    }

    private fun sleepInterruptibly(delayMs: Long, conn: ActiveConnection): Boolean {
        val deadlineNs = System.nanoTime() + delayMs * 1_000_000L
        controlLock.withLock {
            while (!closed.get() && !conn.aborted.get()) {
                val remNs = deadlineNs - System.nanoTime()
                if (remNs <= 0L) return true
                try {
                    controlCondition.await(remNs, TimeUnit.NANOSECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
        return false
    }

    private fun nextJitterMs(minMs: Long, maxMs: Long): Long {
        if (maxMs <= minMs) return minMs.coerceAtLeast(0L)
        while (true) {
            val cur = rngState.get()
            var x = if (cur == 0L) 0x9E37_79B9_7F4A_7C15UL.toLong() else cur
            x = x xor (x shl 13)
            x = x xor (x ushr 7)
            x = x xor (x shl 17)
            if (rngState.compareAndSet(cur, x)) {
                val span = (maxMs - minMs + 1L).coerceAtLeast(1L)
                val unsigned = x.toULong() % span.toULong()
                return minMs + unsigned.toLong()
            }
        }
    }

    private fun forceReset(socket: Socket) {
        runCatching {
            socket.setSoLinger(true, 0)
            socket.close()
        }
    }

    private companion object {
        const val MIN_HTTP_REQUEST_LINE_BYTES = 14
        const val MAX_REQUEST_LINE_SCAN_BYTES = 512
        val HTTP_METHODS = listOf("GET ", "POST ", "PUT ", "PATCH ", "DELETE ", "HEAD ")
    }
}
