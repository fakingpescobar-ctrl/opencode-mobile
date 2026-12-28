package org.opencode.mobile.tts

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.opencode.mobile.tts.silero.SileroSelfTest
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Мост между лентой чата и озвучкой: принимает текст assistant-сообщения
 * (наш чат приходит поллингом, не SSE) и раскладывает его в очередь синтеза.
 *
 * Наружу торчат три вызова: [onAssistantText], [stop] и [release]. Вся механика
 * — дифф по префиксу, чанкер, движок, плеер — внутри. Правила «что вообще
 * можно озвучить» живут в [SpeechFilter], выбор движка — в [SpeechFactory].
 */
// Функций больше дефолтного предела: reconfigure() после скачивания модели и
// startLoad() — фоновая сборка движка. Это фасад озвучки, дробить его дальше
// незачем; состояние у всех функций одно.
@Suppress("TooManyFunctions")
object TtsNarrator {
    private const val TAG = "TTS"

    /** Сколько символов очередного куска попадает в лог для разбора. */
    private const val LOG_PREVIEW_CHARS = 40

    /** Явная остановка: пользователь нажал «стоп», гасим мягче отката. */
    private const val STOP_FADE_MS = 120

    /** Простой без синтеза, после которого Silero выгружается (~как idleMinutes=5 в RuVoice). */
    private const val IDLE_UNLOAD_MS = 300_000L

    /** Как часто перепроверять, закончилась ли длинная очередь речи. */
    private const val IDLE_RECHECK_MS = 30_000L

    private var speaker: TtsSpeaker? = null
    private var chunker = SentenceChunker()
    private var consumedPrefix = ""

    /**
     * Текст реплики, снятой [stop]. Держим до первого нового текста: следующий
     * снапшот той же реплики обязан дочитать только хвост, а не всё с начала.
     * Сбрасывается в [release], чтобы чужая сессия не наследовала старый префикс.
     */
    private var stoppedPrefix: String? = null

    private var loadedFor = ""

    /**
     * Ключ движка, который грузится прямо сейчас.
     *
     * Отдельно от [loadedFor], потому что ключ ставится до фоновой сборки. Раньше
     * `if (key == loadedFor) return speaker` отдавал СТАРЫЙ спикер, пока новый
     * движок ещё собирался: часть ответа уходила в прежний голос (а при смене
     * движка — в движок, который вот-вот освободят). Теперь совпадение с
     * [loadedFor] значит «собран и готов», а [loadingFor] — «идёт загрузка, текст
     * откладываем».
     */
    private var loadingFor = ""

    /**
     * Почему поднятый движок отличается от выбранного.
     *
     * Поток, а не поле по двум причинам. Первая: движок грузится лениво на первом
     * [onAssistantText], то есть через десятки секунд после открытия панели - опрос
     * с потолком в несколько секунд успевал бы только в одном случае из десяти.
     * Вторая: причина меняется сама (юзер докачал модель, вставил ключ, движок
     * пересобрался) - UI обязан увидеть это без перезапуска экрана.
     *
     * Значение пишет тот, кто реально грузил движок (см. [SpeechFactory.Resolved]),
     * а не пересчёт по наличию файлов: файл модели может быть, а читать его нечем,
     * и предсказание такое сказало бы «всё в порядке».
     */
    private val fallback = MutableStateFlow<String?>(null)

    val fallbackReason: StateFlow<String?> = fallback.asStateFlow()

    /**
     * Текст, который пришёл, пока движок грузился: пара «текст, ответ дописан».
     *
     * Отложенного два слота, и это важно. Ответ и превью голоса приходят из
     * разных мест: ответ — из поллинга чата, превью — из тапа по голосу в
     * настройках. Общий слот означал, что тап по голосу затирал ещё не
     * озвученный ответ (найдено аудитом 10.12). Ответ важнее тестовой фразы,
     * поэтому он лежит отдельно и не вытесняется.
     */
    private var deferredAnswer: Pair<String, Boolean>? = null

    /** Тестовая фраза из настроек, ждущая сборки движка. */
    private var deferredPreview: String? = null

