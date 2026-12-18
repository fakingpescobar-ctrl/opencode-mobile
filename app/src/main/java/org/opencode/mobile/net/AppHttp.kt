package org.opencode.mobile.net

import android.content.Context
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

/**
 * Единая точка открытия HTTP(S) соединений.
 *
 * - Если прокси включён в [NetPrefs] — используем его.
 * - localhost/127.0.0.1/::1 и no_proxy всегда идут напрямую (иначе сломаем
 *   локальный opencode/memory/ynison health).
 * - Вызовы без Context работают как раньше (напрямую) — для совместимости.
 */
object AppHttp {
    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun open(
        url: URL,
        context: Context? = appContext,
    ): HttpURLConnection {
        val proxy = resolveProxy(url, context)
        return (if (proxy != null) url.openConnection(proxy) else url.openConnection()) as HttpURLConnection
    }

    /**
     * Если Zapret2 включён в режиме PROXY и хост не локальный, весь внешний
     * HTTP(S) приложения идёт через встроенный десинк-прокси. Локальные вызовы
     * (opencode/memory/ynison) остаются напрямую.
     */
    private fun resolveProxy(
        url: URL,
        context: Context?,
    ): Proxy? {
        val zapret = context?.let { runCatching { Zapret2Prefs.load(it) }.getOrNull() }
        val viaZapret =
            zapret != null &&
                zapret.enabled &&
                zapret.mode == Zapret2Prefs.MODE_PROXY &&
                !isLocalHost(url.host)
        if (viaZapret) return Proxy(Proxy.Type.HTTP, InetSocketAddress(DesyncProxy.HOST, DesyncProxy.PORT))
        val cfg = context?.let { runCatching { NetPrefs.load(it) }.getOrNull() }
        return resolveProxy(url, cfg)
    }

    private fun isLocalHost(host: String): Boolean {
        val h = host.lowercase()
        return h == "localhost" || h == "127.0.0.1" || h == "::1" || h == "0.0.0.0"
    }

    fun open(
        urlString: String,
        context: Context? = appContext,
    ): HttpURLConnection = open(URL(urlString), context)

    internal fun resolveProxy(
        url: URL,
        config: NetPrefs.ProxyConfig?,
    ): Proxy? {
        val safe = config ?: return null
        val usable = safe.enabled && safe.isValid() && !NetPrefs.shouldBypass(url.host, safe)
        return if (usable) {
            val type = if (safe.type == NetPrefs.TYPE_SOCKS) Proxy.Type.SOCKS else Proxy.Type.HTTP
            Proxy(type, InetSocketAddress(safe.host.trim(), safe.port))
        } else {
            null
        }
    }
}
