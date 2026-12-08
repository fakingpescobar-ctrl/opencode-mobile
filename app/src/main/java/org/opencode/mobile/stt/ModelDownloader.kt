package org.opencode.mobile.stt

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.opencode.mobile.net.AppHttp

/**
 * Скачивание STT-моделей на устройство по требованию.
 *
 * Whisper ggml small — single-file в filesDir/models.
 * Sherpa-onnx модели — multi-file каталоги в filesDir/stt/<id>/.
 */
object ModelDownloader {
    private const val TAG = "ModelDL"

    private const val HF_BASE = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main"

    private const val URL_TINY = "$HF_BASE/ggml-tiny.bin"
    const val TINY_FILE = "ggml-tiny.bin"
    const val MIN_TINY = 70L * 1024 * 1024
    const val TINY_BYTES = 77_691_713L
    private const val MIN_FREE_TINY = 120L * 1024 * 1024

    private const val URL_BASE = "$HF_BASE/ggml-base.bin"
    const val BASE_FILE = "ggml-base.bin"
    const val MIN_BASE = 140L * 1024 * 1024
    const val BASE_BYTES = 147_951_465L
    private const val MIN_FREE_BASE = 200L * 1024 * 1024

    private const val URL_SMALL = "$HF_BASE/ggml-small.bin"
    const val SMALL_FILE = "ggml-small.bin"
    const val MIN_SMALL = 460L * 1024 * 1024
    const val SMALL_BYTES = 487601967L
    const val SMALL_MODEL = "small"
    private const val MIN_FREE_SMALL = 550L * 1024 * 1024

    private const val PODLODKA_HF = "https://huggingface.co/JoaoZaokk/whisper-podlodka-turbo-ggml/resolve/main"
    private const val URL_PODLODKA_Q5 = "$PODLODKA_HF/ggml-whisper-podlodka-turbo-q5_0.bin"
    const val PODLODKA_Q5_FILE = "ggml-whisper-podlodka-turbo-q5_0.bin"
    const val MIN_PODLODKA_Q5 = 540L * 1024 * 1024
    const val PODLODKA_Q5_BYTES = 574_041_195L
    private const val MIN_FREE_PODLODKA_Q5 = 650L * 1024 * 1024

    private const val URL_PODLODKA_Q8 = "$PODLODKA_HF/ggml-whisper-podlodka-turbo-q8_0.bin"
    const val PODLODKA_Q8_FILE = "ggml-whisper-podlodka-turbo-q8_0.bin"
    const val MIN_PODLODKA_Q8 = 830L * 1024 * 1024
    const val PODLODKA_Q8_BYTES = 874_188_075L
    private const val MIN_FREE_PODLODKA_Q8 = 950L * 1024 * 1024

    private val RETIRED_MODEL_DIRS = listOf("ncnn-turbo")

    // ---- VAD / turn-detection components (not STT models) ----
    private const val SHERPA_ASR_BASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models"
    const val SILERO_VAD_FILE = "silero_vad.onnx"
    const val SILERO_VAD_BYTES = 643_854L
    const val SILERO_VAD_SHA256 = "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6"
    private const val SILERO_VAD_URL = "$SHERPA_ASR_BASE/silero_vad.onnx"

    fun vadDir(context: Context): File = File(context.filesDir, "vad").apply { mkdirs() }

    fun sileroVadFile(context: Context): File = File(vadDir(context), SILERO_VAD_FILE)

    fun sileroVadReady(context: Context): Boolean {
        val f = sileroVadFile(context)
        return f.exists() && f.length() == SILERO_VAD_BYTES
    }

    suspend fun downloadSileroVad(
        context: Context,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): File {
        return downloadMutex.withLock {
            withContext(Dispatchers.IO) {
                val dest = sileroVadFile(context)
                if (dest.exists() && dest.length() == SILERO_VAD_BYTES) return@withContext dest
                ensureFreeSpace(context, "silero-vad-v6", SILERO_VAD_BYTES + 4L * 1024L * 1024L)
                val tmp = File(dest.parentFile, dest.name + ".part")
                if (tmp.exists()) tmp.delete()
                downloadRawFile(SILERO_VAD_URL, tmp, SILERO_VAD_BYTES, onProgress)
                val got = sha256Of(tmp)
                if (got == null || !got.equals(SILERO_VAD_SHA256, ignoreCase = true)) {
                    tmp.delete()
                    error("Silero VAD sha256 mismatch")
                }
                if (dest.exists()) dest.delete()
                if (!tmp.renameTo(dest)) {
                    tmp.copyTo(dest, overwrite = true)
                    tmp.delete()
                }
                dest
            }
        }
    }

    private suspend fun downloadRawFile(
        url: String,
        dest: File,
        expected: Long,
        onProgress: (Long, Long) -> Unit,
    ) {
        val conn = AppHttp.open(url).apply {
            connectTimeout = 30_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", "opencode-mobile/1.0")
        }
        try {
            conn.connect()
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) error("HTTP $code при скачивании $url")
            val total = conn.contentLengthLong.takeIf { it > 0L } ?: expected
            FileOutputStream(dest).use { out ->
                conn.inputStream.use { input ->
                    val buf = ByteArray(DEFAULT_BUF)
                    var read: Int
                    var done = 0L
                    var last = 0L
                    while (input.read(buf).also { read = it } >= 0) {
                        coroutineContext.ensureActive()
                        if (read == 0) continue
                        out.write(buf, 0, read)
                        done += read
                        val now = System.currentTimeMillis()
                        if (now - last > PROGRESS_MS) {
                            onProgress(done, total.coerceAtLeast(done))
                            last = now
                        }
                    }
                    out.fd.sync()
                    onProgress(done, total.coerceAtLeast(done))
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    /** Папка каталога ggml-моделей внутри filesDir: <filesDir>/models/. */
    fun modelsDir(context: Context): File = File(context.filesDir, "models").apply { mkdirs() }

    private val downloadMutex = Mutex()
