package dev.phoneuse

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/** A byte-stream connection, real or virtual (like Go's net.Conn). */
interface Conn : Closeable {
    val input: InputStream
    val output: OutputStream
    fun setReadTimeout(ms: Int) {}
}

/** Source of connections (like Go's net.Listener). accept() throws IOException once closed. */
interface Listener : Closeable {
    fun accept(): Conn
}

class TcpListener(port: Int) : Listener {
    private val ss = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(port)) }

    override fun accept(): Conn {
        val s: Socket = ss.accept()
        return object : Conn {
            override val input: InputStream = s.getInputStream()
            override val output: OutputStream = s.getOutputStream()
            override fun setReadTimeout(ms: Int) { s.soTimeout = ms }
            override fun close() = s.close()
        }
    }

    override fun close() = ss.close()
}
