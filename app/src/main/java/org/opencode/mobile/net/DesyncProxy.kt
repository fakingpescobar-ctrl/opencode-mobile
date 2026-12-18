package org.opencode.mobile.net

import android.content.Context
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Userspace DPI-bypass: общий движок для PROXY и VPN.
 *
 * На 127.0.0.1:3130 живут два протокола: HTTP CONNECT/HTTP-прокси и SOCKS5
 * (первый байт 0x05). Оба режут TLS ClientHello (по SNI или по заданному байту)
 * на две TCP-секции с паузой, чтобы DPI не увидел полный SNI в первом сегменте.
 * SOCKS5 дополнительно умеет UDP ASSOCIATE (UDP идёт без desync). Без root и
 * NDK, обычные сокеты.
 *
 * В PROXY сюда ходит трафик приложения (AppHttp), в VPN — системный TUN через
 * hev-socks5-tunnel ([VpnTunnelService]). Наше приложение из туннеля исключено.
 */
object DesyncProxy {
    const val PORT = 3130
    const val HOST = "127.0.0.1"

    private const val HEADER_LIMIT = 32 * 1024
    private const val HEADER_BUFFER = 8 * 1024
    private const val HEADER_TIMEOUT_MS = 30_000
    private const val TLS_TIMEOUT_MS = 5_000
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val PUMP_TIMEOUT_MS = 120_000
    private const val SPLIT_PAUSE_MS = 25L
    private const val BUFFER_SIZE = 64 * 1024
    private const val TLS_MAX = 16 * 1024
    private const val LOG_LIMIT = 40
    private const val BYTE_MASK = 0xFF
    private const val SHIFT_8 = 8
    private const val TLS_HEADER = 5
    private const val TLS_RECORD_LEN_HI = 3
    private const val TLS_RECORD_LEN_LO = 4
    private const val HEADER_END_LEN = 4
    private const val TLS_HANDSHAKE = 0x16
    private const val HTTPS_PORT = 443
    private const val CONNECT_ESTABLISHED = "HTTP/1.1 200 Connection established\r\n\r\n"
    private const val BAD_GATEWAY = "HTTP/1.1 502 Bad Gateway\r\n\r\n"
    private const val BAD_REQUEST = "HTTP/1.1 400 Bad Request\r\n\r\n"

    // SOCKS5 (RFC 1928) поверх того же порта: первый байт 0x05 отличает его от HTTP.
    private const val SOCKS5_VERSION = 0x05
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss")

    data class Status(
        val running: Boolean,
        val port: Int,
        val active: Int,
        val total: Long,
        val desynced: Long,
        val lastError: String?,
    )

    private data class Engine(
        val desyncHttp: Boolean,
        val desyncHttps: Boolean,
        val ports: Set<Int>,
        val hostlist: String,
        val splitPos: Int,
    )

    @Volatile
    private var engine = Engine(desyncHttp = true, desyncHttps = true, ports = emptySet(), hostlist = "", splitPos = 0)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var lastError: String? = null

    private val running = AtomicBoolean(false)
    private val totalCount = AtomicLong()
    private val desyncCount = AtomicLong()
    private val clients = Collections.synchronizedSet(mutableSetOf<Socket>())
    private val logs = ArrayDeque<String>()

    private val log: (String) -> Unit = { message ->
        val line = "${timeFormat.format(LocalTime.now())} $message"
        synchronized(logs) {
            logs.addLast(line)
            while (logs.size > LOG_LIMIT) logs.removeFirst()
        }
    }

    fun status(): Status =
        Status(
            running = running.get() && serverSocket?.isBound == true,
            port = PORT,
            active = clients.size,
            total = totalCount.get(),
            desynced = desyncCount.get(),
            lastError = lastError,
        )

    fun logLines(): List<String> = synchronized(logs) { logs.toList() }

    /**
     * Применяет сохранённые настройки: PROXY и VPN держат один и тот же движок
     * на 3130, разница только в том, кто в него шлёт трафик (AppHttp или TUN).
     */
    fun sync(
        context: Context,
        startVpn: Boolean = true,
    ) {
        val cfg = Zapret2Prefs.load(context)
        when {
            !cfg.enabled || cfg.mode == Zapret2Prefs.MODE_OFF -> {
                VpnTunnelService.stop(context)
                stop()
            }
            cfg.mode == Zapret2Prefs.MODE_PROXY -> {
                VpnTunnelService.stop(context)
                start(cfg)
            }
            cfg.mode == Zapret2Prefs.MODE_VPN -> {
                start(cfg)
                // Из самого VpnTunnelService звать start нельзя: startVpn=false.
                if (startVpn) VpnTunnelService.start(context)
            }
            else -> {
                VpnTunnelService.stop(context)
                stop()
            }
        }
    }

