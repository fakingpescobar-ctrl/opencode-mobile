package org.opencode.mobile.net

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private const val SOCKS_VERSION = 0x05
private const val METHOD_NO_AUTH = 0x00
private const val METHOD_NONE = 0xFF
private const val CMD_CONNECT = 0x01
private const val CMD_UDP = 0x03
private const val REP_OK = 0x00
private const val REP_FAIL = 0x01
private const val REP_CMD = 0x07
private const val REP_ATYP = 0x08
private const val RSV = 0x00
private const val HEADER_LEN = 4
private const val ATYP_IPV4 = 0x01
private const val ATYP_DOMAIN = 0x03
private const val ATYP_IPV6 = 0x04
private const val IPV4_LEN = 4
private const val IPV6_LEN = 16
private const val PORT_LEN = 2
private const val UDP_HEADER_RSV = 3
private const val UDP_ATYP_OFFSET = UDP_HEADER_RSV
private const val UDP_BUFFER = 64 * 1024
private const val CONTROL_BUFFER = 4096
private const val BYTE_MASK = 0xFF
private const val SHIFT_8 = 8
private const val ATYP_OFFSET = 3

/**
 * Зависимости SOCKS5 от движка [DesyncProxy]: лог, ошибки, connect и split-туннель.
 * Так Socks5 не лезет во внутренности DesyncProxy, а тестируется отдельно.
 */
data class Socks5Deps(
    val log: (String) -> Unit,
    val onError: (String) -> Unit,
    val connect: (String, Int) -> Socket?,
    val tunnel: (Socket, Socket, String, Int, ByteArray) -> Unit,
)

/**
 * SOCKS5 (RFC 1928): no-auth, CONNECT и UDP ASSOCIATE.
 *
 * CONNECT отдаёт готовый сокет в [Socks5Deps.tunnel] — там тот же split TLS
 * ClientHello, что и у HTTP CONNECT. UDP ASSOCIATE уходит в [SocksUdp].
 */
object Socks5 {
    /**
     * Рукопожатие: методы, затем запрос. BIND честно отвечаем 0x07,
     * неизвестный ATYP — 0x08.
     */
    fun handle(
        client: Socket,
        deps: Socks5Deps,
    ) {
        val input = client.getInputStream()
        val out = client.getOutputStream()
        val methodCount = input.read()
        if (methodCount <= 0) return
        val methods = ByteArray(methodCount)
        if (!readFully(input, methods)) return
        val noAuth = methods.any { (it.toInt() and BYTE_MASK) == METHOD_NO_AUTH }
        if (!noAuth) {
            out.write(byteArrayOf(SOCKS_VERSION.toByte(), METHOD_NONE.toByte()))
            out.flush()
            deps.log("SOCKS5: клиент не предложил no-auth")
        } else {
            out.write(byteArrayOf(SOCKS_VERSION.toByte(), METHOD_NO_AUTH.toByte()))
            out.flush()
            dispatch(client, input, out, deps)
        }
    }

    private fun dispatch(
        client: Socket,
        input: InputStream,
        out: OutputStream,
        deps: Socks5Deps,
    ) {
        val header = ByteArray(HEADER_LEN)
        if (!readFully(input, header)) return
        val version = header[0].toInt() and BYTE_MASK
        val cmd = header[1].toInt() and BYTE_MASK
        val atyp = header[ATYP_OFFSET].toInt() and BYTE_MASK
        if (version != SOCKS_VERSION) {
            socksReply(out, REP_FAIL, InetAddress.getByName(DesyncProxy.HOST), 0)
        } else if (atyp != ATYP_IPV4 && atyp != ATYP_DOMAIN && atyp != ATYP_IPV6) {
            deps.log("SOCKS5: неизвестный ATYP $atyp")
            socksReply(out, REP_ATYP, InetAddress.getByName(DesyncProxy.HOST), 0)
        } else {
            val endpoint = readEndpoint(input, atyp)
            if (endpoint == null) {
                deps.log("SOCKS5: обрезанный адрес запроса")
                socksReply(out, REP_FAIL, InetAddress.getByName(DesyncProxy.HOST), 0)
            } else {
                handleEndpoint(client, cmd, endpoint, deps)
            }
        }
    }

    private fun handleEndpoint(
        client: Socket,
        cmd: Int,
        endpoint: Pair<String, Int>,
        deps: Socks5Deps,
    ) {
        val (host, port) = endpoint
        when (cmd) {
            CMD_CONNECT -> handleConnect(client, host, port, deps)
            CMD_UDP -> SocksUdp.handle(client, deps.log)
            else -> {
                deps.log("SOCKS5: команда $cmd не поддержана")
                socksReply(client.getOutputStream(), REP_CMD, InetAddress.getByName(DesyncProxy.HOST), 0)
            }
        }
    }

