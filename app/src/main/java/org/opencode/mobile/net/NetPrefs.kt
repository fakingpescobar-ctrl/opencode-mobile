package org.opencode.mobile.net

import android.content.Context

/**
 * Настройки локального прокси для исходящих HTTP(S) запросов приложения.
 *
 * Храним в SharedPreferences (без секретов в логах). По умолчанию выключено,
 * чтобы ничего не менялось для пользователей без прокси.
 */
object NetPrefs {
    private const val PREFS = "network_proxy"
    private const val KEY_ENABLED = "proxy_enabled"
    private const val KEY_TYPE = "proxy_type" // HTTP | SOCKS
    private const val KEY_HOST = "proxy_host"
    private const val KEY_PORT = "proxy_port"
    private const val KEY_NO_PROXY = "no_proxy" // csv: localhost,127.0.0.1,::1
    private const val PORT_MIN = 1
    private const val PORT_MAX = 65535

    const val TYPE_HTTP = "HTTP"
    const val TYPE_SOCKS = "SOCKS"
    const val DEFAULT_HOST = "127.0.0.1"
    const val DEFAULT_PORT = 3128
    const val DEFAULT_NO_PROXY = "localhost,127.0.0.1,::1"

    data class ProxyConfig(
        val enabled: Boolean = false,
        val type: String = TYPE_HTTP,
        val host: String = DEFAULT_HOST,
        val port: Int = DEFAULT_PORT,
        val noProxy: String = DEFAULT_NO_PROXY,
    ) {
        fun isValid(): Boolean {
            val portOk = port in PORT_MIN..PORT_MAX
            val typeOk = type == TYPE_HTTP || type == TYPE_SOCKS
            return host.isNotBlank() && portOk && typeOk
        }
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(context: Context): ProxyConfig {
        val p = prefs(context)
        val port = p.getInt(KEY_PORT, DEFAULT_PORT)
        return ProxyConfig(
            enabled = p.getBoolean(KEY_ENABLED, false),
            type = p.getString(KEY_TYPE, TYPE_HTTP) ?: TYPE_HTTP,
            host = p.getString(KEY_HOST, DEFAULT_HOST) ?: DEFAULT_HOST,
            port = port,
            noProxy = p.getString(KEY_NO_PROXY, DEFAULT_NO_PROXY) ?: DEFAULT_NO_PROXY,
        )
    }

    fun save(
        context: Context,
        config: ProxyConfig,
    ) {
        prefs(context)
            .edit()
            .putBoolean(KEY_ENABLED, config.enabled)
            .putString(KEY_TYPE, config.type)
            .putString(KEY_HOST, config.host.trim())
            .putInt(KEY_PORT, config.port)
            .putString(KEY_NO_PROXY, config.noProxy.trim())
            .apply()
    }

    fun shouldBypass(
        host: String?,
        config: ProxyConfig,
    ): Boolean {
        val h = host?.lowercase()?.trim().orEmpty()
        val tokens =
            config.noProxy
                .split(',')
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
        val local = h.isEmpty() || isLocalHost(h)
        return local || tokens.any { token -> matchesToken(h, token) }
    }

    private fun isLocalHost(host: String): Boolean = host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "0.0.0.0"

    private fun matchesToken(
        host: String,
        token: String,
    ): Boolean {
        val wildcard = token.startsWith("*.") && host.endsWith(token.removePrefix("*"))
        return token == host || wildcard || host.endsWith(".$token")
    }
}
