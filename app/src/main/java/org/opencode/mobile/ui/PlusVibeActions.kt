package org.opencode.mobile.ui

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.opencode.mobile.server.ModelRouting
import org.opencode.mobile.server.ModelRoutingPrefs
import org.opencode.mobile.server.OpencodeRuntime
import org.opencode.mobile.server.PlusVibeClient
import org.opencode.mobile.server.PlusVibeConfig
import org.opencode.mobile.server.PlusVibeModels
import org.opencode.mobile.server.PlusVibePrefs
import org.opencode.mobile.server.PlusVibeSaved
import org.opencode.mobile.server.RoutingApply

/** Состояние секции PlusVibeAPI: всё, что секция показывает и меняет. */
@Stable
internal class PlusVibeState(saved: PlusVibeSaved) {
    var keyInput by mutableStateOf("")
    var savedKey by mutableStateOf(saved.apiKey)
    var baseUrl by mutableStateOf(saved.baseUrl)
    var models by mutableStateOf(saved.models)
    var selected by mutableStateOf(saved.selectedModel)
    var status by mutableStateOf("")
    var busy by mutableStateOf(false)
    var showAll by mutableStateOf(false)
}

/**
 * Действия секции: загрузка списка моделей и включение PlusVibe с рестартом.
 *
 * Сеть и диск уходят в IO; состояние Compose обновляется уже на главном
 * диспатчере. Ошибка верхнего уровня превращается в строку статуса, а не в
 * падение экрана.
 */
internal class PlusVibeActions(
    private val context: Context,
    private val scope: CoroutineScope,
    private val state: PlusVibeState,
) {
    fun select(id: String) {
        state.selected = id
        PlusVibePrefs.save(context, effectiveKey(), state.baseUrl, state.models, id)
    }

    fun useRegion(url: String) {
        state.baseUrl = url
        PlusVibePrefs.save(context, effectiveKey(), url, state.models, state.selected)
    }

    fun toggleShowAll() {
        state.showAll = !state.showAll
    }

    fun load() {
        if (state.busy) return
        val key = effectiveKey()
        if (key.isEmpty()) {
            state.status = EMPTY_KEY
            return
        }
        state.busy = true
        state.status = LOADING
        scope.launch {
            val outcome =
                withContext(Dispatchers.IO) {
                    runCatching {
                        PlusVibePrefs.save(context, key, state.baseUrl, state.models, state.selected)
                        val fresh = PlusVibeClient.fetchModels(context, state.baseUrl, key).getOrThrow()
                        key to fresh
                    }
                }
            outcome
                .onSuccess { (savedKey, models) ->
                    state.savedKey = savedKey
                    state.keyInput = ""
                    state.models = models
                    state.selected = state.selected.takeIf { it in models } ?: models.first()
                    PlusVibePrefs.save(context, savedKey, state.baseUrl, models, state.selected)
                    state.status = "Найдено ${models.size} моделей"
                }.onFailure {
                    state.savedKey = key
                    state.status = it.message ?: FAILED
                }
            state.busy = false
        }
    }

    fun enable() {
        if (state.busy) return
        val selected = state.selected
        val key = effectiveKey()
        when {
            selected.isEmpty() -> state.status = NO_MODEL
            key.isEmpty() -> state.status = EMPTY_KEY
            else -> startEnable(key, selected)
        }
    }

    private fun startEnable(
        key: String,
        selected: String,
    ) {
        state.busy = true
        state.status = APPLYING
        scope.launch {
            val result = runCatching { applyAndRestart(key, selected) }
            state.status = result.getOrElse { it.message ?: FAILED }
            state.busy = false
        }
    }

    private suspend fun applyAndRestart(
        key: String,
        selected: String,
    ): String =
        withContext(Dispatchers.IO) {
            val routing =
                ModelRouting(
                    heavy = "plusvibe/$selected",
                    light = "plusvibe/$selected",
                    small = "plusvibe/$selected",
                )
            PlusVibePrefs.save(context, key, state.baseUrl, state.models, selected)
            val entry = PlusVibeModels.providerEntry(context, state.baseUrl, state.models)
            val config = PlusVibeConfig.apply(context, entry)
            val routed = config != RoutingApply.FAILED && route(routing)
            when {
                config == RoutingApply.FAILED -> CONFIG_FAILED
                !routed -> ROUTING_FAILED
                else -> restartAndVerify(context, routing).message.ifBlank { "PlusVibe включён: $selected" }
            }
        }

    private fun route(routing: ModelRouting): Boolean {
        ModelRoutingPrefs.save(context, routing)
        return OpencodeRuntime.applyModelRouting(context) != RoutingApply.FAILED
    }

    private fun effectiveKey(): String = state.keyInput.trim().ifEmpty { state.savedKey }
}

private const val EMPTY_KEY = "Вставь API-ключ"
private const val NO_MODEL = "Сначала выбери модель"
private const val LOADING = "Загружаю модели…"
private const val APPLYING = "Применяю и перезапускаю…"
private const val FAILED = "Не получилось — попробуй ещё раз"
private const val CONFIG_FAILED =
    "не удалось записать провайдер в конфиг — форма файла не наша"
private const val ROUTING_FAILED = "провайдер записан, но маршрутизацию применить не вышло"
