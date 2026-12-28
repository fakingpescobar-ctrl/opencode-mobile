package org.opencode.mobile.installer

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.opencode.mobile.ChatUiCommand
import org.opencode.mobile.DiagnosticsCommand
import org.opencode.mobile.MemoryCoreCommand
import org.opencode.mobile.account.LikedPage
import org.opencode.mobile.account.PlaylistEdit
import org.opencode.mobile.account.PlaylistPage
import org.opencode.mobile.account.PlaylistPlayback
import org.opencode.mobile.account.PlaylistSummary
import org.opencode.mobile.account.YandexAccountController
import org.opencode.mobile.account.YandexAccountRequestValidator
import org.opencode.mobile.account.YandexPlaylistPlayer
import org.opencode.mobile.media.CatalogTrack
import org.opencode.mobile.media.MediaAppSnapshot
import org.opencode.mobile.media.MediaControlController
import org.opencode.mobile.media.MediaControlRequestValidator
import org.opencode.mobile.media.MediaUiAutomation
import org.opencode.mobile.media.MediaUiBounds
import org.opencode.mobile.media.MediaUiCandidate
import org.opencode.mobile.media.MediaUiClickRequestValidator
import org.opencode.mobile.media.MediaUiOutcome
import org.opencode.mobile.media.MediaUiSwipeRequestValidator
import org.opencode.mobile.media.MediaWire
import org.opencode.mobile.media.ScreenshotOutcome
import org.opencode.mobile.media.screenshotFile
import org.opencode.mobile.net.DeviceNetCollector
import org.opencode.mobile.net.DeviceNetWire
import org.opencode.mobile.tts.TtsConfig
import org.opencode.mobile.tts.TtsNarrator
import org.opencode.mobile.tts.TtsSelfTest
import org.opencode.mobile.tts.TtsStats
import org.opencode.mobile.tts.silero.SileroPackFiles
import org.opencode.mobile.tts.silero.SileroSelfTest
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

/**
 * Небольшой loopback RPC только для локального opencode MCP.
 * Поддерживает установку APK и ограниченный запуск launcher-приложений.
 *
 * Каждый запрос обязан иметь Bearer-токен, выданный текущему процессу приложения.
 * Наружу сокет не слушает; токен передаётся memory.js через environment.
 */
@Suppress("MagicNumber", "TooManyFunctions", "LargeClass")
object AppInstallBridge {
    const val PORT = 4202
    const val ENV_TOKEN = "MOBILE_INSTALL_TOKEN"
    const val ENV_PORT = "MOBILE_INSTALL_PORT"

    private const val TAG = "AppInstallBridge"
    private const val MAX_HEADER_BYTES = 16 * 1024
    private const val MAX_BODY_BYTES = 32 * 1024
    private const val SOCKET_TIMEOUT_MS = 10_000
    private const val UI_CLICK_HARD_TIMEOUT_GRACE_MS = 3_000L

