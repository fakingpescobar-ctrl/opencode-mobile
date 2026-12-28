package org.opencode.mobile.ui.chat

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.opencode.mobile.tts.Qwen3G4Models
import org.opencode.mobile.tts.TtsConfig
import org.opencode.mobile.tts.TtsEngine
import org.opencode.mobile.tts.TtsNarrator
import org.opencode.mobile.tts.TtsSelfTest
import org.opencode.mobile.tts.silero.SileroPackDef
import org.opencode.mobile.tts.silero.SileroPackInfo
import org.opencode.mobile.tts.silero.SileroPackStore
import org.opencode.mobile.tts.silero.SileroPacks
import org.opencode.mobile.tts.silero.SileroSelfTest
import org.opencode.mobile.tts.silero.SileroStats
import org.opencode.mobile.ui.DiagTone
import org.opencode.mobile.ui.MoltAccent
import org.opencode.mobile.ui.MoltCard
import org.opencode.mobile.ui.MoltChipOff
import org.opencode.mobile.ui.MoltIdle
import org.opencode.mobile.ui.MoltValue
import org.opencode.mobile.ui.SMALL
import org.opencode.mobile.ui.SMALL_LINE
import org.opencode.mobile.ui.SttModelPicker
import org.opencode.mobile.ui.TINY
import org.opencode.mobile.ui.TINY_LINE
import java.util.Locale
import kotlin.random.Random

// Голосовые панели шапки: STT под Mic, TTS под динамиком. Разнесены по разным
// иконкам, чтобы выбор движка распознавания и настройка озвучки не мешались.

private val PanelBg = Brush.verticalGradient(listOf(Color(0xFF1A1F2B), Color(0xFF141821)))
private val CardBg = Color(0xFF202838)
private val Accent = Color(0xFFFF8A3D)
private val TextDim = Color(0xFF93A0B8)

/**
 * Тёплая палитра диагностики для карточки озвучки: графит, янтарь, зелёный.
 */
@Suppress("MagicNumber")
private object TtsPalette {
    val PanelEdge = Color(0xFF2E2719)
    val ChipActive = Color(0xFF392C12)
    val ChipEdge = Color(0xFF3B3222)
    val PanelBg = Brush.verticalGradient(listOf(Color(0xFF1C1811), MoltCard))
}

private val TTS_PREVIEW_PHRASES = listOf(
    "Это мой голос.",
    "Это мой новый голос.",
    "Привет, так я звучу.",
    "Проверка голоса, как слышно?",
    "Вот так будет звучать ответ.",
)

@Composable
internal fun SttPanel(voice: VoiceSettings) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 6.dp, bottom = 2.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(PanelBg)
            .border(1.dp, Color(0xFF2A3550), RoundedCornerShape(14.dp))
            .testTag(TAG_PANEL_STT)
            .padding(horizontal = 10.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    "РАСПОЗНАВАНИЕ РЕЧИ",
                    color = Accent,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp,
                )
                Text(
                    if (voice.sttEngine == VoiceEngine.WHISPER) "Локальный · GigaAM приоритет" else "Системный Android/Google",
                    color = TextDim,
                    fontSize = 10.sp,
                )
            }
            SttEngineChip("SYS", voice.sttEngine == VoiceEngine.SYSTEM) { voice.chooseEngine(VoiceEngine.SYSTEM) }
            Spacer(Modifier.width(6.dp))
            SttEngineChip("LOCAL", voice.sttEngine == VoiceEngine.WHISPER) { voice.chooseEngine(VoiceEngine.WHISPER) }
        }

        if (voice.sttEngine == VoiceEngine.WHISPER) {
            Spacer(Modifier.height(8.dp))
            SttModelPicker(
                selected = voice.whisperModelId,
                onSelect = { picked -> voice.chooseWhisperModel(picked) },
            )
        } else {
            Text(
                "Локальные модели не нужны.",
                color = TextDim,
                fontSize = 10.sp,
                modifier = Modifier.padding(top = 8.dp, start = 2.dp),
            )
        }
    }
}

