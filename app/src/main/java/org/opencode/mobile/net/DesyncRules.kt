package org.opencode.mobile.net

/**
 * Чистые функции разбора для [DesyncProxy]: без Android, поэтому проверяются
 * обычным JVM-тестом. Здесь только арифметика над байтами и строками —
 * сокеты, потоки и таймауты живут в [DesyncProxy].
 */
object DesyncRules {
    private const val DEFAULT_HTTP_PORT = 80
    private const val DEFAULT_HTTPS_PORT = 443
    private const val PORT_MAX = 65535
    private const val BYTE_MASK = 0xFF
    private const val SHIFT_8 = 8
    private const val TLS_HANDSHAKE = 0x16
    private const val CLIENT_HELLO = 0x01
    private const val TLS_RECORD_HEADER = 5
    private const val TLS_RECORD_LEN_OFFSET = 3
    private const val HANDSHAKE_HEADER = 4
    private const val TLS_VERSION_LEN = 2
    private const val RANDOM_LEN = 32
    private const val HELLO_MIN = TLS_RECORD_HEADER + HANDSHAKE_HEADER + TLS_VERSION_LEN + RANDOM_LEN
    private const val EXT_HEADER = 4
    private const val EXT_SERVER_NAME = 0
    private const val SNI_HOST_NAME = 0
    private const val SNI_LIST_LEN = 2
    private const val SNI_TYPE_OFFSET = 2
    private const val SNI_LEN_OFFSET = 3
    private const val SNI_HEADER = 5
    private const val HTTP_SCHEME = "http://"
    private const val HOST_HEADER = "host:"

    /** Разобранная absolute-form строка HTTP-прокси. */
    data class HttpTarget(
        val method: String,
        val urlHost: String,
        val urlPort: Int,
        val originPath: String,
    )

    /**
     * `host:port` из CONNECT (или authority URI). IPv6 в скобках понимаем как
     * `[::1]:443`, без скобок много двоеточий считаем голым хостом и не падаем.
     */
    fun parseHostPort(
        target: String,
        defaultPort: Int,
    ): Pair<String, Int> {
        val text = target.trim()
        val colon = text.lastIndexOf(':')
        val bracket = text.startsWith("[")
        val singleColon = !bracket && text.count { it == ':' } == 1
        val hasPort = if (bracket) !text.endsWith("]") else singleColon
        val host = if (hasPort) text.substring(0, colon.coerceAtLeast(0)) else text
        val port =
            if (hasPort) {
                text.substring(colon + 1).toIntOrNull()?.takeIf { it in 1..PORT_MAX } ?: defaultPort
            } else {
                defaultPort
            }
        return host to port
    }

    /**
     * Смещение начала имени SNI внутри TLS ClientHello или -1.
     *
     * Все индексы ограничены длиной записи и буфера, поэтому мусор на входе
     * даёт -1, а не исключение: прокси не должен падать от чужого пакета.
     */
    fun findSniOffset(
        bytes: ByteArray,
        len: Int,
    ): Int {
        val limit = minOf(len, bytes.size)
        val hello =
            limit >= HELLO_MIN &&
                (bytes[0].toInt() and BYTE_MASK) == TLS_HANDSHAKE &&
                (bytes[TLS_RECORD_HEADER].toInt() and BYTE_MASK) == CLIENT_HELLO
        return if (hello) scanSni(bytes, limit) else -1
    }

    private fun scanSni(
        bytes: ByteArray,
        limit: Int,
    ): Int {
        val recordEnd = minOf(limit, TLS_RECORD_HEADER + readU16(bytes, TLS_RECORD_LEN_OFFSET))
        var pos = HELLO_MIN
        pos = skipVector(bytes, pos, recordEnd, wide = false)
        pos = skipVector(bytes, pos, recordEnd, wide = true)
        pos = skipVector(bytes, pos, recordEnd, wide = false)
        val extLen = if (pos + 2 <= recordEnd) readU16(bytes, pos) else 0
        val extStart = minOf(pos + 2, recordEnd)
        return scanExtensions(bytes, extStart, minOf(recordEnd, extStart + extLen))
    }

    private fun skipVector(
        bytes: ByteArray,
        start: Int,
        end: Int,
        wide: Boolean,
    ): Int {
        val width = if (wide) 2 else 1
        val len = when {
            start + width > end -> 0
            wide -> readU16(bytes, start)
            else -> bytes[start].toInt() and BYTE_MASK
        }
        return minOf(start + width + len, end)
    }