    /**
     * Старт приложения: PROXY поднимаем как раньше, а VPN из фона не запускаем.
     * Без видимого окна Android режет старт foreground-сервиса, а согласие
     * VpnService.prepare показать некому. Бэкенд готовим заранее, туннель
     * включает пользователь из UI.
     */
    fun syncOnLaunch(context: Context) {
        val cfg = Zapret2Prefs.load(context)
        if (cfg.enabled && cfg.mode == Zapret2Prefs.MODE_PROXY && cfg.autoStart) start(cfg)
        if (cfg.enabled && cfg.mode == Zapret2Prefs.MODE_VPN && cfg.autoStart) {
            start(cfg)
            log("VPN-бэкенд готов; туннель включится из UI")
        }
    }

    private fun start(cfg: Zapret2Prefs.Config) {
        engine =
            Engine(
                desyncHttp = cfg.desyncHttp,
                desyncHttps = cfg.desyncHttps,
                ports = DesyncRules.parsePorts(cfg.ports),
                hostlist = cfg.hostlist,
                splitPos = cfg.splitPos,
            )
        if (serverSocket != null) return
        synchronized(this) {
            if (serverSocket != null) return
            try {
                val socket = ServerSocket()
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(HOST, PORT))
                serverSocket = socket
                running.set(true)
                lastError = null
                log("PROXY слушает $HOST:$PORT")
                Thread({ acceptLoop(socket) }, "desync-proxy-accept").start()
            } catch (e: IOException) {
                lastError = e.message ?: e.javaClass.simpleName
                log("старт не удался: $lastError")
                running.set(false)
            }
        }
    }

    fun stop() {
        running.set(false)
        val socket = serverSocket
        serverSocket = null
        try {
            socket?.close()
        } catch (e: IOException) {
            log("stop: ${e.message}")
        }
        synchronized(clients) {
            clients.forEach { client ->
                try {
                    client.close()
                } catch (e: IOException) {
                    log("client close: ${e.message}")
                }
            }
            clients.clear()
        }
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get()) {
            try {
                val client = socket.accept()
                clients.add(client)
                Thread({ handleClient(client) }, "desync-proxy-conn").start()
            } catch (e: IOException) {
                if (running.get()) {
                    lastError = e.message
                    log("accept: ${e.message}")
                }
            }
        }
    }

    private fun handleClient(client: Socket) {
        totalCount.incrementAndGet()
        try {
            client.soTimeout = HEADER_TIMEOUT_MS
            val input = client.getInputStream()
            val first = input.read()
            if (first < 0) return
            if ((first and BYTE_MASK) == SOCKS5_VERSION) {
                handleSocks(client)
            } else {
                handleHttpClient(client, byteArrayOf(first.toByte()))
            }
        } catch (e: IOException) {
            lastError = e.message
            log("conn: ${e.message}")
        } finally {
            clients.remove(client)
            closeQuietly(client)
        }
    }

    /** Первый байт уже прочитан: начало HTTP-запроса или магический 0x05 SOCKS5. */
    private val handleHttpClient: (Socket, ByteArray) -> Unit = { client, first ->
        val headers = readHeaders(client, first)
        if (headers != null) {
            val firstLine = headers.substringBefore("\r\n")
            val parts = firstLine.split(' ')
            val method = parts.getOrNull(0).orEmpty()
            val target = parts.getOrNull(1).orEmpty()
            val extra = headers.substringAfter("\r\n\r\n", "").toByteArray(Charsets.ISO_8859_1)
            if (method.equals("CONNECT", ignoreCase = true)) {
                val (host, port) = DesyncRules.parseHostPort(target, HTTPS_PORT)
                handleConnect(client, host, port, extra)
            } else {
                val http = DesyncRules.parseHttpAbsoluteUri(firstLine)
                val out = client.getOutputStream()
                if (http == null) {
                    out.write(BAD_REQUEST.toByteArray())
                    out.flush()
                } else {
                    handleHttp(client, http, headers)
                }
            }
        }
    }

    private fun handleConnect(
        client: Socket,
        host: String,
        port: Int,
        extra: ByteArray,
    ) {
        val upstream = connectUpstream(host, port)
        if (upstream == null) {
            lastError = "connect $host:$port"
            log("CONNECT $host:$port не удалось")
            client.getOutputStream().write(BAD_GATEWAY.toByteArray())
            client.getOutputStream().flush()
            return
        }
        try {
            val clientOut = client.getOutputStream()
            clientOut.write(CONNECT_ESTABLISHED.toByteArray())
            clientOut.flush()
            startTlsTunnel(client, upstream, host, port, extra)
        } finally {
            closeQuietly(upstream)
        }
    }

    /**
     * Общая часть CONNECT (HTTP и SOCKS5): читаем ClientHello, режем его по SNI
     * и дальше гоняем байты в обе стороны.
     */
    private val startTlsTunnel: (Socket, Socket, String, Int, ByteArray) -> Unit = { client, upstream, host, port, extra ->
        client.soTimeout = TLS_TIMEOUT_MS
        val hello = readTlsHello(client, extra)
        if (hello != null && hello.isNotEmpty()) sendHello(upstream, hello, host, port)
        client.soTimeout = PUMP_TIMEOUT_MS
        upstream.soTimeout = PUMP_TIMEOUT_MS
        val clientOut = client.getOutputStream()
        Thread({ pump(upstream.getInputStream(), clientOut) }, "desync-pump-up").start()
        pump(client.getInputStream(), upstream.getOutputStream())
    }

    /** SOCKS5 на том же порту: вся логика в [Socks5], здесь только зависимости. */
    private val handleSocks: (Socket) -> Unit = { client ->
        Socks5.handle(
            client,
            Socks5Deps(
                log = log,
                onError = { message -> lastError = message },
                connect = connectUpstream,
                tunnel = startTlsTunnel,
            ),
        )
    }

    private fun handleHttp(
        client: Socket,
        target: DesyncRules.HttpTarget,
        headers: String,
    ) {
        val upstream = connectUpstream(target.urlHost, target.urlPort)
        if (upstream == null) {
            lastError = "connect ${target.urlHost}:${target.urlPort}"
            log("HTTP ${target.urlHost}:${target.urlPort} не удалось")
            client.getOutputStream().write(BAD_GATEWAY.toByteArray())
            client.getOutputStream().flush()
            return
        }
        try {
            val headerEnd = headers.indexOf("\r\n\r\n")
            val head = if (headerEnd < 0) headers else headers.substring(0, headerEnd)
            val extra = if (headerEnd < 0) "" else headers.substring(headerEnd + HEADER_END_LEN)
            val lines =
                head.split("\r\n").drop(1).filterNot {
                    it.startsWith("Connection:", ignoreCase = true) ||
                        it.startsWith("Proxy-Connection:", ignoreCase = true)
                }
            val requestText =
                "${target.method} ${target.originPath} HTTP/1.1\r\n" +
                    (lines.filter { it.isNotEmpty() } + "Connection: close").joinToString("\r\n") +
                    "\r\n\r\n" + extra
            val request = requestText.toByteArray(Charsets.ISO_8859_1)
            val cfg = engine
            val desync = cfg.desyncHttp && target.urlPort in cfg.ports && DesyncRules.hostAllowed(target.urlHost, cfg.hostlist)
            val out = upstream.getOutputStream()
            if (desync) {
                upstream.tcpNoDelay = true
                val split = DesyncRules.httpSplitOffset(request, request.size, target.urlHost)
                out.write(request, 0, split)
                out.flush()
                pauseBetweenSegments()
                out.write(request, split, request.size - split)
                out.flush()
                desyncCount.incrementAndGet()
                log("HTTP ${target.method} ${target.urlHost}:${target.urlPort} split@$split")
            } else {
                out.write(request)
                out.flush()
                log("HTTP ${target.method} ${target.urlHost}:${target.urlPort} прокси")
            }
            upstream.soTimeout = PUMP_TIMEOUT_MS
            client.soTimeout = PUMP_TIMEOUT_MS
            val hasBody =
                head.indexOf("Content-Length:", ignoreCase = true) >= 0 ||
                    head.indexOf("Transfer-Encoding:", ignoreCase = true) >= 0
            if (hasBody) Thread({ pump(client.getInputStream(), out) }, "desync-pump-down").start()
            pump(upstream.getInputStream(), client.getOutputStream())
        } finally {
            closeQuietly(upstream)
        }
    }

    private val sendHello: (Socket, ByteArray, String, Int) -> Unit = { upstream, hello, host, port ->
        val cfg = engine
        val desync = cfg.desyncHttps && port in cfg.ports && DesyncRules.hostAllowed(host, cfg.hostlist)
        val upstreamOut = upstream.getOutputStream()
        if (desync) {
            upstream.tcpNoDelay = true
            val split = DesyncRules.chooseTlsSplit(hello, hello.size, cfg.splitPos)
            upstreamOut.write(hello, 0, split)
            upstreamOut.flush()
            pauseBetweenSegments()
            upstreamOut.write(hello, split, hello.size - split)
            upstreamOut.flush()
            desyncCount.incrementAndGet()
            val label = if (cfg.splitPos <= 0) "sni" else "pos"
            log("CONNECT $host:$port split@$split ($label)")
        } else {
            upstreamOut.write(hello)
            upstreamOut.flush()
            log("CONNECT $host:$port туннель")
        }
    }

    private val pauseBetweenSegments: () -> Unit = {
        try {
            Thread.sleep(SPLIT_PAUSE_MS)
        } catch (e: InterruptedException) {
            log("split pause: ${e.message}")
            Thread.currentThread().interrupt()
        }
    }

    private val readHeaders: (Socket, ByteArray) -> String? = { client, prefix ->
        val input = client.getInputStream()
        val buffer = ByteArray(HEADER_BUFFER)
        val text = StringBuilder(String(prefix, Charsets.ISO_8859_1))
        var result: String? = null
        while (text.length < HEADER_LIMIT && result == null) {
            val read = input.read(buffer)
            if (read < 0) {
                result = text.takeIf { it.isNotEmpty() }?.toString()
            } else {
                text.append(String(buffer, 0, read, Charsets.ISO_8859_1))
                if (text.contains("\r\n\r\n")) result = text.toString()
            }
        }
        result
    }

    private val readTlsHello: (Socket, ByteArray) -> ByteArray? = { client, prefix ->
        val input = client.getInputStream()
        val buffer = ByteArray(TLS_MAX)
        var size = minOf(prefix.size, TLS_MAX)
        prefix.copyInto(buffer, 0, 0, size)
        var need = TLS_HEADER
        var result: ByteArray? = null
        while (size < TLS_MAX && result == null) {
            if (size >= TLS_HEADER) {
                val isHello = (buffer[0].toInt() and BYTE_MASK) == TLS_HANDSHAKE
                val recordLen =
                    ((buffer[TLS_RECORD_LEN_HI].toInt() and BYTE_MASK) shl SHIFT_8) or
                        (buffer[TLS_RECORD_LEN_LO].toInt() and BYTE_MASK)
                need = if (isHello) minOf(TLS_HEADER + recordLen, TLS_MAX) else size
            }
            if (size >= need) {
                result = buffer.copyOf(size)
            } else {
                val read =
                    try {
                        input.read(buffer, size, need - size)
                    } catch (e: IOException) {
                        log("tls read: ${e.message}")
                        -1
                    }
                if (read <= 0) {
                    result = if (size > 0) buffer.copyOf(size) else null
                } else {
                    size += read
                }
            }
        }
        result
    }

    private val connectUpstream: (String, Int) -> Socket? = { host, port ->
        var socket: Socket? = null
        try {
            val candidates = InetAddress.getAllByName(host)
            val ipv4 = candidates.filterIsInstance<Inet4Address>()
            val ordered = if (ipv4.isNotEmpty()) ipv4 else candidates.toList()
            for (address in ordered) {
                val candidate = Socket()
                try {
                    candidate.connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MS)
                    socket = candidate
                    break
                } catch (e: IOException) {
                    log("connect ${address.hostAddress}:$port: ${e.message}")
                    closeQuietly(candidate)
                }
            }
        } catch (e: IOException) {
            log("resolve $host: ${e.message}")
        }
        socket
    }

    private val pump: (InputStream, OutputStream) -> Unit = { source, sink ->
        val buffer = ByteArray(BUFFER_SIZE)
        try {
            var read = source.read(buffer)
            while (read >= 0) {
                sink.write(buffer, 0, read)
                sink.flush()
                read = source.read(buffer)
            }
        } catch (e: IOException) {
            log("pump: ${e.message}")
        } finally {
            try {
                sink.close()
            } catch (e: IOException) {
                log("pump close: ${e.message}")
            }
        }
    }

    private val closeQuietly: (Socket?) -> Unit = { socket ->
        try {
            socket?.close()
        } catch (e: IOException) {
            log("close: ${e.message}")
        }
    }
}