@Composable
private fun SttEngineChip(
    label: String,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    val border = if (selected) Accent else Color(0xFF33405C)
    val bg = if (selected) Color(0xFF2A241D) else CardBg
    Box(
        Modifier
            .clip(RoundedCornerShape(9.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(9.dp))
            .clickable(onClick = onSelect)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Text(
            label,
            color = if (selected) Accent else TextDim,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.4.sp,
        )
    }
}

@Composable
internal fun TtsPanel(
    context: Context,
    tts: TtsSettings,
    ttsOn: Boolean,
    ttsFallback: String?,
    elevenKey: ElevenKeySettings,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 8.dp, bottom = 2.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(TtsPalette.PanelBg)
            .border(1.dp, TtsPalette.PanelEdge, RoundedCornerShape(14.dp))
            .testTag(TAG_PANEL_TTS)
            .animateContentSize(animationSpec = spring(dampingRatio = 0.8f, stiffness = 500f))
            .padding(horizontal = 10.dp, vertical = 9.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StateDot(tone = if (ttsOn) DiagTone.OK else DiagTone.IDLE, pulsing = ttsOn)
            Spacer(Modifier.width(6.dp))
            Text(
                "ОЗВУЧКА ОТВЕТОВ",
                color = MoltAccent,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.2.sp,
                modifier = Modifier.weight(1f),
            )
            DiagChip(label = if (ttsOn) "ON" else "OFF", selected = ttsOn) {
                tts.setEnabled(!ttsOn)
            }
        }

        if (!ttsOn) {
            Text(
                if (TtsConfig.read(context).modelInstalled(context)) {
                    "Supertonic offline готов, sid ${tts.config.sid + 1}."
                } else {
                    "Модель Supertonic не скачана — скачай в Диагностике."
                },
                color = MoltIdle,
                fontSize = TINY,
                lineHeight = TINY_LINE,
                modifier = Modifier.padding(start = 12.dp, top = 6.dp),
            )
        } else {
            Spacer(Modifier.height(8.dp))
            TtsEngineSection(tts, ttsFallback)
            when (tts.config.engine) {
                TtsEngine.ElevenLabs -> ElevenKeySection(tts, elevenKey)
                TtsEngine.Qwen3G4 -> Qwen3G4Section(context)
                TtsEngine.Silero -> SileroSection(context, tts)
                else -> TtsVoiceSection(tts, context)
            }
            TtsSpeedSection(tts)
            TtsDumpSection(context, tts)
        }
    }
}

/** Точка состояния в духе диагностики: пульсирует, пока озвучка включена. */
@Composable
private fun StateDot(
    tone: DiagTone,
    pulsing: Boolean = false,
) {
    val color by animateColorAsState(tone.color(), animationSpec = tween(220), label = "dotColor")
    val infinite = rememberInfiniteTransition(label = "dotPulse")
    val pulse by infinite.animateFloat(
        initialValue = 0.4f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1000, easing = LinearEasing), RepeatMode.Reverse),
        label = "dotAlpha",
    )
    Box(
        Modifier
            .size(6.dp)
            .graphicsLayer { alpha = if (pulsing) pulse else 1f }
            .clip(CircleShape)
            .background(color),
    )
}

/** Строка-заголовок секции: капс серым, справа — необязательная подсказка. */
@Composable
private fun TtsLabelRow(
    text: String,
    trailing: String? = null,
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(
            text,
            color = MoltIdle,
            fontSize = TINY,
            lineHeight = TINY_LINE,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.1.sp,
        )
        if (trailing != null) {
            Spacer(Modifier.weight(1f))
            Text(trailing, color = MoltIdle, fontSize = TINY, lineHeight = TINY_LINE)
        }
    }
}

