@file:Suppress("MatchingDeclarationName") // файл назван по ленте (ChatFeed), а не по её
// состоянию: главное здесь — composable, ChatFeedState только его вход.

package org.opencode.mobile.ui.chat

import android.content.Context
import android.util.Log
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import org.opencode.mobile.ui.ChatMsg
import org.opencode.mobile.ui.ChatNotice
import org.opencode.mobile.ui.ChatSnapshot
import org.opencode.mobile.ui.EmptyChatArt

/**
 * Всё, что лента берёт из состояния экрана.
 *
 * Отдельным объектом, а не шестью параметрами: список сообщений, снимок сессии и
 * оформление меняются вместе, и по отдельности они ничего не значат.
 */
internal data class ChatFeedState(
    val messages: List<ChatMsg>,
    val snapshot: ChatSnapshot?,
    val noticeLatch: ChatNotice?,
    val modelFont: FontFamily,
    val modelColor: Color,
    val typingKey: String?,
    /**
     * Единственное, чем лента пишет наружу: гасит ключ печати после того, как
     * последняя реплика напечаталась. Ключ живёт в экране, потому что переживает
     * пересборку ленты при каждом опросе сервера.
     */
    val onTyped: (String) -> Unit,
)

// Лента чата: пустая картинка, сообщения, строка «думаю», живой чип инструмента
// и плашка отказа. Всё, что растёт вниз и скроллится, — здесь; шапка, поле ввода
// и панели живут снаружи и не перерисовываются от новых сообщений.
//
// modifier приходит от вызывающего, потому что weight(1f) задаётся в родительской
// Column: без гибкого ребёнка колонка сжимается до содержимого и поле ввода
// уезжает вверх — так и было в новой или очищенной сессии.
@Composable
internal fun ChatFeed(
    state: ChatFeedState,
    listState: LazyListState,
    modifier: Modifier = Modifier,
    onAbortDead: (String) -> Unit = {},
    onResetDead: (String) -> Unit = {},
) {
    val context = LocalContext.current
    // The empty-state art fades out on the first message instead of blinking off.
    // It is driven here rather than inside the branch that draws it, because a
    // branch flip cannot be animated.
    val emptyAlpha by animateFloatAsState(
        targetValue = if (state.messages.isEmpty()) 1f else 0f,
        animationSpec = tween(durationMillis = 450),
        label = "empty-art",
    )
    LaunchedEffect(state.messages.size, state.snapshot?.thinking, state.snapshot?.liveTool) {
        Log.d(
            "ChatOverlay",
            "RENDER msgs=${state.messages.size} thinking=${state.snapshot?.thinking} " +
                "live=${state.snapshot?.liveTool?.name}",
        )
    }
    // The octopus is composed even while the feed has messages, so it can fade out
    // instead of blinking off. It sits under the feed.
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        EmptyChatArt(alpha = emptyAlpha)
        if (state.messages.isNotEmpty()) {
            LazyColumn(
                state = listState,
                modifier =
                    Modifier
                        .fillMaxSize()
                        .padding(top = 6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                feedItems(state, context, onAbortDead, onResetDead)
            }
        }
    }
}