    private val loader = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tts-loader").apply { isDaemon = true }
    }

    /** Выгрузка Silero по простою: таймер один, перезапускается на каждом синтезе. */
    private val idleTimer = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "tts-idle").apply { isDaemon = true }
    }

    @Volatile
    private var loadedEngine: TtsEngine? = null

    @Volatile
    private var lastActiveAt = 0L

    private var idleTick: ScheduledFuture<*>? = null

    /** Включён ли выключатель озвучки. */
    fun isEnabled(context: Context): Boolean = TtsConfig.read(context).isEnabled

    /** Переключатель из UI. */
    fun setEnabled(
        context: Context,
        enabled: Boolean,
    ) {
        val current = TtsConfig.read(context)
        if (enabled == current.isEnabled) return
        val next = current.copy(
            engine = when {
                !enabled -> TtsEngine.Off
                // Облако выбрано осознанно в панели: переключатель вкл/выкл не
                // должен молча уводить юзера на локальный движок. Локальная
                // модель облаку не нужна, проверять её тут нечего.
                current.engine.isCloud -> current.engine
                // Системный Android из приложения выпилен (14.10.2026): он хрипел
                // и пердил, поэтому оставшийся выбор — только Supertonic. Если
                // его модели нет, лучше тишина с внятной причиной в плашке, чем
                // чужой голос, который юзер принял бы за наш.
                else -> {
                    if (!current.modelInstalled(context)) {
                        Log.w(TAG, "модель Supertonic не установлена — озвучка молчит")
                    }
                    TtsEngine.Sherpa
                }
            },
        )
        TtsConfig.save(context, next)
        if (!enabled) stop()
        ensureSpeaker(context, next)
    }

    /**
     * Применить новую модель/движок сразу, без перезапуска приложения.
     *
     * Вызывается после скачивания модели: [ensureSpeaker] читает настройки
     * каждый вызов, но ключ [loadedFor] мог остаться от прежней (ещё не
     * скачанной) модели. Сбрасываем его и поднимаем синтезатор заново; старый
     * спикер освободится внутри загрузчика, сервер и чат не трогаем.
     */
    fun reconfigure(context: Context) {
        // RUAccent опционален: подхватится лениво при следующем синтезе (файлы/флаг).
        runCatching { RuAccentPreprocessor.reloadIfNeeded(context.applicationContext) }
            .onFailure { Log.w(TAG, "ruaccent reload: ${it.message}") }
        val cfg = TtsConfig.read(context)
        loadedFor = ""
        loadingFor = ""
        loadedEngine = null
        deferredAnswer = null
        deferredPreview = null
        cancelIdle()
        ensureSpeaker(context, cfg)
    }

    /**
     * Текст assistant-сообщения. [isFinal] — ответ дописан, можно отдавать остаток буфера.
     */
    fun onAssistantText(
        context: Context,
        text: String,
        isFinal: Boolean,
    ) {
        // Настройки читаем всегда: пустой снапшот (начало thinking-а или tool call)
        // тоже должен выйти молча, а не доезжать до логики отката — раньше он
        // сбрасывал чанкер и гасил речь на каждом таком шаге.
        val cfg = TtsConfig.read(context)
        if (text.isEmpty() || !cfg.isEnabled) return

        val sp = ensureSpeaker(context, cfg)
        if (sp == null) {
            // Движок грузится в фоне (первый запуск грузит модель — около секунды).
            // Раньше текст здесь просто проглатывался: включил озвучку, отправил
            // вопрос — первый ответ молчал, озвучка начиналась только со второго.
            // Откладываем последний кусок ответа и доигрываем его сразу после
            // загрузки движка. Превью голоса лежит в своём слоте и ответ не затрёт.
            deferredAnswer = text to isFinal
            TtsStats.record(
                chars = text.length,
                chunks = 0,
                spoken = 0,
                note = "deferred",
                head = text.take(LOG_PREVIEW_CHARS),
            )
            Log.i(TAG, "движок ещё грузится, текст отложен: ${text.length} симв., isFinal=$isFinal")
            return
        }
        speak(sp, cfg, text, isFinal)
    }

    private fun speak(
        sp: TtsSpeaker,
        cfg: TtsConfig,
        text: String,
        isFinal: Boolean,
    ) {
        sp.start(cfg.sid, cfg.speechRate)

        // Возобновление после stop(): курсор озвучки продолжает отдавать ту же
        // реплику целиком, и без этой метки она читалась бы с начала. Если текст
        // другой — это новый ответ, и его читаем полностью.
        stoppedPrefix?.let { stopped ->
            consumedPrefix = SpeechFilter.resumePrefix(text, stopped)
            stoppedPrefix = null
        }

        val delta = SpeechFilter.delta(text, consumedPrefix)
        if (delta is SpeechFilter.Delta.Rollback) {
            // Снапшот короче уже сказанного — это не новый ответ, а сдвиг окна
            // (сервер отдаёт последние 50 реплик) или мигнувшая пустая реплика.
            // Раньше здесь гасилась речь и сбрасывался чанкер, то есть сказанное
            // читалось заново с начала. Новый ответ всегда приходит через stop()
            // или onNewAssistantMessage(), поэтому просто ждём следующий текст.
            Log.i(TAG, "снапшот короче сказанного — пропускаю, курсор не двигаю")
            return
        }
        if (delta is SpeechFilter.Delta.Rewritten) {
            // Контракт `Rewritten`: `text` — уже хвост после общего префикса, а
            // вызывающий решает про чанкер. Без сброса к невыданному хвосту
            // приклеивался новый: «abcde» + «XYZ» вместо «XYZ». Сбрасываем и
            // подаём только то, что реально изменилось с позиции from.
            Log.i(TAG, "текст перезаписан, беру хвост с позиции ${delta.from}")
            chunker.reset()
        }
        if (delta.text.isEmpty() && !isFinal) return
        consumedPrefix = text

        val chunks = if (isFinal) chunker.push(delta.text) + chunker.flush() else chunker.push(delta.text)
        val spoken = chunks.mapNotNull(SpeechFilter::speechableText)
        spoken.forEach { sp.enqueue(it) }
        TtsStats.record(
            chars = delta.text.length,
            chunks = chunks.size,
            spoken = spoken.size,
            note = if (spoken.isEmpty()) "filtered" else "queued",
            head = spoken.firstOrNull()?.take(LOG_PREVIEW_CHARS).orEmpty(),
        )
        if (spoken.isNotEmpty()) {
            touchActivity()
            val head = spoken.first().take(LOG_PREVIEW_CHARS)
            Log.d(TAG, "в очередь ${spoken.size} из ${chunks.size}: $head…")
        }
    }

    /**
     * Агент прислал новое сообщение ответа, а не дополнил текущее.
     *
     * Если агент пишет несколько предложений подряд (обычная практика: рассуждал,
     * вызвал tool, заговорил снова), UI раньше брал только последнее сообщение, а
     * приход нового считался откатом: `sp.stop()` с fadeOut 60мс срезал уже начатое
     * предложение, и на слух получались обрывки — с одного предложения на другое.
     *
     * Здесь остаток текущего сообщения доигрывается, чанкер сбрасывается, но
     * играющее НЕ гасится: новое встаёт в очередь сразу после старого.
     */
    fun onNewAssistantMessage() {
        val sp = speaker
        val rest = if (sp == null) emptyList() else chunker.flush().mapNotNull(SpeechFilter::speechableText)
        if (rest.isNotEmpty()) {
            rest.forEach { sp?.enqueue(it) }
            Log.d(TAG, "перед новым сообщением доигрываю остаток: ${rest.size}")
        }
        chunker.reset()
        consumedPrefix = ""
        stoppedPrefix = null
    }

    /**
     * Новый ответ или явная остановка: очередь чистим, играющее гасим.
     *
     * Раньше рядом стоял ещё [onNewResponse], который делал ровно то же, но без
     * гашения. Оба вызова шли в паре `stop(); onNewResponse()` — то есть второй
     * был пустым, и его легко было забыть, оставив фразу висеть. Один метод
     * делает состояние очереди однозначным.
     */
    fun stop() {
        stopPlayback(clearDeferred = true)
    }

    /**
     * Общая часть [stop] и превью голоса.
     *
     * [clearDeferred] == false нужен превью: оно гасит текущую речь, но не
     * должно выбрасывать ответ, который ещё ждёт сборки движка (аудит 10.12).
     */
    private fun stopPlayback(clearDeferred: Boolean) {
        // Текст снятой реплики запоминаем: курсор озвучки продолжит отдавать её
        // на каждом поллинге, и без метки уже услышанное читалось бы заново.
        // Повторный stop() (кнопка, потом поллинг) метку не затирает: нового
        // текста с прошлой остановки нет.
        stoppedPrefix = consumedPrefix.takeIf { it.isNotEmpty() } ?: stoppedPrefix
        consumedPrefix = ""
        chunker.reset()
        if (clearDeferred) {
            deferredAnswer = null
            deferredPreview = null
        }
        // Причину отката здесь НЕ трогаем: stop() зовут из radio-строк и при тапе по
        // уже выбранному движку, где ключ не меняется и движок не пересобирается -
        // сброс стёр бы причину навсегда. Сбрасывает её ensureSpeaker, то есть
        // ровно тогда, когда движок правда собирается заново.
        speaker?.stop(fadeOutMs = STOP_FADE_MS)
    }

    /**
     * Применить переключатель дампа PCM к ЖИВОЙ озвучке.
     *
     * Дамп живёт в companion-объекте [AudioTrackPlayer] и переживает смену голоса,
     * движка и перезапуск спикера, поэтому переключатель в настройках обязан
     * применять его сам. Раньше флаг читался только при создании движка: тумблер
     * менял prefs, но файл продолжал писаться до перезапуска приложения.
     */
    fun applyDumpPref(context: Context) {
        if (TtsConfig.read(context).dumpPcm) {
            // Не открываем второй файл поверх уже открытого: startDump перезатирает
            // прежний буфер, и начало текущей записи потерялось бы.
            if (AudioTrackPlayer.isDumping()) return
            AudioTrackPlayer.startDump(java.io.File(context.filesDir, "tts-dump.pcm"))
            Log.i(TAG, "дамп PCM включён: ${context.filesDir}/tts-dump.pcm")
        } else {
            if (!AudioTrackPlayer.isDumping()) return
            AudioTrackPlayer.stopDump()
            Log.i(TAG, "дамп PCM выключен")
        }
    }

    /**
     * Идёт ли сейчас озвучка.
     *
     * Функция, а не свойство: так её зовёт androidTest `SmokeTtsTest`, написанный
     * мобильным агентом против боевого DEX.
     */
    fun isSpeaking(): Boolean = speaker?.isSpeaking == true

    /**
     * Короткий тестовый прогон голоса. Используется при выборе голоса в UI:
     * пользователь слышит результат сразу, не дожидаясь ответа ассистента.
     * Текущую очередь очищаем, чтобы превью не смешивалось с речью.
     */
    fun speakPreview(
        context: Context,
        text: String,
    ) {
        val cfg = TtsConfig.read(context)
        if (!cfg.isEnabled || text.isBlank()) return
        // Превью гасит текущую речь, но не ответ, отложенный до конца загрузки:
        // ответ — настоящий контент, тестовая фраза его не вытесняет.
        stopPlayback(clearDeferred = false)
        val sp = ensureSpeaker(context, cfg)
        if (sp == null) {
            deferredPreview = text
            Log.i(TAG, "превью голоса отложено: движок грузится")
            return
        }
        enqueuePreview(sp, cfg, text)
    }

    /** Превью — отдельный, одноразовый чанкер: курсор ответа оно не двигает. */
    private fun enqueuePreview(
        sp: TtsSpeaker,
        cfg: TtsConfig,
        text: String,
    ) {
        sp.start(cfg.sid, cfg.speechRate)
        val chunks = SentenceChunker().let { it.push(text) + it.flush() }
        val spoken = chunks.mapNotNull(SpeechFilter::speechableText)
        if (spoken.isNotEmpty()) touchActivity()
        spoken.forEach { sp.enqueue(it) }
    }

    fun release() {
        stop()
        stoppedPrefix = null
        speaker?.release()
        speaker = null
        loadedFor = ""
        loadingFor = ""
        loadedEngine = null
        lastActiveAt = 0L
        cancelIdle()
        // Резидентный musl-процесс держит ~600 МБ модели. При выходе из чата
        // его надо отпустить, иначе память не вернётся до убийства приложения.
        Qwen3G4Tts.stop()
    }

    /** Отметить синтез: сбросить таймер выгрузки моделей по простою. */
    @Synchronized
    private fun touchActivity() {
        lastActiveAt = System.currentTimeMillis()
        scheduleIdleCheck(IDLE_UNLOAD_MS)
    }

    @Synchronized
    private fun scheduleIdleCheck(delayMs: Long) {
        idleTick?.cancel(false)
        idleTick = idleTimer.schedule({ idleCheck() }, delayMs, TimeUnit.MILLISECONDS)
    }

    @Synchronized
    private fun cancelIdle() {
        idleTick?.cancel(false)
        idleTick = null
    }

    /**
     * Проверка простоя: пока идёт речь — перепроверить позже; после [IDLE_UNLOAD_MS]
     * тишины выгрузить Silero (~350–500 МБ RAM). Спикер сбрасывается, чтобы
     * следующий текст собрал движок заново и дочитал отложенное.
     */
    private fun idleCheck() {
        val speaking = speaker?.isSpeaking == true
        val left = IDLE_UNLOAD_MS - (System.currentTimeMillis() - lastActiveAt)
        when {
            speaking -> scheduleIdleCheck(IDLE_RECHECK_MS)
            left > 0 -> scheduleIdleCheck(left)
            loadedEngine == TtsEngine.Silero && loadedFor.isNotEmpty() -> loader.execute { unloadIdleSilero() }
        }
    }

    private fun unloadIdleSilero() {
        val stillIdle =
            speaker?.isSpeaking != true && System.currentTimeMillis() - lastActiveAt >= IDLE_UNLOAD_MS
        if (!stillIdle || loadedEngine != TtsEngine.Silero) return
        speaker?.release()
        speaker = null
        loadedFor = ""
        loadingFor = ""
        loadedEngine = null
        SileroSelfTest.releaseIfPack()
        Log.i(TAG, "Silero: модели выгружены по простою")
    }

    /** Движок и спикер живут между ответами: модель грузится один раз, не каждый ответ. */
    private fun ensureSpeaker(
        context: Context,
        cfg: TtsConfig,
    ): TtsSpeaker? {
        // RUAccent опционален: если компонент скачан и ударения включены —
        // поднимаем словарь один раз (дальше reloadIfNeeded выходит сразу).
        // Без компонента это no-op, поведение озвучки не меняется.
        RuAccentPreprocessor.reloadIfNeeded(context.applicationContext)
        // Голос и модель облака входят в ключ пересоздания: смена голоса в UI
        // обязана поднимать новый движок, иначе озвучка продолжила бы старым.
        // Плюс ревизия ключа ElevenLabs — иначе ввод нового ключа при том же
        // голосе/модели оставил бы движок со старым ключом (или без него).
        val key = "${cfg.engine.prefValue}:${cfg.model}:${cfg.qwenModel}:${cfg.sileroVoice}:${cfg.sileroPack}:" +
            "${cfg.elevenVoice}:${cfg.elevenModel}:${ElevenLabsSecret.revision(context)}:${context.filesDir}"
        if (key == loadedFor) return speaker
        // Загрузка ещё не начата — запускаем. Если этот же ключ уже грузится,
        // второй раз не лезем: текст просто отложится до готовности.
        if (key != loadingFor) startLoad(context, cfg, key)
        // При смене движка возвращаем null: тот спикер, что остался в поле, поднят
        // под ПРЕДЫДУЩИЙ ключ, озвучивать им новый движок нельзя. Текст уйдёт в deferred.
        return null
    }

    /**
     * Фоновая сборка движка под ключ [key].
     *
     * Вынесено из [ensureSpeaker]: у неё ровно два выхода — «готовый спикер» и
     * «текст отложен» (detekt ReturnCount), а здесь ранние выходы уместны:
     * задача одноразовая и заканчивается сама. Ключ ставится до сборки, чтобы
     * два быстрые вызова подряд не запустили две загрузки модели; готовым он
     * станет только после успешной сборки ([loadedFor]).
     */
    private fun startLoad(
        context: Context,
        cfg: TtsConfig,
        key: String,
    ) {
        loadingFor = key
        // Причину отката здесь НЕ сбрасываем. Раньше сбрасывали, и при
        // неудачной загрузке (нет модели) ключ снимался, следующий вызов
        // начинал новую попытку — и плашка с причиной гасла на пару секунд,
        // чтобы тут же вернуться с той же причиной. Мигание вводит в
        // заблуждение: кажется, движок починился. Старая причина уедет сама,
        // когда попытка закончится успехом (reason = null).
        loader.execute {
            // Исключение в этом потоке раньше убивало его молча: пул одноразовый,
            // `fallback` не записывался, плашка в панели не появлялась — и озвучка
            // молчала навсегда без единой причины на экране. Теперь падение
            // движка становится таким же наблюдаемым исходом, как «модель не
            // установлена»: причина уходит в `fallbackReason`, ключ снимается,
            // следующая попытка возможна.
            runCatching {
                // Переход с G4 на любой другой движок (включая Off) должен
                // освободить 600 МБ, даже если новый движок не поднялся:
                // иначе пустой tts-server живёт в фоне неопределённо долго.
                if (cfg.engine != TtsEngine.Qwen3G4) Qwen3G4Tts.stop()
                val resolved = SpeechFactory.build(context, cfg)
                val synth = resolved.synth
                // Сборка шла под key. Если за это время юзер сменил движок,
                // loadingFor уже вперёд: результат про прошлый ключ, и ключи
                // трогать нельзя — иначе следующий ensureSpeaker решит, что новый
                // движок уже собран, и не станет его грузить.
                val stillCurrent = loadingFor == key
                if (stillCurrent) fallback.value = resolved.reason
                if (synth == null) {
                    Log.w(TAG, "движок ${cfg.engine.label} недоступен, озвучка выключена")
                    // Снимаем ключ: следующий вызов попробует снова (пользователь мог
                    // переключить движок обратно или скачать модель).
                    if (stillCurrent) {
                        loadedFor = ""
                        loadingFor = ""
                        loadedEngine = null
                    }
                    return@execute
                }
                Log.i(TAG, "движок готов: ${resolved.effective.label}")
                speaker?.release()
                speaker = TtsSpeaker(synth)
                applyDumpPref(context)
                // Готовым движок считается только здесь: с этого момента
                // ensureSpeaker отдаёт его, а не откладывает текст.
                if (!stillCurrent) return@execute
                loadedFor = key
                loadingFor = ""
                loadedEngine = cfg.engine
                touchActivity()

                // Текст, пришедший во время загрузки, озвучиваем сразу — иначе первый
                // ответ после включения озвучки пропадал бы молча. Превью — первым:
                // человек только что тапнул по голосу и ждёт ответа на тап; ответ
                // встаёт следом, ничего не теряя.
                val preview = deferredPreview
                deferredPreview = null
                val fresh = speaker
                if (preview != null && fresh != null) {
                    Log.i(TAG, "доигрываю отложенное превью: ${preview.length} симв.")
                    enqueuePreview(fresh, cfg, preview)
                }
                val late = deferredAnswer
                deferredAnswer = null
                if (late != null && fresh != null) {
                    Log.i(TAG, "доигрываю отложенный текст: ${late.first.length} симв.")
                    speak(fresh, cfg, late.first, late.second)
                }
            }.onFailure { failure ->
                Log.e(TAG, "движок ${cfg.engine.label} упал при загрузке", failure)
                if (loadingFor == key) {
                    fallback.value = "движок ${cfg.engine.label} упал: ${failure.javaClass.simpleName}"
                    loadedFor = ""
                    loadingFor = ""
                }
            }
        }
    }
}
