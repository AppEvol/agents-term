package com.appevol.agentsterm.sync

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.nio.channels.SocketChannel
import java.util.concurrent.atomic.AtomicLong
import javax.net.SocketFactory
import okhttp3.MediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import okio.GzipSink
import okio.buffer

internal const val HTTP_POOL_MAX_IDLE_CONNECTIONS = 5
internal const val HTTP_POOL_KEEP_ALIVE_SECONDS = 45L
internal const val DEFAULT_WS_PING_INTERVAL_MS = 25_000L
internal const val STALE_SOCKET_MAX_ATTEMPTS = 2
internal const val HTTP_BAD_REQUEST = 400
internal const val HTTP_UNSUPPORTED_MEDIA_TYPE = 415
private const val DEFAULT_PROGRESS_NOTIFY_INTERVAL_MS = 150L
private const val NANOS_PER_MS = 1_000_000L

/**
 * Compresses [rawBytes] eagerly with gzip so OkHttp sets an exact `Content-Length` header and
 * retries or fallbacks can inspect or reuse the encoded bytes safely.
 */
internal fun gzipRequestBody(rawBytes: ByteArray, contentType: MediaType): RequestBody {
    val buffer = Buffer()
    GzipSink(buffer).buffer().use { sink -> sink.write(rawBytes) }
    return buffer.readByteArray().toRequestBody(contentType)
}

/**
 * Executes an HTTP call with a single stale-socket retry on [IOException] (setting `Connection:
 * close` on attempt 2 so pooled sockets are bypassed).
 *
 * Never retries [HttpStatusException] or coroutine cancellation; callers must decode JSON bodies
 * outside this call so Moshi `JsonEncodingException` (which extends [IOException]) is not retried.
 */
internal suspend fun <T> executeWithStaleSocketRetry(
    allowRetry: Boolean,
    attemptBlock: suspend (forceCloseConnection: Boolean) -> T,
): T {
    var lastError: IOException? = null
    val maxAttempts = if (allowRetry) STALE_SOCKET_MAX_ATTEMPTS else 1
    for (attempt in 1..maxAttempts) {
        val forceClose = attempt > 1
        try {
            return attemptBlock(forceClose)
        } catch (err: HttpStatusException) {
            throw err
        } catch (err: IOException) {
            lastError = err
        }
    }
    throw lastError ?: IOException("Request failed")
}

/**
 * Plaintext WebSocket [SocketFactory] that fires a throttled [onReadProgress] callback whenever
 * bytes arrive on the socket's [InputStream]. This lets the `tab_sync` watchdog recognize active
 * transfer progress even while a single monolithic WebSocket frame arrives slowly (e.g. `2 KB/s`).
 */
internal class ProgressTrackingSocketFactory(
    private val delegate: SocketFactory = SocketFactory.getDefault(),
    private val minNotifyIntervalMs: Long = DEFAULT_PROGRESS_NOTIFY_INTERVAL_MS,
    private val onReadProgress: () -> Unit,
) : SocketFactory() {
    override fun createSocket(): Socket = wrap(delegate.createSocket())

    override fun createSocket(host: String, port: Int): Socket =
        wrap(delegate.createSocket(host, port))

    override fun createSocket(
        host: String,
        port: Int,
        localHost: InetAddress,
        localPort: Int,
    ): Socket = wrap(delegate.createSocket(host, port, localHost, localPort))

    override fun createSocket(host: InetAddress, port: Int): Socket =
        wrap(delegate.createSocket(host, port))

    override fun createSocket(
        address: InetAddress,
        port: Int,
        localAddress: InetAddress,
        localPort: Int,
    ): Socket = wrap(delegate.createSocket(address, port, localAddress, localPort))

    private fun wrap(socket: Socket): Socket =
        ProgressTrackingSocket(socket, minNotifyIntervalMs, onReadProgress)
}

