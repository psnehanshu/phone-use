package dev.phoneuse

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * End-to-end: HttpServer on a RelayListener, through the real Worker.
 * Run the Worker first:  cd relay && npx wrangler dev --port 8787
 * then:  RELAY_TEST_URL=http://127.0.0.1:8787 ./gradlew testDebugUnitTest
 */
class RelayTest {
    private val relay = System.getenv("RELAY_TEST_URL")
    private val secret = (1..64).map { "0123456789abcdef".random() }.joinToString("")
    private val id = MessageDigest.getInstance("SHA-256").digest(secret.toByteArray()).take(16).joinToString("") { "%02x".format(it) }
    private val streamEnded = AtomicBoolean(false)
    private lateinit var listener: RelayListener
    private lateinit var server: HttpServer

    @Before fun setUp() {
        assumeTrue("set RELAY_TEST_URL to run", relay != null)
        listener = RelayListener(relay!!, secret)
        server = HttpServer(listener) { r ->
            when (r.path) {
                "/echo" -> Response.text(200, "${r.method} ${r.query["x"]} ${String(r.body)} auth=${r.headers["authorization"]}")
                "/big" -> Response(200, "application/octet-stream", ByteArray(1_000_000) { (it % 251).toByte() })
                "/empty" -> Response(202)
                "/stream" -> Response(200, "text/plain") { out ->
                    try {
                        var i = 0
                        while (true) { out.write("chunk ${i++}\n".toByteArray()); out.flush(); Thread.sleep(100) }
                    } finally { streamEnded.set(true) }
                }
                else -> Response.text(404, "nope")
            }
        }
        server.start()
        val deadline = System.currentTimeMillis() + 15_000
        while (listener.status != "connected" && System.currentTimeMillis() < deadline) Thread.sleep(100)
        assertEquals("connected", listener.status)
    }

    @After fun tearDown() { if (relay != null) server.stop() }

    private fun req(path: String, method: String = "GET", body: String? = null, base: String = "$relay/p/$id"): Pair<Int, ByteArray> {
        val c = URL(base + path).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.setRequestProperty("Authorization", "Bearer t0k")
        if (body != null) { c.doOutput = true; c.outputStream.use { it.write(body.toByteArray()) } }
        val code = c.responseCode
        val bytes = (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes() } ?: ByteArray(0)
        return code to bytes
    }

    @Test fun echoPost() {
        val (code, body) = req("/echo?x=42", "POST", "hello relay")
        assertEquals(200, code)
        assertEquals("POST 42 hello relay auth=Bearer t0k", String(body))
    }

    @Test fun largeBody() {
        val (code, body) = req("/big")
        assertEquals(200, code)
        assertEquals(1_000_000, body.size)
        assertTrue(body.withIndex().all { (i, b) -> b == (i % 251).toByte() })
    }

    @Test fun emptyResponse() = assertEquals(202, req("/empty", "POST", "{}").first)

    @Test fun concurrent() {
        val pool = Executors.newFixedThreadPool(16)
        val results = (0 until 40).map { n -> pool.submit<String> { String(req("/echo?x=$n", "POST", "b$n").second) } }
        results.forEachIndexed { n, f -> assertEquals("POST $n b$n auth=Bearer t0k", f.get(30, TimeUnit.SECONDS)) }
        pool.shutdown()
    }

    @Test fun streamingAndClientDisconnect() {
        val c = URL("$relay/p/$id/stream").openConnection() as HttpURLConnection
        val r = c.inputStream.bufferedReader()
        assertEquals("chunk 0", r.readLine()); assertEquals("chunk 1", r.readLine()); assertEquals("chunk 2", r.readLine())
        c.disconnect()
        val deadline = System.currentTimeMillis() + 10_000
        while (!streamEnded.get() && System.currentTimeMillis() < deadline) Thread.sleep(100)
        assertTrue("phone-side stream should stop when the client leaves", streamEnded.get())
    }

    @Test fun unknownChannelIsOffline() {
        assertEquals(502, req("/echo", base = "$relay/p/${"0".repeat(32)}").first)
    }
}
