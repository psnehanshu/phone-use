package dev.phoneuse

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Collections
import java.util.concurrent.Executors
import kotlin.concurrent.thread

class Request(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    val headers: Map<String, String>, // lower-case keys
    val body: ByteArray,
)

class Response(
    val status: Int,
    val contentType: String? = null,
    val body: ByteArray = ByteArray(0),
    val headers: Map<String, String> = emptyMap(),
    /** If set, headers are sent without Content-Length and this writes the body. */
    val stream: ((OutputStream) -> Unit)? = null,
) {
    companion object {
        fun text(status: Int, s: String) = Response(status, "text/plain; charset=utf-8", s.toByteArray())
        fun json(status: Int, s: String) = Response(status, "application/json", s.toByteArray())
    }
}

/** Tiny dependency-free HTTP/1.1 server (one request per connection). */
class HttpServer(private val port: Int, private val handler: (Request) -> Response) {
    private var socket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    private val clients = Collections.synchronizedSet(HashSet<Socket>())
    @Volatile var running = false
        private set

    fun start() {
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(port))
        socket = s
        running = true
        thread(name = "phone-use-http", isDaemon = true) {
            while (running) {
                val c = try { s.accept() } catch (e: IOException) { break }
                clients.add(c)
                pool.execute {
                    try { serve(c) } catch (_: Throwable) {
                    } finally {
                        clients.remove(c)
                        try { c.close() } catch (_: IOException) {}
                    }
                }
            }
            running = false
        }
    }

    fun stop() {
        running = false
        try { socket?.close() } catch (_: IOException) {}
        synchronized(clients) { clients.forEach { try { it.close() } catch (_: IOException) {} } }
        pool.shutdownNow()
    }

    private fun serve(c: Socket) {
        c.soTimeout = 30_000
        val input = BufferedInputStream(c.getInputStream())
        val requestLine = readLine(input) ?: return
        val parts = requestLine.split(" ")
        if (parts.size < 2) return
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: return
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
        }
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        if (len < 0 || len > 16 * 1024 * 1024) return write(c.getOutputStream(), Response.text(413, "too large"))
        val body = ByteArray(len)
        DataInputStream(input).readFully(body)

        val target = parts[1]
        val q = target.indexOf('?')
        val path = if (q >= 0) target.substring(0, q) else target
        val query = HashMap<String, String>()
        if (q >= 0) {
            for (kv in target.substring(q + 1).split('&')) {
                if (kv.isEmpty()) continue
                val e = kv.indexOf('=')
                val k = if (e >= 0) kv.substring(0, e) else kv
                val v = if (e >= 0) kv.substring(e + 1) else ""
                query[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8")
            }
        }
        val req = Request(parts[0].uppercase(), path, query, headers, body)
        val resp = try { handler(req) } catch (e: Throwable) { Response.text(500, e.toString()) }
        c.soTimeout = 0
        write(c.getOutputStream(), resp)
    }

    private fun write(out: OutputStream, r: Response) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ${r.status} ${reason(r.status)}\r\n")
        r.contentType?.let { sb.append("Content-Type: $it\r\n") }
        if (r.stream == null) sb.append("Content-Length: ${r.body.size}\r\n")
        sb.append("Cache-Control: no-store\r\n")
        sb.append("Connection: close\r\n")
        r.headers.forEach { (k, v) -> sb.append("$k: $v\r\n") }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (r.stream != null) r.stream.invoke(out) else out.write(r.body)
        out.flush()
    }

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (buf.size() == 0) null else buf.toString("ISO-8859-1")
            if (b == '\n'.code) break
            if (buf.size() > 16 * 1024) return null
            buf.write(b)
        }
        return buf.toString("ISO-8859-1").trimEnd('\r')
    }

    private fun reason(s: Int) = when (s) {
        200 -> "OK"; 202 -> "Accepted"; 400 -> "Bad Request"; 401 -> "Unauthorized"
        404 -> "Not Found"; 405 -> "Method Not Allowed"; 413 -> "Payload Too Large"
        500 -> "Internal Server Error"; else -> "Status"
    }
}
