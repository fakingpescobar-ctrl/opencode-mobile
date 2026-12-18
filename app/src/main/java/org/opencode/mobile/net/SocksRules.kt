package org.opencode.mobile.net

/**
 * Чистый разбор SOCKS5-адресов для [DesyncProxy]: без Android и без сокетов,
 * поэтому проверяется обычным JVM-тестом. Отдельный object, чтобы не раздувать
 * [DesyncRules] (у detekt есть порог функций на object).
 */
object SocksRules {
    private const val BYTE_MASK = 0xFF
    private const val SHIFT_8 = 8
    private const val ATYP_IPV4 = 0x01
    private const val ATYP_DOMAIN = 0x03
    private const val ATYP_IPV6 = 0x04
    private const val IPV4_LEN = 4
    private const val IPV6_LEN = 16
    private const val IPV6_GROUPS = 8
    private const val PORT_LEN = 2

    /** Разобранный SOCKS5-адрес: хост, порт и сколько байт занял (atyp+addr+port). */
    data class SocksEndpoint(
        val host: String,
        val port: Int,
        val length: Int,
    )

    /**
     * SOCKS5-адрес начиная с ATYP: IPv4, домен (len+bytes) или IPv6, затем порт.
     * Возвращает null на неизвестный ATYP и на обрезанный буфер — вызывающий
     * (UDP-релей) просто выбрасывает такой пакет, а не падает.
     */
    fun parseSocksEndpoint(
        bytes: ByteArray,
        offset: Int,
        limit: Int = bytes.size,
    ): SocksEndpoint? {
        val end = minOf(limit, bytes.size)
        if (offset < 0 || offset >= end) return null
        val atyp = bytes[offset].toInt() and BYTE_MASK
        val addrStart = offset + 1
        val hostLen =
            when (atyp) {
                ATYP_IPV4 -> IPV4_LEN
                ATYP_IPV6 -> IPV6_LEN
                ATYP_DOMAIN -> if (addrStart < end) bytes[addrStart].toInt() and BYTE_MASK else 0
                else -> 0
            }
        val hostStart = if (atyp == ATYP_DOMAIN) addrStart + 1 else addrStart
        val portStart = hostStart + hostLen
        return if (hostLen > 0 && portStart + PORT_LEN <= end) {
            val host =
                when (atyp) {
                    ATYP_DOMAIN -> String(bytes, hostStart, hostLen, Charsets.US_ASCII)
                    ATYP_IPV6 -> ipv6Text(bytes, hostStart)
                    else -> ipv4Text(bytes, hostStart)
                }
            val port =
                ((bytes[portStart].toInt() and BYTE_MASK) shl SHIFT_8) or
                    (bytes[portStart + 1].toInt() and BYTE_MASK)
            SocksEndpoint(host, port, portStart + PORT_LEN - offset)
        } else {
            null
        }
    }

    private fun ipv4Text(
        bytes: ByteArray,
        start: Int,
    ): String = (0 until IPV4_LEN).joinToString(".") { (bytes[start + it].toInt() and BYTE_MASK).toString() }

    private fun ipv6Text(
        bytes: ByteArray,
        start: Int,
    ): String =
        (0 until IPV6_GROUPS).joinToString(":") { group ->
            val hi = bytes[start + group * 2].toInt() and BYTE_MASK
            val lo = bytes[start + group * 2 + 1].toInt() and BYTE_MASK
            Integer.toHexString((hi shl SHIFT_8) or lo)
        }
}
