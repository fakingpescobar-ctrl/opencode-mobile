package org.opencode.mobile.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import org.opencode.mobile.net.DesyncProxy
import org.opencode.mobile.net.VpnTunnelService
import org.opencode.mobile.net.Zapret2Prefs

internal fun zapretStatusText(
    cfg: Zapret2Prefs.Config,
    status: DesyncProxy.Status,
    vpn: VpnTunnelService.Status,
): String {
    val vpnMode = cfg.enabled && cfg.mode == Zapret2Prefs.MODE_VPN
    return when {
        vpnMode && vpn.running -> "VPN работает: системный TUN + SOCKS5 127.0.0.1:3130"
        vpnMode && vpn.lastError != null -> "VPN ошибка: ${vpn.lastError}"
        vpnMode -> "VPN не запущен: ${vpn.lastError ?: "остановлен"}"
        status.running ->
            "работает: 127.0.0.1:3130 (PROXY), соединений: ${status.active}, десинк: ${status.desynced}"
        cfg.enabled && cfg.mode == Zapret2Prefs.MODE_PROXY -> "не запущен: ${status.lastError ?: "остановлен"}"
        else -> "выключен"
    }
}

@Composable
internal fun zapretStatusColor(
    cfg: Zapret2Prefs.Config,
    status: DesyncProxy.Status,
    vpn: VpnTunnelService.Status,
): Color {
    val vpnMode = cfg.enabled && cfg.mode == Zapret2Prefs.MODE_VPN
    return when {
        (vpnMode && vpn.running) || status.running -> Color(0xFF80CBC4)
        vpnMode && vpn.lastError != null -> Color(0xFFFF6B6B)
        cfg.enabled -> Color(0xFFFFC107)
        else -> MoltIdle
    }
}

/** Пояснения Zapret2: куда ходит трафик, лог движка и честные ограничения. */
@Composable
internal fun ZapretDetailsRows(
    cfg: Zapret2Prefs.Config,
    logTail: List<String>,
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
