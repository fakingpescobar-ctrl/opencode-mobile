@file:Suppress("MagicNumber")

package org.opencode.mobile.tts

import android.content.Context
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import org.opencode.mobile.server.OpencodeRuntime
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Резидентный Qwen3-TTS G4 (`codec8`).
 *
 * Модель живёт в отдельном процессе `tts-server` (musl), который поднимается
 * через `libldmusl.so` из APK, как opencode serve и MCP-скрипты. В процессе
 * приложения её держать нельзя: сервер — musl-ELF, грузящий ggml-библиотеки.
 *
 * Запуск найден замером: `libldmusl.so  tts-server --model <talker> --codec
 * <tokenizer> --host 127.0.0.1 --port N`, `LD_LIBRARY_PATH` = каталог пакета +
 * musl-каталог + `nativeLibraryDir`. Процесс один на всё приложение: загрузка
 * ~600 МБ модели занимает секунды, перезапуск на каждой фразе был бы провалом.
 *
 * Синтез — HTTP `POST /v1/audio/speech` с `response_format=wav`. WAV выбран,
 * потому что `pcm`-ответ сервера на замере приходил коротким и почти нулевым;
 * WAV отдаётся полным файлом с корректным заголовком и разбирается локально.
 */
internal object Qwen3G4Tts {
    private const val TAG = "Qwen3G4"

    /** Частота WAV от G4 (`1ch/24kHz/16bit` на замере). */
    const val SAMPLE_RATE = 24_000

    private const val PORT = 18_080
    private const val HOST = "127.0.0.1"
    private const val HEALTH_TIMEOUT_MS = 150_000L
    private const val HEALTH_POLL_MS = 500L
    private const val RETRY_COOLDOWN_MS = 60_000L
    private const val CONNECT_MS = 5_000
    private const val SPEECH_READ_MS = 180_000
    private const val VOICE_READ_MS = 60_000
    private const val HEALTH_CONNECT_MS = 1_000
    private const val HEALTH_READ_MS = 1_000
    private const val LOG_MAX_BYTES = 4L * 1024 * 1024
    private const val HTTP_OK = 200
    private const val PCM16_MAX = 32_768f
    private const val BITS_PER_BYTE = 8

    /** Старший бит 16-битного сэмпла: всё, что выше, — отрицательное число. */
    private const val SIGN_BIT_16 = 0x8000
    private const val FULL_RANGE_16 = 0x10000

    /**
     * Референс голоса. Модель `-base` без `voice` выбирает случайного диктора
     * на каждый запрос, поэтому ответ читался разными голосами. Референс
     * регистрируется в tts-server один раз после старта и передаётся в каждом
     * запросе полем `voice`.
     */
    private const val VOICE_NAME = "callum"
    private const val VOICE_ASSET = "tts/callum-ref-24k.wav"

    private val lock = Any()
    private val requestLock = Any()

    private var process: Process? = null
    private var runningDir: String? = null
    private var lastAttemptAt = 0L
    private var voiceRegistered = false
    private var voiceAttempted = false

    /** Причина прошлого отказа; null — последний старт удался. */
    @Volatile
    var lastError: String? = null
        private set

    /** Снять cooldown после скачивания: следующий вызов попробует поднять сервер. */
    fun resetLoadAttempt() {
        synchronized(lock) {
            lastAttemptAt = 0L
            lastError = null
        }
    }

    fun stop() {
        synchronized(lock) { stopLocked() }
    }

    private fun stopLocked() {
        val p = process ?: return
        process = null
        runningDir = null
        voiceRegistered = false
        voiceAttempted = false
        runCatching { p.destroy() }
        Thread {
            runCatching { p.waitFor() }
            runCatching { p.destroyForcibly() }
        }.apply { isDaemon = true }.start()
        Log.i(TAG, "tts-server остановлен")
    }

    /**
     * Вернуть клиента, подняв сервер при необходимости.
     *
     * Блокируется на загрузке модели (до [HEALTH_TIMEOUT_MS]) — вызывается с
     * фонового потока загрузчика озвучки, а не с UI.
     */
    @Suppress("ReturnCount")
    fun start(context: Context, dir: File): Qwen3G4Client? {
        val app = context.applicationContext
        synchronized(lock) {
            val running = process
            if (running != null && running.isAlive && runningDir == dir.absolutePath) {
                registerVoice(app)
                return Qwen3G4Client(app, dir)
            }
            stopLocked()
            val now = SystemClock.elapsedRealtime()
            val previous = lastError
            if (previous != null && now - lastAttemptAt < RETRY_COOLDOWN_MS) {
                Log.w(TAG, "повторный старт отложен: $previous")
                return null
            }
            lastAttemptAt = now
            if (!Qwen3G4Models.isReady(dir)) {
                lastError = "Пакет Qwen3-TTS G4 не скачан или неполный"
                return null
            }
            val p = launch(app, dir)
            if (p == null) {
                lastError = "Не удалось запустить tts-server"
                return null
            }
            process = p
            runningDir = dir.absolutePath
            if (!waitHealthy(p)) {
                lastError = healthFailure(p)
                Log.e(TAG, lastError ?: "")
                stopLocked()
                return null
            }
            lastError = null
            Log.i(TAG, "tts-server готов: ${dir.absolutePath}")
            registerVoice(app)
            return Qwen3G4Client(app, dir)
        }
    }

