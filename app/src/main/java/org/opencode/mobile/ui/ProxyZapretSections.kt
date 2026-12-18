package org.opencode.mobile.ui

import android.app.Activity
import android.content.Context
import android.net.VpnService
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.opencode.mobile.net.AppHttp
import org.opencode.mobile.net.DesyncProxy
import org.opencode.mobile.net.NetPrefs
import org.opencode.mobile.net.VpnTunnelService
import org.opencode.mobile.net.Zapret2Prefs
import java.net.HttpURLConnection

private const val PROBE_CONNECT_TIMEOUT_MS = 7000
private const val PROBE_READ_TIMEOUT_MS = 7000
private const val STATUS_REFRESH_MS = 1000L
private const val LOG_PREVIEW = 8

@Composable
internal fun ProxySection(context: Context) {
    val scope = rememberCoroutineScope()
    var cfg by remember { mutableStateOf(NetPrefs.load(context)) }
    var host by remember { mutableStateOf(cfg.host) }
    var port by remember { mutableStateOf(cfg.port.toString()) }
    var noProxy by remember { mutableStateOf(cfg.noProxy) }
    var type by remember { mutableStateOf(cfg.type) }
    var check by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }

    fun save(next: NetPrefs.ProxyConfig) {
        cfg = next
        NetPrefs.save(context, next)
    }

    fun build(enabled: Boolean): NetPrefs.ProxyConfig {
        val p = (port.toIntOrNull() ?: NetPrefs.DEFAULT_PORT).coerceIn(1, 65535)
        val nextHost = host.trim().ifBlank { NetPrefs.DEFAULT_HOST }
        return cfg.copy(enabled = enabled, host = nextHost, port = p, noProxy = noProxy.trim(), type = type)
    }

    val status = if (cfg.enabled) "включён (${cfg.type} ${cfg.host}:${cfg.port})" else "выключен (напрямую)"
    InfoRow("Статус", status)
    InfoRow(
        "Зачем",
        "Направляет исходящие HTTP(S) запросы приложения через локальный прокси. " +
            "Полезно когда GitHub/модели рвутся. localhost идёт напрямую.",
    )
    ProxyModeRow(
        cfg.enabled,
        type,
        onEnabled = { save(cfg.copy(enabled = it)) },
        onType = {
            type = it
            save(cfg.copy(type = it))
        },
    )
    Spacer(Modifier.height(6.dp))
    SmallField("Хост (адрес прокси, напр. 127.0.0.1)", host) { host = it }
    SmallField("Порт (напр. 3128)", port) { port = it.filter(Char::isDigit).take(5) }
    SmallField("No-proxy (через запятую: домены/хосты без прокси)", noProxy) { noProxy = it }
    Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        downloadButton("Сохранить") {
            save(build(cfg.enabled))
            Toast.makeText(context, "Прокси сохранён", Toast.LENGTH_SHORT).show()
        }
    }
    downloadButton(if (checking) "Проверяю..." else "Проверить соединение (api.github.com)") {
        if (checking) return@downloadButton
        val testCfg = build(true)
        checking = true
        check = null
        scope.launch {
            check = withContext(Dispatchers.IO) { probeProxy(testCfg) }
            checking = false
        }
    }
    if (check != null) {
        val ok = (check ?: "").startsWith("HTTP")
        InfoRow("Проверка", check ?: "", if (ok) Color(0xFF80CBC4) else Color(0xFFFF6B6B))
    }
    InfoRow(
        "Важно",
        "Это прокси приложения (скачивания/обновления/API). " +
            "Прокси процесса opencode (Ipv4Proxy 127.0.0.1:3128) настраивается отдельно.",
        MoltIdle,
    )
}

@Composable
private fun ProxyModeRow(
    enabled: Boolean,
    type: String,
    onEnabled: (Boolean) -> Unit,
    onType: (String) -> Unit,
) {
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        ToggleChip("Выкл", !enabled) { onEnabled(false) }
        Spacer(Modifier.width(6.dp))
        ToggleChip("Вкл", enabled) { onEnabled(true) }
        Spacer(Modifier.width(10.dp))
        ToggleChip("HTTP", type == NetPrefs.TYPE_HTTP) { onType(NetPrefs.TYPE_HTTP) }
        Spacer(Modifier.width(6.dp))
        ToggleChip("SOCKS", type == NetPrefs.TYPE_SOCKS) { onType(NetPrefs.TYPE_SOCKS) }
    }
}

private fun probeProxy(testCfg: NetPrefs.ProxyConfig): String =
    runCatching {
        val url = java.net.URL("https://api.github.com")
        val proxy = AppHttp.resolveProxy(url, testCfg)
        val conn = if (proxy != null) url.openConnection(proxy) else url.openConnection()
        val c = conn as HttpURLConnection
        c.connectTimeout = PROBE_CONNECT_TIMEOUT_MS
        c.readTimeout = PROBE_READ_TIMEOUT_MS
        c.setRequestProperty("User-Agent", "OpenCodeMobile")
        try {
            "HTTP ${c.responseCode} (${c.responseMessage ?: ""})"
        } finally {
            c.disconnect()
        }
    }.getOrElse { "ошибка: ${it.javaClass.simpleName}: ${it.message}" }

