package org.opencode.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.opencode.mobile.server.PlusVibeBalance
import org.opencode.mobile.server.PlusVibeLimits
import java.util.Locale

private const val DATE_LENGTH = 10
private const val DATE_PARTS = 3

/** Денежная строка без валюты: точка-разделитель, без локали устройства. */
internal fun amountText(value: Double): String = String.format(Locale.US, "%.2f", value)

/** Цена в рублях: `/usage` отдаёт цену именно в RUB. */
internal fun rubText(value: Double): String = "${amountText(value)} ₽"

/** `2027-01-17T…` → `17.01.2027`; незнакомый формат остаётся как был. */
internal fun shortDate(iso: String): String {
    val date = iso.take(DATE_LENGTH)
    val parts = date.split('-')
    return if (parts.size == DATE_PARTS) "${parts[2]}.${parts[1]}.${parts[0]}" else date
}

/** Тёмная карточка с заголовком-капсом — общий контейнер экрана статистики. */
@Composable
internal fun StatsCard(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(bottom = 10.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF191919))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(
            title,
            color = Color(0xFF8A8A8A),
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp,
        )
        Spacer(Modifier.height(6.dp))
        content()
    }
}

/** Главное число экрана: баланс крупно и бонусный грант под ним. */
@Composable
internal fun PlusVibeBalanceCard(balance: PlusVibeBalance?) {
    StatsCard("БАЛАНС") {
        Text(
            text = balance?.let { "${amountText(it.balance)} ${it.currency}" } ?: "…",
            color = Color(0xFF7BD88F),
            fontSize = 32.sp,
            fontWeight = FontWeight.Black,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
        )
        if (balance != null) {
            val currency = balance.currency
            Text(
                "израсходовано: ${balance.spent?.let { "${amountText(it)} $currency" } ?: "—"}",
                color = Color(0xFFBDBDBD),
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 4.dp),
            )
            Text(
                "бонус: ${balance.bonusTotal?.let { "${amountText(it)} $currency" } ?: "—"}" +
                    " · до ${balance.bonusExpiresAt?.let(::shortDate) ?: "—"}",
                color = Color(0xFF9A9A9A),
                fontSize = 11.sp,
            )
        }
    }
}

/** Лимиты подписки: три потолка, отсутствующий честно показан прочерком. */
@Composable
internal fun PlusVibeLimitsCard(limits: PlusVibeLimits?) {
    StatsCard("ЛИМИТЫ") {
        LimitRow("мягкий", limits?.softLimitUsd)
        LimitRow("жёсткий", limits?.hardLimitUsd)
        LimitRow("системный", limits?.systemHardLimitUsd)
        if (limits == null) {
            Text("лимиты не загружены", color = Color(0xFF8A8A8A), fontSize = 11.sp)
        }
    }
}

@Composable
private fun LimitRow(
    label: String,
    value: Double?,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            color = Color(0xFF8A8A8A),
            fontSize = 11.sp,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value?.let { "\$${amountText(it)}" } ?: "—",
            color = if (value == null) Color(0xFF8A8A8A) else Color(0xFFE0E0E0),
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}
