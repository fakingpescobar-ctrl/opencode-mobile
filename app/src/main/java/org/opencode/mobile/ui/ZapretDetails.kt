package org.opencode.mobile.ui

import androidx.compose.runtime.Composable
import org.opencode.mobile.net.Zapret2Prefs

/** Пояснения Zapret2: куда ходит трафик, лог движка и честные ограничения. */
@Composable
internal fun ZapretDetailsRows(
    cfg: Zapret2Prefs.Config,
    logTail: String,
) {
    InfoRow(
        "Адрес прокси",
        "127.0.0.1:3130 — один и тот же движок для PROXY (HTTP CONNECT/HTTP) и VPN (SOCKS5). " +
            "В PROXY внешние HTTP-запросы приложения идут через него автоматически, " +
            "локальные — напрямую.",
        MoltIdle,
    )
    if (cfg.logEnabled) {
        InfoRow("Лог движка", logTail.joinToString("\n").ifEmpty { "пока пусто" }, MoltIdle)
    }
    InfoRow(
        "Ограничения",
        "Split TLS ClientHello/SNI и HTTP-заголовка работает в обоих режимах. " +
            "В VPN системный TUN гонит TCP/UDP через локальный SOCKS5: TLS режется, " +
            "UDP идёт без desync, QUIC/fake/TTL не применяются. " +
            "Наше приложение исключено из туннеля, чтобы не было петли. " +
            "NFQUEUE/iptables без root недоступны, профили могут устаревать " +
            "под DPI провайдера.",
        MoltIdle,
    )
}
