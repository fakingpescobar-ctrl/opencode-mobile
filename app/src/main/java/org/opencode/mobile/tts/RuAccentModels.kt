package org.opencode.mobile.tts

import android.content.Context
import java.io.File

/**
 * Манифест опционального компонента RUAccent (ударения/омографы русского) для TTS.
 *
 * Источник весов: Hugging Face `ruaccent/accentuator`, ревизия зафиксирована
 * (b78ae5ea1e62beaf138bed1865cd8c3b0b5ca855, 2026-07-17). В APK ничего не кладём —
 * компонент скачивается по кнопке в диагностике. Без него Supertonic работает как
 * раньше, но может ошибаться в ударениях (омографы вроде замок/замок).
 *
 * Формат выбран как turbo3.1 full (самый новый/точный на момент интеграции):
 * 4 ONNX-модели + словари, итого ~501 МБ. Это осознанно тяжело; размер честно
 * показывается в UI и проверяется свободное место перед скачиванием.
 */
internal object RuAccentModels {
    const val REPO = "ruaccent/accentuator"
    const val REVISION = "b78ae5ea1e62beaf138bed1865cd8c3b0b5ca855"
    const val VERSION_DIR = "turbo3.1"

    private const val BYTES_PER_MB = 1024L * 1024L

    /** Файлы, без которых препроцессор не поднимается. Пути относительны каталогу модели. */
    val REQUIRED_FILES = listOf(
        TtsModelFile("nn/nn_omograph/turbo3.1/model.onnx", 359_306_923L, "2cb6a174c4cdb45bd3132b4f7c8a3779fc4b6869863180ed7d0e421bcd453dbd"),
        TtsModelFile("nn/nn_omograph/turbo3.1/added_tokens.json", 279_418L, "071c01df9ba59b64b9d0d9af0eaac5412a5fc558d540a214ada4ee7531d38096"),
        TtsModelFile("nn/nn_omograph/turbo3.1/config.json", 723L, "fa47e006d2a15a164d36e0303b5f8344a795f2108a3e55724133a87710216136"),
        TtsModelFile("nn/nn_omograph/turbo3.1/merges.txt", 1_213_606L, "120c75258d87ba748b2025f517819fd0e0386e8d31cc6b29a21f900d395dd825"),
        TtsModelFile("nn/nn_omograph/turbo3.1/special_tokens_map.json", 280L, "06e405a36dfe4b9604f484f6a1e619af1a7f7d09e34a8555eb0b77b66318067f"),
        TtsModelFile("nn/nn_omograph/turbo3.1/tokenizer.json", 5_532_343L, "eb84a77af38a91f6f327486c7827d8541f8d446250f8d408909999b6be817afa"),
        TtsModelFile("nn/nn_omograph/turbo3.1/tokenizer_config.json", 492L, "f159df92d0b0be03e1ceb0768222aa4c21dcfd37c5763b6b395b6864e023c7fb"),
        TtsModelFile("nn/nn_omograph/turbo3.1/vocab.json", 1_555_282L, "ba028ba89c029a473ac369716b4d52bb252a38004fc5dd085d18f4ada4a760b3"),
        TtsModelFile("nn/nn_stress_usage_predictor/model.onnx", 116_473_561L, "3d547500637b4ddfec8880ed6d1405fd50ee9d3f0131ef8a2a69dcf961dbefeb"),
        TtsModelFile("nn/nn_stress_usage_predictor/config.json", 822L, "aa0638edf56254f123e593e96f034c2b5e68303ac207b29f64f0878dc4c22631"),
        TtsModelFile("nn/nn_stress_usage_predictor/special_tokens_map.json", 125L, "b6d346be366a7d1d48332dbc9fdf3bf8960b5d879522b7799ddba59e76237ee3"),
        TtsModelFile("nn/nn_stress_usage_predictor/tokenizer.json", 2_413_536L, "ce51cde5df60ecb167abec4c90db11360482150628f7a91f3e316df6d6ff6f6f"),
        TtsModelFile("nn/nn_stress_usage_predictor/tokenizer_config.json", 368L, "4466c2e475c434d35bce0f4a46f918730155386b50582fa3742b7b7d67897e96"),
        TtsModelFile("nn/nn_stress_usage_predictor/vocab.txt", 1_080_667L, "f056a69b097422652053bf87565c35543e5d81540ca4b7dddd28de4157a969e0"),
        TtsModelFile("nn/nn_yo_homograph_resolver/model.onnx", 14_332_169L, "42cc85bf0c4b319dfe3d89fa17b162a92fd5e1c651a657cb3d5f44978d4e70ac"),
        TtsModelFile("nn/nn_yo_homograph_resolver/config.json", 625L, "adf7fd2c67be1498071f447ec4a23dbe84904c49f95d1d3e6c7d9df269b9a2e9"),
        TtsModelFile("nn/nn_yo_homograph_resolver/special_tokens_map.json", 125L, "b6d346be366a7d1d48332dbc9fdf3bf8960b5d879522b7799ddba59e76237ee3"),
        TtsModelFile("nn/nn_yo_homograph_resolver/tokenizer.json", 126_952L, "f2bf174f2fe62ff11c28d56555f9c0cf16b24e162ef53bcf42ff85ebcf6ebfa8"),
        TtsModelFile("nn/nn_yo_homograph_resolver/tokenizer_config.json", 401L, "804b8a4b4a02c9d38af8c88706206718759061ff9a102ad8483e9ac00011188c"),
        TtsModelFile("nn/nn_yo_homograph_resolver/vocab.txt", 48_576L, "9276b81ff34cd9560563a476de6735abf5ed9a3871131644992230dc4e630056"),
        TtsModelFile("nn/nn_accent/model.onnx", 803_402L, "4e393144e45626f6f1062a0784ef06f921b97321a8e7b87ac2a09a892286500a"),
        TtsModelFile("nn/nn_accent/config.json", 841L, "e377f159a8fc8673e211f100d4a237d5fe3dceb3b6789a5a738bf50bda23be49"),
        TtsModelFile("nn/nn_accent/ort_config.json", 727L, "31dd1c06997b2c5097b558829e46b4e91a5ef8e5c6bea07dfc67e48b3bbc8775"),
        TtsModelFile("nn/nn_accent/special_tokens_map.json", 99L, "2acac3fb89054158ccbeff3c52744ca93979f738002709c0aea001597213024b"),
        TtsModelFile("nn/nn_accent/tokenizer_config.json", 257L, "efea18a18af2809330eb0f431ab86979304d2559571e887de7b6359e3f18f0d8"),
        TtsModelFile("nn/nn_accent/vocab.txt", 140L, "242882b2f27800e49a6babf46867dabf6dc9b6535b600776a68815fe4d4f4382"),
        TtsModelFile("dictionary/accents.json.gz", 20_954_156L, "aa460ebba90de00fbbf3d41d121961f605b98667e45efb7920f127473b15515e"),
        TtsModelFile("dictionary/omographs.json.gz", 219_047L, "04a9e81c68d65f65ba493fe0110f99e79087548c2beeec3032e2b66e28706f36"),
        TtsModelFile("dictionary/yo_homographs.json.gz", 5_747L, "c4ee777bbbab87f9eac838f370ad92974e079d02b21903e480c54b5f0c8c60d1"),
        TtsModelFile("dictionary/yo_words.json.gz", 548_914L, "a19fa89a964a0691d9fe4ee384783e3934904891843d8f59a1c480d67947a82a"),
    )