    private fun handleConnect(
        client: Socket,
        host: String,
        port: Int,
        deps: Socks5Deps,
    ) {
        val upstream = deps.connect(host, port)
        val out = client.getOutputStream()
        if (upstream == null) {
            deps.onError("connect $host:$port")
            deps.log("SOCKS5 CONNECT $host:$port не удалось")
            socksReply(out, REP_FAIL, InetAddress.getByName(DesyncProxy.HOST), 0)
            return
        }
        try {
            socksReply(out, REP_OK, InetAddress.getByName(DesyncProxy.HOST), upstream.localPort)
            deps.log("SOCKS5 CONNECT $host:$port")
            deps.tunnel(client, upstream, host, port, ByteArray(0))
        } finally {
            try {
                upstream.close()
            } catch (e: IOException) {
                deps.log("SOCKS5 upstream close: ${e.message}")
            }
        }
    }

    private fun readEndpoint(
        input: InputStream,
        atyp: Int,
    ): Pair<String, Int>? {
        val host =
            when (atyp) {
                ATYP_IPV4 -> readAddress(input, IPV4_LEN)
                ATYP_IPV6 -> readAddress(input, IPV6_LEN)
                ATYP_DOMAIN -> readDomain(input)
                else -> null
            }
        val portBytes = ByteArray(PORT_LEN)
        return if (host != null && readFully(input, portBytes)) {
            val port = ((portBytes[0].toInt() and BYTE_MASK) shl SHIFT_8) or (portBytes[1].toInt() and BYTE_MASK)
            host to port
        } else {
            null
        }
    }

    private fun readAddress(
        input: InputStream,
        size: Int,
    ): String? {
        val bytes = ByteArray(size)
        if (!readFully(input, bytes)) return null
        return InetAddress.getByAddress(bytes).hostAddress
    }

    private fun readDomain(input: InputStream): String? {
        val len = input.read()
        if (len <= 0) return null
        val bytes = ByteArray(len)
        return if (readFully(input, bytes)) String(bytes, Charsets.US_ASCII) else null
    }

    /** Дочитывает поле целиком: короткое чтение не считается концом. */
    private fun readFully(
        input: InputStream,
        buffer: ByteArray,
    ): Boolean {
        var offset = 0
        while (offset < buffer.size) {
            val read = input.read(buffer, offset, buffer.size - offset)
            if (read <= 0) return false
            offset += read
        }
        return true
    }
}

/**
 * UDP ASSOCIATE: TCP-соединение — это время жизни ассоциации, а датаграммы
 * ходят через два UDP-сокета. Клиентский сокет принимает только инкапсуляцию
 * от клиента, исходящий — ответы целей, поэтому их легко различить без
 * угадывания по адресу.
 */
object SocksUdp {
    fun handle(
        client: Socket,
        log: (String) -> Unit,
    ) {
        val out = client.getOutputStream()
        val loopback = InetAddress.getByName(DesyncProxy.HOST)
        val clientUdp =
            try {
                DatagramSocket(InetSocketAddress(loopback, 0))
            } catch (e: IOException) {
                log("SOCKS5 UDP: не удалось открыть сокет: ${e.message}")
                socksReply(out, REP_FAIL, loopback, 0)
                return
            }
        val targetUdp =
            try {
                DatagramSocket()
            } catch (e: IOException) {
                log("SOCKS5 UDP: не удалось открыть исходящий сокет: ${e.message}")
                closeQuietly(clientUdp, log)
                socksReply(out, REP_FAIL, loopback, 0)
                return
            }
        try {
            client.soTimeout = 0
            socksReply(out, REP_OK, loopback, clientUdp.localPort)
            log("SOCKS5 UDP ASSOCIATE ${DesyncProxy.HOST}:${clientUdp.localPort}")
            val alive = AtomicBoolean(true)
            val clientAddr = AtomicReference<InetSocketAddress?>()
            Thread(
                { watchControl(client, clientUdp, targetUdp, alive, log) },
                "desync-socks-udp-ctl",
            ).start()
            Thread(
                { relayTargetToClient(targetUdp, clientUdp, clientAddr, alive, log) },
                "desync-socks-udp-down",
            ).start()
            relayClientToTarget(clientUdp, targetUdp, clientAddr, alive, log)
        } finally {
            closeQuietly(clientUdp, log)
            closeQuietly(targetUdp, log)
        }
    }

