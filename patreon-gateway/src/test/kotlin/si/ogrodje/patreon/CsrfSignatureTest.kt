package si.ogrodje.patreon

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CsrfSignatureTest {
    @Test
    fun `the meta tag's, as Patreon's pages have it since December 2026`() {
        val page = """<link rel="icon" href="/pwa-192.png"><meta name="csrf-token" content="abc-123_XYZ="><script nonce="">"""
        assertEquals("abc-123_XYZ=", csrfSignature(page))
    }

    @Test
    fun `the page's data, its quotes escaped in a script's string`() {
        val page = """<script>self.__next_f.push([1,"{\"session\":{\"csrf_signature\":\"abc-123_XYZ=\",\"hashed_session_id\":\"h\"}}"])</script>"""
        assertEquals("abc-123_XYZ=", csrfSignature(page))
    }

    @Test
    fun `the page's data as JSON, as it was before`() {
        val page = """<script id="__NEXT_DATA__">{"session": {"csrf_signature" : "abc-123_XYZ="}}</script>"""
        assertEquals("abc-123_XYZ=", csrfSignature(page))
    }

    @Test
    fun `none on a page without one`() {
        assertNull(csrfSignature("""<html><head><title>Just a moment...</title></head></html>"""))
    }
}