    private fun scanExtensions(
        bytes: ByteArray,
        start: Int,
        end: Int,
    ): Int {
        var pos = start
        var result = -1
        while (pos + EXT_HEADER <= end && result < 0) {
            val type = readU16(bytes, pos)
            val extLen = readU16(bytes, pos + 2)
            val dataStart = pos + EXT_HEADER
            val dataEnd = minOf(dataStart + extLen, end)
            if (type == EXT_SERVER_NAME && dataStart + SNI_HEADER <= dataEnd) {
                val listEnd = minOf(dataEnd, dataStart + SNI_LIST_LEN + readU16(bytes, dataStart))
                val nameType = bytes[dataStart + SNI_TYPE_OFFSET].toInt() and BYTE_MASK
                val nameLen = readU16(bytes, dataStart + SNI_LEN_OFFSET)
                val nameStart = dataStart + SNI_HEADER
                if (nameType == SNI_HOST_NAME && nameLen > 0 && nameStart + nameLen <= listEnd) result = nameStart
            }
            pos = dataStart + extLen
        }
        return result
    }

    private val readU16: (ByteArray, Int) -> Int = { bytes, index ->
        ((bytes[index].toInt() and BYTE_MASK) shl SHIFT_8) or (bytes[index + 1].toInt() and BYTE_MASK)
    }

    /**
     * Куда резать ClientHello. `configured > 0` уважаем (clamp), иначе режем
     * внутри имени SNI, а без SNI — пополам. Для len <= 1 резать нечего.
     */
    fun chooseTlsSplit(
        bytes: ByteArray,
        len: Int,
        configured: Int,
    ): Int {
        val limit = minOf(len, bytes.size)
        val sni = if (configured <= 0) findSniOffset(bytes, limit) else -1
        val auto = if (sni >= 0 && limit > sni + 1) sni + 1 else limit / 2
        val split = if (configured > 0) configured else auto
        return if (limit <= 1) 0 else split.coerceIn(1, limit - 1)
    }

    /** "80,443" -> {80,443}; мусор игнорируется, пусто -> {80,443}. */
    fun parsePorts(csv: String): Set<Int> {
        val parsed =
            csv
                .split(',', ' ', ';', '\t', '\n')
                .mapNotNull { it.trim().toIntOrNull() }
                .filter { it in 1..PORT_MAX }
                .toSet()
        return parsed.ifEmpty { setOf(DEFAULT_HTTP_PORT, DEFAULT_HTTPS_PORT) }
    }

    /** Пустой hostlist = все хосты; иначе точное совпадение или поддомен. */
    fun hostAllowed(
        host: String,
        hostlistCsv: String,
    ): Boolean {
        val h = host.trim().lowercase()
        val entries =
            hostlistCsv
                .split(',', ' ', ';', '\t', '\n')
                .map { raw ->
                    raw
                        .trim()
                        .lowercase()
                        .removePrefix("*.")
                        .trimStart('.')
                }
                .filter { it.isNotEmpty() }
        return h.isNotEmpty() && (entries.isEmpty() || entries.any { h == it || h.endsWith(".$it") })
    }

    /**
     * `GET http://example.com:8080/foo?x=1 HTTP/1.1` -> method/host/port/path.
     * Понимаем только http:// (CONNECT идёт другим путём), null на мусор.
     */
    fun parseHttpAbsoluteUri(line: String): HttpTarget? {
        val parts = line.trim().split(' ').filter { it.isNotEmpty() }
        val method = parts.getOrNull(0)
        val url = parts.getOrNull(1)
        val schemeOk = url != null && url.startsWith(HTTP_SCHEME, ignoreCase = true)
        val rest = if (url != null && schemeOk) url.substring(HTTP_SCHEME.length) else ""
        val slash = rest.indexOf('/')
        val authority = if (slash < 0) rest else rest.substring(0, slash)
        val path = if (slash < 0) "/" else rest.substring(slash)
        val (host, port) = parseHostPort(authority, DEFAULT_HTTP_PORT)
        return if (method != null && schemeOk && host.isNotEmpty()) {
            HttpTarget(method, host, port, path)
        } else {
            null
        }
    }

    /**
     * Смещение разреза HTTP-запроса: внутри значения заголовка `Host:` +1 байт,
     * fallback — середина запроса. Всегда 1..len-1 (или 0 для пустого).
     */
    fun httpSplitOffset(
        request: ByteArray,
        len: Int,
        host: String,
    ): Int {
        val limit = minOf(len, request.size)
        val text = String(request, 0, limit, Charsets.ISO_8859_1)
        val headersStart = text.indexOf("\r\n").let { if (it < 0) 0 else it + 2 }
        val hostHeader = text.indexOf(HOST_HEADER, headersStart, ignoreCase = true)
        var valueStart = if (hostHeader < 0) -1 else hostHeader + HOST_HEADER.length
        while (valueStart in 0 until limit && text[valueStart].isWhitespace()) valueStart++
        val hostAt = if (valueStart in 0 until limit) text.indexOf(host, valueStart, ignoreCase = true) else -1
        val target = if (hostAt in 0 until limit) hostAt + 1 else limit / 2
        return if (limit <= 1) 0 else target.coerceIn(1, limit - 1)
    }
}
