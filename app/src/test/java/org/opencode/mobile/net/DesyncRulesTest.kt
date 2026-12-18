package org.opencode.mobile.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val SHIFT_8 = 8
private const val SHIFT_16 = 16
private const val RANDOM_LEN = 32
private const val CIPHER_SUITES_LEN = 2
private const val SNI_LIST_OVERHEAD = 3
private const val TLS_RECORD_TYPE = 0x16
private const val TLS_VERSION = 0x03
private const val TLS_LEGACY_VERSION = 0x01
private const val CIPHER_AES128 = 0x13
private const val HTTP_PORT = 80
private const val HTTPS_PORT = 443
private const val ALT_PORT = 8080
private const val ALT_TLS_PORT = 8443
private const val TOO_BIG_PORT = 70000
private const val NEGATIVE_PORT = -5
private const val CONFIGURED_SPLIT = 10
private const val FALLBACK_LEN = 20

class DesyncRulesTest {
    @Test
    fun `findSniOffset находит имя SNI и не падает на обрезках`() {
        val host = "example.com"
        val hello = buildHello(host)

        assertEquals(hello.size - host.length, DesyncRules.findSniOffset(hello, hello.size))
        for (n in 0..hello.size) {
            DesyncRules.findSniOffset(hello, n)
        }
        assertEquals(-1, DesyncRules.findSniOffset(ByteArray(hello.size), hello.size))
        assertEquals(-1, DesyncRules.findSniOffset(ByteArray(0), 0))
    }

    @Test
    fun `chooseTlsSplit уважает configured и зажимает в границы`() {
        val hello = buildHello("example.com")

        assertEquals(CONFIGURED_SPLIT, DesyncRules.chooseTlsSplit(hello, hello.size, CONFIGURED_SPLIT))
        assertEquals(hello.size - 1, DesyncRules.chooseTlsSplit(hello, hello.size, Int.MAX_VALUE))
    }

    @Test
    fun `chooseTlsSplit авто режет внутри SNI, иначе пополам`() {
        val host = "example.com"
        val hello = buildHello(host)
        val garbage = ByteArray(FALLBACK_LEN)

        assertEquals(hello.size - host.length + 1, DesyncRules.chooseTlsSplit(hello, hello.size, 0))
        assertEquals(FALLBACK_LEN / 2, DesyncRules.chooseTlsSplit(garbage, garbage.size, 0))
        assertEquals(0, DesyncRules.chooseTlsSplit(garbage, 0, 0))
        assertEquals(0, DesyncRules.chooseTlsSplit(garbage, 1, 0))
    }

    @Test
    fun `parsePorts понимает csv, мусор и пустоту`() {
        assertEquals(setOf(HTTP_PORT, HTTPS_PORT), DesyncRules.parsePorts("80,443"))
        assertEquals(setOf(HTTP_PORT, HTTPS_PORT), DesyncRules.parsePorts(""))
        assertEquals(setOf(ALT_PORT), DesyncRules.parsePorts("abc, $ALT_PORT, $TOO_BIG_PORT, $NEGATIVE_PORT"))
    }

    @Test
    fun `hostAllowed фильтрует домены и поддомены`() {
        assertFalse(DesyncRules.hostAllowed("", ""))
        assertTrue(DesyncRules.hostAllowed("anything.example", ""))
        assertTrue(DesyncRules.hostAllowed("sub.example.com", "example.com"))
        assertTrue(DesyncRules.hostAllowed("example.com", "*.example.com"))
        assertTrue(DesyncRules.hostAllowed("example.com", ".example.com"))
        assertFalse(DesyncRules.hostAllowed("other.com", "example.com"))
    }

    @Test
    fun `parseHostPort разбирает host port и IPv6`() {
        assertEquals("example.com" to ALT_PORT, DesyncRules.parseHostPort("example.com:$ALT_PORT", HTTPS_PORT))
        assertEquals("example.com" to HTTPS_PORT, DesyncRules.parseHostPort("example.com", HTTPS_PORT))
        assertEquals("[::1]" to ALT_TLS_PORT, DesyncRules.parseHostPort("[::1]:$ALT_TLS_PORT", HTTPS_PORT))
        assertEquals("2001:db8::1" to HTTPS_PORT, DesyncRules.parseHostPort("2001:db8::1", HTTPS_PORT))
        assertEquals("host" to HTTP_PORT, DesyncRules.parseHostPort("host:bad", HTTP_PORT))
    }

    @Test
    fun `parseHttpAbsoluteUri переписывает absolute-form`() {
        val target = DesyncRules.parseHttpAbsoluteUri("GET http://example.com:$ALT_PORT/foo?x=1 HTTP/1.1")

        assertEquals("GET", target?.method)
        assertEquals("example.com", target?.urlHost)
        assertEquals(ALT_PORT, target?.urlPort)
        assertEquals("/foo?x=1", target?.originPath)
        assertEquals("/", DesyncRules.parseHttpAbsoluteUri("GET http://example.com HTTP/1.1")?.originPath)
        assertNull(DesyncRules.parseHttpAbsoluteUri("CONNECT example.com:443 HTTP/1.1"))
        assertNull(DesyncRules.parseHttpAbsoluteUri("GET https://example.com/ HTTP/1.1"))
    }

    @Test
    fun `httpSplitOffset режет внутри Host и имеет fallback`() {
        val text = "GET / HTTP/1.1\r\nHost: example.com\r\n\r\n"
        val request = text.toByteArray(Charsets.ISO_8859_1)
        val expected = text.indexOf("example.com") + 1

        assertEquals(expected, DesyncRules.httpSplitOffset(request, request.size, "example.com"))

        val noHost = "GET / HTTP/1.1\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        assertEquals(noHost.size / 2, DesyncRules.httpSplitOffset(noHost, noHost.size, "example.com"))
        assertEquals(0, DesyncRules.httpSplitOffset(ByteArray(0), 0, "example.com"))
    }

    private fun u16(value: Int): ByteArray = byteArrayOf((value ushr SHIFT_8).toByte(), value.toByte())

    private fun buildHello(host: String): ByteArray {
        val hostBytes = host.toByteArray()
        val sniData = u16(hostBytes.size + SNI_LIST_OVERHEAD) + byteArrayOf(0) + u16(hostBytes.size) + hostBytes
        val extensions = byteArrayOf(0, 0) + u16(sniData.size) + sniData
        val body =
            byteArrayOf(TLS_VERSION.toByte(), TLS_VERSION.toByte()) + ByteArray(RANDOM_LEN) +
                byteArrayOf(0) + u16(CIPHER_SUITES_LEN) + byteArrayOf(CIPHER_AES128.toByte(), TLS_LEGACY_VERSION.toByte()) +
                byteArrayOf(1, 0) + u16(extensions.size) + extensions
        val handshake =
            byteArrayOf(
                1,
                (body.size ushr SHIFT_16).toByte(),
                (body.size ushr SHIFT_8).toByte(),
                body.size.toByte(),
            ) + body
        return byteArrayOf(TLS_RECORD_TYPE.toByte(), TLS_VERSION.toByte(), TLS_LEGACY_VERSION.toByte()) +
            u16(handshake.size) + handshake
    }
}