// Строки ленты. Вынесено из ChatFeed, потому что всё это — один LazyListScope:
// сам composable остаётся про картинку и скролл, а состав ленты читается отдельно.
private fun LazyListScope.feedItems(
    state: ChatFeedState,
    context: Context,
    onAbortDead: (String) -> Unit,
    onResetDead: (String) -> Unit,
) {
    val msgs = state.messages
    // Печатать можно последний непустой ответ ассистента, а не последнюю строку
    // ленты: после ответа сервер вставляет пустой tool-шаг, и от условия
    // `idx == lastIndex` печать гасла на середине, а когда шаг исчезал —
    // начиналась заново с начала (найдено аудитом 10.12).
    val printableIdx = printableAnswerIndex(msgs)
    // Ключ — id сообщения сервера, а не позиция. С позиционным ключом слот
    // строки «переезжает» при любом сдвиге ленты, а лента сдвигается постоянно:
    // пустой tool-шаг вставляется и исчезает, последние 50 реплик вытесняют
    // старые. Вместе со слотом сбрасывался `remember` печати, и последняя
    // реплика печаталась заново с начала (замечено 10.12).
    //
    // Ключ из контента крашил LazyColumn (`Key … was already used`) на
    // дубликатах вроде дважды отправленного «Стой». Поэтому у серверных реплик —
    // их уникальный id, у добавленных клиентом (id пустой) — индекс: он в
    // пределах одного кадра уникален, а такие строки не печатаются.
    itemsIndexed(msgs, key = { idx, m -> m.id.ifBlank { "local:$idx" } }) { idx, m ->
        // Печать — только последнему непустому ответу модели и только один раз на
        // его текст. Ключ гасится в onTyped: иначе каждая пересборка ленты
        // (опрос сервера каждые доли секунды) начинала бы печать заново, а
        // возврат в чат перепечатывал бы всю историю. Пустой live-шаг с одними
        // вызовами инструментов в ленте есть, но печатать в нём нечего —
        // поэтому смотрим на последний непустой ответ, а не на последнюю строку.
        val printable = idx == printableIdx
        MessageRow(
            m,
            state.snapshot?.modelName ?: "Модель",
            state.modelFont,
            state.modelColor,
            onTyped =
                if (printable && state.typingKey != typedKeyOf(m)) {
                    { state.onTyped(typedKeyOf(m)) }
                } else {
                    null
                },
        )
    }
    if (state.snapshot?.thinking == true) {
        val snap = requireNotNull(state.snapshot)
        item(key = if (snap.stalled) "stalled" else "thinking") {
            when {
                snap.stalledDead ->
                    DeadRow(
                        onAbort = { snap.activeId?.let(onAbortDead) },
                        onReset = { snap.activeId?.let(onResetDead) },
                    )
                snap.stalled -> StalledRow()
                else -> ThinkingRow()
            }
        }
        // Живой чип «какой тул выполняет модель» — поверх индикатора думания.
        // Ключ не включает detail: сервер обновляет его на каждом тике, и от
        // хеша в ключе строка пересоздавалась целиком — чип мерцал, терял
        // анимацию. Имя тула за ход не меняется, поэтому ключ стабилен, а текст
        // detail обновляется обычной рекомпозицией.
        snap.liveTool?.let { t ->
            item(key = "livetool_${t.name}") {
                LiveToolRow(t)
            }
        }
    }
    // Работающие сабагенты: по одной строке на сессию, под «Модель думает…».
    // Их сообщения в ленту не приходят — только этот честный индикатор.
    // Блок вне thinking: сабагент может ещё считать, когда родитель уже снял
    // думание, а пропадать индикатор до его завершения не должен.
    subagentRows(state.snapshot?.subagents.orEmpty())
    // Причина отказа сервера (квота/ретрай) — всегда последняя строка,
    // чтобы её не съедал автоскролл вниз и она читалась как вывод.
    // Рендерим защёлку: плашка должна висеть, пока сервер держит
    // ту же причину, даже если конкретный тик опроса её не увидел.
    (state.noticeLatch ?: state.snapshot?.notice)?.let { n ->
        item(key = "notice_${n.title}_${n.attempt}") {
            NoticeRow(n, context)
        }
    }
}

/** Отдельная функция, чтобы не раздувать циклом сложность составления ленты. */
private fun LazyListScope.subagentRows(subagents: List<SubagentWork>) {
    for (sub in subagents) {
        item(key = "subagent_${sub.id}") {
            SubagentRow(sub)
        }
    }
}

/**
 * Последний завершённый ответ в ленте: индекс и устойчивый ключ.
 *
 * Индекс нужен, чтобы дождаться фактической отрисовки в viewport, ключ — чтобы
 * не уведомлять про один ответ дважды. Признаком «уже показали» индекс быть не
 * может: лента обрезается до MAX_SHOWN, и после 120 сообщений последний ответ
 * навсегда остаётся на индексе 119 — сравнение индексов отключало вибрацию и
 * звук до перезапуска приложения (найдено аудитом 07.12).
 */
internal data class LastAnswer(
    val index: Int,
    val key: String,
)

internal fun lastAnswerOf(messages: List<ChatMsg>): LastAnswer? {
    val idx = messages.indexOfLast { it.role == "assistant" && it.text.isNotBlank() && it.notice == null }
    if (idx < 0) return null
    return LastAnswer(idx, typedKeyOf(messages[idx]))
}

/**
 * Индекс реплики, которую лента ещё может печатать, или -1.
 *
 * Это последний непустой ответ ассистента, если после него нет ничего, кроме
 * пустых live-шагов. Сравнение с `lastIndex` не годится: пока ответ жив,
 * сервер держит в ленте пустой шаг с вызовами инструментов, и от такого
 * условия печать гасла на середине, а когда шаг исчезал — начиналась заново
 * (найдено аудитом 10.12).
 */
internal fun printableAnswerIndex(messages: List<ChatMsg>): Int {
    val answer = messages.indexOfLast { it.role == "assistant" && it.text.isNotBlank() }
    if (answer < 0) return -1
    // После ответа допустимы только пустые live-шаги. Своя реплика или ошибка
    // сервера отменяют печать: иначе при открытии чата с историей последний
    // ответ начинал печататься заново.
    val onlyEmptySteps = messages.drop(answer + 1).all { it.role == "assistant" && it.text.isBlank() }
    return if (onlyEmptySteps) answer else -1
}
