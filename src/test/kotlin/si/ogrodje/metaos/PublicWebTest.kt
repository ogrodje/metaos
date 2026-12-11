package si.ogrodje.metaos

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PublicWebTest {
    private val web = PublicWeb(allowLocal = true, bodySeconds = 1)

    // Answers each request with its headers and the beginning of a body, then holds the connection open
    private fun server(release: CountDownLatch, body: String, declared: Int, stalls: Boolean) = ServerSocket(0).also { server ->
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    socket.use {
                        val input = it.getInputStream().bufferedReader()
                        while (input.readLine().orEmpty().isNotEmpty()) Unit
                        it.getOutputStream().apply {
                            write("HTTP/1.1 200 OK\r\nContent-Length: $declared\r\nContent-Type: image/png\r\n\r\n$body".toByteArray())
                            flush()
                        }
                        if (stalls) release.await()
                    }
                }
            }
        }
    }

    @Test
    fun `fetches from the web over its https port only, from no private address and with no login in the address`() {
        val public = PublicWeb(allowLocal = false, bodySeconds = 1)
        listOf(
            "http://example.com/", "https://example.com:8443/", "https://example.com:80/", "https://user:secret@example.com/",
            "https://127.0.0.1/", "https://[::1]/", "https://169.254.169.254/latest", "https://[64:ff9b::a9fe:a9fe]/", "file:///etc/passwd",
        ).forEach { url ->
            val e = assertThrows<PreviewUnavailable>(url) { public.get(url, "*/*", 1_000) }
            assertFalse(e.message!!.contains("secret"), e.message)
        }
    }

    @Test
    fun `a host that sends its headers and stalls its body is let go`() {
        val release = CountDownLatch(1)
        val stalling = server(release, "0123456789", 1000, stalls = true)
        val fine = server(release, "ok", 2, stalls = false)
        try {
            val started = System.nanoTime()
            val e = assertThrows<IOException> { web.get("http://127.0.0.1:${stalling.localPort}/", "image/*", 1_000_000) }
            assertTrue(e.message!!.contains("too slowly"), e.message)
            assertTrue((System.nanoTime() - started) / 1_000_000_000 < 10)
            assertEquals("ok", String(web.get("http://127.0.0.1:${fine.localPort}/", "*/*", 1_000_000).body))
        } finally {
            release.countDown()
            stalling.close()
            fine.close()
        }
    }
}
