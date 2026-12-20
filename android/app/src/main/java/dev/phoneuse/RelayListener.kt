package dev.phoneuse

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * A [Listener] whose connections arrive through a relay (Cloudflare Worker) over one
 * outbound WebSocket — the phone needs no open port and no tunnel daemon.
 *
 * Wire format, one binary WebSocket message per frame:
 *   [type: u8][stream id: u32 big-endian][payload]
 *   OPEN=1 (relay -> phone, new connection), DATA=2 (both ways), CLOSE=3 (both ways)
 * Text "ping" / "pong" keep the connection alive.
 */
class RelayListener(
    relayUrl: String,
    private val secret: String,
) : Listener {
    private val wsUrl = relayUrl.trimEnd('/').replaceFirst(Regex("^http"), "ws") + "/connect"
    private val pending = LinkedBlockingQueue<Any>()
    private val streams = ConcurrentHashMap<Int, VConn>()
    @Volatile private var ws: WebSocket? = null
    @Volatile private var closed = false
    @Volatile var status: String = "starting"
        private set

    private val runner = thread(name = "phone-use-relay", isDaemon = true) { run() }

    override fun accept(): Conn {
        if (closed) throw IOException("listener closed")
        val c = pending.take()
        if (c is VConn) return c
        throw IOException("listener closed")
    }

    override fun close() {
        closed = true
        status = "off"
        ws?.close()
        pending.put(CLOSED)
        runner.interrupt()
    }

    private fun run() {
        var backoff = 1000L
        while (!closed) {
            var sock: WebSocket? = null
            try {
                status = "connecting…"
                sock = WebSocket.connect(wsUrl, mapOf("X-Relay-Secret" to secret))
                ws = sock
                status = "connected"
                backoff = 1000L
                val s = sock
                thread(name = "phone-use-relay-ping", isDaemon = true) {
                    while (s.isOpen) {
                        try { Thread.sleep(PING_MS) } catch (_: InterruptedException) { break }
                        if (System.currentTimeMillis() - s.lastReceived > DEAD_MS) { s.close(); break }
                        try { s.sendText("ping") } catch (_: IOException) { s.close(); break }
                    }
                }
                while (true) {
                    val m = s.read() ?: break
                    if (m is WebSocket.Message.Binary) handle(m.data)
                }
                if (!closed) status = "disconnected, retrying…"
            } catch (e: Exception) {
                if (!closed) status = "error: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                sock?.close()
                ws = null
                streams.values.toList().forEach { it.remoteClosed() }
                streams.clear()
            }
            if (closed) break
            try { Thread.sleep(backoff) } catch (_: InterruptedException) {}
            backoff = minOf(backoff * 2, 30_000L)
        }
    }

    private fun handle(f: ByteArray) {
        if (f.size < 5) return
        val type = f[0].toInt()
        val id = ByteBuffer.wrap(f, 1, 4).int
        when (type) {
            OPEN -> VConn(id).also { streams[id] = it; pending.put(it) }
            DATA -> streams[id]?.feed(f.copyOfRange(5, f.size)) ?: send(CLOSE, id)
            CLOSE -> streams.remove(id)?.remoteClosed()
        }
    }

    private fun send(type: Int, id: Int, payload: ByteArray = ByteArray(0), off: Int = 0, len: Int = payload.size) {
        val s = ws ?: throw IOException("relay disconnected")
        val f = ByteBuffer.allocate(5 + len).put(type.toByte()).putInt(id).put(payload, off, len).array()
        s.sendBinary(f)
    }

    /** One virtual connection multiplexed over the WebSocket. */
    private inner class VConn(val id: Int) : Conn {
        private val chunks = LinkedBlockingQueue<ByteArray>() // empty array = EOF
        @Volatile private var closedLocal = false
        @Volatile private var closedRemote = false
        @Volatile private var timeoutMs = 0

        fun feed(b: ByteArray) { if (b.isNotEmpty()) chunks.put(b) }
        fun remoteClosed() { closedRemote = true; chunks.put(EOF) }

        override fun setReadTimeout(ms: Int) { timeoutMs = ms }

        override val input: InputStream = object : InputStream() {
            private var cur = EOF
            private var pos = 0
            private var eof = false

            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xff
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                while (pos >= cur.size) {
                    if (eof) return -1
                    val next = if (timeoutMs > 0) chunks.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                        ?: throw SocketTimeoutException("read timed out") else chunks.take()
                    if (next.isEmpty()) { eof = true; return -1 }
                    cur = next; pos = 0
                }
                val n = minOf(len, cur.size - pos)
                System.arraycopy(cur, pos, b, off, n)
                pos += n
                return n
            }
        }

        override val output: OutputStream = object : OutputStream() {
            private val buf = ByteArrayOutputStream()
            override fun write(b: Int) { buf.write(b); if (buf.size() >= CHUNK) flush() }
            override fun write(b: ByteArray, off: Int, len: Int) {
                var o = off; var l = len
                while (l > 0) {
                    val n = minOf(l, CHUNK - buf.size())
                    buf.write(b, o, n); o += n; l -= n
                    if (buf.size() >= CHUNK) flush()
                }
            }
            override fun flush() {
                if (closedRemote || closedLocal) throw IOException("stream closed")
                if (buf.size() == 0) return
                val data = buf.toByteArray(); buf.reset()
                send(DATA, id, data)
            }
        }

        override fun close() {
            if (closedLocal) return
            try { output.flush() } catch (_: IOException) {}
            closedLocal = true
            streams.remove(id)
            if (!closedRemote) try { send(CLOSE, id) } catch (_: IOException) {}
        }
    }

    companion object {
        private const val OPEN = 1
        private const val DATA = 2
        private const val CLOSE = 3
        private const val CHUNK = 64 * 1024
        private const val PING_MS = 25_000L
        private const val DEAD_MS = 70_000L
        private val EOF = ByteArray(0)
        private val CLOSED = Any()
    }
}
