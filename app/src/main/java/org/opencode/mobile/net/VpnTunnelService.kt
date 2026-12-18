package org.opencode.mobile.net

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.ServiceCompat
import hev.htproxy.TProxyService
import java.io.File
import java.io.IOException
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * VPN-режим Zapret2: системный TUN -> hev-socks5-tunnel -> локальный SOCKS5
 * [DesyncProxy] на 127.0.0.1:3130. TCP идёт через тот же split TLS ClientHello,
 * UDP ретранслируется без desync (hev отправляет его в SOCKS5 UDP ASSOCIATE).
 *
 * Наше приложение исключено из туннеля ([Builder.addDisallowedApplication]):
 * opencode, сам прокси и hev живут в одном процессе, и если их трафик завернуть
 * в TUN, получится петля «туннель -> прокси -> туннель».
 */
class VpnTunnelService : VpnService() {
    companion object {
        const val ACTION_START = "org.opencode.mobile.net.VPN_START"
        private const val CHANNEL_ID = "zapret2_vpn"
        private const val CHANNEL_NAME = "Zapret2 VPN"
        private const val NOTIFICATION_ID = 4001
        private const val CONFIG_FILE = "hev-socks5-tunnel.yml"
        private const val LOG_FILE = "hev-socks5-tunnel.log"
        private const val SESSION = "Zapret2 VPN"
        private const val TUN_ADDRESS = "198.18.0.1"
        private const val TUN_PREFIX = 30
        private const val TUN_DNS = "1.1.1.1"
        private const val TUN_MTU = 8500
        private const val LOG_LIMIT = 60
        private const val NATIVE_WATCH_MS = 1000L
        private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss")

        @Volatile
        var running: Boolean = false
            private set

        @Volatile
        var lastError: String? = null
            private set

        private val logs = ArrayDeque<String>()
        private val starting = AtomicBoolean(false)

        data class Status(
            val running: Boolean,
            val lastError: String?,
            val logs: List<String>,
            val stats: List<Long>,
        )

        fun status(): Status {
            val stats =
                if (running) {
                    runCatching { TProxyService.TProxyGetStats().toList() }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }
            return Status(running, lastError, logLines(), stats)
        }

        fun logLines(): List<String> = synchronized(logs) { logs.toList() }

        fun start(context: Context) {
            val intent = Intent(context, VpnTunnelService::class.java).setAction(ACTION_START)
            context.startForegroundService(intent)
        }

        /** Останавливает сервис, если он поднят; onDestroy сам закроет TUN и hev. */
        fun stop(context: Context) {
            context.stopService(Intent(context, VpnTunnelService::class.java))
        }

        internal fun log(message: String) {
            val line = "${timeFormat.format(LocalTime.now())} $message"
            synchronized(logs) {
                logs.addLast(line)
                while (logs.size > LOG_LIMIT) logs.removeFirst()
            }
        }

        internal fun fail(message: String) {
            lastError = message
            log(message)
        }

        /**
         * Нативный вызов через runCatching: если .so нет или JNI не нашёл метод,
         * это LinkageError, а не Exception, и обычный catch его пропустит.
         */
        private fun startNative(
            configPath: String,
            fd: Int,
        ): Boolean =
            runCatching { TProxyService.TProxyStartService(configPath, fd) }
                .onFailure { log("hev: ${it.javaClass.simpleName}: ${it.message}") }
                .getOrDefault(false)

        /**
         * hev крутится в своём потоке и при ошибке конфига/туннеля молча выходит.
         * Тогда TUN остаётся поднятым без читателя и режет телефону сеть — поэтому
         * следим за TProxyIsRunning и при остановке сами закрываем TUN и сервис.
         */
        private fun watchNative(service: VpnTunnelService) {
            while (!service.destroyed && service.running) {
                val slept =
                    try {
                        Thread.sleep(NATIVE_WATCH_MS)
                        true
                    } catch (e: InterruptedException) {
                        log("watch: ${e.message}")
                        Thread.currentThread().interrupt()
                        false
                    }
                if (!slept) return
                val alive = runCatching { TProxyService.TProxyIsRunning() }.getOrDefault(false)
                if (!service.destroyed && service.running && !alive) {
                    fail("hev-socks5-tunnel остановился — VPN снят, сеть возвращена")
                    service.stopNative()
                    service.stopSelf()
                    return
                }
            }
        }
    }

