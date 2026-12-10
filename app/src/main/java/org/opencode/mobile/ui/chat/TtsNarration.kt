package org.opencode.mobile.ui.chat

/**
 * Курсор озвучки: какие реплики уже отданы нарратору и в какой сессии.
 *
 * Вынесено из `ChatOverlay`, где это был десяток `var` в композиции и ветвистый
 * `if/else` на каждый снапшот. Правила здесь такие, что проверяются только ушами
 * на телефоне, поэтому каждое закреплено тестом:
 *
 * 1. Первый снапшот после запуска НЕ читает историю — только запоминает сессию
 *    и вопрос. Иначе приложение на старте читает вслух последний ответ из ленты.
 * 2. Смена сессии — жёсткая граница: речь гаснет, курсор сбрасывается. У новой
 *    сессии своя история, читать её без запроса нельзя.
 * 3. Новый вопрос — жёсткий сброс: очередь чистим, речь гасим, вооружаемся.
 *    Новый вопрос — это СМЕНА id последнего user-сообщения, а не счётчик.
 * 4. Смена сессии и новый вопрос могут прийти ОДНИМ снапшотом (человек успевает
 *    отправить сообщение до следующего тика поллинга). Тогда id вопроса уже
 *    новый, но это тот же оборот: ориентир — живая переписка `thinking=true`.
 *
 * Почему id, а не счётчик сообщений. Сервер отдаёт только последние 50 реплик,
 * окно ползёт, и старая реплика вопроса вылетает из него на длинном ответе.
 * Со счётчиком («сколько user-сообщений в окне») это выглядело как новый
 * вопрос: речь гасилась, курсор откатывался на -1, и озвучка заново читала
 * весь текущий оборот — до десятков реплик. Замер 10.12: `users=2 → 3 → 2 → 1`
 * за один оборот, каждое изменение — полный повтор. Плюс своё сообщение
 * мелькает в ленте без id (оптимистичная отрисовка) и счётчик дёргается ещё
 * и на отправке. id последнего вопроса от обрезки окна не зависит.
 *
 * Что и почему попадает в озвучку:
 *
 * - Пустой текст — это начало thinking или tool call, а не откат ответа.
 * - Последнее (растущее) сообщение отдаётся на КАЖДОМ снапшоте — по нему
 *   нарратор считает дельту; без повторной передачи текст никогда не доигран.
 * - Если за один тик появилось несколько реплик, пропущенные отдаются целиком,
 *   иначе они молчат навсегда.
 * - Реплика, которую читали ДО нового вопроса, не читается: она уже сказана.
 *   Это же правило спасает, когда окно откатывается назад и «последней» снова
 *   становится старая реплика.
 */
internal class TtsNarration {
    private var sessionId: String? = null

    /** id последнего user-сообщения, на который уже настроен оборот. */
    private var questionId: String? = null

    private var armed = false

    /** Реплика, которую читаем сейчас: её текст растёт по мере стрима. */
    private var liveId: String? = null

    /**
     * Реплика, которую намеренно НЕ читаем: последний ответ до нового вопроса
     * или до момента включения озвучки. Без неё после вооружения читался бы
     * ответ предыдущего оборота.
     */
    private var skippedId: String? = null

    /** id уже отданных реплик — защита от повторного чтения после сдвига окна. */
    private val spoken = LinkedHashSet<String>()

    fun onSnapshot(input: NarrationInput): NarrationPlan {
        var stop = false
        if (sessionId != input.sessionId) {
            // Первая сессия после запуска: гасить нечего, но и читать историю нельзя.
            stop = sessionId != null
            sessionId = input.sessionId
            questionId = input.lastUserId
            armed = false
            resetCursor()
        } else if (input.lastUserId != null && input.lastUserId != questionId) {
            questionId = input.lastUserId
            armed = true
            stop = true
            resetCursor()
            skippedId = input.assistants.lastOrNull()?.id
        } else if (!armed && input.thinking) {
            armed = true
            resetCursor()
            skippedId = input.assistants.lastOrNull()?.id
        }
        if (!armed) return NarrationPlan(stop = stop)

        val last = input.assistants.lastOrNull() ?: return NarrationPlan(stop = stop, speak = true)
        var finishPrevious = false
        val finalMessages = mutableListOf<String>()
        when {
            liveId == null -> {
                // Ждём первую реплику после пропущенной.
                if (last.id == skippedId || last.id in spoken) {
                    return NarrationPlan(stop = stop, speak = true)
                }
                liveId = last.id
                finishPrevious = skippedId != null
                finalMessages += collectBetween(input.assistants, skippedId, last.id)
            }
            last.id != liveId -> {
                // Окно откатилось назад: «последней» стала уже сказанная реплика.
                if (last.id in spoken) return NarrationPlan(stop = stop, speak = true)
                finishPrevious = true
                finalMessages += collectBetween(input.assistants, liveId, last.id)
                spoken += checkNotNull(liveId)
                liveId = last.id
            }
        }
        return NarrationPlan(
            stop = stop,
            speak = true,
            finishPrevious = finishPrevious,
            finalMessages = finalMessages,
            liveText = last.text,
            liveIsFinal = !input.thinking,
        )
    }

    /**
     * Реплики между [fromId] и [toId], ещё не отданные, по порядку.
     *
     * Если [fromId] выпал из окна, что было пропущено — неизвестно; тогда молчим.
     * Лучше потерять кусок, чем перечитать уже сказанное.
     */
    private fun collectBetween(
        lines: List<NarrationLine>,
        fromId: String?,
        toId: String,
    ): List<String> {
        if (fromId == null) return emptyList()
        val start = lines.indexOfFirst { it.id == fromId }
        if (start < 0) return emptyList()
        val out = mutableListOf<String>()
        for (i in start + 1 until lines.size) {
            val line = lines[i]
            if (line.id == toId) break
            if (!spoken.add(line.id)) continue
            if (line.text.isNotBlank()) out += line.text
        }
        return out
    }

    private fun resetCursor() {
        liveId = null
        skippedId = null
        spoken.clear()
    }
}

/** Одна assistant-реплика ленты: устойчивый id и текст для озвучки. */
internal data class NarrationLine(
    val id: String,
    val text: String,
)

/** Всё, что нужно курсору из одного снапшота. */
internal data class NarrationInput(
    val sessionId: String?,
    /**
     * id последнего user-сообщения в окне ленты. `null` — вопроса в окне нет
     * (например, длинный ответ вытеснил его из последних 50 реплик); это НЕ
     * повод считать оборот новым или сбрасывать курсор.
     */
    val lastUserId: String?,
    val thinking: Boolean,
    /** Все assistant-реплики окна по порядку; текст может быть пустым. */
    val assistants: List<NarrationLine>,
)

/** Что сделать с нарратором по этому снапшоту. */
internal data class NarrationPlan(
    val stop: Boolean = false,
    val speak: Boolean = false,
    val finishPrevious: Boolean = false,
    val finalMessages: List<String> = emptyList(),
    val liveText: String? = null,
    val liveIsFinal: Boolean = false,
)
