@file:Suppress("MagicNumber")

package org.opencode.mobile.tts

import android.content.Context
import java.io.File

/**
 * Один файл пакета Qwen3-TTS G4.
 *
 * [localName] — имя на диске. Для ggml-библиотек это soname из DT_NEEDED
 * (`libggml.so.1`), а [urlName] — имя ассета в релизе (`libggml.so.1.0.0`).
 * Симлинки по HTTP не скачать, поэтому файл сразу кладётся под именем, которое
 * ищет динамический загрузчик.
 */
internal data class Qwen3G4File(
    val localName: String,
    val bytes: Long,
    val sha256: String,
    val urlName: String = localName,
    /** Нужно ли выставлять executable после скачивания. */
    val executable: Boolean = false,
)

/**
 * Локальный пакет Qwen3-TTS G4 (codec8).
 *
 * Размеры и sha256 сняты `sha256sum` с проверенных артефактов smoke на
 * устройстве 03.12.2026 — это источник истины, а не оценка. Пакет качается
 * отдельным релизом [REL], в APK не кладётся.
 */
internal object Qwen3G4Models {
    const val DEFAULT_MODEL = "qwen3-tts-g4-codec8"
    const val REL = "tts-qwen3-g4-v1"
    const val BASE = "https://github.com/fakingpescobar-ctrl/opencode-mobile/releases/download/$REL/"

    const val TALKER = "qwen-talker-0.6b-base-Q4_K_M.gguf"
    const val TOKENIZER = "qwen-tokenizer-12hz-Q4_K_M.gguf"
    const val SERVER = "tts-server"
    const val LOG = "tts-qwen3-g4.log"

    private const val OK_MARKER = ".ok"

    val FILES = listOf(
        Qwen3G4File(SERVER, 22_958_776L, "ecba6b63c77958e08a5942a6fdf7c1db54f10b6ef3f0c0583e3c0fe37351c835", executable = true),
        Qwen3G4File("libqwen.so", 6_112_984L, "cf76c0ae49fe31a4989ccb3c4b3defd661c34429f053d7ecc8b01b3a49a9fe54"),
        Qwen3G4File("libggml-base.so.1", 7_834_592L, "d80869acab7f232e96403d6c60efe6ac7519ccf082369d218142ee58de0650a8", urlName = "libggml-base.so.1.0.0"),
        Qwen3G4File("libggml-cpu.so.1", 5_761_296L, "b0bc63b93b2d789aaefdf0893b534044563561e40e8c8db856c91a60434a711f", urlName = "libggml-cpu.so.1.0.0"),
        Qwen3G4File("libggml.so.1", 4_696_520L, "0e5ea20a9611d2acd1ab3e953912f529c94d7de27f14373b70a418f07cf58b36", urlName = "libggml.so.1.0.0"),
        Qwen3G4File(TALKER, 628_905_056L, "4b468ec7b1f62b90ef4ca316c0aa57deadfd54b2cf9651703ea753cedaf04226"),
        Qwen3G4File(TOKENIZER, 254_974_752L, "cf3788b4d50aaa665fb6e57c170396aae03a3555fea52d2b5d0cda902d658039"),
    )

    val TOTAL_BYTES: Long = FILES.sumOf { it.bytes }

    fun sizeLabel(): String = "%.0f МБ".format(TOTAL_BYTES / 1_048_576.0)

    fun root(context: Context): File = File(context.filesDir, "models/tts").apply { mkdirs() }

    fun dir(context: Context, model: String = DEFAULT_MODEL): File = File(root(context), model).apply { mkdirs() }

    /** Пакет цел: маркер есть и каждый файл ровно того размера, что в манифесте. */
    fun isReady(dir: File): Boolean = File(dir, OK_MARKER).isFile && FILES.all { File(dir, it.localName).length() == it.bytes }

    fun bytesOnDisk(context: Context, model: String = DEFAULT_MODEL): Long =
        dir(context, model).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun okMarker(dir: File): File = File(dir, OK_MARKER)
}
