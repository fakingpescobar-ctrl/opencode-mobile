package org.opencode.mobile.tts.silero

import android.util.Log
import com.facebook.soloader.nativeloader.NativeLoader
import com.facebook.soloader.nativeloader.SystemDelegate
import org.pytorch.LiteModuleLoader
import org.pytorch.LitePyTorchAndroid
import org.pytorch.Module
import org.pytorch.executorch.Module as ExecuTorchModule
import java.io.File

/**
 * Загруженная тройка Silero v5.5_ru: `tts_mel.ptl` и `head.ptl` (TorchScript
 * Lite) плюс `backbone.pte` (ExecuTorch/XNNPACK).
 *
 * Модели грузятся из приватной папки пака и держат нативные ресурсы до [close].
 * Forward и синтез появятся в следующем инкременте.
 */
internal class SileroRuntime private constructor(
    val mel: Module,
    val head: Module,
    val backbone: ExecuTorchModule,
) : AutoCloseable {
    override fun close() {
        runCatching { mel.destroy() }
        runCatching { head.destroy() }
        runCatching { backbone.destroy() }
    }

    companion object {
        private const val TAG = "SileroTts"
        const val DEFAULT_THREADS = 4

        private fun ensureNativeLoader() {
            if (!NativeLoader.isInitialized()) NativeLoader.init(SystemDelegate())
        }

        /**
         * Загрузить все три модуля из [dir]. Ошибка на любом шаге освобождает
         * уже загруженное и пробрасывается наверх: полусобранная тройка хуже
         * честного отказа.
         */
        fun load(
            dir: File,
            threads: Int = DEFAULT_THREADS,
        ): SileroRuntime {
            ensureNativeLoader()
            LitePyTorchAndroid.setNumThreads(threads)
            val mel = LiteModuleLoader.load(File(dir, SileroPackFiles.TTS_MEL).absolutePath)
            val head =
                runCatching { LiteModuleLoader.load(File(dir, SileroPackFiles.HEAD).absolutePath) }
                    .onFailure { mel.destroy() }
                    .getOrThrow()
            val backbone = loadBackbone(File(dir, SileroPackFiles.BACKBONE).absolutePath, threads, mel, head)
            Log.i(TAG, "модели Silero загружены: $dir, потоков $threads")
            return SileroRuntime(mel, head, backbone)
        }

        private fun loadBackbone(
            path: String,
            threads: Int,
            mel: Module,
            head: Module,
        ): ExecuTorchModule {
            val module =
                runCatching { ExecuTorchModule.load(path, ExecuTorchModule.LOAD_MODE_MMAP, threads) }
                    .onFailure {
                        head.destroy()
                        mel.destroy()
                    }
                    .getOrThrow()
            runCatching { module.loadMethod("forward") }
                .onFailure {
                    module.destroy()
                    head.destroy()
                    mel.destroy()
                }
                .getOrThrow()
            return module
        }
    }
}
