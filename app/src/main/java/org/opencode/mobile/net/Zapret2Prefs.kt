package org.opencode.mobile.net

import android.content.Context

/**
 * Настройки Zapret2 (каркас интеграции).
 *
 * Движок nfqws2/zapret2 пока не встроен в APK: настройки сохраняются и
 * показываются честно. Реальное применение появится в фазах 3-5 (см.
 * MOBILE_AGENT/ZAPRET2_INTEGRATION.md).
 */
object Zapret2Prefs {
    private const val PREFS = "zapret2"
    private const val DEFAULT_SPLIT_POS = 2
    private const val DEFAULT_TTL = 5

    const val MODE_OFF = "OFF"
    const val MODE_PROXY = "PROXY" // локальный прокси/endpoint (MVP)
    const val MODE_VPN = "VPN"     // VpnService (полный охват, позже)

    data class Config(
        val enabled: Boolean = false,
        val mode: String = MODE_OFF,
        val profile: String = "default",
        val desyncHttp: Boolean = true,
        val desyncHttps: Boolean = true,
        val desyncQuic: Boolean = false,
        val splitPos: Int = DEFAULT_SPLIT_POS,
        val ttl: Int = DEFAULT_TTL,
        val fakeSni: String = "",
        val hostlist: String = "",
        val ports: String = "80,443",
        val autoStart: Boolean = false,
        val logEnabled: Boolean = true,
    )

    private fun p(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(context: Context): Config {
        val sp = p(context)
        return Config(
            enabled = sp.getBoolean("enabled", false),
            mode = sp.getString("mode", MODE_OFF) ?: MODE_OFF,
            profile = sp.getString("profile", "default") ?: "default",
            desyncHttp = sp.getBoolean("desync_http", true),
            desyncHttps = sp.getBoolean("desync_https", true),
            desyncQuic = sp.getBoolean("desync_quic", false),
            splitPos = sp.getInt("split_pos", DEFAULT_SPLIT_POS),
            ttl = sp.getInt("ttl", DEFAULT_TTL),
            fakeSni = sp.getString("fake_sni", "") ?: "",
            hostlist = sp.getString("hostlist", "") ?: "",
            ports = sp.getString("ports", "80,443") ?: "80,443",
            autoStart = sp.getBoolean("auto_start", false),
            logEnabled = sp.getBoolean("log_enabled", true),
        )
    }

    fun save(context: Context, c: Config) {
        p(context).edit()
            .putBoolean("enabled", c.enabled)
            .putString("mode", c.mode)
            .putString("profile", c.profile)
            .putBoolean("desync_http", c.desyncHttp)
            .putBoolean("desync_https", c.desyncHttps)
            .putBoolean("desync_quic", c.desyncQuic)
            .putInt("split_pos", c.splitPos)
            .putInt("ttl", c.ttl)
            .putString("fake_sni", c.fakeSni)
            .putString("hostlist", c.hostlist)
            .putString("ports", c.ports)
            .putBoolean("auto_start", c.autoStart)
            .putBoolean("log_enabled", c.logEnabled)
            .apply()
    }
}
