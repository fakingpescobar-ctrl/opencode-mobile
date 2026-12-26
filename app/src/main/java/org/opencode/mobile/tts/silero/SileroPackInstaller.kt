package org.opencode.mobile.tts.silero

import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/**
 * Распаковка `ruvoice-pack-ru.zip` в каталог пака.
 *
 * Берём из архива только четыре известных файла — `pack.json`, `tts_mel.ptl`,
 * `backbone.pte`, `head.ptl`, — поэтому zip-slip и лишние записи сюда не
 * проходят. Сначала всё пишется во временный каталог рядом, затем каталог
 * подменяется целиком: недособранный пак не выглядит установленным.
 * Целостность содержимого гарантирует sha256 архива до распаковки.
 */
internal object SileroPackInstaller {
    private const val TEMP_PREFIX = ".tmp-"
    private const val COPY_BUFFER = 64 * 1024

    fun unpack(
        archive: File,
        dest: File,
        expected: Map<String, Long> = emptyMap(),
        keepNames: List<String> = SileroPackFiles.REQUIRED_FILES,
    ) {
        val parent = dest.parentFile ?: throw IOException("Нет родительского каталога у $dest")
        parent.mkdirs()
        cleanLeftovers(parent)
        val tmp = File(parent, "$TEMP_PREFIX${System.nanoTime()}").apply { mkdirs() }
        try {
            extractAll(archive, tmp, expected, keepNames)
            // Манифест проверяем до переименования: битый pack.json не должен занять место пака.
            SileroPackSpec.parse(File(tmp, SileroPackFiles.PACK_JSON).readText())
            replace(tmp, dest)
        } finally {
            if (tmp.exists()) tmp.deleteRecursively()
        }
    }

    private fun extractAll(
        archive: File,
        tmp: File,
        expected: Map<String, Long>,
        keepNames: List<String>,
    ) {
        ZipFile(archive).use { zip ->
            for (name in keepNames) extractEntry(zip, tmp, name, expected)
        }
    }

    private fun extractEntry(
        zip: ZipFile,
        tmp: File,
        name: String,
        expected: Map<String, Long>,
    ) {
        val entry = zip.getEntry(name) ?: throw IOException("В архиве нет $name")
        val target = File(tmp, name)
        zip.getInputStream(entry).use { input ->
            target.outputStream().use { output -> input.copyTo(output, COPY_BUFFER) }
        }
        requireIntact(target, name, expected[name])
    }

    /** Размер распакованного файла: пустой или не совпавший с ожидаемым — битый пак. */
    private fun requireIntact(
        target: File,
        name: String,
        want: Long?,
    ) {
        val actual = target.length()
        when {
            actual == 0L -> throw IOException("$name распаковался пустым")
            want != null && actual != want -> throw IOException("Размер $name не совпал: $actual вместо $want")
        }
    }

    private fun replace(
        tmp: File,
        dest: File,
    ) {
        if (dest.exists() && !dest.deleteRecursively()) {
            throw IOException("Не удалось удалить старый пак ${dest.name}")
        }
        if (!tmp.renameTo(dest)) {
            tmp.copyRecursively(dest, overwrite = true)
            tmp.deleteRecursively()
        }
    }

    private fun cleanLeftovers(parent: File) {
        for (file in parent.listFiles().orEmpty()) {
            if (file.name.startsWith(TEMP_PREFIX)) file.deleteRecursively()
        }
    }
}