private data class ZapretTextState(
    val ports: String,
    val splitPos: String,
    val ttl: String,
    val fakeSni: String,
    val hostlist: String,
    val onPorts: (String) -> Unit,
    val onSplit: (String) -> Unit,
    val onTtl: (String) -> Unit,
    val onSni: (String) -> Unit,
    val onHost: (String) -> Unit,
)

@Composable
internal fun Zapret2Section(context: Context) {
    var cfg by remember { mutableStateOf(Zapret2Prefs.load(context)) }
    var fakeSni by remember { mutableStateOf(cfg.fakeSni) }
    var hostlist by remember { mutableStateOf(cfg.hostlist) }
    var ports by remember { mutableStateOf(cfg.ports) }
    var splitPos by remember { mutableStateOf(cfg.splitPos.toString()) }
    var ttl by remember { mutableStateOf(cfg.ttl.toString()) }
    var tick by remember { mutableStateOf(0) }

    fun save(next: Zapret2Prefs.Config) {
        cfg = next
        Zapret2Prefs.save(context, next)
        DesyncProxy.sync(context)
    }
    // Согласие Android на VPN спрашивается Activity-интентом: без него
    // VpnService.prepare возвращает отказ и туннель поднять нельзя.
    val vpnConsent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            save(cfg.copy(enabled = true, mode = Zapret2Prefs.MODE_VPN))
        } else {
            Toast.makeText(context, "Без согласия Android VPN не включить", Toast.LENGTH_SHORT).show()
        }
    }
    fun enableVpn() {
        val consent = VpnService.prepare(context)
        if (consent != null) {
            vpnConsent.launch(consent)
        } else {
            save(cfg.copy(enabled = true, mode = Zapret2Prefs.MODE_VPN))
        }
    }
    LaunchedEffect(Unit) {
        while (true) {
            delay(STATUS_REFRESH_MS)
            tick++
        }
    }
    val status = remember(tick, cfg) { DesyncProxy.status() }
    val vpn = remember(tick, cfg) { VpnTunnelService.status() }
    val logTail = remember(tick, cfg) { DesyncProxy.logLines().takeLast(LOG_PREVIEW) }

    ZapretHeader(cfg, status, vpn, { save(it) }, { enableVpn() })
    val state = ZapretTextState(
        ports = ports,
        splitPos = splitPos,
        ttl = ttl,
        fakeSni = fakeSni,
        hostlist = hostlist,
        onPorts = { ports = it },
        onSplit = { splitPos = it.filter(Char::isDigit).take(4) },
        onTtl = { ttl = it.filter(Char::isDigit).take(3) },
        onSni = { fakeSni = it },
        onHost = { hostlist = it },
    )
    ZapretFields(state)
    downloadButton("Сохранить настройки Zapret2") {
        val next = cfg.copy(
            ports = ports.trim(),
            splitPos = splitPos.toIntOrNull() ?: 0,
            ttl = ttl.toIntOrNull() ?: 5,
            fakeSni = fakeSni.trim(),
            hostlist = hostlist.trim(),
        )
        save(next)
        Toast.makeText(context, "Настройки Zapret2 сохранены", Toast.LENGTH_SHORT).show()
    }
    ZapretDetailsRows(cfg, logTail)
}

@Composable
private fun ZapretHeader(
    cfg: Zapret2Prefs.Config,
    status: DesyncProxy.Status,
    vpn: VpnTunnelService.Status,
    save: (Zapret2Prefs.Config) -> Unit,
    onVpn: () -> Unit,
) {
    val vpnMode = cfg.enabled && cfg.mode == Zapret2Prefs.MODE_VPN
    val statusText = when {
        vpnMode && vpn.running -> "VPN работает: системный TUN + SOCKS5 127.0.0.1:3130"
        vpnMode && vpn.lastError != null -> "VPN ошибка: ${vpn.lastError}"
        vpnMode -> "VPN не запущен: ${vpn.lastError ?: "остановлен"}"
        status.running ->
            "работает: 127.0.0.1:3130 (PROXY), соединений: ${status.active}, десинк: ${status.desynced}"
        cfg.enabled && cfg.mode == Zapret2Prefs.MODE_PROXY -> "не запущен: ${status.lastError ?: "остановлен"}"
        else -> "выключен"
    }
    val statusColor = when {
        (vpnMode && vpn.running) || status.running -> Color(0xFF80CBC4)
        vpnMode && vpn.lastError != null -> Color(0xFFFF6B6B)
        cfg.enabled -> Color(0xFFFFC107)
        else -> MoltIdle
    }
    InfoRow("Статус", statusText, statusColor)
    InfoRow(
        "Что это",
        "Zapret2 / обход DPI: локальный userspace-движок режет TLS ClientHello по SNI " +
            "и HTTP-заголовок на две TCP-секции, чтобы DPI не увидел полный SNI " +
            "в первом сегменте. Без root: PROXY охватывает трафик приложения, " +
            "VPN — системный трафик через TUN.",
        MoltIdle,
    )
    InfoRow(
        "Движок",
        "встроен: userspace split-прокси (Kotlin) на 127.0.0.1:3130; для VPN сверху hev-socks5-tunnel " +
            "и системный TUN. Split TLS ClientHello/SNI и HTTP-запроса в обоих режимах.",
        MoltIdle,
    )
    InfoRow("Режим", "выбран «${cfg.mode}»", MoltIdle)
    ZapretModeRow(cfg, vpn, onSave = save, onVpn = onVpn)
    Spacer(Modifier.height(4.dp))
    ToggleRow("HTTP десинхронизация (split для порта 80)", cfg.desyncHttp) { save(cfg.copy(desyncHttp = it)) }
    ToggleRow("HTTPS/TLS десинхронизация (split ClientHello/SNI)", cfg.desyncHttps) {
        save(cfg.copy(desyncHttps = it))
    }
    ToggleRow("QUIC/HTTP3 десинхронизация (не применяется: нужен UDP/VPN)", cfg.desyncQuic) {
        save(cfg.copy(desyncQuic = it))
    }
    ToggleRow("Автозапуск PROXY вместе с приложением", cfg.autoStart) {
        save(cfg.copy(autoStart = it))
    }
    ToggleRow("Лог движка", cfg.logEnabled) { save(cfg.copy(logEnabled = it)) }
}