    /**
     * Зарегистрировать референсный голос в живом сервере.
     *
     * Реестр голосов живёт в памяти процесса: после каждого перезапуска
     * `tts-server` регистрация повторяется. Неудача не блокирует синтез —
     * сервер просто выберет случайного диктора.
     */
    private fun registerVoice(context: Context) {
        if (voiceRegistered || voiceAttempted) return
        voiceAttempted = true
        val wav =
            runCatching {
                context.assets.open(VOICE_ASSET).use { it.readBytes() }
            }.getOrNull()
        if (wav == null || wav.size < WAV_MIN_BYTES) {
            Log.w(TAG, "нет ассета референса $VOICE_ASSET")
            return
        }
        val body =
            JSONObject()
                .put("name", VOICE_NAME)
                .put("wav_b64", android.util.Base64.encodeToString(wav, android.util.Base64.NO_WRAP))
                .toString()
        val startedAt = System.currentTimeMillis()
        runCatching {
            val conn =
                (URL("http://$HOST:$PORT/v1/audio/voices").openConnection() as HttpURLConnection).apply {
                    connectTimeout = CONNECT_MS
                    readTimeout = VOICE_READ_MS
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            try {
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code == HTTP_OK) {
                    voiceRegistered = true
                    Log.i(TAG, "голос $VOICE_NAME зарегистрирован за ${System.currentTimeMillis() - startedAt} мс")
                } else {
                    Log.w(TAG, "регистрация голоса HTTP $code: ${errorBody(conn).take(200)}")
                }
            } finally {
                conn.disconnect()
            }
        }.onFailure { Log.w(TAG, "регистрация голоса упала: ${it.message}") }
    }

