package org.opencode.mobile.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

private const val ATYP_IPV4: Byte = 0x01
private const val ATYP_DOMAIN: Byte = 0x03
private const val ATYP_IPV6: Byte = 0x04
private const val UDP_HEADER = 3
private const val PORT_HTTP = 80
private const val PORT_DNS = 53
private const val PORT_HTTPS = 443
private const val PORT_ALT = 8080
private const val IPV6_LEN = 16
private const val IPV4_ENDPOINT_LEN = 7
private const val DOMAIN_OVERHEAD = 4

class SocksEndpointTest {
    @Test
    fun `parseSocksEndpoint разбирает IPv4 и порт`() {
        val bytes = byteArrayOf(ATYP_IPV4, 127, 0, 0, 1, 0x1F, 0x90.toByte())

        val endpoint = SocksRules.parseSocksEndpoint(bytes, 0)

        assertEquals("127.0.0.1", endpoint?.host)
        assertEquals(PORT_ALT, endpoint?.port)
        assertEquals(IPV4_ENDPOINT_LEN, endpoint?.length)
    }

    @Test
    fun `parseSocksEndpoint разбирает домен`() {
        val host = "example.com"
        val bytes =
            byteArrayOf(ATYP_DOMAIN, host.length.toByte()) +
                host.toByteArray(Charsets.US_ASCII) +
                byteArrayOf(0, PORT_HTTP.toByte())

        val endpoint = SocksRules.parseSocksEndpoint(bytes, 0)

        assertEquals(host, endpoint?.host)
        assertEquals(PORT_HTTP, endpoint?.port)
        assertEquals(bytes.size, endpoint?.length)
        assertEquals(host.length + DOMAIN_OVERHEAD, endpoint?.length)
    }

    @Test
    fun `parseSocksEndpoint разбирает IPv6`() {
        val address = ByteArray(IPV6_LEN)
        address[0] = 0x20.toByte()
        address[1] = 0x01.toByte()
        address[IPV6_LEN - 1] = 0x01.toByte()
        val bytes = byteArrayOf(ATYP_IPV6) + address + byteArrayOf(0x01, 0xBB.toByte())

        val endpoint = SocksRules.parseSocksEndpoint(bytes, 0)

        assertEquals("2001:0:0:0:0:0:0:1", endpoint?.host)
        assertEquals(PORT_HTTPS, endpoint?.port)
        assertEquals(1 + IPV6_LEN + 2, endpoint?.length)
    }

    @Test
    fun `parseSocksEndpoint читает адрес со смещением в UDP-заголовке`() {
        val bytes =
            byteArrayOf(0, 0, 0, ATYP_IPV4, 10, 0, 0, 1, 0, PORT_DNS.toByte()) +
                byteArrayOf(1, 2, 3)

        val endpoint = SocksRules.parseSocksEndpoint(bytes, UDP_HEADER)

        assertEquals("10.0.0.1", endpoint?.host)
        assertEquals(PORT_DNS, endpoint?.port)
        assertEquals(IPV4_ENDPOINT_LEN, endpoint?.length)
    }

    @Test
    fun `parseSocksEndpoint не падает на мусор и обрезки`() {
        assertNull(SocksRules.parseSocksEndpoint(ByteArray(0), 0))
        assertNull(SocksRules.parseSocksEndpoint(byteArrayOf(0x09, 1, 2), 0))
        assertNull(SocksRules.parseSocksEndpoint(byteArrayOf(ATYP_IPV4, 1, 2), 0))
        assertNull(SocksRules.parseSocksEndpoint(byteArrayOf(ATYP_DOMAIN), 0))
        assertNull(SocksRules.parseSocksEndpoint(byteArrayOf(ATYP_DOMAIN, 5, 1, 2), 0))
        assertNull(SocksRules.parseSocksEndpoint(byteArrayOf(ATYP_IPV6, 1, 2), 0))
        assertNull(SocksRules.parseSocksEndpoint(byteArrayOf(ATYP_IPV4, 1, 2, 3, 4), -1))
    }
}