@Composable
private fun ZapretModeRow(
    cfg: Zapret2Prefs.Config,
    vpn: VpnTunnelService.Status,
    onSave: (Zapret2Prefs.Config) -> Unit,
    onVpn: () -> Unit,
) {
    val vpnMode = cfg.enabled && cfg.mode == Zapret2Prefs.MODE_VPN
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        ToggleChip("Выкл", !cfg.enabled) { onSave(cfg.copy(enabled = false, mode = Zapret2Prefs.MODE_OFF)) }
        Spacer(Modifier.width(6.dp))
        val proxyOn = cfg.enabled && cfg.mode == Zapret2Prefs.MODE_PROXY
        ToggleChip("PROXY", proxyOn) { onSave(cfg.copy(enabled = true, mode = Zapret2Prefs.MODE_PROXY)) }
        Spacer(Modifier.width(6.dp))
        ToggleChip("VPN", vpnMode, onVpn)
    }
    if (vpnMode) {
        val traffic = if (vpn.stats.isEmpty()) "" else ", hev stats: ${vpn.stats.joinToString("/")}"
        InfoRow(
            "VPN сейчас",
            if (vpn.running) "туннель поднят$traffic" else (vpn.lastError ?: "остановлен"),
            if (vpn.running) Color(0xFF80CBC4) else Color(0xFFFFC107),
        )
        val vpnLog = (vpn.logs + DesyncProxy.logLines()).takeLast(LOG_PREVIEW).joinToString("\n")
        InfoRow("VPN лог", vpnLog.ifEmpty { "пока пусто" }, MoltIdle)
    }
}

@Composable
private fun ZapretFields(state: ZapretTextState) {
    SmallField("Порты (через запятую) — какие порты обрабатывать", state.ports, state.onPorts)
    SmallField("Split pos — разрез ClientHello в байтах (0 = авто: внутри SNI)", state.splitPos, state.onSplit)
    SmallField("TTL — лимит hops для fake-пакета (в PROXY не применяется)", state.ttl, state.onTtl)
    SmallField("Fake SNI/host (подмена SNI; в PROXY не применяется)", state.fakeSni, state.onSni)
    SmallField("Hostlist (домены через запятую; пусто = все хосты)", state.hostlist, state.onHost)
}

@Composable
private fun ToggleChip(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    val bg = if (active) MoltAccent.copy(alpha = 0.2f) else MoltChipOff
    val mod = Modifier
        .background(bg, RoundedCornerShape(6.dp))
        .clickable(onClick = onClick)
        .padding(horizontal = 10.dp, vertical = 6.dp)
    Box(mod) {
        Text(
            label,
            color = if (active) MoltAccent else MoltIdle,
            fontSize = BODY,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
        )
    }
}

@Composable
private fun ToggleRow(
    label: String,
    value: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = MoltValue, fontSize = SMALL, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        ToggleChip(if (value) "Вкл" else "Выкл", value) { onChange(!value) }
    }
}

@Composable
private fun SmallField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
) {
    val labelMod = Modifier.padding(top = 6.dp, bottom = 2.dp)
    Text(label, color = MoltIdle, fontSize = TINY, lineHeight = TINY_LINE, modifier = labelMod)
    val boxMod = Modifier
        .fillMaxWidth()
        .background(MoltChipOff, RoundedCornerShape(6.dp))
        .padding(horizontal = 8.dp, vertical = 6.dp)
    Box(boxMod) {
        BasicTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            textStyle = TextStyle(color = MoltValue, fontSize = SMALL),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