// Thin delegating java.net.Socket wrapper for plaintext WS read-progress tracking.
@Suppress("TooManyFunctions")
private class ProgressTrackingSocket(
    private val delegate: Socket,
    minNotifyIntervalMs: Long,
    private val onReadProgress: () -> Unit,
) : Socket() {
    private val minIntervalNs = minNotifyIntervalMs.coerceAtLeast(0L) * NANOS_PER_MS
    private val lastNotifyNs = AtomicLong(Long.MIN_VALUE)

    private fun maybeNotify() {
        val now = System.nanoTime()
        val prev = lastNotifyNs.get()
        if (
            (prev == Long.MIN_VALUE || now - prev >= minIntervalNs) &&
                lastNotifyNs.compareAndSet(prev, now)
        ) {
            onReadProgress()
        }
    }

    override fun getInputStream(): InputStream =
        object : FilterInputStream(delegate.getInputStream()) {
            override fun read(): Int {
                val value = super.read()
                if (value >= 0) maybeNotify()
                return value
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val count = super.read(b, off, len)
                if (count > 0) maybeNotify()
                return count
            }
        }

    override fun getOutputStream(): OutputStream = delegate.getOutputStream()

    override fun connect(endpoint: SocketAddress) = delegate.connect(endpoint)

    override fun connect(endpoint: SocketAddress, timeout: Int) =
        delegate.connect(endpoint, timeout)

    override fun bind(bindpoint: SocketAddress?) = delegate.bind(bindpoint)

    override fun getInetAddress(): InetAddress? = delegate.inetAddress

    override fun getLocalAddress(): InetAddress? = delegate.localAddress

    override fun getPort(): Int = delegate.port

    override fun getLocalPort(): Int = delegate.localPort

    override fun getRemoteSocketAddress(): SocketAddress? = delegate.remoteSocketAddress

    override fun getLocalSocketAddress(): SocketAddress? = delegate.localSocketAddress

    override fun getChannel(): SocketChannel? = delegate.channel

    override fun setTcpNoDelay(on: Boolean) {
        delegate.tcpNoDelay = on
    }

    override fun getTcpNoDelay(): Boolean = delegate.tcpNoDelay

    override fun setSoLinger(on: Boolean, linger: Int) = delegate.setSoLinger(on, linger)

    override fun getSoLinger(): Int = delegate.soLinger

    override fun sendUrgentData(data: Int) = delegate.sendUrgentData(data)

    override fun setOOBInline(on: Boolean) {
        delegate.oobInline = on
    }

    override fun getOOBInline(): Boolean = delegate.oobInline

    override fun setSoTimeout(timeout: Int) {
        delegate.soTimeout = timeout
    }

    override fun getSoTimeout(): Int = delegate.soTimeout

    override fun setSendBufferSize(size: Int) {
        delegate.sendBufferSize = size
    }

    override fun getSendBufferSize(): Int = delegate.sendBufferSize

    override fun setReceiveBufferSize(size: Int) {
        delegate.receiveBufferSize = size
    }

    override fun getReceiveBufferSize(): Int = delegate.receiveBufferSize

    override fun setKeepAlive(on: Boolean) {
        delegate.keepAlive = on
    }

    override fun getKeepAlive(): Boolean = delegate.keepAlive

    override fun setTrafficClass(tc: Int) {
        delegate.trafficClass = tc
    }

    override fun getTrafficClass(): Int = delegate.trafficClass

    override fun setReuseAddress(on: Boolean) {
        delegate.reuseAddress = on
    }

    override fun getReuseAddress(): Boolean = delegate.reuseAddress

    override fun close() = delegate.close()

    override fun shutdownInput() = delegate.shutdownInput()

    override fun shutdownOutput() = delegate.shutdownOutput()

    override fun isConnected(): Boolean = delegate.isConnected

    override fun isBound(): Boolean = delegate.isBound

    override fun isClosed(): Boolean = delegate.isClosed

    override fun isInputShutdown(): Boolean = delegate.isInputShutdown

    override fun isOutputShutdown(): Boolean = delegate.isOutputShutdown

    override fun setPerformancePreferences(connectionTime: Int, latency: Int, bandwidth: Int) =
        delegate.setPerformancePreferences(connectionTime, latency, bandwidth)

    override fun toString(): String = delegate.toString()
}
