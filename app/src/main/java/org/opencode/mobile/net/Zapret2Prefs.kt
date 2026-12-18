package org.opencode.mobile.net

import android.content.Context

/**
 * Настройки обхода DPI (Zapret2).
 *
 * Важно: на non-root Android нельзя делать настоящий NFQUEUE/nfqws2.
 * Поэтому "включено" здесь означает локальный userspace-режим: PROXY поднимает
 * встроенный split-прокси [DesyncProxy] (127.0.0.1:3130), а VPN заворачивает
 * системный трафик в TUN и гонит его через тот же SOCKS5-бэкенд
 * ([VpnTunnelService] + hev-socks5-tunnel).
 */
object Zapret2Prefs {
    private const val PREFS = "zapret2_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_MODE = "mode" // off|proxy|vpn
    private const val KEY_DESYNC_HTTP = "desync_http"
    private const val KEY_DESYNC_HTTPS = "desync_https"
    private const val KEY_DESYNC_QUIC = "desync_quic"
    private const val KEY_PORTS = "ports" // csv, e.g. 80,443
    private const val KEY_HOSTLIST = "hostlist" // csv domains or empty = default
    private const val KEY_SPLIT_POS = "split_pos"
    private const val KEY_TTL = "ttl"
    private const val KEY_FAKE_SNI = "fake_sni"
    private const val KEY_AUTO_START = "auto_start"
    private const val KEY_LOG = "log"

    const val MODE_OFF = "off"
    const val MODE_PROXY = "proxy" // локальный десинк-прокси (без root)
    const val MODE_VPN = "vpn" // системный TUN через VpnService + SOCKS5-бэкенд
    private const val DEFAULT_TTL = 5

    data class Config(
        val enabled: Boolean = false,
        val mode: String = MODE_OFF,
        val desyncHttp: Boolean = true,
        val desyncHttps: Boolean = true,
        val desyncQuic: Boolean = false,
        val ports: String = "80,443",
        val hostlist: String = "",
        val splitPos: Int = 0, // 0 = авто: разрез внутри имени SNI; >0 = фиксированный байт ClientHello
        val ttl: Int = DEFAULT_TTL,
        val fakeSni: String = "",
        val autoStart: Boolean = false,
        val logEnabled: Boolean = false,
    )

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(context: Context): Config {
        val p = prefs(context)
        return Config(
            enabled = p.getBoolean(KEY_ENABLED, false),
            mode = p.getString(KEY_MODE, MODE_OFF) ?: MODE_OFF,
            desyncHttp = p.getBoolean(KEY_DESYNC_HTTP, true),
            desyncHttps = p.getBoolean(KEY_DESYNC_HTTPS, true),
            desyncQuic = p.getBoolean(KEY_DESYNC_QUIC, false),
            ports = p.getString(KEY_PORTS, "80,443") ?: "80,443",
            hostlist = p.getString(KEY_HOSTLIST, "") ?: "",
            splitPos = p.getInt(KEY_SPLIT_POS, 0),
            ttl = p.getInt(KEY_TTL, DEFAULT_TTL),
            fakeSni = p.getString(KEY_FAKE_SNI, "") ?: "",
            autoStart = p.getBoolean(KEY_AUTO_START, false),
            logEnabled = p.getBoolean(KEY_LOG, false),
        )
    }

    fun save(
        context: Context,
        config: Config,
    ) {
        prefs(context)
            .edit()
            .putBoolean(KEY_ENABLED, config.enabled)
            .putString(KEY_MODE, config.mode)
            .putBoolean(KEY_DESYNC_HTTP, config.desyncHttp)
            .putBoolean(KEY_DESYNC_HTTPS, config.desyncHttps)
            .putBoolean(KEY_DESYNC_QUIC, config.desyncQuic)
            .putString(KEY_PORTS, config.ports)
            .putString(KEY_HOSTLIST, config.hostlist)
            .putInt(KEY_SPLIT_POS, config.splitPos)
            .putInt(KEY_TTL, config.ttl)
            .putString(KEY_FAKE_SNI, config.fakeSni)
            .putBoolean(KEY_AUTO_START, config.autoStart)
            .putBoolean(KEY_LOG, config.logEnabled)
            .apply()
    }
}
