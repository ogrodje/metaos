package si.ogrodje.scrapers

import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What the scrapers fetch (OG-97): public addresses only, whole bodies up to a cap, webcal as https. No network. */
class WebTest {

    // Literals only, so nothing is looked up
    private fun isPublic(address: String) = isPublicAddress(InetAddress.getByName(address))

    @Test
    fun `refuses the addresses of its own network`() {
        listOf(
            "127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.1.1", "169.254.169.254", "100.64.0.1", "0.0.0.0", "224.0.0.1",
            "::1", "fd00::1", "fe80::1", "64:ff9b::808:808", "2002:808:808::1", "192.0.0.1", "2001::1", "::a9fe:a9fe",
        ).forEach { assertFalse(isPublic(it), it) }
    }

    @Test
    fun `takes a public address`() {
        assertTrue(isPublic("93.184.216.34"))
        assertTrue(isPublic("2606:4700::6810:85e5"))
    }

    @Test
    fun `asks nothing from a private address, before it connects`() {
        listOf("http://127.0.0.1:1/", "http://169.254.169.254/latest/meta-data/", "http://[::1]/", "http://10.0.0.1/")
            .forEach { assertFailsWith<IllegalArgumentException>(it) { HttpWeb().get(URI(it)) } }
    }

    @Test
    fun `connects only to the address it checked, so DNS that answers otherwise the second time reaches nothing private`() {
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
            val reached = AtomicInteger()
            thread(isDaemon = true) {
                while (true) runCatching { server.accept() }.getOrNull()?.also { reached.incrementAndGet() }?.close() ?: break
            }
            // Public when it's checked, this machine every time after that
            val answers = ArrayDeque(listOf(InetAddress.getByName("2001:db8::1")))
            val web = HttpWeb(Duration.ofSeconds(2), lookup = { listOf(answers.removeFirstOrNull() ?: InetAddress.getLoopbackAddress()) })
            assertFails { web.get(URI("http://localhost:${server.localPort}/")) }
            assertEquals(0, reached.get())
        }
    }

    // A stand-in server on this machine, which answers each connection's head (and body) as [answer] says
    private fun serving(answer: (String) -> String, test: (port: Int, heads: List<String>) -> Unit) {
        val heads = java.util.Collections.synchronizedList(mutableListOf<String>())
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
            thread(isDaemon = true) {
                while (true) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    socket.use {
                        val input = it.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val head = generateSequence { input.readLine()?.ifEmpty { null } }.toList()
                        val length = head.firstOrNull { h -> h.startsWith("Content-Length:") }?.substringAfter(':')?.trim()?.toInt() ?: 0
                        val request = head.joinToString("\n") + "\n\n" + String(CharArray(length).also { c -> input.read(c) })
                        heads += request
                        it.getOutputStream().apply { write(answer(request).toByteArray(Charsets.UTF_8)); flush() }
                    }
                }
            }
            test(server.localPort, heads)
        }
    }

    @Test
    fun `follows a redirect to a chunked answer, as the host asked by its name`() = serving({ request ->
        if (request.startsWith("GET /a?x=1 ")) "HTTP/1.1 302 Found\r\nLocation: /b\r\nContent-Length: 0\r\n\r\n"
        else "HTTP/1.1 103 Early Hints\r\nLink: </s.css>\r\n\r\nHTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\n" +
            "Transfer-Encoding: chunked\r\n\r\n6\r\nhello \r\n6;x=y\r\nwörld\r\n0\r\n\r\n"
    }) { port, heads ->
        val web = HttpWeb(lookup = { listOf(InetAddress.getLoopbackAddress()) }, allowLocal = true)
        assertEquals("hello wörld", web.get(URI("http://ogrodje.test:$port/a?x=1"), mapOf("Accept" to "text/plain")))
        assertEquals(listOf("GET /a?x=1 HTTP/1.1", "GET /b HTTP/1.1"), heads.map { it.lines().first() })
        assertTrue("Host: ogrodje.test:$port" in heads[1].lines() && "Accept: text/plain" in heads[1].lines(), heads[1])
    }

    @Test
    fun `posts its body, which a 303 turns into a GET, and refuses an answer cut short`() = serving({ request ->
        when {
            request.startsWith("POST /api ") -> "HTTP/1.1 303 See Other\r\nLocation: /done\r\n\r\n"
            request.startsWith("GET /done ") -> "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"
            request.startsWith("GET /short ") -> "HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nshort"
            else -> "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"
        }
    }) { port, heads ->
        val web = HttpWeb(lookup = { listOf(InetAddress.getLoopbackAddress()) }, allowLocal = true)
        assertEquals("ok", web.post(URI("http://ogrodje.test:$port/api"), """{"q":"č"}""", "application/json"))
        assertTrue(heads[0].endsWith("""{"q":"č"}""".toByteArray().let { String(it, Charsets.ISO_8859_1) }), heads[0])
        assertTrue("Content-Type: application/json" in heads[0].lines(), heads[0])
        assertFailsWith<java.io.IOException> { web.get(URI("http://ogrodje.test:$port/short")) }
        assertFailsWith<WebException> { web.get(URI("http://ogrodje.test:$port/missing")) }
    }

    @Test
    fun `names the host over TLS (SNI), though it connects to the address looked up`() {
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
            // The client's hello, then nothing
            val hello = CompletableFuture.supplyAsync {
                server.accept().use { server.close(); it.soTimeout = 5_000; ByteArray(4096).let { b -> String(b, 0, it.getInputStream().read(b), Charsets.ISO_8859_1) } }
            }
            val web = HttpWeb(lookup = { listOf(InetAddress.getLoopbackAddress()) }, allowLocal = true)
            assertFails { web.get(URI("https://ogrodje.test:${server.localPort}/")) }
            assertTrue("ogrodje.test" in hello.get(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `refuses a private address as an IllegalArgumentException, from DNS or the URL, so it isn't tried again`() {
        val private = HttpWeb(lookup = { listOf(InetAddress.getByName("10.0.0.1")) })
        val dns = assertFailsWith<IllegalArgumentException> { private.get(URI("https://ogrodje.test/")) }
        assertTrue("ogrodje.test isn't a public address" in dns.message!!, dns.message)
        // An IP address skips the Dns: the socket refuses it
        val socket = assertFailsWith<IllegalArgumentException> { HttpWeb().get(URI("https://[fd00::1]:8443/")) }
        assertTrue("isn't a public address" in socket.message!!, socket.message)
        assertFailsWith<IllegalArgumentException> { HttpWeb().post(URI("http://169.254.169.254/"), "{}", "application/json") }
    }

    @Test
    fun `fetches webcal as https, and only http and https`() {
        assertEquals(URI("https://example.com/cal.ics?a=1"), fetchable(URI("webcal://example.com/cal.ics?a=1")))
        assertEquals(URI("http://example.com/"), fetchable(URI("http://example.com/")))
        assertFailsWith<IllegalArgumentException> { fetchable(URI("file:///etc/passwd")) }
        assertFailsWith<IllegalArgumentException> { fetchable(URI("ftp://example.com/")) }
    }

    @Test
    fun `refuses a body over the cap, it does not cut it short`() {
        val url = URI("https://example.com/")
        assertEquals("a".repeat(10), readCapped(ByteArrayInputStream("a".repeat(10).toByteArray()), 10, url))
        assertFailsWith<IllegalArgumentException> { readCapped(ByteArrayInputStream(ByteArray(11)), 10, url) }
    }
}
