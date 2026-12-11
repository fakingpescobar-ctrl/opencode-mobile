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

    /**
     * Выключенная озвучка не двигает курсор: иначе включение на ходу читало бы
     * последний готовый ответ как новый текст. При включении курсор разоружается,
     * и следующий вопрос вооружает его заново.
     */
    private var wasEnabled = true

    fun onSnapshot(input: NarrationInput): NarrationPlan {
        if (!input.enabled) {
            wasEnabled = false
            return NarrationPlan()
        }
        if (!wasEnabled) {
            wasEnabled = true
            armed = false
            resetCursor()
        }
        val stop = advanceSession(input)
        val last = input.assistants.lastOrNull()
        return when {
            !armed -> NarrationPlan(stop = stop)
            last == null -> NarrationPlan(stop = stop, speak = true)
            liveId == null -> beginLive(input, last, stop)
            liveId != last.id -> switchLive(input, last, stop)
            else -> planFor(last, input.thinking, stop)
        }
    }

    /** Смена сессии или вопроса; `true` значит «погасить текущую речь». */
    private fun advanceSession(input: NarrationInput): Boolean =
        when {
            sessionId != input.sessionId -> startSession(input)
            input.lastUserId != null && input.lastUserId != questionId -> startQuestion(input)
            !armed && input.thinking -> armOnThinking(input)
            else -> false
        }

    private fun startSession(input: NarrationInput): Boolean {
        // Первая сессия после запуска: гасить нечего, но и читать историю нельзя.
        val stop = sessionId != null
        sessionId = input.sessionId
        questionId = input.lastUserId
        armed = false
        resetCursor()
        return stop
    }

    private fun startQuestion(input: NarrationInput): Boolean {
        questionId = input.lastUserId
        armed = true
        resetCursor()
        skippedId = input.assistants.lastOrNull()?.id
        return true
    }

    private fun armOnThinking(input: NarrationInput): Boolean {
        armed = true
        resetCursor()
        skippedId = input.assistants.lastOrNull()?.id
        return false
    }

    /** Первая реплика после вооружения: её читаем, всё до неё — нет. */
    private fun beginLive(
        input: NarrationInput,
        last: NarrationLine,
        stop: Boolean,
    ): NarrationPlan {
        // Ждём первую реплику после пропущенной.
        if (last.id == skippedId || last.id in spoken) return NarrationPlan(stop = stop, speak = true)
        liveId = last.id
        val finals = collectBetween(input.assistants, skippedId, last.id)
        return planFor(last, input.thinking, stop, finishPrevious = skippedId != null, finals = finals)
    }

    /** Живая реплика сменилась: доигрываем предыдущую и переключаемся. */
    private fun switchLive(
        input: NarrationInput,
        last: NarrationLine,
        stop: Boolean,
    ): NarrationPlan {
        // Окно откатилось назад: «последней» стала уже сказанная реплика или та,
        // которую мы намеренно пропустили (ответ до нового вопроса). Раньше
        // проверялся только `spoken`, и пропущенная a1 возвращалась после того,
        // как пустой tool-шаг a2 выпал из ленты, — она читалась второй раз.
        if (last.id == skippedId || last.id in spoken) return NarrationPlan(stop = stop, speak = true)
        val finals = collectBetween(input.assistants, liveId, last.id)
        spoken += checkNotNull(liveId)
        liveId = last.id
        return planFor(last, input.thinking, stop, finishPrevious = true, finals = finals)
    }

    /** План для растущей реплики: её текст идёт в `liveText` на каждом тике. */
    private fun planFor(
        last: NarrationLine,
        thinking: Boolean,
        stop: Boolean,
        finishPrevious: Boolean = false,
        finals: List<String> = emptyList(),
    ): NarrationPlan =
        NarrationPlan(
            stop = stop,
            speak = true,
            finishPrevious = finishPrevious,
            finalMessages = finals,
            liveText = last.text,
            liveIsFinal = !thinking,
        )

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
        val start = lines.indexOfFirst { it.id == fromId }
        if (fromId == null || start < 0) return emptyList()
        val out = mutableListOf<String>()
        for (i in start + 1 until lines.size) {
            val line = lines[i]
            if (line.id == toId) break
            val fresh = spoken.add(line.id)
            if (fresh && line.text.isNotBlank()) out += line.text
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
    /** Включена ли озвучка сейчас; выключенная не двигает курсор. */
    val enabled: Boolean = true,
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