    private fun launch(context: Context, dir: File): Process? {
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val loader = File(nativeDir, "libldmusl.so")
        val server = File(dir, Qwen3G4Models.SERVER)
        if (!loader.isFile || !server.isFile) {
            Log.e(TAG, "нет loader/server: ${loader.absolutePath} / ${server.absolutePath}")
            return null
        }
        val musl = runCatching { OpencodeRuntime.ensureMuslLibs(context) }.getOrNull()
        val cmd =
            listOf(
                loader.absolutePath,
                server.absolutePath,
                "--model",
                File(dir, Qwen3G4Models.TALKER).absolutePath,
                "--codec",
                File(dir, Qwen3G4Models.TOKENIZER).absolutePath,
                "--host",
                HOST,
                "--port",
                PORT.toString(),
            )
        val pb = ProcessBuilder(cmd).directory(dir)
        val libs =
            buildList {
                add(dir.absolutePath)
                musl?.let { add(it.absolutePath) }
                add(nativeDir)
            }.joinToString(":")
        val env = pb.environment()
        env["LD_LIBRARY_PATH"] = libs
        env["HOME"] = context.filesDir.absolutePath
        env["TMPDIR"] = context.cacheDir.absolutePath
        env["NO_COLOR"] = "1"
        env["PATH"] = (env["PATH"] ?: "") + ":" + nativeDir
        val log = File(context.filesDir, Qwen3G4Models.LOG)
        if (log.length() > LOG_MAX_BYTES) runCatching { log.delete() }
        pb.redirectErrorStream(true)
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(log))
        Log.i(TAG, "exec: $cmd")
        return runCatching { pb.start() }
            .onFailure { Log.e(TAG, "старт tts-server упал: ${it.message}") }
            .getOrNull()
    }

    private fun waitHealthy(p: Process): Boolean {
        val startedAt = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - startedAt < HEALTH_TIMEOUT_MS) {
            if (!p.isAlive) return false
            if (pingHealth()) return true
            Thread.sleep(HEALTH_POLL_MS)
        }
        return false
    }

    private fun healthFailure(p: Process): String =
        if (!p.isAlive) {
            "tts-server завершился при загрузке модели (см. ${Qwen3G4Models.LOG})"
        } else {
            "tts-server не ответил на /health за ${HEALTH_TIMEOUT_MS / 1000} с"
        }

    private fun pingHealth(): Boolean =
        runCatching {
            val conn =
                (URL("http://$HOST:$PORT/health").openConnection() as HttpURLConnection).apply {
                    connectTimeout = HEALTH_CONNECT_MS
                    readTimeout = HEALTH_READ_MS
                    requestMethod = "GET"
                }
            try {
                conn.responseCode == HTTP_OK
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(false)

    /** Синтез одной реплики. null — сервер/ответ не дал звука. */
    @Suppress("ReturnCount")
    fun synthesize(
        context: Context,
        dir: File,
        text: String,
    ): TtsAudio? {
        if (text.isBlank()) return null
        start(context.applicationContext, dir) ?: return null
        val startedAt = System.currentTimeMillis()
        val body =
            JSONObject()
                .put("input", text)
                .put("voice", VOICE_NAME)
                .put("language", languageOf(text))
                .put("response_format", "wav")
                .toString()
        synchronized(requestLock) {
            val conn =
                runCatching {
                    (URL("http://$HOST:$PORT/v1/audio/speech").openConnection() as HttpURLConnection).apply {
                        connectTimeout = CONNECT_MS
                        readTimeout = SPEECH_READ_MS
                        requestMethod = "POST"
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json; charset=utf-8")
                        setRequestProperty("Accept", "audio/wav")
                    }
                }.getOrNull() ?: return null
            try {
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code != HTTP_OK) {
                    Log.w(TAG, "speech HTTP $code: ${errorBody(conn).take(200)}")
                    return null
                }
                val bytes = conn.inputStream.use { it.readBytes() }
                val audio = decodeWav(bytes)
                if (audio == null) {
                    Log.w(TAG, "WAV не разобран: ${bytes.size} б")
                    return null
                }
                val totalMs = System.currentTimeMillis() - startedAt
                val duration = audio.samples.size.toFloat() / audio.sampleRate
                Log.d(
                    TAG,
                    "synth total=${totalMs}ms audio=${"%.2f".format(duration)}s " +
                        "rtf=${"%.3f".format(totalMs / 1000f / duration)}",
                )
                return audio
            } catch (t: Throwable) {
                Log.e(TAG, "synth упал: ${t.message}")
                return null
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun errorBody(conn: HttpURLConnection): String =
        runCatching { conn.errorStream?.readBytes()?.toString(Charsets.UTF_8) ?: "" }.getOrDefault("")

    /** Язык по алфавиту: G4 принимает полные имена (`russian`/`english`). */
    private fun languageOf(text: String): String =
        if (text.any { it in '\u0400'..'\u04FF' }) "russian" else "english"

    /** Разбор WAV 16-bit PCM; многоканальный сводится в моно. */
    @Suppress("ReturnCount")
    private fun decodeWav(bytes: ByteArray): TtsAudio? {
        if (bytes.size < WAV_MIN_BYTES) return null
        if (ascii(bytes, 0) != "RIFF" || ascii(bytes, 8) != "WAVE") return null
        var pos = 12
        var sampleRate = SAMPLE_RATE
        var channels = 1
        var bits = 16
        while (pos + 8 <= bytes.size) {
            val id = ascii(bytes, pos)
            val size = leInt(bytes, pos + 4)
            val dataStart = pos + 8
            when (id) {
                "fmt " -> {
                    if (dataStart + 16 > bytes.size) return null
                    channels = leShort(bytes, dataStart + 2)
                    sampleRate = leInt(bytes, dataStart + 4)
                    bits = leShort(bytes, dataStart + 14)
                }

                "data" -> {
                    if (bits != BITS_PER_BYTE * 2 || channels !in 1..2) return null
                    val end = minOf(dataStart + size, bytes.size)
                    val frameBytes = 2 * channels
                    val frames = (end - dataStart) / frameBytes
                    if (frames <= 0) return null
                    val out = FloatArray(frames)
                    var p = dataStart
                    for (i in 0 until frames) {
                        var acc = 0f
                        repeat(channels) {
                            acc += leShort(bytes, p) / PCM16_MAX
                            p += 2
                        }
                        out[i] = acc / channels
                    }
                    return TtsAudio(out, if (sampleRate > 0) sampleRate else SAMPLE_RATE)
                }
            }
            pos = dataStart + size + (size and 1)
        }
        return null
    }

    private fun ascii(bytes: ByteArray, offset: Int): String =
        String(bytes, offset, 4, Charsets.ISO_8859_1)

    /**
     * Знаковый 16-битный little-endian.
     *
     * Раньше здесь возвращалось беззнаковое 0..65535: отрицательные полуволны
     * PCM превращались в +2.0 вместо −1.0, сигнал выпрямлялся наполовину —
     * отсюда хрип и «рация» в озвучке.
     */
    private fun leShort(bytes: ByteArray, offset: Int): Int {
        val raw = (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl BITS_PER_BYTE)
        return if (raw >= SIGN_BIT_16) raw - FULL_RANGE_16 else raw
    }

    private fun leInt(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl BITS_PER_BYTE) or
            ((bytes[offset + 2].toInt() and 0xFF) shl (BITS_PER_BYTE * 2)) or
            ((bytes[offset + 3].toInt() and 0xFF) shl (BITS_PER_BYTE * 3))

    private const val WAV_MIN_BYTES = 44
}

/** Тонкая обёртка [Qwen3G4Tts] под контракт [SpeechSynth]. */
internal class Qwen3G4Client internal constructor(
    private val appContext: Context,
    private val dir: File,
) : SpeechSynth {
    override val sampleRate: Int = Qwen3G4Tts.SAMPLE_RATE

    override fun synthesize(
        text: String,
        sid: Int,
        speed: Float,
    ): TtsAudio? = Qwen3G4Tts.synthesize(appContext, dir, text)
}
