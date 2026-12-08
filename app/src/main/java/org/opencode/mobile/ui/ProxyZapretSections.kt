package org.opencode.mobile.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.opencode.mobile.net.AppHttp
import org.opencode.mobile.net.NetPrefs
import org.opencode.mobile.net.Zapret2Prefs
import org.opencode.mobile.ui.theme.MoltAccent
import org.opencode.mobile.ui.theme.MoltChipOff
import org.opencode.mobile.ui.theme.MoltIdle
import org.opencode.mobile.ui.theme.MoltValue
import java.net.HttpURLConnection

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

    val status =
        if (cfg.enabled) {
            "включён (${cfg.type} ${cfg.host}:${cfg.port})"
        } else {
            "выключен (напрямую)"
        }
    InfoRow("Статус", status)
    InfoRow(
        "Зачем",
        "Направляет исходящие HTTP(S) запросы приложения через локальный прокси. " +
            "Полезно когда GitHub/модели рвутся. " +
            "localhost (opencode/memory/ynison) всегда идёт напрямую.",
    )
    Row(
        Modifier.fillMaxWidth().padding(top = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ToggleChip("Выкл", !cfg.enabled) { save(cfg.copy(enabled = false)) }
        Spacer(Modifier.width(6.dp))
        ToggleChip("Вкл", cfg.enabled) { save(cfg.copy(enabled = true)) }
        Spacer(Modifier.width(10.dp))
        ToggleChip("HTTP", type == NetPrefs.TYPE_HTTP) {
            type = NetPrefs.TYPE_HTTP
            save(cfg.copy(type = type))
        }
        Spacer(Modifier.width(6.dp))
        ToggleChip("SOCKS", type == NetPrefs.TYPE_SOCKS) {
            type = NetPrefs.TYPE_SOCKS
            save(cfg.copy(type = type))
        }
    }
    Spacer(Modifier.height(6.dp))
    SmallField("Хост (адрес прокси, напр. 127.0.0.1)", host) { host = it }
    SmallField("Порт (напр. 3128)", port) { port = it.filter { c -> c.isDigit() }.take(5) }
    SmallField("No-proxy (через запятую: домены/хосты без прокси)", noProxy) { noProxy = it }
    Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        downloadButton("Сохранить") {
            val p = port.toIntOrNull() ?: NetPrefs.DEFAULT_PORT
            val nextHost = host.trim().ifBlank { NetPrefs.DEFAULT_HOST }
            save(
                cfg.copy(
                    host = nextHost,
                    port = p.coerceIn(1, 65535),
                    noProxy = noProxy.trim(),
                    type = type,
                ),
            )
            Toast.makeText(context, "Прокси сохранён", Toast.LENGTH_SHORT).show()
        }
    }
    downloadButton(if (checking) "Проверяю..." else "Проверить соединение (api.github.com)") {
        if (checking) return@downloadButton
        val p = port.toIntOrNull() ?: NetPrefs.DEFAULT_PORT
        val testCfg =
            cfg.copy(
                enabled = true,
                host = host.trim().ifBlank { NetPrefs.DEFAULT_HOST },
                port = p.coerceIn(1, 65535),
                noProxy = noProxy.trim(),
                type = type,
            )
        checking = true
        check = null
        scope.launch {
            val res =
                withContext(Dispatchers.IO) {
                    runCatching {
                        val proxy = AppHttp.resolveProxy(java.net.URL("https://api.github.com"), testCfg)
                        val c =
                            (
                                if (proxy != null) {
                                    java.net.URL("https://api.github.com").openConnection(proxy)
                                } else {
                                    java.net.URL("https://api.github.com").openConnection()
                                }
                            ) as HttpURLConnection
                        c.connectTimeout = 7000
                        c.readTimeout = 7000
                        c.setRequestProperty("User-Agent", "OpenCodeMobile")
                        try {
                            val code = c.responseCode
                            "HTTP $code (${c.responseMessage ?: ""})"
                        } finally {
                            c.disconnect()
                        }
                    }.getOrElse { "ошибка: ${it.javaClass.simpleName}: ${it.message}" }
                }
            check = res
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
internal fun Zapret2Section(context: Context) {
    var cfg by remember { mutableStateOf(Zapret2Prefs.load(context)) }
    var fakeSni by remember { mutableStateOf(cfg.fakeSni) }
    var hostlist by remember { mutableStateOf(cfg.hostlist) }
    var ports by remember { mutableStateOf(cfg.ports) }
    var splitPos by remember { mutableStateOf(cfg.splitPos.toString()) }
    var ttl by remember { mutableStateOf(cfg.ttl.toString()) }

    fun save(next: Zapret2Prefs.Config) {
        cfg = next
        Zapret2Prefs.save(context, next)
    }

    InfoRow("Статус", if (cfg.enabled) "включён (режим ${cfg.mode})" else "выключен")
    InfoRow(
        "Что это",
        "Zapret2 — обход DPI (глубокой инспекции пакетов): помогает когда сайты/сервисы " +
            "режутся по SNI/сигнатурам. На non-root Android полный NFQUEUE-режим невозможен; " +
            "реальный движок будет встроен поэтапно (proxy/VPN).",
        MoltIdle,
    )
    InfoRow(
        "Движок",
        "не встроен в эту сборку (каркас настроек готов). " +
            "Применение — после интеграции движка (см. MOBILE_AGENT/ZAPRET2_INTEGRATION.md).",
        Color(0xFFFFC107),
    )

    Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        ToggleChip("Выкл", !cfg.enabled) { save(cfg.copy(enabled = false, mode = Zapret2Prefs.MODE_OFF)) }
        Spacer(Modifier.width(6.dp))
        ToggleChip("PROXY", cfg.enabled && cfg.mode == Zapret2Prefs.MODE_PROXY) {
            save(cfg.copy(enabled = true, mode = Zapret2Prefs.MODE_PROXY))
        }
        Spacer(Modifier.width(6.dp))
        ToggleChip("VPN (позже)", cfg.enabled && cfg.mode == Zapret2Prefs.MODE_VPN) {
            save(cfg.copy(enabled = true, mode = Zapret2Prefs.MODE_VPN))
        }
    }
    Spacer(Modifier.height(6.dp))
    InfoRow(
        "Режим PROXY",
        "Локальный десинк-прокси для трафика приложения. Работает без root; покрывает то, что идёт через прокси.",
        MoltIdle,
    )
    InfoRow(
        "Режим VPN",
        "VpnService + локальный движок (системный охват). Нужен отдельный этап; конфликтует с другим VPN. Без root.",
        MoltIdle,
    )

    Spacer(Modifier.height(4.dp))
    ToggleRow("HTTP десинхронизация (split/fake для порта 80)", cfg.desyncHttp) {
        save(cfg.copy(desyncHttp = it))
    }
    ToggleRow("HTTPS/TLS десинхронизация (split ClientHello/SNI)", cfg.desyncHttps) {
        save(cfg.copy(desyncHttps = it))
    }
    ToggleRow("QUIC/HTTP3 десинхронизация (эксперимент)", cfg.desyncQuic) {
        save(cfg.copy(desyncQuic = it))
    }
    ToggleRow("Автозапуск вместе с приложением (когда движок будет встроен)", cfg.autoStart) {
        save(cfg.copy(autoStart = it))
    }
    ToggleRow("Лог движка", cfg.logEnabled) { save(cfg.copy(logEnabled = it)) }

    SmallField("Порты (через запятую) — какие порты обрабатывать", ports) { ports = it }
    SmallField("Split pos — позиция разреза пакета (байт), влияет на обход SNI-DPI", splitPos) {
        splitPos = it.filter { c -> c.isDigit() }.take(4)
    }
    SmallField("TTL — лимит hops для fake-пакета (только где поддерживается)", ttl) {
        ttl = it.filter { c -> c.isDigit() }.take(3)
    }
    SmallField("Fake SNI/host (подмена SNI для фейка, опционально)", fakeSni) { fakeSni = it }
    SmallField("Hostlist (домены через запятую; пусто = по умолчанию)", hostlist) { hostlist = it }

    downloadButton("Сохранить настройки Zapret2") {
        save(
            cfg.copy(
                ports = ports.trim(),
                splitPos = splitPos.toIntOrNull() ?: 2,
                ttl = ttl.toIntOrNull() ?: 5,
                fakeSni = fakeSni.trim(),
                hostlist = hostlist.trim(),
            ),
        )
        Toast.makeText(context, "Настройки Zapret2 сохранены", Toast.LENGTH_SHORT).show()
    }
    InfoRow(
        "Ограничения",
        "NFQUEUE/iptables без root недоступны. Fake/raw-пакеты ограничены. " +
            "Профили могут устаревать под DPI провайдера. Включать осознанно.",
        MoltIdle,
    )
}

@Composable
private fun ToggleChip(label: String, active: Boolean, onClick: () -> Unit) {
    val bg = if (active) MoltAccent.copy(alpha = 0.2f) else MoltChipOff
    Box(
        Modifier
            .background(bg, RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Text(
            label,
            color = if (active) MoltAccent else MoltIdle,
            fontSize = BODY,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
        )
    }
}

@Composable
private fun ToggleRow(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = MoltValue, fontSize = SMALL, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        ToggleChip(if (value) "Вкл" else "Выкл", value) { onChange(!value) }
    }
}

@Composable
private fun SmallField(label: String, value: String, onChange: (String) -> Unit) {
    Text(
        label,
        color = MoltIdle,
        fontSize = TINY,
        lineHeight = TINY_LINE,
        modifier = Modifier.padding(top = 6.dp, bottom = 2.dp),
    )
    Box(
        Modifier
            .fillMaxWidth()
            .background(MoltChipOff, RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        BasicTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            textStyle = TextStyle(color = MoltValue, fontSize = SMALL),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