    val TOTAL_BYTES: Long = REQUIRED_FILES.sumOf { it.bytes }

    /** Prefs-ключ: расставлять ли ударения (по умолчанию выключено, см. STEP0). */
    const val KEY_STRESS = "tts_ruaccent_stress"

    fun stressEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(TtsConfig.PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_STRESS, false)

    fun setStressEnabled(
        context: Context,
        on: Boolean,
    ) {
        context.applicationContext
            .getSharedPreferences(TtsConfig.PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_STRESS, on)
            .apply()
    }

    fun root(context: Context): File {
        val dir = File(TtsModels.root(context), "ruaccent")
        dir.mkdirs()
        return dir
    }

    fun dir(context: Context): File = File(root(context), VERSION_DIR)

    /** Готовность по точному размеру каждого файла (как у TtsModels/TtsModelDownloader). */
    fun isReady(context: Context): Boolean {
        val base = dir(context)
        return REQUIRED_FILES.all { file -> File(base, file.name).length() == file.bytes }
    }

    /** Занято на диске всем каталогом ruaccent (включая хвосты старых версий). */
    fun usedBytes(context: Context): Long = root(context).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun sizeLabel(): String = "%.0f МБ".format(TOTAL_BYTES.toDouble() / BYTES_PER_MB)

    /** Почему компонент не готов, либо null если готов. */
    fun problemOf(context: Context): String? {
        if (isReady(context)) return null
        val base = dir(context)
        val missing = REQUIRED_FILES.firstOrNull { file -> File(base, file.name).length() != file.bytes }
        return if (missing == null) null else "RUAccent не скачан: нет ${missing.name.substringAfterLast('/')}"
    }
}