@Composable
private fun TtsSpeedSection(tts: TtsSettings) {
    val rate = tts.config.speechRate
    Spacer(Modifier.height(4.dp))
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(
            "ТЕМП",
            color = MoltIdle,
            fontSize = TINY,
            lineHeight = TINY_LINE,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.1.sp,
            modifier = Modifier.width(38.dp),
        )
        Slider(
            value = rate,
            onValueChange = { value -> tts.update { it.copy(speechRate = value) } },
            valueRange = TtsConfig.MIN_SPEECH_RATE..TtsConfig.MAX_SPEECH_RATE,
            steps = 14,
            modifier = Modifier.weight(1f).height(26.dp),
            colors = SliderDefaults.colors(
                thumbColor = MoltAccent,
                activeTrackColor = MoltAccent,
                inactiveTrackColor = TtsPalette.PanelEdge,
                activeTickColor = Color.Transparent,
                inactiveTickColor = Color.Transparent,
            ),
        )
        Text(
            String.format(Locale.US, "%.1f×", rate),
            color = MoltAccent,
            fontSize = SMALL,
            lineHeight = SMALL_LINE,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.width(36.dp),
            textAlign = TextAlign.End,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TtsEngineSection(
    tts: TtsSettings,
    ttsFallback: String?,
) {
    val options =
        listOf(
            Triple(TtsEngine.Sherpa, "Supertonic", "Офлайн, русский, без сети"),
            Triple(TtsEngine.Silero, "Silero", "Офлайн, RuVoice: ударения, числа, омографы"),
            Triple(TtsEngine.Qwen3G4, "Qwen3", "Локально, качество выше, грузится дольше; ~${Qwen3G4Models.sizeLabel()}"),
            Triple(TtsEngine.ElevenLabs, "ElevenLabs", "Облако, нужен API-ключ и VPN из РФ"),
        )
    TtsLabelRow("ДВИЖОК")
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.padding(top = 5.dp),
    ) {
        for ((engine, title, _) in options) {
            DiagChip(title, selected = tts.config.engine == engine) { tts.chooseEngine(engine) }
        }
    }
    val subtitle = options.firstOrNull { it.first == tts.config.engine }?.third
    if (subtitle != null) {
        Text(
            subtitle,
            color = MoltIdle,
            fontSize = TINY,
            lineHeight = TINY_LINE,
            modifier = Modifier.padding(start = 2.dp, top = 4.dp),
        )
    }
    ttsFallback?.let { reason ->
        Text(
            reason,
            color = DiagTone.WARN.color(),
            fontSize = TINY,
            lineHeight = TINY_LINE,
            modifier = Modifier.padding(start = 2.dp, top = 5.dp),
        )
    }
}

/**
 * Чип выбора в стиле диагностики: тёмная плашка MoltChipOff, активный —
 * янтарная рамка и тёплая заливка. Подсветка и нажатие анимированы, чтобы
 * переключение читалось как касание, а не как мгновенная перерисовка.
 */
@Composable
private fun DiagChip(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.94f else 1f,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = 900f),
        label = "chipScale",
    )
    val bg by animateColorAsState(
        targetValue = if (selected) TtsPalette.ChipActive else MoltChipOff,
        animationSpec = tween(180),
        label = "chipBg",
    )
    val edge by animateColorAsState(
        targetValue = if (selected) MoltAccent else TtsPalette.ChipEdge,
        animationSpec = tween(180),
        label = "chipEdge",
    )
    val fg by animateColorAsState(
        targetValue = if (selected) MoltAccent else MoltValue,
        animationSpec = tween(180),
        label = "chipFg",
    )
    val alpha by animateFloatAsState(
        targetValue = if (enabled) 1f else 0.45f,
        animationSpec = tween(160),
        label = "chipAlpha",
    )
    Box(
        Modifier
            .graphicsLayer(scaleX = scale, scaleY = scale, alpha = alpha)
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .border(1.dp, edge, RoundedCornerShape(8.dp))
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp),
    ) {
        Text(
            label,
            color = fg,
            fontSize = SMALL,
            lineHeight = SMALL_LINE,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun ElevenKeySection(
    tts: TtsSettings,
    elevenKey: ElevenKeySettings,
) {
    Spacer(Modifier.height(8.dp))
    Text(
        "api.elevenlabs.io из РФ закрыт — нужен VPN. Без сети фраза уйдёт " +
            "в локальный движок.",
        color = MoltIdle,
        fontSize = TINY,
        lineHeight = TINY_LINE,
    )
    Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ElevenKeyField(elevenKey)
        ElevenVoiceField(tts)
    }
}

@Composable
private fun ElevenKeyField(elevenKey: ElevenKeySettings) {
    Text(
        when {
            !elevenKey.hasKey -> "API-ключ не задан"
            else -> "API-ключ сохранён " + (elevenKey.preview ?: "(зашифрован)")
        },
        color = if (elevenKey.hasKey) ElevenKeyPalette.HintOk else ElevenKeyPalette.HintMissing,
        fontSize = 11.sp,
    )
    BasicTextField(
        value = elevenKey.draft,
        onValueChange = elevenKey::edit,
        modifier = Modifier
            .fillMaxWidth()
            .background(MoltChipOff, RoundedCornerShape(8.dp))
            .padding(horizontal = 9.dp, vertical = 7.dp),
        textStyle = TextStyle(color = MoltValue, fontSize = 12.sp),
        cursorBrush = SolidColor(MoltAccent),
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
        decorationBox = { inner ->
            Box {
                if (elevenKey.draft.isEmpty()) {
                    Text("sk_…", color = MoltIdle, fontSize = 12.sp)
                }
                inner()
            }
        },
    )
    ElevenKeyActions(elevenKey)
}

@Composable
private fun ElevenKeyActions(elevenKey: ElevenKeySettings) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "Сохранить",
            color = if (elevenKey.draft.isBlank()) ElevenKeyPalette.SaveIdle else ElevenKeyPalette.SaveReady,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .clickable(enabled = elevenKey.draft.isNotBlank()) { elevenKey.save() }
                .padding(horizontal = 8.dp, vertical = 4.dp),
        )
        if (elevenKey.hasKey) {
            Text(
                "Удалить",
                color = ElevenKeyPalette.Danger,
                fontSize = 12.sp,
                modifier = Modifier.clickable { elevenKey.remove() }.padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
    }
    elevenKey.error?.let { why ->
        Text(
            "не сохранено: $why",
            color = ElevenKeyPalette.Danger,
            fontSize = 11.sp,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

@Composable
private fun ElevenVoiceField(tts: TtsSettings) {
    Text("Voice ID:", color = MoltIdle, fontSize = TINY, lineHeight = TINY_LINE)
    BasicTextField(
        value = tts.config.elevenVoice,
        onValueChange = { value -> tts.update { it.copy(elevenVoice = value) } },
        modifier = Modifier
            .fillMaxWidth()
            .background(MoltChipOff, RoundedCornerShape(8.dp))
            .padding(horizontal = 9.dp, vertical = 7.dp),
        textStyle = TextStyle(color = MoltValue, fontSize = 12.sp),
        cursorBrush = SolidColor(MoltAccent),
        singleLine = true,
    )
    Text("Модель: ${tts.config.elevenModel}", color = MoltIdle, fontSize = TINY, lineHeight = TINY_LINE)
}

/**
 * Управление локальным G4: у базовой модели нет выбора speaker id, поэтому
 * вместо сетки голосов показываем готовность пакета и проверку звука.
 */
@Composable
private fun Qwen3G4Section(context: Context) {
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    val ready = Qwen3G4Models.isReady(Qwen3G4Models.dir(context))
    Spacer(Modifier.height(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        StateDot(tone = if (ready) DiagTone.OK else DiagTone.WARN)
        Spacer(Modifier.width(6.dp))
        Text(
            if (ready) {
                "Qwen3-TTS G4: пакет готов (~${Qwen3G4Models.sizeLabel()})"
            } else {
                "Qwen3-TTS G4: модель не скачана — скачай в Диагностике"
            },
            color = if (ready) MoltValue else DiagTone.WARN.color(),
            fontSize = TINY,
            lineHeight = TINY_LINE,
        )
    }
    Spacer(Modifier.height(6.dp))
    DiagChip(
        label = if (checking) "ПРОВЕРЯЮ…" else "ПРОСЛУШАТЬ",
        selected = ready && !checking,
        enabled = ready && !checking,
    ) {
        checking = true
        result = "Загружаю модель…"
        scope.launch(Dispatchers.IO) {
            val r = TtsSelfTest.run(context, play = true)
            result =
                if (r.ok) {
                    "Ок: ${"%.1f".format(r.durationSec)} с, пик ${"%.3f".format(r.peak)}"
                } else {
                    "Не вышло: ${r.reason}"
                }
            checking = false
        }
    }
    AnimatedVisibility(
        visible = result != null,
        enter = fadeIn(tween(200)) + expandVertically(tween(220)),
        exit = fadeOut(tween(140)) + shrinkVertically(tween(180)),
    ) {
        Text(
            result.orEmpty(),
            color = MoltIdle,
            fontSize = TINY,
            lineHeight = TINY_LINE,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

/**
 * Карточка Silero: набор голосов (штатный `ru` / второй русский `cis_ru`),
 * статус пака, голоса из манифеста, самотест и RTF последнего синтеза. В APK
 * паков нет: первый самотест скачает выбранный (~86 МБ) и распакует в
 * приватную папку.
 */
@Composable
private fun SileroSection(
    context: Context,
    tts: TtsSettings,
) {
    val pack = SileroPacks.byId(tts.config.sileroPack)
    val ready = SileroPackStore.isReady(context, pack)
    val info by produceState(initialValue = SileroInfo(), key1 = pack.id to ready) {
        value = withContext(Dispatchers.IO) { readSileroInfo(context, pack) }
    }
    // Самолечение: сохранённый голос не из выбранного пака — вернуть дефолт.
    LaunchedEffect(info.voices, tts.config.sileroVoice) {
        val voices = info.voices
        if (voices.isNotEmpty() && tts.config.sileroVoice !in voices) {
            tts.update { it.copy(sileroVoice = info.defaultVoice ?: voices.first()) }
        }
    }
    var last by remember { mutableStateOf(SileroStats.last()) }
    SileroPackSwitcher(tts, pack.id)
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
        StateDot(tone = if (ready) DiagTone.OK else DiagTone.WARN)
        Spacer(Modifier.width(6.dp))
        Text(
            if (ready) {
                "Пак установлен"
            } else {
                "Пак не скачан — самотест скачает (~${pack.sizeLabel})"
            },
            color = if (ready) MoltValue else DiagTone.WARN.color(),
            fontSize = TINY,
            lineHeight = TINY_LINE,
        )
    }
    Text(
        sileroInfoLine(ready, info, last),
        color = MoltIdle,
        fontSize = TINY,
        lineHeight = TINY_LINE,
        maxLines = 2,
        modifier = Modifier.padding(start = 12.dp, top = 2.dp),
    )
    SileroVoices(context, tts, info)
    SileroSelfTestButton(context, tts) { last = SileroStats.last() }
}

/** Выбор набора голосов Silero: у каждого пака своя папка, перекачки нет. */
@Composable
private fun SileroPackSwitcher(
    tts: TtsSettings,
    selectedId: String,
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
        Text(
            "НАБОР",
            color = MoltIdle,
            fontSize = TINY,
            lineHeight = TINY_LINE,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.1.sp,
        )
        Spacer(Modifier.width(8.dp))
        DiagChip("Штатные · 5", selected = selectedId == SileroPacks.RU.id) {
            tts.chooseSileroPack(SileroPacks.RU.id)
        }
        Spacer(Modifier.width(6.dp))
        DiagChip("CIS · 29", selected = selectedId == SileroPacks.CIS_RU.id) {
            tts.chooseSileroPack(SileroPacks.CIS_RU.id)
        }
    }
    Text(
        if (selectedId == SileroPacks.CIS_RU.id) {
            "v5_cis_base_nostress · MIT · экспериментальный"
        } else {
            "v5.5 · просодия и типы предложений"
        },
        color = MoltIdle,
        fontSize = TINY,
        lineHeight = TINY_LINE,
        modifier = Modifier.padding(start = 2.dp, top = 4.dp),
    )
}

@Composable
private fun SileroVoices(
    context: Context,
    tts: TtsSettings,
    info: SileroInfo,
) {
    val voices = info.voices
    val listState = rememberLazyListState()
    val activeIndex = voices.indexOf(tts.config.sileroVoice).coerceAtLeast(0)
    LaunchedEffect(voices, activeIndex) {
        if (voices.isEmpty()) return@LaunchedEffect
        val visible = listState.layoutInfo.visibleItemsInfo.any { it.index == activeIndex }
        if (!visible) listState.animateScrollToItem(activeIndex.coerceIn(0, voices.lastIndex))
    }
    // Лента не прыгает на каждый тап: доскролливаем только к голосу вне кадра.
    Spacer(Modifier.height(8.dp))
    TtsLabelRow(
        text = if (voices.isEmpty()) "ГОЛОС" else "ГОЛОС · ${voices.size}",
        trailing = if (voices.isEmpty()) null else "нажми — превью",
    )
    if (voices.isEmpty()) {
        Text(
            "Список голосов появится после установки пака.",
            color = MoltIdle,
            fontSize = TINY,
            lineHeight = TINY_LINE,
            modifier = Modifier.padding(start = 2.dp, top = 4.dp),
        )
        return
    }
    LazyRow(
        state = listState,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.padding(top = 5.dp),
    ) {
        items(voices) { voice ->
            DiagChip(voice, selected = tts.config.sileroVoice == voice) {
                tts.update { it.copy(sileroVoice = voice) }
                // speakPreview сам гасит речь и не выбрасывает отложенный ответ.
                val phrase = TTS_PREVIEW_PHRASES[Random.nextInt(TTS_PREVIEW_PHRASES.size)]
                TtsNarrator.speakPreview(context, phrase)
            }
        }
    }
}

@Composable
private fun SileroSelfTestButton(
    context: Context,
    tts: TtsSettings,
    onDone: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    Spacer(Modifier.height(7.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        DiagChip(
            label = if (checking) "ПРОВЕРЯЮ…" else "ПРОВЕРИТЬ ЗВУК",
            selected = !checking,
            enabled = !checking,
        ) {
            checking = true
            result = "Скачиваю пак и синтезирую…"
            val voice = tts.config.sileroVoice
            scope.launch(Dispatchers.IO) {
                val outcome = runCatching { SileroSelfTest.run(context, SileroSelfTest.DEFAULT_TEXT, voice) }
                result =
                    outcome.fold(
                        onSuccess = { json ->
                            "Готово: RTF ${"%.2f".format(json.optDouble("rtf"))}, " +
                                "${"%.0f".format(json.optDouble("ms"))} мс, голос ${json.optString("voice")}"
                        },
                        onFailure = { "Не вышло: ${it.message ?: it.javaClass.simpleName}" },
                    )
                onDone()
                checking = false
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(
            "самотест выбранного пака",
            color = MoltIdle,
            fontSize = TINY,
            lineHeight = TINY_LINE,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    AnimatedVisibility(
        visible = result != null,
        enter = fadeIn(tween(200)) + expandVertically(tween(220)),
        exit = fadeOut(tween(140)) + shrinkVertically(tween(180)),
    ) {
        Text(
            result.orEmpty(),
            color = MoltIdle,
            fontSize = TINY,
            lineHeight = TINY_LINE,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

/** Данные пака для инфо-строки: версия, голоса, дефолт, размер на диске. */
private class SileroInfo(
    val title: String? = null,
    val voices: List<String> = emptyList(),
    val defaultVoice: String? = null,
    val bytes: Long = 0L,
)

private fun readSileroInfo(
    context: Context,
    pack: SileroPackDef,
): SileroInfo =
    SileroInfo(
        title = SileroPackInfo.title(context, pack),
        voices = SileroPackInfo.voices(context, pack),
        defaultVoice = SileroPackInfo.defaultVoice(context, pack),
        bytes = SileroPackInfo.packBytes(context, pack),
    )

private const val SILERO_MB = 1024.0 * 1024.0

private fun sileroInfoLine(
    ready: Boolean,
    info: SileroInfo,
    last: SileroStats.Last?,
): String {
    val parts = ArrayList<String>()
    parts += info.title ?: "Silero v5.5"
    if (ready) parts += "%.0f МБ".format(info.bytes / SILERO_MB)
    if (last != null) parts += "RTF ${"%.2f".format(last.rtf)} (${last.ms} мс, ${last.voice})"
    return parts.joinToString(" · ")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TtsVoiceSection(
    tts: TtsSettings,
    context: Context,
) {
    Spacer(Modifier.height(8.dp))
    TtsLabelRow(text = "ГОЛОС", trailing = "нажми — превью")
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.padding(top = 5.dp),
    ) {
        for (sid in 0..TtsConfig.MAX_SID) {
            DiagChip("${sid + 1}", selected = tts.config.sid == sid) {
                tts.update { it.copy(sid = sid) }
                // speakPreview сам гасит речь и не выбрасывает отложенный ответ.
                val phrase = TTS_PREVIEW_PHRASES[Random.nextInt(TTS_PREVIEW_PHRASES.size)]
                TtsNarrator.speakPreview(context, phrase)
            }
        }
    }
}

@Composable
private fun TtsDumpSection(
    context: Context,
    tts: TtsSettings,
) {
    Spacer(Modifier.height(3.dp))
    val on = tts.config.dumpPcm
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                tts.update { it.copy(dumpPcm = !it.dumpPcm) }
                TtsNarrator.applyDumpPref(context)
                TtsNarrator.stop()
            }.padding(vertical = 3.dp),
    ) {
        DumpCheckbox(on)
        Spacer(Modifier.width(6.dp))
        Text(
            "Дамп PCM (диагностика)",
            color = if (on) MoltValue else MoltIdle,
            fontSize = TINY,
            lineHeight = TINY_LINE,
        )
    }
    AnimatedVisibility(
        visible = on,
        enter = fadeIn(tween(200)) + expandVertically(tween(220)),
        exit = fadeOut(tween(140)) + shrinkVertically(tween(180)),
    ) {
        Text(
            "Пишет files/tts-dump.pcm. Забрать: adb exec-out run-as org.opencode.mobile.debug " +
                "cat files/tts-dump.pcm > dump.pcm",
            color = MoltIdle,
            fontSize = TINY,
            lineHeight = TINY_LINE,
            modifier = Modifier.padding(start = 20.dp, top = 2.dp),
        )
    }
}

/** Анимированный чекбокс дампа: рамка и заливка к акценту, галочка проявляется. */
@Composable
private fun DumpCheckbox(on: Boolean) {
    val boxEdge by animateColorAsState(
        targetValue = if (on) MoltAccent else TtsPalette.ChipEdge,
        animationSpec = tween(180),
        label = "dumpEdge",
    )
    val boxFill by animateColorAsState(
        targetValue = if (on) TtsPalette.ChipActive else MoltChipOff,
        animationSpec = tween(180),
        label = "dumpFill",
    )
    val checkAlpha by animateFloatAsState(
        targetValue = if (on) 1f else 0f,
        animationSpec = tween(180),
        label = "dumpCheck",
    )
    Box(
        Modifier
            .size(14.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(boxFill)
            .border(1.dp, boxEdge, RoundedCornerShape(4.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            "\u2713",
            color = MoltAccent,
            fontSize = 9.sp,
            lineHeight = 9.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.graphicsLayer { alpha = checkAlpha },
        )
    }
}

private const val TAG_PANEL_STT = "panel_stt"
private const val TAG_PANEL_TTS = "panel_tts"

@Suppress("MagicNumber")
private object ElevenKeyPalette {
    val HintOk = Color(0xFF7BD88F)
    val HintMissing = Color(0xFFFFC107)
    val SaveIdle = Color(0xFF8A8A8A)
    val SaveReady = Color(0xFFFFB020)
    val Danger = Color(0xFFFF6F5A)
}
