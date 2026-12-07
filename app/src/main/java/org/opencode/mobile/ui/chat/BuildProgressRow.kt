package org.opencode.mobile.ui.chat

import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.opencode.mobile.server.BuildProgress

/**
 * Живой прогресс сборок: строка на каждый активный прогон, только пока он идёт.
 *
 * Показываем шаги, а не проценты: «4/7» — это то, что реально известно из API.
 * Счётчик не включает служебные Post-шаги, а под ним видно, что идёт сейчас.
 * Остаток времени — медиана прошлых прогонов, поэтому с «~»: обещать точную
 * минуту тут нечестно.
 */
@Composable
internal fun BuildProgressRows(runs: List<BuildProgress.Run>) {
    runs.forEach { run ->
        Column(Modifier.padding(top = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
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
                    text =
                        when {
                            run.completed -> "готово"
                            run.waitText != null -> "в очереди · ${run.waitText}"
                            run.etaText != null -> "${run.stepsText} · ${run.etaText}"
                            else -> run.stepsText
                        },
                    color = Color(0xFFBDBDBD),
                    fontSize = 11.sp,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
            // Какой шаг идёт сейчас: без него «12/26» выглядит как зависание.
            // Когда все обычные шаги пройдены, а Post-уборка ещё идёт, честно
            // говорим «финализация» вместо пустоты.
            val detail =
                when {
                    run.currentStep != null -> run.currentStep
                    run.waiting -> "ждёт свободный раннер"
                    run.active && run.stepsTotal > 0 && run.stepsDone >= run.stepsTotal -> "финализация"
                    else -> null
                }
            detail?.let {
                Text(
                    text = it,
                    color = Color(0xFF9E9E9E),
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 52.dp, top = 2.dp),
                )
            }
        }
    }
}