    private var tun: ParcelFileDescriptor? = null

    @Volatile
    private var destroyed = false

    override fun onCreate() {
        super.onCreate()
        destroyed = false
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW),
        )
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        if (intent?.action != ACTION_START) {
            stopSelf()
            return START_NOT_STICKY
        }
        val fgsType =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), fgsType)
        Thread({ startTunnel() }, "zapret2-vpn").start()
        return START_NOT_STICKY
    }

    private fun startTunnel() {
        if (running) {
            log("VPN уже работает")
            return
        }
        if (!starting.compareAndSet(false, true)) {
            log("VPN уже стартует")
            return
        }
        try {
            doStartTunnel()
        } finally {
            starting.set(false)
        }
    }

    private fun doStartTunnel() {
        if (VpnService.prepare(this) != null) {
            abortStart("нет согласия на VPN")
            return
        }
        lastError = null
        log("старт VPN")
        val failure =
            runCatching {
                DesyncProxy.sync(this, startVpn = false)
                if (destroyed) error("сервис остановлен")
                val backend = DesyncProxy.status()
                if (!backend.running) {
                    error("SOCKS5-бэкенд не запустился: ${backend.lastError ?: "порт занят"}")
                }
                val configFile = File(filesDir, CONFIG_FILE)
                configFile.writeText(buildHevConfig(File(filesDir, LOG_FILE)))
                val fd =
                    Builder()
                        .setSession(SESSION)
                        .addAddress(TUN_ADDRESS, TUN_PREFIX)
                        .addRoute("0.0.0.0", 0)
                        .addDnsServer(TUN_DNS)
                        .addDisallowedApplication(packageName)
                        .setMtu(TUN_MTU)
                        .establish()
                if (fd == null) error("establish() вернул null")
                tun = fd
                if (destroyed) error("сервис остановлен")
                if (!startNative(configFile.absolutePath, fd.fd)) {
                    error("hev не запустился (TProxyStartService=false)")
                }
            }.exceptionOrNull()
        if (failure == null) {
            running = true
            log("VPN запущен: TUN + SOCKS5 ${DesyncProxy.HOST}:${DesyncProxy.PORT}")
            Thread({ watchNative(this) }, "zapret2-vpn-watch").start()
        } else {
            abortStart("старт VPN: ${failure.javaClass.simpleName}: ${failure.message}")
        }
    }

    private fun abortStart(message: String) {
        fail(message)
        stopNative()
        if (!destroyed) {
            DesyncProxy.stop()
        }
        stopSelf()
    }

    /**
     * Конфиг hev 2.21.0: тот же SOCKS5, что слушает DesyncProxy, UDP включён.
     * Лог лежит во внутреннем каталоге; кавычки и экранирование — на случай
     * пробела или одинарной кавычки в пути.
     */
    private fun buildHevConfig(logFile: File): String {
        val logPath = logFile.absolutePath.replace("'", "''")
        return """
            tunnel:
              ipv4: 198.18.0.1
              mtu: 8500
              ipv6: 'fc00::1'
            socks5:
              port: ${DesyncProxy.PORT}
              address: 127.0.0.1
              udp: 'udp'
            misc:
              log-file: '$logPath'
              log-level: warn
            """.trimIndent()
    }

    private fun buildNotification(): Notification {
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        val pending =
            launch?.let {
                PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            }
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Zapret2 VPN")
            .setContentText("Туннель через SOCKS5 127.0.0.1:${DesyncProxy.PORT}")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
    }

    /** Гасит hev и TUN; вызывается и при ошибке старта, и в onDestroy. */
    private fun stopNative() {
        running = false
        runCatching { TProxyService.TProxyStopService() }
            .onFailure { log("TProxyStopService: ${it.message}") }
        try {
            tun?.close()
        } catch (e: IOException) {
            log("tun close: ${e.message}")
        }
        tun = null
    }

    /** Система отозвала VPN (другое VPN, ручное отключение) — не держим hev живым. */
    override fun onRevoke() {
        stopNative()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        destroyed = true
        stopNative()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