    private data class Request(
        val method: String,
        val path: String,
        val query: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private val lock = Any()
    private val executor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "app-install-rpc").apply {
            isDaemon = true
        }
    }

    /**
     * Клик по чужому окну ждёт, пока нужное окно появится, - то есть блокирует поток на весь бюджет.
     * На пуле RPC (а он на два потока) это значит «половина моста лежит», поэтому клики получают
     * собственный поток. Побочный, но полезный эффект: клики выстраиваются в очередь, а не
     * отбивают друг у друга занятость.
     */
    private val uiClickExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "media-ui-click").apply {
            isDaemon = true
        }
    }
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var started = false

    @Volatile
    private var token: String = ""

    /** Контекст приложения: нужен маршрутам, которые читают настройки (озвучка). */
    @Volatile
    private var appContext: Context? = null

    fun start(context: Context) {
        synchronized(lock) {
            if (started) return
            appContext = context.applicationContext
            ApkInstaller.initialize(context)
            InstalledAppController.initialize(context)
            MediaControlController.initialize(context)
            YandexAccountController.initialize(context)
            YandexPlaylistPlayer.initialize(context)
            val nextToken = token.ifBlank { UUID.randomUUID().toString() }
            val socket =
                runCatching {
                    ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1"))
                }.getOrElse { error ->
                    Log.e(TAG, "Cannot bind loopback installer bridge", error)
                    return
                }
            serverSocket = socket
            token = nextToken
            started = true
            thread(name = "app-install-accept", isDaemon = true) { acceptLoop(socket) }
            Log.i(TAG, "Installer bridge listening on 127.0.0.1:$PORT")
        }
    }

    fun environment(): Map<String, String> {
        val currentToken =
            token.ifBlank {
                synchronized(lock) {
                    token.ifBlank { UUID.randomUUID().toString().also { token = it } }
                }
            }
        return mapOf(ENV_TOKEN to currentToken, ENV_PORT to PORT.toString())
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed && started) {
            val client =
                runCatching { socket.accept() }.getOrElse {
                    if (started) Log.w(TAG, "Installer bridge accept failed", it)
                    return
                }
            executor.execute { serve(client) }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun serve(client: Socket) {
        client.use {
            client.soTimeout = SOCKET_TIMEOUT_MS
            val input = BufferedInputStream(client.getInputStream())
            val output = BufferedOutputStream(client.getOutputStream())
            val request =
                runCatching { readRequest(input) }.getOrElse { error ->
                    writeJson(output, 400, error(error))
                    return
                }
            if (!authorized(request.headers)) {
                writeJson(output, 401, error("unauthorized"))
                return
            }
            try {
                route(output, request)
            } catch (failure: Exception) {
                // Разбор кода и текста - в AppInstallWire.httpFailure: там же объяснено, почему
                // JSONException обязан быть 400, а не 500. Логируем только настоящие сбои.
                val httpFailure = AppInstallWire.httpFailure(failure)
                if (httpFailure.code >= AppInstallWire.SERVER_ERROR) {
                    Log.w(TAG, "Installer bridge request failed", failure)
                }
                writeJson(output, httpFailure.code, error(httpFailure.message))
            }
        }
    }

    /** Таблица роутов: добавление endpoint-а не раздувает сложность dispatch-а. */
    private data class Route(
        val method: String,
        val path: String,
        val handler: (BufferedOutputStream, Request) -> Unit,
    )

    private fun route(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val match = routes().firstOrNull { it.method == request.method && it.path == request.path }
        if (match != null) {
            match.handler(output, request)
        } else {
            writeJson(output, 404, error("not found"))
        }
    }

    private fun routes(): List<Route> =
        listOf(
            Route("GET", "/v1/health") { output, _ -> writeHealth(output) },
            Route("GET", "/v1/apps", ::listApps),
            Route("GET", "/v1/apps/status", ::status),
            Route("POST", "/v1/apps/launch", ::launchApp),
            // Снимок экрана: обычный screencap оболочке агента запрещён (untrusted_app),
            // поэтому кадр берёт служба доступности. Имя файла — параметр name,
            // без него метка времени; файл всегда ложится в Download.
            Route("GET", "/v1/screen/shot", ::screenShot),
            // Экран диагностики: команда «открой»/«закрой» из моста. Раньше его
            // мог открыть только палец по иконке «i»: у оболочки агента нет
            // INJECT_EVENTS, а у службы доступности — жестов. Мост живёт в том
            // же процессе, что и оверлей, поэтому пишет общее состояние напрямую.
            Route("POST", "/v1/ui/diagnostics", ::uiDiagnostics),
            // Показать конкретную секцию: раскрыть и подтянуть в кадр. Нужно
            // агенту, чтобы проверять вид своими глазами, а не просить человека
            // прокрутить и нажать: прокрутка и тап ему недоступны.
            Route("POST", "/v1/ui/diagnostics/focus", ::uiDiagnosticsFocus),
            // Readback по фокусу: POST говорит «просьба записана», этот GET —
            // «секция её забрала», с тем же seq. Без него агент проверяет форму
            // ответа, а не состояние секции (issue #1).
            Route("GET", "/v1/ui/diagnostics/readback", ::uiDiagnosticsReadback),
            // Панель шапки чата: открыть (`panel`) или закрыть (`panel: null`).
            // Тап оболочке агента недоступен (INJECT_EVENTS), поэтому «покажи
            // озвучку» — это запись общего состояния, а не нажатие.
            Route("POST", "/v1/ui/panel", ::uiPanel),
            // Readback по панели: POST говорит «просьба записана», этот GET —
            // «оверлей её применил». Совпал seq — просьба дошла; видимость на
            // экране по-прежнему доказывает только кадр.
            Route("GET", "/v1/ui/panel", ::uiPanelReadback),
            // Экран «Ядро памяти»: открыть/закрыть напрямую. Иконка в шапке —
            // это Compose-состояние MemoryCoreCommand, поэтому мост пишет его
            // без касания экрана; GET — readback, что оверлей применил.
            Route("POST", "/v1/ui/memorycore", ::uiMemoryCore),
            Route("GET", "/v1/ui/memorycore", ::uiMemoryCoreReadback),
            // Универсальное нажатие по тексту/описанию/прямоугольнику через
            // службу доступности. Нужно агенту, чтобы самому пройти карточку
            // MemoryCore (L0/L1/карта) и проверить экран кадром, а не просить
            // человека нажимать и прокручивать.
            Route("POST", "/v1/ui/click", ::uiClick),
            // Свайп: прокрутка содержимого, у которого в дереве нет своей кнопки.
            Route("POST", "/v1/ui/swipe", ::uiSwipe),
            // Состояние озвучки и исход последнего куска текста: причина тишины
            // без похода в UI и без слуха (движок, фильтр или вывод).
            Route("GET", "/v1/ui/tts", ::uiTts),
            // Самопроверка движка: синтез в WAV, замер пика и, по желанию, звук.
            Route("POST", "/v1/ui/tts/test", ::uiTtsTest),
            // Сетевая информация устройства: агенту недоступны /proc/net и netlink,
            // но приложению доступен ConnectivityManager/NetworkInterface (public API).
            Route("GET", "/v1/device/net", ::deviceNet),
            // Silero этап 1: скрытый тестовый синтез без UI (R            Route("GET", "/v1/device/net", ::deviceNet),D, замер RTF).
            Route("GET", "/v1/tts/silero-test", ::sileroTest),
            Route("POST", "/v1/apps/install", ::install),
            // Из /v1/media/* живёт только like: лайк у Яндекс Музыки идёт кастомной
            // командой сессии, и REST/OAuth его не заменяют. Остальные десять маршрутов
            // обслуживали инструменты, которых в выдаче агента больше нет, - держать
            // обработчики значило бы держать вход, которым никто не пользуется.
            Route("POST", "/v1/media/like", ::likeMedia),
            // MediaSession-транспорт: работает по активной сессии и НЕ запускает activity, а
            // значит не упирается в Android BAL (result code=102), который блокирует запуск
            // Яндекс.Музыки из фонового serve. Это запасной путь, когда приложение ещё живо,
            // но поднять его из фона система не даёт.
            Route("POST", "/v1/media/status", ::mediaStatus),
            Route("POST", "/v1/media/control", ::mediaControl),
            Route("GET", "/v1/media/apps", ::mediaApps),
            // Честный ответ на «почему Яндекс.Музыка не поднялась»: выдано ли то самое
            // SYSTEM_ALERT_WINDOW, без которого BAL запрещает фоновому serve любой запуск.
            Route("GET", "/v1/launch/blocker", ::launchBlocker),
            Route("POST", "/v1/account/yandex/connect", ::connectYandex),
            Route("POST", "/v1/account/yandex/device/poll", ::yandexDevicePoll),
            Route("GET", "/v1/account/yandex/status", ::yandexStatus),
            Route("POST", "/v1/account/yandex/disconnect", ::disconnectYandex),
            Route("GET", "/v1/account/yandex/likes", ::yandexLikes),
            Route("GET", "/v1/account/yandex/playlists", ::yandexPlaylists),
            Route("GET", "/v1/account/yandex/playlist", ::yandexPlaylist),
            Route("POST", "/v1/account/yandex/playlist/track/add", ::yandexPlaylistAddTrack),
            Route("POST", "/v1/account/yandex/playlist/track/remove", ::yandexPlaylistRemoveTrack),
            Route("POST", "/v1/account/yandex/playlist/play", ::yandexPlaylistPlay),
        )

    private fun writeHealth(output: BufferedOutputStream) {
        writeJson(output, 200, JSONObject().put("ok", true).put("service", "android-app-install"))
    }

    private fun listApps(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val spec =
            AppControlRequestValidator.list(
                query = parameter(request.query, "query"),
                limit = optionalIntParameter(request.query, "limit"),
            )
        val apps = InstalledAppController.listApps(spec)
        val items =
            JSONArray().apply {
                apps.forEach { app -> put(app.toJson()) }
            }
        writeJson(
            output,
            200,
            JSONObject().put("ok", true).put("count", apps.size).put("apps", items),
        )
    }

    private fun launchApp(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val body = jsonObject(request)
        val spec = AppControlRequestValidator.launch(body.getString("package"))
        val app = InstalledAppController.launchApp(spec)
        writeJson(output, 200, AppInstallWire.launchResponse(app))
    }

    /**
     * Тестовый синтез Silero (этап 1, R&D): фраза → WAV в filesDir + JSON со временем и RTF.
     * Препроцессор RuVoice не портирован: ударения и числа читаются как есть - это ожидаемо.
     */
    private fun sileroTest(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val context = appContext
        if (context == null) {
            writeJson(output, 503, error("bridge is not started"))
            return
        }
        val text = parameter(request.query, "text")?.takeIf { it.isNotBlank() } ?: SileroSelfTest.DEFAULT_TEXT
        val voice = parameter(request.query, "voice")?.takeIf { it.isNotBlank() } ?: SileroPackFiles.DEFAULT_VOICE
        val speed = parameter(request.query, "speed")?.toFloatOrNull()?.takeIf { it.isFinite() } ?: 1f
        try {
            writeJson(output, 200, SileroSelfTest.run(context, text, voice, speed))
        } catch (failure: IllegalStateException) {
            writeJson(output, 500, error(failure.message ?: "silero synthesis failed"))
        } catch (failure: IllegalArgumentException) {
            writeJson(output, 500, error(failure.message ?: "silero synthesis failed"))
        }
    }

    /**
     * Сетевая информация устройства для агента.
     *
     * Shell-процесс агента (untrusted_app) не видит /proc/net и не может ходить в
     * netlink, а у приложения есть доступ к публичным Java API сети. Только сетевые
     * интерфейсы и активная сеть — никаких приватных идентификаторов устройства.
     */
    @Suppress("UnusedParameter")
    private fun deviceNet(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val context = appContext
        if (context == null) {
            writeJson(output, 503, error("bridge is not started"))
            return
        }
        val snapshot = DeviceNetCollector.collect(context, System.currentTimeMillis())
        writeJson(output, 200, DeviceNetWire.toJson(snapshot))
    }

    /**
     * Снимок экрана для агента: файл в Download и честный исход.
     *
     * 409, а не 500: «служба доступности выключена» — состояние телефона, которое
     * чинится включением службы, а не сбой моста. Агент читает reason и говорит
     * человеку, что именно включить.
     */
    private fun screenShot(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val dest = screenshotFile(parameter(request.query, "name"), System.currentTimeMillis())
        when (val outcome = MediaUiAutomation.screenshot(dest)) {
            is ScreenshotOutcome.Saved ->
                writeJson(
                    output,
                    200,
                    JSONObject()
                        .put("ok", true)
                        .put("path", outcome.file.path)
                        .put("width", outcome.width)
                        .put("height", outcome.height)
                        .put("bytes", outcome.bytes),
                )

            is ScreenshotOutcome.Failed -> writeJson(output, 409, error(outcome.reason))
        }
    }

    /**
     * Показать или скрыть экран диагностики.
     *
     * Тело необязательно: пустое тело = `{"open": true}`, то есть «открой».
     * Ответ несёт состояние ПОСЛЕ вызова: `"open": false` — это «закрыл», а не
     * «не смог»; отказ выглядел бы как 4xx/5xx.
     */
    private fun uiDiagnostics(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val body = jsonObject(request)
        val open = body.optionalBoolean("open") ?: true
        val now = DiagnosticsCommand.setOpen(open)
        writeJson(
            output,
            200,
            JSONObject()
                .put("ok", true)
                .put("screen", "diagnostics")
                .put("open", now),
        )
    }

    /**
     * Показать секцию диагностики: раскрыть её и подтянуть в кадр.
     *
     * Ответ — «просьба принята», а не «секция найдена»: заголовки живут в
     * композабле, и сверка идёт там. По seq видно, что это новая просьба, а не
     * эхо прошлой; дошла ли она до секции — GET /v1/ui/diagnostics/readback,
     * а что реально видно на экране — только кадр.
     *
     * `expand=false` — только прокрутить, не раскрывая: у свёрнутой секции
     * высота меньше, и она гарантированно влезает в кадр целиком.
     */
    private fun uiDiagnosticsFocus(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val body = jsonObject(request)
        val section = body.optionalString("section").orEmpty()
        if (section.isEmpty()) {
            writeJson(output, 400, JSONObject().put("ok", false).put("error", "section required"))
            return
        }
        val expand = body.optionalBoolean("expand") ?: true
        val accepted = DiagnosticsCommand.focusSection(section, expand)
        writeJson(
            output,
            200,
            JSONObject()
                .put("ok", true)
                .put("accepted", true)
                .put("section", accepted.section)
                .put("expand", accepted.expand)
                .put("seq", accepted.seq),
        )
    }

    /**
     * Что секция диагностики реально применила после последней просьбы.
     *
     * `accepted:true` у POST /focus значит только «просьба записана»: заголовок
     * сверяется в композабле, в другом потоке. Здесь отдаётся seq, который секция
     * забрала через claimFocus. Агент сравнивает его с seq из POST: совпало —
     * просьба дошла до секции, нет — ещё не дошла или адрес не тот. Видимость на
     * экране по-прежнему доказывает только кадр.
     */
    // GET без параметров: request нужен только сигнатуре Route, телу он не нужен.
    @Suppress("UnusedParameter")
    private fun uiDiagnosticsReadback(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val applied = DiagnosticsCommand.appliedFocus.value
        writeJson(
            output,
            200,
            JSONObject()
                .put("ok", true)
                .put(
                    "applied",
                    applied?.let {
                        JSONObject()
                            .put("section", it.section)
                            .put("expand", it.expand)
                            .put("seq", it.seq)
                    } ?: JSONObject.NULL,
                ),
        )
    }

    /**
     * Открыть панель шапки чата по просьбе агента.
     *
     * `accepted: true` значит только «просьба записана в общее состояние»: панель
     * ставит композиция в другом потоке. Применение проверяется `GET /v1/ui/panel`,
     * а видимость — кадром экрана, как и у секций диагностики.
     */
    private fun uiPanel(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val body = jsonObject(request)
        val accepted =
            try {
                ChatUiCommand.open(body.optionalString("panel"))
            } catch (failure: IllegalArgumentException) {
                writeJson(output, 400, error(failure.message ?: "bad panel"))
                return
            }
        writeJson(
            output,
            200,
            JSONObject()
                .put("ok", true)
                .put("accepted", true)
                .put("panel", accepted.panel ?: JSONObject.NULL)
                .put("seq", accepted.seq),
        )
    }

    // GET без параметров: request нужен только сигнатуре Route, телу он не нужен.
    @Suppress("UnusedParameter")
    private fun uiPanelReadback(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val applied = ChatUiCommand.applied.value
        writeJson(
            output,
            200,
            JSONObject()
                .put("ok", true)
                .put(
                    "applied",
                    applied?.let {
                        JSONObject()
                            .put("panel", it.panel ?: JSONObject.NULL)
                            .put("seq", it.seq)
                    } ?: JSONObject.NULL,
                ),
        )
    }

    /**
     * Показать или скрыть экран «Ядро памяти».
     *
     * Тело необязательно: пустое тело = `{"open": true}`. Ответ несёт состояние
     * ПОСЛЕ вызова, поэтому `"open": false` — это «закрыл», а не «не смог».
     */
    private fun uiMemoryCore(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val body = jsonObject(request)
        val open = body.optionalBoolean("open") ?: true
        val applied = MemoryCoreCommand.setOpen(open)
        writeJson(output, 200, JSONObject().put("ok", true).put("open", applied))
    }

    @Suppress("UnusedParameter")
    private fun uiMemoryCoreReadback(
        output: BufferedOutputStream,
        request: Request,
    ) {
        writeJson(output, 200, JSONObject().put("ok", true).put("open", MemoryCoreCommand.visible.value))
    }

    /**
     * Нажать узел по тексту/описанию/ресурсу или по прямоугольнику.
     *
     * Исход честный: найден и нажат — 200, узел не нашёлся — 404 со списком
     * кандидатов и их рамками, служба выключена или действие не прошло — 409.
     * Так агент отличает «не тот экран» от «телефон не дал нажать».
     */
    private fun uiClick(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val body = jsonObject(request)
        val spec =
            try {
                MediaUiClickRequestValidator.click(
                    packageName = body.optionalString("package") ?: selfPackage(),
                    textContains = body.stringList("text"),
                    contentDescriptions = body.stringList("content_description"),
                    resourceIds = body.stringList("resource_id"),
                    bounds = body.optionalBounds("bounds"),
                    action = body.optionalString("action"),
                    text = body.optionalString("text_value"),
                    timeoutMs = body.optionalLong("timeout_ms"),
                )
            } catch (failure: IllegalArgumentException) {
                writeJson(output, 400, error(failure.message ?: "bad ui target"))
                return
            }
        val outcome = MediaUiAutomation.perform(spec.target, spec.action, spec.timeoutMs)
        val status =
            when (outcome) {
                is MediaUiOutcome.Performed -> 200
                is MediaUiOutcome.NotFound -> 404
                else -> 409
            }
        writeJson(output, status, outcome.toJson())
    }

    /**
     * Свайп между двумя точками: прокрутка содержимого, у которого нет кнопки.
     *
     * Успех — 200; служба выключена, жест отменён или координаты кривые — 409/400.
     */
    private fun uiSwipe(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val body = jsonObject(request)
        val spec =
            try {
                MediaUiSwipeRequestValidator.swipe(
                    fromX = body.requiredInt("from_x"),
                    fromY = body.requiredInt("from_y"),
                    toX = body.requiredInt("to_x"),
                    toY = body.requiredInt("to_y"),
                    durationMs = body.optionalLong("duration_ms"),
                )
            } catch (failure: IllegalArgumentException) {
                writeJson(output, 400, error(failure.message ?: "bad swipe"))
                return
            }
        val refused = MediaUiAutomation.swipe(spec)
        if (refused == null) {
            writeJson(output, 200, JSONObject().put("ok", true).put("state", "swiped"))
        } else {
            writeJson(output, 409, JSONObject().put("ok", false).put("state", "failed").put("reason", refused))
        }
    }

    private fun selfPackage(): String =
        // checkNotNull, а не error(): в этом классе есть свой error() -> JSONObject,
        // и он перекрывает stdlib-версию.
        checkNotNull(appContext) { "android bridge is not started" }.packageName

    private fun MediaUiOutcome.toJson(): JSONObject =
        when (this) {
            is MediaUiOutcome.Performed ->
                JSONObject()
                    .put("ok", true)
                    .put("state", "performed")
                    .put("action", action.kind)
                    .put("label", label)
                    .put("window_focused", windowFocused)
                    .put("gesture_used", gestureUsed)

            is MediaUiOutcome.Rejected ->
                JSONObject()
                    .put("ok", false)
                    .put("state", "rejected")
                    .put("label", label)
                    .put("reason", reason)

            is MediaUiOutcome.NotFound ->
                JSONObject()
                    .put("ok", false)
                    .put("state", "not_found")
                    .put("candidates", JSONArray().apply { candidates.forEach { put(it.toJson()) } })

            is MediaUiOutcome.Failed ->
                JSONObject()
                    .put("ok", false)
                    .put("state", "failed")
                    .put("reason", reason)
        }

    private fun MediaUiCandidate.toJson(): JSONObject =
        JSONObject()
            .put("label", label ?: JSONObject.NULL)
            .put("clickable", clickable)
            .put("editable", editable)
            .put(
                "bounds",
                bounds?.let {
                    JSONObject()
                        .put("left", it.left)
                        .put("top", it.top)
                        .put("right", it.right)
                        .put("bottom", it.bottom)
                } ?: JSONObject.NULL,
            )

    /**
     * Состояние озвучки: что выбрано, что поднялось и что стало с последним текстом.
     *
     * Три причины тишины различимы по полям, а не по догадке: `fallback` — движок
     * не тот, что выбран; `last.note = filtered` — фильтр выбросил фразу;
     * `last.note = queued` при `speaking = false` — звук ушёл в трек и уже кончился.
     */
    @Suppress("UnusedParameter")
    private fun uiTts(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val context = appContext
        if (context == null) {
            writeJson(output, 503, error("bridge is not started"))
            return
        }
        val cfg = TtsConfig.read(context)
        val last = TtsStats.last()
        writeJson(
            output,
            200,
            JSONObject()
                .put("ok", true)
                .put("engine", cfg.engine.prefValue)
                .put("on", cfg.isEnabled)
                .put("model", cfg.model)
                .put("pack", cfg.sileroPack)
                .put("sid", cfg.sid)
                .put("speed", cfg.speechRate.toDouble())
                .put("dump", cfg.dumpPcm)
                .put("speaking", TtsNarrator.isSpeaking())
                .put("fallback", TtsNarrator.fallbackReason.value ?: JSONObject.NULL)
                .put(
                    "last",
                    last?.let {
                        JSONObject()
                            .put("at", it.at)
                            .put("chars", it.chars)
                            .put("chunks", it.chunks)
                            .put("spoken", it.spoken)
                            .put("note", it.note)
                            .put("head", it.head)
                    } ?: JSONObject.NULL,
                ),
        )
    }

    /**
     * Самопроверка озвучки: синтез известной фразы в WAV и, по просьбе, звук.
     *
     * Нужна, чтобы «я не слышу» перестало быть единственным свидетельством:
     * `ok` и `peak` говорят, есть ли сигнал, `duration_sec` — сколько его,
     * `file` — где лежит, `played` — ушёл ли он в тот же AudioTrack.
     */
    private fun uiTtsTest(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val context = appContext
        if (context == null) {
            writeJson(output, 503, error("bridge is not started"))
            return
        }
        val body = jsonObject(request)
        val text = body.optionalString("text")?.takeIf { it.isNotBlank() } ?: TtsSelfTest.DEFAULT_TEXT
        val play = body.optionalBoolean("play") ?: false
        val result = TtsSelfTest.run(context, text, play)
        writeJson(
            output,
            200,
            JSONObject()
                .put("ok", result.ok)
                .put("reason", result.reason ?: JSONObject.NULL)
                .put("engine", result.engine)
                .put("effective", result.effective)
                .put("samples", result.samples)
                .put("sample_rate", result.sampleRate)
                .put("duration_sec", result.durationSec)
                .put("peak", result.peak)
                .put("file", result.file ?: JSONObject.NULL)
                .put("played", result.played)
                .put("synth_text", result.synthText)
                .put("text_problems", result.textProblems.joinToString("; "))
                .put("debug", result.debug),
        )
    }

    private fun status(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val id = parameter(request.query, "id")
        require(!id.isNullOrBlank()) { "id is required" }
        val status = requireNotNull(ApkInstaller.status(id)) { "unknown install job" }
        writeJson(output, 200, JSONObject().put("ok", true).put("job", status.toJson()))
    }

    /**
     * То же, но для работы, которая держится минуту: запуск плейлиста ждёт загрузку экрана,
     * тап, а затем чтение сессии, и на пуле RPC (а он на два потока) это значит «половина моста
     * лежит». Пул один, но долгие вещи на нём и не живут.
     *
     * `SwallowedException` подавлен намеренно: обёртка `ExecutionException` выбрасывается,
     * а наружу уходит её причина - именно её должен видеть вызывающий, а не «ui job failed».
     */
    @Suppress("SwallowedException")
    private fun <T> offRpcPool(
        budgetMs: Long,
        what: String,
        action: () -> T,
    ): T? {
        val settled = CompletableFuture<T>()
        uiClickExecutor.execute {
            // Ошибку отдаём в future, а не бросаем в поток: иначе она уходит в uncaught handler,
            // future не завершается никогда, и вызовер честно ждёт весь бюджет, чтобы потом
            // соврать про таймаут вместо реальной причины.
            runCatching { action() }
                .onSuccess { settled.complete(it) }
                .onFailure { error ->
                    settled.completeExceptionally(
                        IllegalStateException("$what failed: ${error.message}", error),
                    )
                }
        }
        return try {
            settled.get(budgetMs, TimeUnit.MILLISECONDS)
        } catch (timeout: TimeoutException) {
            null
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        }
    }

    private fun connectYandex(
        output: BufferedOutputStream,
        @Suppress("UNUSED_PARAMETER") request: Request,
    ) {
        val status = YandexAccountController.startConnect()
        writeJson(
            output,
            200,
            JSONObject()
                .put("ok", true)
                .put("account", status.toJson())
                // Отдельным полем, а не внутри status: именно это должен сделать агент —
                // показать юзеру код, дождаться подтверждения и позвать poll, а не считать
                // задачу выполненной. Окно жизни кода — пять минут, поэтому промедление
                // агента здесь стоит реально: код протухнет и вход придётся начинать заново.
                .put(
                    "next_step",
                    "show the user account.device_prompt.user_code with " +
                        "account.device_prompt.verification_url, then poll /v1/account/yandex/device/poll " +
                        "every account.device_prompt.interval_seconds seconds",
                ),
        )
    }

    /**
     * Один опрос device-flow.
     *
     * Отдельный поток не нужен: мост уже обслуживает каждое соединение на своём пуле, и
     * остальные сетевые эндпоинты Яндекса ходят так же. Свой поток заводить было бы
     * дублированием — опрос занимает ровно один запрос с тем же таймаутом, что и чтение
     * библиотеки. [offRpcPool] тут не подходит: он для долгих заданий с бюджетом
     * ожидания, а не для одиночного запроса.
     */
    private fun yandexDevicePoll(
        output: BufferedOutputStream,
        @Suppress("UNUSED_PARAMETER") request: Request,
    ) {
        val outcome =
            runCatching { YandexAccountController.pollConnect() }
                .getOrElse { error ->
                    YandexAccountController.Outcome.Rejected(error.message ?: "device authorization failed")
                }
        writeJson(output, 200, outcome.toJson())
    }

    private fun yandexStatus(
        output: BufferedOutputStream,
        @Suppress("UNUSED_PARAMETER") request: Request,
    ) {
        val status = YandexAccountController.status()
        writeJson(output, 200, JSONObject().put("ok", true).put("account", status.toJson()))
    }

    private fun disconnectYandex(
        output: BufferedOutputStream,
        @Suppress("UNUSED_PARAMETER") request: Request,
    ) {
        YandexAccountController.disconnect()
        val status = YandexAccountController.status()
        writeJson(output, 200, JSONObject().put("ok", true).put("account", status.toJson()))
    }

    private fun yandexLikes(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val (offset, limit) =
            YandexAccountRequestValidator.page(
                offset = parameter(request.query, "offset"),
                limit = parameter(request.query, "limit"),
            )
        val page = YandexAccountController.readLikes(offset, limit)
        writeJson(output, 200, JSONObject().put("ok", true).put("likes", page.toJson()))
    }

    @Suppress("UNUSED_PARAMETER")
    private fun yandexPlaylists(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val playlists = YandexAccountController.readPlaylists()
        val items = JSONArray().apply { playlists.forEach { put(it.toJson()) } }
        writeJson(
            output,
            200,
            JSONObject().put("ok", true).put("count", playlists.size).put("playlists", items),
        )
    }

    private fun yandexPlaylist(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val kind = YandexAccountRequestValidator.playlistKind(parameter(request.query, "kind"))
        val (offset, limit) =
            YandexAccountRequestValidator.page(
                offset = parameter(request.query, "offset"),
                limit = parameter(request.query, "limit"),
            )
        val page = YandexAccountController.readPlaylist(kind, offset, limit)
        writeJson(output, 200, JSONObject().put("ok", true).put("playlist", page.toJson()))
    }

    /**
     * Кладёт трек в плейлист.
     *
     * Намеренно тонкий мост: ревизия, позиция и `albumId` — вещи, которые обязан решать
     * владелец аккаунта ([YandexAccountController]), а не проксировать агент. Иначе агент
     * получает право составить diff по чужой ревизии и узнаёт об этом только из 400.
     */
    private fun yandexPlaylistAddTrack(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val body = jsonObject(request)
        val kind = YandexAccountRequestValidator.playlistKind(body.optionalString("kind"))
        val edit =
            YandexAccountController.addTrackToPlaylist(
                kind = kind,
                trackId = YandexAccountRequestValidator.trackId(body.optionalString("track_id")),
                at = YandexAccountRequestValidator.insertPosition(body.optionalString("at")),
            )
        writeJson(output, 200, JSONObject().put("ok", true).put("edit", edit.toJson()))
    }

    /** Убирает трек из плейлиста; позиция вычисляется по прочитанному плейлисту, агент её не задаёт. */
    private fun yandexPlaylistRemoveTrack(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val body = jsonObject(request)
        val kind = YandexAccountRequestValidator.playlistKind(body.optionalString("kind"))
        val edit =
            YandexAccountController.removeTrackFromPlaylist(
                kind = kind,
                trackId = YandexAccountRequestValidator.trackId(body.optionalString("track_id")),
            )
        writeJson(output, 200, JSONObject().put("ok", true).put("edit", edit.toJson()))
    }

    private fun yandexPlaylistPlay(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val kind = YandexAccountRequestValidator.playlistKind(jsonObject(request).optionalString("kind"))
        val budget = YandexPlaylistPlayer.WORST_CASE_MS + UI_CLICK_HARD_TIMEOUT_GRACE_MS
        val playback =
            offRpcPool(budget, "playlist playback") { YandexAccountController.playPlaylist(kind) }
                ?: return writeJson(
                    output,
                    200,
                    JSONObject()
                        .put("ok", false)
                        .put(
                            "playback",
                            JSONObject()
                                .put("kind", kind)
                                .put("started", false)
                                .put("message", "playlist playback did not answer inside ${budget / 1000}s"),
                        ),
                )
        writeJson(output, 200, JSONObject().put("ok", playback.started).put("playback", playback.toJson()))
    }

    private fun likeMedia(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val body = jsonObject(request)
        val spec =
            MediaControlRequestValidator.like(
                action = body.optionalString("action"),
                packageName = body.optionalString("package"),
            )
        val result = MediaControlController.like(spec)
        writeJson(output, 200, MediaWire.likeResponse(result))
    }

    /** Текущее состояние плеера через активную MediaSession - без запуска приложения. */
    private fun mediaStatus(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val body = jsonObject(request)
        // package необязателен: контроллер сам найдёт единственную живую сессию и в ошибке
        // перечислит кандидатов. Обязателен он ровно там, где сессий несколько.
        val result = MediaControlController.status(MediaControlRequestValidator.status(body.optionalString("package")))
        writeJson(output, 200, MediaWire.statusResponse(result))
    }

    /**
     * Команда транспорта: play, pause, play_pause, next, previous, stop.
     *
     * Перемотки тут нет намеренно: `MediaController.TransportControls` не умеет seek-to-offset,
     * а телефон всё равно не возобновляет с паузы. Полный список — в [MediaCommand.fromWireName],
     * и enum агентского инструмента session_control обязан совпадать с ним, иначе заявленное
     * значение будет отвергаться валидатором с 400.
     *
     * Это то, чем Ynison не может: сессия уже активна, поэтому команда уходит прямо в
     * [android.media.session.MediaController] и Android ничего запускать не пытается.
     */
    private fun mediaControl(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val body = jsonObject(request)
        val result =
            MediaControlController.control(
                MediaControlRequestValidator.control(
                    action = body.optionalString("action"),
                    packageName = body.optionalString("package"),
                ),
            )
        writeJson(output, 200, MediaWire.controlResponse(result))
    }

    /**
     * Диагностика фонового запуска.
     *
     * Android не даёт приложению без видимого окна запускать чужую activity: `startActivity`
     * возвращает успех, но старт режется с `result code=102 (BAL_BLOCK)`. Serve живёт как
     * foreground service, то есть ровно в этой ситуации. Единственное штатное исключение -
     * выданное `SYSTEM_ALERT_WINDOW`, и оно выдаётся пользователем руками, поэтому агент должен
* знать текущее состояние и уметь показать, куда идти, вместо того чтобы повторять запуск.
     *
     * Тело запроса не нужно: спрашивать тут не о чем - маршрут возвращает состояние права.
     */
    @Suppress("UnusedParameter")
    private fun launchBlocker(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val granted = InstalledAppController.canDrawOverlays()
        writeJson(
            output,
            200,
            JSONObject()
                .put(
                    "ok",
                    true,
                ).put("system_alert_window_granted", granted)
                .put(
                    "background_launch_allowed",
                    granted,
                ).put(
                    "hint",
                    if (granted) {
                        "SYSTEM_ALERT_WINDOW is granted: launching other apps from the background is allowed"
                    } else {
                        "SYSTEM_ALERT_WINDOW is NOT granted, so Android blocks any background app " +
                            "launch with BAL_BLOCK (result code=102). Grant it in Settings -> Apps -> " +
                            "Display over other apps -> OpenCode. Until then use /v1/media/* , which " +
                            "drives the active MediaSession and never starts an activity."
                    },
                ).put("settings_action", "android.settings.action.MANAGE_OVERLAY_PERMISSION"),
        )
    }

    /**
     * Какие приложения вообще публикуют MediaSession - нужно, чтобы понять, к кому есть доступ.
     *
     * Параметры читаются из query-строки, а не из тела: маршрут GET, а fetch тела на нём не
     * отправляет. Раньше `package` брался из `jsonObject(request)`, то есть был null всегда, а
     * `limit` был прибит к 50 - оба поля выглядели рабочими и не делали ничего.
     */
    private fun mediaApps(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val spec =
            MediaControlRequestValidator.list(
                query = parameter(request.query, "query"),
                limit = optionalIntParameter(request.query, "limit"),
            )
        val apps = MediaControlController.listApps(spec)
        writeJson(
            output,
            200,
            JSONObject()
                .put("ok", true)
                .put("apps", org.json.JSONArray().apply { apps.forEach { put(it.toJson()) } }),
        )
    }

    private fun install(
        output: BufferedOutputStream,
        request: Request,
    ) {
        val body = jsonObject(request)
        val action = body.optString("action")
        require(action == "play" || action == "apk" || action == "local") {
            "action must be play, apk, or local"
        }
        val status =
            when (action) {
                "play" -> playRequest(body)
                "apk" -> apkRequest(body)
                else -> localApkRequest(body)
            }
        val code = if (action == "play") 200 else 202
        writeJson(output, code, JSONObject().put("ok", true).put("job", status.toJson()))
    }

    private fun playRequest(body: JSONObject): InstallJobSnapshot =
        ApkInstaller.openPlay(
            AppInstallRequestValidator.play(
                packageName = body.optionalString("package"),
                query = body.optionalString("query"),
            ),
        )

    private fun apkRequest(body: JSONObject): InstallJobSnapshot {
        val sizeBytes =
            if (body.has("size_bytes") && !body.isNull("size_bytes")) {
                body.getLong("size_bytes")
            } else {
                null
            }
        return ApkInstaller.submit(
            AppInstallRequestValidator.apk(
                url = body.getString("url"),
                sha256 = body.getString("sha256"),
                sizeBytes = sizeBytes,
                expectedPackageName = body.optionalString("package"),
                source = body.optionalString("source"),
                signingCertificateSha256 = body.optionalString("signing_certificate_sha256"),
            ),
        )
    }

    private fun localApkRequest(body: JSONObject): InstallJobSnapshot =
        ApkInstaller.submitLocal(
            AppInstallRequestValidator.local(
                path = body.getString("path"),
                sha256 = body.getString("sha256"),
                sizeBytes = body.getLong("size_bytes"),
                expectedPackageName = body.optionalString("package"),
                signingCertificateSha256 = body.optionalString("signing_certificate_sha256"),
            ),
        )

    private fun authorized(headers: Map<String, String>): Boolean {
        val provided = headers["authorization"]?.removePrefix("Bearer ").orEmpty()
        val expected = token
        val providedBytes = provided.toByteArray(StandardCharsets.UTF_8)
        val expectedBytes = expected.toByteArray(StandardCharsets.UTF_8)
        return expected.isNotBlank() &&
            provided.length == expected.length &&
            MessageDigest.isEqual(providedBytes, expectedBytes)
    }

    private fun readRequest(input: InputStream): Request {
        val requestLine = readLine(input, MAX_HEADER_BYTES) ?: throw IllegalArgumentException("empty request")
        val parts = requestLine.split(' ', limit = 3)
        require(parts.size == 3) { "malformed request line" }
        val target = URI(parts[1])
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readLine(input, MAX_HEADER_BYTES) ?: throw IllegalArgumentException("truncated headers")
            if (line.isEmpty()) break
            val separator = line.indexOf(':')
            require(separator > 0) { "malformed header" }
            headers[line.substring(0, separator).lowercase(Locale.ROOT)] = line.substring(separator + 1).trim()
        }
        val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
        require(contentLength in 0L..MAX_BODY_BYTES.toLong()) { "request body is too large" }
        return Request(
            parts[0],
            target.path.orEmpty(),
            target.rawQuery.orEmpty(),
            headers,
            readBody(input, contentLength.toInt()),
        )
    }

    private fun readLine(
        input: InputStream,
        maxBytes: Int,
    ): String? {
        val output = ByteArrayOutputStream()
        while (true) {
            val value = input.read()
            if (value < 0) return if (output.size() == 0) null else output.toString(StandardCharsets.ISO_8859_1.name())
            if (value == '\n'.code) {
                val bytes = output.toByteArray()
                val end = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                return String(bytes, 0, end, StandardCharsets.ISO_8859_1)
            }
            require(output.size() < maxBytes) { "HTTP header is too large" }
            output.write(value)
        }
    }

    private fun readBody(
        input: InputStream,
        size: Int,
    ): String {
        val body = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val count = input.read(body, offset, size - offset)
            require(count >= 0) { "truncated request body" }
            offset += count
        }
        return String(body, StandardCharsets.UTF_8)
    }

    private fun parameter(
        query: String,
        name: String,
    ): String? =
        query.split('&').firstNotNullOfOrNull { item ->
            val parts = item.split('=', limit = 2)
            if (parts[0] == name) {
                URLDecoder.decode(parts.getOrElse(1) { "" }, StandardCharsets.UTF_8.name())
            } else {
                null
            }
        }

    private fun optionalIntParameter(
        query: String,
        name: String,
    ): Int? {
        val raw = parameter(query, name) ?: return null
        return raw.toIntOrNull() ?: throw IllegalArgumentException("$name must be an integer")
    }

    /**
     * Тело запроса как объект. Разбор и правило «пустое тело = пустой объект» — в
     * [AppInstallWire.jsonObject]: там же тесты.
     */
    private fun jsonObject(request: Request): JSONObject = AppInstallWire.jsonObject(request.body)

    private fun JSONObject.optionalString(name: String): String? =
        if (has(name) && !isNull(name)) getString(name).takeIf { it.isNotBlank() } else null

    private fun JSONObject.optionalBoolean(name: String): Boolean? = if (has(name) && !isNull(name)) getBoolean(name) else null

    private fun JSONObject.optionalLong(name: String): Long? = if (has(name) && !isNull(name)) getLong(name) else null

    private fun JSONObject.optionalInt(name: String): Int? = if (has(name) && !isNull(name)) getInt(name) else null

    private fun JSONObject.requiredInt(name: String): Int = optionalInt(name) ?: throw IllegalArgumentException("$name is required")

    /** Селектор принимает и одну строку, и массив строк: так и curl, и скрипт остаются короткими. */
    private fun JSONObject.stringList(name: String): List<String> =
        when (val raw = if (has(name) && !isNull(name)) get(name) else null) {
            null -> emptyList()
            is JSONArray ->
                (0 until raw.length()).mapNotNull { index ->
                    raw.optString(index).takeIf { it.isNotBlank() }
                }

            else -> listOfNotNull(optionalString(name))
        }

    private fun JSONObject.optionalBounds(name: String): MediaUiBounds? {
        if (!has(name) || isNull(name)) return null
        val raw = getJSONObject(name)
        return MediaUiBounds(
            left = raw.getInt("left"),
            top = raw.getInt("top"),
            right = raw.getInt("right"),
            bottom = raw.getInt("bottom"),
        )
    }

    private fun LaunchableAppSnapshot.toJson(): JSONObject =
        JSONObject()
            .put("package", packageName)
            .put("label", label)
            .put("component", componentName)
            .put("version", versionName)

    /**
     * Список приложений с активной MediaSession - кому вообще можно слать команды.
     *
     * [MediaAppSnapshot.controlable] важнее списка сервисов: приложение может публиковать
     * сессию, но без явного `MediaBrowserService` наш контроллер к ней не подключится, и
     * команды будут уходить в никуда. `hiddenSessionServices` показывает, что сессия есть,
     * но доступ к ней закрыт - это и есть отличие «нечем играть» от «нечем управлять».
     */
    private fun MediaAppSnapshot.toJson(): JSONObject =
        JSONObject()
            .put("package", packageName)
            .put("label", label)
            .put("controlable", controlable)
            .put("session_services", org.json.JSONArray().apply { sessionServices.forEach { put(it) } })
            .put("hidden_session_services", hiddenSessionServices)
            .put("media_button_receiver", mediaButtonReceiver ?: JSONObject.NULL)

    private fun InstallJobSnapshot.toJson(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("state", state.wireName)
            .put("source", source)
            .put("package", packageName ?: JSONObject.NULL)
            .put("message", message)
            .put("updated_at", updatedAt)
            .put("signing_certificate_sha256", signingCertificateSha256 ?: JSONObject.NULL)

    /**
     * Итог опроса device-flow. Три исхода остаются тремя: [YandexAccountController.Outcome]
     * различает «ещё не подтверждено» и «отказали» именно потому, что свёртка в boolean
     * отдала бы агенту ложь, а retry при [YandexAccountController.Outcome.Waiting] тут же
     * и объясняет, когда следующий запрос.
     */
    private fun YandexAccountController.Outcome.toJson(): JSONObject =
        when (this) {
            is YandexAccountController.Outcome.Connected ->
                JSONObject()
                    .put("state", "connected")
                    .put(
                        "identity",
                        JSONObject()
                            .put("login", identity.login)
                            .put("uid", identity.uid),
                    )

            is YandexAccountController.Outcome.Rejected ->
                JSONObject()
                    .put("state", "rejected")
                    .put("reason", reason)

            is YandexAccountController.Outcome.Waiting ->
                JSONObject()
                    .put("state", "waiting")
                    .put("retry_after_seconds", retryAfterSeconds)
        }

    private fun YandexAccountController.Status.toJson(): JSONObject =
        JSONObject()
            .put("connected", connected)
            .put("login", identity?.login ?: JSONObject.NULL)
            .put("uid", identity?.uid ?: JSONObject.NULL)
            .put("expires_at", expiresAtMillis)
            .put("can_refresh", canRefresh)
            // Отдельно от connected: «токен есть, а код согласия ещё не пришёл» — это не
            // подключение, но и не поломка, и агенту надо различать эти два состояния.
            .put("awaiting_code", awaitingCode)

    private fun LikedPage.toJson(): JSONObject =
        JSONObject()
            .put("login", login)
            .put("uid", uid)
            .put("revision", revision)
            .put("offset", offset)
            .put("total", total)
            .put("has_more", hasMore)
            .put("track_ids", JSONArray(trackIds))
            .put("tracks", trackArray(tracks))

    private fun PlaylistSummary.toJson(): JSONObject =
        JSONObject()
            .put("kind", kind)
            .put("uuid", uuid)
            .put("title", title)
            .put("track_count", trackCount)
            .put("duration_ms", durationMs)

    /**
     * Плейлист отдаётся агенту с теми же полями трека, что и лайки, плюс `original_index`:
     * в плейлисте порядок — часть содержания, и потерянный он превращает вопрос «что третьим»
     * в вопрос «что третьим в нашей выдаче», а это разные вещи.
     */
    private fun PlaylistPage.toJson(): JSONObject =
        JSONObject()
            .put("kind", kind)
            .put("uuid", uuid)
            .put("title", title)
            .put("revision", revision)
            .put("offset", offset)
            .put("total", total)
            .put("has_more", hasMore)
            .put("track_ids", JSONArray(trackIds))
            .put("original_indexes", JSONArray(originalIndexes))
            .put("tracks", trackArray(tracks, originalIndexes))

    /**
     * Отчёт о правке плейлиста.
     *
     * `track_title` кладётся только когда он есть: `put` с null в org.json **убирает** ключ,
     * а не пишет null, и это как раз то поведение, которого хочется - у удалённого трека
     * названия уже нет, и пустой строкой врать не о чем.
     */
    private fun PlaylistEdit.toJson(): JSONObject =
        JSONObject()
            .put("action", action)
            .put("kind", kind)
            .put("title", title)
            .put("track_id", trackId)
            .put("track_title", trackTitle)
            .put("position", position)
            .put("track_count", trackCount)

    private fun PlaylistPlayback.toJson(): JSONObject =
        JSONObject()
            .put("kind", kind)
            .put("title", title)
            .put("started", started)
            .put("now_playing", nowPlaying ?: JSONObject.NULL)
            .put("now_playing_artist", nowPlayingArtist ?: JSONObject.NULL)
            .put("message", message)

    /**
     * Общий вид трека для лайков и плейлистов.
     *
     * Два места отдают треки одинаково, и расходиться им незачем: агент, который уже умеет
     * читать `tracks` из лайков, получит плейлист в том же виде без новой догадки о полях.
     */
    private fun trackArray(
        tracks: List<CatalogTrack>,
        originalIndexes: List<Int>? = null,
    ): JSONArray =
        JSONArray().apply {
            tracks.forEachIndexed { index, track ->
                val node =
                    JSONObject()
                        .put("id", track.id)
                        .put("title", track.title)
                        .put("artist", track.artist)
                        .put("album", track.album)
                        .put("duration_ms", track.durationMs)
                        .put("available", track.available)
                        .put("uri", track.deepLink)
                if (originalIndexes != null && index < originalIndexes.size) {
                    node.put("original_index", originalIndexes[index])
                }
                put(node)
            }
        }

    private fun error(message: String): JSONObject = JSONObject().put("ok", false).put("error", message)

    private fun writeJson(
        output: BufferedOutputStream,
        statusCode: Int,
        body: JSONObject,
    ) {
        val bytes = body.toString().toByteArray(StandardCharsets.UTF_8)
        val statusText =
            when (statusCode) {
                200 -> "OK"
                202 -> "Accepted"
                400 -> "Bad Request"
                401 -> "Unauthorized"
                404 -> "Not Found"
                500 -> "Internal Server Error"
                else -> "Error"
            }
        val headers =
            "HTTP/1.1 $statusCode $statusText\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n" +
                "Cache-Control: no-store\r\n" +
                "X-Content-Type-Options: nosniff\r\n\r\n"
        output.write(headers.toByteArray(StandardCharsets.ISO_8859_1))
        output.write(bytes)
        output.flush()
    }
}
