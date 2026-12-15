package si.ogrodje.scrapers

import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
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
