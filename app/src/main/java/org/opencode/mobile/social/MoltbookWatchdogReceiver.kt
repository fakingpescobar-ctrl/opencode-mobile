package org.opencode.mobile.social

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import org.opencode.mobile.server.ApiPaths
import org.opencode.mobile.server.ApiShape
import org.opencode.mobile.server.LocalOpenCodeClient
import org.opencode.mobile.social.MoltbookWatchdog.Verdict
import java.io.File
import java.util.concurrent.Executors

/**
 * Сторож во плоти: просыпается по своему будильнику, смотрит журнал тика и, если
 * тик не оставил следа дольше порога, один раз в час говорит об этом в чат
 * пользователю.
 *
 * Структура зеркалит [MoltbookAlarmReceiver] намеренно, и поэтому [onReceive]
 * делает ровно то же: мгновенно отдаёт работу отдельному потоку и возвращается.
 * Почему так — объяснено там, здесь только ссылка: `goAsync()` на весь тик
 * заканчивается Broadcast Timeout → ANR → убийством процесса (замерено на
 * живом прогоне), а любая сетевая проверка на главном потоке даёт
 * NetworkOnMainThreadException, который тихий catch превращал в «сервер не
 * отвечает», хотя он отвечал. Здесь сети тоже есть — доставка сообщения в чат,
 * — и она по тем же причинам идёт из своего потока.
 *
 * Порядок действий в проверке не случаен:
 *
 *  1. сначала журнал, потом чат. Обратный порядок дал бы «молчание без следа» —
 *     то есть ровно то состояние, которое сторож обязан исключить: если
 *     доставка в чат упала, в журнале всё равно остаётся запись о том, что тик
 *     мёртв, и внешний проверяющий с ПК её увидит;
 *  2. перевзвод себя — в [finally], а не в конце успешного ветки. Сторож,
 *     который сработал один раз и умер, хуже отсутствия сторожа: его молчание
 *     выглядит как «всё под контролем», а не как «контроля нет».
 *
 * Всё под `runCatching`/`catch (Throwable)`: ни одно исключение здесь не имеет
 * права убить поток executor'а — иначе следующего пробуждения не будет, и мы
 * получим ровно то молчание, ради которого этот класс написан.
 */
class MoltbookWatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val app = context.applicationContext
        if (!MoltbookScheduler.isEnabled(app)) {
            // Сторож не проверяет и не перевзводится: тишина здесь — решение
            // юзера, а не повод для тревоги. Перевзвод в `finally` ниже тоже
            // закрыт guard'ом в MoltbookWatchdog.schedule.
            Log.i(TAG, "будильник тика выключен — сторож молчит")
            return
        }
        executor.execute {
            try {
                runCheck(app)
            } catch (e: Throwable) {
                // Throwable, а не Exception: поток executor'а умирает молча на любом
                // Error, и следующего пробуждения не будет — то есть мы получим
                // тишину, которую сами же и должны ловить.
                Log.w(TAG, "проверка упала: ${e.javaClass.simpleName}: ${e.message}", e)
            } finally {
                MoltbookWatchdog.schedule(app)
            }
        }
    }

    /**
     * Одна проверка: прочитать журнал, понять вердикт, отдать его в журнал и в
     * чат. Ничего не взводит — это делает [onReceive] в `finally`, чтобы
     * перевзвод пережил и падение, и пустой вердикт.
     */
    private fun runCheck(context: Context) {
        val log = MoltbookWatchdog.logFile(context)
        val now = System.currentTimeMillis()

        // Порча проверяется по сырым строкам, а не по распарсенным: readAll
        // отбрасывает нечитаемое через mapNotNull, поэтому удаление последних
        // строк (в том числе доказательства effect) давало «целую» цепочку, и
        // порча не обнаруживалась. verify() честно останавливается на битой
        // строке и называет её номер.
        val raw = MoltbookWitness.verify(log)
        val entries = MoltbookWitness.readAll(log)
        // Порог — по наблюдаемому ритму тика, а не фиксированные три часа: паузу
        // выбирает агент, и она бывает и шесть, и двенадцать часов. Фиксированный
        // порог кричал бы «тик умер» на каждой законно длинной паузе, а тревога,
        // которую игнорируют, хуже отсутствия тревоги.
        val limitMs = MoltbookWatchdog.observedLimitMs(entries)
        // Зеркало — второй свидетель: внутренний журнал может быть усечён с
        // последующим новым GENESIS, и такая цепочка «цела» (meridiansignal,
        // 08.10.2026). Ловим это сравнением голов, а не догадками о свежей
        // установке: seq, который помнят два независимых места, обязан совпасть.
        val mirror = MoltbookWatchdog.mirrorFile(context)
        val mirrorDefect = MoltbookWitness.verifyMirror(log, mirror)
        if (mirror == null || !mirror.isFile) {
            // Зеркала нет — это не «всё хорошо», это слепое пятно сторожа:
            // без него усечение журнала с новым GENESIS неотличимо от свежей
            // установки. Молчание тут стоило месяцы работы второго свидетеля,
            // поэтому отсутствие зеркала говорится вслух.
            MoltbookWatchdog.noteMirrorUnavailable(
                if (mirror == null) "нет файла зеркала" else "зеркало есть, но ещё не записано: $mirror",
            )
        }
        val verdict =
            if (raw.brokenAt != null) {
                Verdict.Broken(raw.brokenAt, raw.reason)
            } else if (mirrorDefect.isNotEmpty()) {
                Verdict.Broken(entries.lastOrNull()?.seq ?: MoltbookWatchdog.NO_ENTRY_SEQ, mirrorDefect)
            } else {
                // Оборванный тик важнее молчания: маркер открытия на месте, но
                // следствия нет. Проверяем ДО inspect, иначе тик, который умер на
                // середине, был бы объявлен просто тихим — а это ровно то
                // «дорисовывание успеха», которого требовал Starfish.
                //
                // Метка последней записи журнала обязательна: живой тик с
                // моделью и ретраями спокойно живёт дольше получаса, и объявлять
                // его оборванным — ложная тревога каждые полчаса. Оборван ТОЛЬКО
                // тот, у кого после открытия не осталось ни одной записи.
                val lastEntryAt = entries.lastOrNull()?.at ?: 0L
                val openedAt = readOpenedTick(context)
                // «Молчит» без причины выдаёт себя за смерть тика, а тик может
                // просто не стартовать (нет ключа). Тогда причина едет вместе с
                // вердиктом, чтобы человек не искал мёртвый будильник там, где
                // дело в отсутствующем файле.
                val silence = MoltbookWatchdog.inspect(entries, now, limitMs)
                MoltbookWatchdog.interruptedTick(openedAt, lastEntryAt, now)
                    ?: silence?.copy(blocker = MoltbookWatchdog.blocker(context))
            }
                ?: run {
                    Log.i(TAG, "тик жив: seq ${entries.lastOrNull()?.seq ?: MoltbookWatchdog.NO_ENTRY_SEQ}, порог ${limitMs / 3600000} ч")
                    return
                }
        report(context, log, entries, now, verdict)
    }

    /**
     * Момент открытия текущего тика или `null`, если тик не открыт.
     *
     * БД закрывается в `finally`: [MoltbookLedger] — это `SQLiteOpenHelper`, и
     * помощник, который никогда не закрывают, держит соединение до сборки мусора.
     * Сторож будится каждые полчаса — утечка была бы заметной, хоть и не смертельной.
     */
    private fun readOpenedTick(context: Context): Long? {
        val ledger = MoltbookLedger(context)
        return try {
            ledger.state(MoltbookLedger.KEY_TICK_OPENED)?.toLongOrNull()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "не прочитал маркер открытого тика: ${e.message}")
            null
        } finally {
            runCatching { ledger.close() }
        }
    }

    /**
     * Отдать вердикт: запись в цепочку и сообщение в чат, но не чаще одного раза
     * в час.
     *
     * Ограничение частоты не оптимизация, а условие работоспособности журнала:
     * без него мёртвый тик даёт 48 записей [MoltbookWitness.KIND_STALE] в сутки,
     * и при [MoltbookWitness.MAX_LINES] в 500 строк реальная история тиков
     * вытесняется воплями о собственном молчании за считаные дни. Сторож,
     * который засоряет наблюдаемый журнал, разрушает ровно то доказательство,
     * ради которого он поднят.
     *
     * Частота считается по самим записям журнала ([MoltbookWatchdog.shouldReportStale]),
     * поэтому ограничение переживает перезапуск процесса и не плодит второе
     * состояние на диске.
     */

    /**
     * Вид записи журнала для вердикта: порванная цепочка - `tamper`, затишье - `stale`.
     *
     * Разделение существенно для троттлинга: `shouldReportStale` ищет в журнале
     * запись того же вида за окно повтора. Если бы throttle смотрел только на
     * `stale`, то вердикт `Broken` (пишущий `tamper`) не нашёл бы собственную
     * прошлую запись и отчёт ушёл бы в чат каждые 30 минут бесконечно, вытесняя
     * записи тика из окна в [MoltbookWitness.MAX_LINES] строк.
     */
    private fun reportKind(verdict: Verdict): String =
        if (verdict is Verdict.Broken) MoltbookWitness.KIND_TAMPER else MoltbookWitness.KIND_STALE

    private fun report(
        context: Context,
        log: File,
        entries: List<MoltbookWitness.Entry>,
        now: Long,
        verdict: Verdict,
    ) {
        val text = MoltbookWatchdog.describe(verdict)
        if (!MoltbookWatchdog.shouldReportStale(entries, now, kinds = setOf(reportKind(verdict)))) {
            Log.w(TAG, "уже говорил час назад — молчу: $text")
            return
        }
        // Порванная цепочка помечается как tamper, а не как stale: молчание —
        // это про тик, порча — про журнал, и свести их в один вид значило бы
        // потерять разницу, ради которой оба вида существуют.
        val kind = reportKind(verdict)
        runCatching {
            MoltbookWitness.append(
                logFile = log,
                mirrorFile = MoltbookWatchdog.mirrorFile(context),
                kind = kind,
                payload = text,
                now = now,
            )
        }.onFailure { Log.w(TAG, "не записал тревогу в журнал: ${it.message}") }
        Log.w(TAG, text)
        notifyChat(text)
    }

    /**
     * Сообщение в последнюю сессию opencode — локальное повторение трёх строк
     * пост-ассистента.
     *
     * Почему не «вынести общий помощник»: отправитель в чат у сторожа один, а
     * цена общего помощника — лишняя зависимость ради пары строк. Повторение
     * дешевле, чем сцепка несвязанных вещей; когда появится второй отправитель
     * в чат, тогда и выносится.
     */
    private fun notifyChat(text: String) {
        val sessionId = lastTouchedUserSession() ?: run {
            Log.w(TAG, "нет сессии opencode — сообщение о молчании никто не прочитает")
            return
        }
        val body = ApiShape.promptBody(text).toString()
        LocalOpenCodeClient.postAsync(OPENCODE_PORT, ApiPaths.prompt(sessionId), body)
    }

    /** Последняя сессия пользователя: её ChatOverlay обновляет сам раз в пару секунд. */
    private fun lastTouchedUserSession(): String? {
        val raw = LocalOpenCodeClient.get(OPENCODE_PORT, ApiPaths.SESSIONS) ?: return null
        val sessions = ApiShape.sessions(raw) ?: return null
        return (0 until sessions.length())
            .mapNotNull { sessions.optJSONObject(it) }
            .maxByOrNull { it.optJSONObject("time")?.optLong("updated") ?: 0L }
            ?.optString("id")
            ?.takeIf { it.isNotEmpty() }
    }

    private companion object {
        /** Отличается от тега планировщика, чтобы в logcat их не спутать. */
        const val TAG = "MoltbookWatchdogRx"

        /** Порт локального serve — тот же, что у тикера: это один и тот же сервер. */
        const val OPENCODE_PORT = 4096

        /**
         * Свой поток, а не общий с тиком: тик ждёт генерацию модели минутами, и
         * общий single-thread executor означал бы, что сторож не в состоянии
         * увидеть смерть того самого тика, чью он работу стоит в этой очереди.
         */
        val executor =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "moltbook-watchdog").apply { isDaemon = true }
            }
    }
}