    /** Ждёт закрытия TCP-контроля и только тогда гасит UDP-ассоциацию. */
    private fun watchControl(
        client: Socket,
        clientUdp: DatagramSocket,
        targetUdp: DatagramSocket,
        alive: AtomicBoolean,
        log: (String) -> Unit,
    ) {
        try {
            val input = client.getInputStream()
            val buffer = ByteArray(CONTROL_BUFFER)
            while (input.read(buffer) >= 0) {
                // Клиент ничего не обязан слать: держим ассоциацию, пока TCP открыт.
            }
        } catch (e: IOException) {
            log("SOCKS5 UDP control: ${e.message}")
        } finally {
            alive.set(false)
            closeQuietly(clientUdp, log)
            closeQuietly(targetUdp, log)
        }
    }

    private fun relayClientToTarget(
        fromClient: DatagramSocket,
        toTarget: DatagramSocket,
        clientAddr: AtomicReference<InetSocketAddress?>,
        alive: AtomicBoolean,
        log: (String) -> Unit,
    ) {
        val buffer = ByteArray(UDP_BUFFER)
        while (alive.get()) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                fromClient.receive(packet)
                handleClientPacket(buffer, packet, toTarget, clientAddr)
            } catch (e: IOException) {
                if (alive.get()) log("SOCKS5 UDP up: ${e.message}") else break
            } catch (e: IllegalArgumentException) {
                log("SOCKS5 UDP up: мусорный пакет: ${e.message}")
            }
        }
    }

    private fun handleClientPacket(
        buffer: ByteArray,
        packet: DatagramPacket,
        toTarget: DatagramSocket,
        clientAddr: AtomicReference<InetSocketAddress?>,
    ) {
        val source = packet.socketAddress as? InetSocketAddress
        val known = clientAddr.get()
        if (source == null || (known != null && known != source)) return
        if (known == null) clientAddr.set(source)
        val endpoint =
            if (packet.length > UDP_HEADER_RSV && (buffer[2].toInt() and BYTE_MASK) == 0) {
                SocksRules.parseSocksEndpoint(buffer, UDP_ATYP_OFFSET, packet.length)
            } else {
                null
            }
        if (endpoint != null) {
            val payload = UDP_ATYP_OFFSET + endpoint.length
            if (packet.length > payload) {
                val data = ByteArray(packet.length - payload)
                buffer.copyInto(data, 0, payload, packet.length)
                val target = InetSocketAddress(InetAddress.getByName(endpoint.host), endpoint.port)
                toTarget.send(DatagramPacket(data, data.size, target))
            }
        }
    }

    private fun relayTargetToClient(
        fromTarget: DatagramSocket,
        toClient: DatagramSocket,
        clientAddr: AtomicReference<InetSocketAddress?>,
        alive: AtomicBoolean,
        log: (String) -> Unit,
    ) {
        val buffer = ByteArray(UDP_BUFFER)
        while (alive.get()) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                fromTarget.receive(packet)
                sendToClient(packet, toClient, clientAddr)
            } catch (e: IOException) {
                if (alive.get()) log("SOCKS5 UDP down: ${e.message}") else break
            }
        }
    }

    private fun sendToClient(
        packet: DatagramPacket,
        toClient: DatagramSocket,
        clientAddr: AtomicReference<InetSocketAddress?>,
    ) {
        val destination = clientAddr.get()
        val source = packet.socketAddress as? InetSocketAddress
        val address = source?.address
        if (destination != null && source != null && address != null) {
            val raw = address.address
            val header = UDP_HEADER_RSV + 1 + raw.size + PORT_LEN
            val reply = ByteArray(header + packet.length)
            reply[UDP_HEADER_RSV] = (if (raw.size == IPV4_LEN) ATYP_IPV4 else ATYP_IPV6).toByte()
            raw.copyInto(reply, UDP_ATYP_OFFSET + 1)
            val portAt = UDP_ATYP_OFFSET + 1 + raw.size
            reply[portAt] = (source.port shr SHIFT_8).toByte()
            reply[portAt + 1] = source.port.toByte()
            packet.data.copyInto(reply, header, 0, packet.length)
            toClient.send(DatagramPacket(reply, reply.size, destination))
        }
    }

    private fun closeQuietly(
        socket: DatagramSocket,
        log: (String) -> Unit,
    ) {
        try {
            socket.close()
        } catch (e: IOException) {
            log("SOCKS5 UDP close: ${e.message}")
        }
    }
}

/** Ответ SOCKS5: VER REP RSV ATYP BND.ADDR BND.PORT. */
private fun socksReply(
    out: OutputStream,
    rep: Int,
    address: InetAddress,
    port: Int,
) {
    val raw = address.address
    val atyp = if (raw.size == IPV4_LEN) ATYP_IPV4 else ATYP_IPV6
    val head = byteArrayOf(SOCKS_VERSION.toByte(), rep.toByte(), RSV.toByte(), atyp.toByte())
    val portBytes = byteArrayOf((port shr SHIFT_8).toByte(), port.toByte())
    out.write(head)
    out.write(raw)
    out.write(portBytes)
    out.flush()
}
