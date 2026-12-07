package org.opencode.mobile.ui.chat

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.opencode.mobile.server.BuildProgress

/**
 * Живой прогресс сборок: строка на каждый активный прогон, только пока он идёт.
 *
 * Показываем шаги, а не проценты: «4/7» — это то, что реально известно из API.
 * Остаток времени — медиана прошлых прогонов, поэтому с «~»: обещать точную
 * минуту тут нечестно.
 */
@Composable
internal fun BuildProgressRows(runs: List<BuildProgress.Run>) {
    runs.forEach { run ->
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
            Text(
                text = run.workflow,
                color = Color(0xFF7BD88F),
                fontSize = 11.sp,
                modifier = Modifier.width(52.dp),
            )
            LinearProgressIndicator(
                progress = { run.progress },
                modifier = Modifier.weight(1f).height(4.dp),
                color = Color(0xFF7BD88F),
                trackColor = Color(0xFF263238),
            )
            Text(
                text = run.etaText?.let { "${run.stepsText} · $it" } ?: run.stepsText,
                color = Color(0xFFBDBDBD),
                fontSize = 11.sp,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}
