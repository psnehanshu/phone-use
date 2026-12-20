package dev.phoneuse

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Minimal RFC 6455 WebSocket client: enough for the relay, no dependencies. */
class WebSocket private constructor(private val socket: Socket) : Closeable {
    sealed class Message {
        class Text(val text: String) : Message()
        class Binary(val data: ByteArray) : Message()
    }

    private val inp = DataInputStream(BufferedInputStream(socket.getInputStream()))
    private val out = BufferedOutputStream(socket.getOutputStream())
    private val random = SecureRandom()
    @Volatile var lastReceived = System.currentTimeMillis()
        private set
    @Volatile var isOpen = true
        private set

    /** Next text/binary message, or null when the connection closed cleanly. Throws on errors. */
    fun read(): Message? {
        val buf = ByteArrayOutputStream()
        var dataOp = -1
        while (true) {
            val b0 = inp.read()
            if (b0 < 0) { isOpen = false; return null }
            val b1 = inp.readUnsignedByte()
            val fin = b0 and 0x80 != 0
            val op = b0 and 0x0f
            var len = (b1 and 0x7f).toLong()
            if (len == 126L) len = inp.readUnsignedShort().toLong()
            else if (len == 127L) len = inp.readLong()
            if (len < 0 || len > MAX_MESSAGE) throw IOException("frame too large: $len")
            val mask = if (b1 and 0x80 != 0) ByteArray(4).also { inp.readFully(it) } else null
            val payload = ByteArray(len.toInt()).also { inp.readFully(it) }
            if (mask != null) for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            lastReceived = System.currentTimeMillis()
            when (op) {
                OP_CONT, OP_TEXT, OP_BINARY -> {
                    if (op != OP_CONT) dataOp = op
                    buf.write(payload)
                    if (buf.size() > MAX_MESSAGE) throw IOException("message too large")
                    if (fin) {
                        val data = buf.toByteArray()
                        return if (dataOp == OP_TEXT) Message.Text(String(data, Charsets.UTF_8)) else Message.Binary(data)
                    }
                }
                OP_CLOSE -> {
                    try { send(OP_CLOSE, payload.copyOf(minOf(2, payload.size))) } catch (_: IOException) {}
                    close()
                    return null
                }
                OP_PING -> send(OP_PONG, payload)
                OP_PONG -> {}
                else -> throw IOException("bad opcode $op")
            }
        }
    }

    fun sendText(s: String) = send(OP_TEXT, s.toByteArray(Charsets.UTF_8))
    fun sendBinary(b: ByteArray) = send(OP_BINARY, b)

    private fun send(op: Int, payload: ByteArray) = synchronized(out) {
        if (!isOpen && op != OP_CLOSE) throw IOException("websocket closed")
        out.write(0x80 or op)
        val n = payload.size
        when {
            n < 126 -> out.write(0x80 or n)
            n <= 0xffff -> { out.write(0x80 or 126); out.write(n ushr 8); out.write(n and 0xff) }
            else -> { out.write(0x80 or 127); for (i in 7 downTo 0) out.write(((n.toLong() ushr (8 * i)) and 0xff).toInt()) }
        }
        val mask = ByteArray(4).also { random.nextBytes(it) }
        out.write(mask)
        val masked = ByteArray(n) { (payload[it].toInt() xor mask[it and 3].toInt()).toByte() }
        out.write(masked)
        out.flush()
    }

    override fun close() {
        isOpen = false
        try { socket.close() } catch (_: IOException) {}
    }

    companion object {
        private const val OP_CONT = 0; private const val OP_TEXT = 1; private const val OP_BINARY = 2
        private const val OP_CLOSE = 8; private const val OP_PING = 9; private const val OP_PONG = 10
        private const val MAX_MESSAGE = 16L * 1024 * 1024
        private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        /** Connect to ws:// or wss:// (TLS with hostname verification). */
        fun connect(url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 15_000): WebSocket {
            val u = URI(url)
            val secure = u.scheme == "wss"
            require(secure || u.scheme == "ws") { "url must be ws:// or wss://" }
            val host = u.host ?: throw IOException("bad url $url")
            val port = if (u.port > 0) u.port else if (secure) 443 else 80
            val raw = Socket()
            raw.connect(InetSocketAddress(host, port), timeoutMs)
            raw.soTimeout = timeoutMs
            val sock: Socket = if (secure) {
                val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, port, true) as SSLSocket
                ssl.sslParameters = ssl.sslParameters.apply { serverNames = listOf(SNIHostName(host)) }
                ssl.startHandshake()
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.session)) {
                    ssl.close(); throw SSLException("certificate does not match $host")
                }
                ssl
            } else raw

            val key = Base64.getEncoder().encodeToString(ByteArray(16).also { SecureRandom().nextBytes(it) })
            val path = (u.rawPath?.ifEmpty { "/" } ?: "/") + (u.rawQuery?.let { "?$it" } ?: "")
            val hostHeader = if (u.port > 0) "$host:$port" else host
            val req = StringBuilder()
                .append("GET $path HTTP/1.1\r\nHost: $hostHeader\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n")
                .append("Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\nUser-Agent: phone-use\r\n")
            headers.forEach { (k, v) -> req.append("$k: $v\r\n") }
            req.append("\r\n")
            val o = sock.getOutputStream()
            o.write(req.toString().toByteArray(Charsets.ISO_8859_1)); o.flush()

            // Read the handshake response byte by byte so no frame data gets buffered away.
            val i = sock.getInputStream()
            val status = readLine(i)
            val respHeaders = HashMap<String, String>()
            while (true) {
                val line = readLine(i)
                if (line.isEmpty()) break
                val c = line.indexOf(':')
                if (c > 0) respHeaders[line.substring(0, c).trim().lowercase()] = line.substring(c + 1).trim()
            }
            if (status.split(" ").getOrNull(1) != "101") { sock.close(); throw IOException("relay refused: $status") }
            val expect = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-1").digest((key + GUID).toByteArray(Charsets.ISO_8859_1)))
            if (respHeaders["sec-websocket-accept"] != expect) { sock.close(); throw IOException("bad websocket handshake") }
            sock.soTimeout = 0
            return WebSocket(sock)
        }

        private fun readLine(i: java.io.InputStream): String {
            val b = ByteArrayOutputStream()
            while (true) {
                val c = i.read()
                if (c < 0) throw IOException("connection closed during handshake")
                if (c == '\n'.code) break
                if (b.size() > 8192) throw IOException("handshake line too long")
                b.write(c)
            }
            return b.toString("ISO-8859-1").trimEnd('\r')
        }
    }
}
