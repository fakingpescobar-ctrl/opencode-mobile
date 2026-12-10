package org.opencode.mobile.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.opencode.mobile.ui.ChatMsg
import org.opencode.mobile.ui.TypewriterLook
import org.opencode.mobile.ui.TypewriterText
import org.opencode.mobile.ui.highlightMarkdown

/** Отдельная роль для сообщения об ошибке — иначе она уезжает в «Система». */
private const val ERROR_ROLE_ARGB = 0xFFE05B5B

/** Промежуток между кусками реплики, когда в ней есть картинки. */
private const val PICTURE_GAP_DP = 8

/** Оформление реплики: шрифт, цвет и признак подсветки ответа модели. */
private data class MessageLook(
    val font: FontFamily,
    val color: Color,
    val highlight: Boolean,
)

/**
 * Текст реплики.
 *
 * [onTyped] == null — печатать не надо (своя реплика, служебная строка, уже
 * напечатанный ответ). Непустой — текст проявляется по буквам, и колбэк
 * вызывается один раз, когда печать дошла до конца.
 */
@Composable
private fun MessageText(
    m: ChatMsg,
    isModel: Boolean,
    look: MessageLook,
    onTyped: (() -> Unit)?,
) {
    val style =
        TextStyle(
            color = if (isModel) look.color else Color(0xFFEDEDED),
            fontFamily = if (isModel) look.font else FontFamily.Default,
            fontSize = 14.sp,
            lineHeight = 19.sp,
        )
    val segments = remember(m.text) { splitPictures(m.text) }
    if (segments.none { it is ChatSegment.Picture }) {
        // Один и тот же composable в обоих случаях: смена ветки означала бы, что при
        // гашении ключа поддерево печати выбрасывается из композиции, а вместе с ним
        // и remember с накопленным прогрессом. Здесь меняется только флаг.
        TypewriterText(
            text = m.text,
            animate = onTyped != null,
            look = TypewriterLook(style, look.highlight),
            key = typedKeyOf(m),
            onTyped = { onTyped?.invoke() },
        )
    } else {
        // Реплика с картинками не печатается по буквам: картинка встаёт на своё
        // место сразу, и порядок «подпись — картинка — подпись» держится только
        // при показе всего куска целиком. Ключ печати всё равно гасим: иначе он
        // навсегда остался бы на этой реплике.
        LaunchedEffect(typedKeyOf(m)) { onTyped?.invoke() }
        PictureSegments(segments, style, look.highlight)
    }
}

/** Кусок реплики: текст или картинка на своём месте, без печати по буквам. */
@Composable
private fun PictureSegments(
    segments: List<ChatSegment>,
    style: TextStyle,
    highlight: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(PICTURE_GAP_DP.dp)) {
        segments.forEach { segment ->
            when (segment) {
                is ChatSegment.Body -> BodyText(segment.text, style, highlight)
                is ChatSegment.Picture -> ChatPictureView(segment.picture)
            }
        }
    }
}

@Composable
private fun BodyText(
    text: String,
    style: TextStyle,
    highlight: Boolean,
) {
    // Разбор markdown — регулярки по всему тексту. Без remember он повторялся
    // на каждую рекомпозицию пузыря (а при стриминге их десятки в секунду),
    // хотя вход не менялся.
    val rendered =
        remember(text, style.color, highlight) {
            if (highlight) highlightMarkdown(text, style.color) else AnnotatedString(text)
        }
    SelectionContainer {
        Text(
            text = rendered,
            color = style.color,
            fontFamily = style.fontFamily,
            fontSize = style.fontSize,
            lineHeight = style.lineHeight,
        )
    }
}

@Composable
internal fun MessageRow(
    m: ChatMsg,
    modelName: String = "Модель",
    modelFont: FontFamily = FontFamily.Monospace,
    modelColor: Color = Color(0xFFD97706),
    onTyped: (() -> Unit)? = null,
) {
    val isModel = m.role == "assistant"
    val roleColor = roleColorOf(m.role)
    val roleLabel = roleLabelOf(m.role, modelName)
    Column(Modifier.fillMaxWidth()) {
        // Пустой шаг модели (одни вызовы инструментов) не рисует даже имя:
        // раньше строка «модель» появлялась и исчезала на каждом tool-шаге,
        // и лента дёргалась вверх-вниз (замечено 10.12). Читать и показывать
        // в такой реплике нечего.
        if (showsHeader(m)) {
            Text(
                roleLabel,
                color = roleColor,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
            )
        }
        if (m.text.isNotBlank()) {
            MessageText(
                m = m,
                isModel = isModel,
                look = MessageLook(modelFont, modelColor, isModel),
                onTyped = onTyped,
            )
        }
        // Причина отказа лежит отдельно от текста, поэтому и рисуется отдельно:
        // под репликой модели её не спутать с самим ответом.
        if (m.notice != null) {
            SelectionContainer {
                Text(
                    m.notice,
                    color = Color(ERROR_ROLE_ARGB),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
        if (hasSttMeta(m)) {
            SelectionContainer {
                Text(
                    m.sttMeta,
                    color = Color(0xFFB388FF),
                    fontSize = 10.sp,
                    lineHeight = 13.sp,
                    fontStyle = FontStyle.Italic,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

/** Цвет имени роли в пузыре; вынесен, чтобы не раздувать сложность `MessageRow`. */
private fun roleColorOf(role: String): Color =
    when (role) {
        "user" -> Color(USER_ROLE_ARGB)
        "assistant" -> Color(MODEL_ROLE_ARGB)
        "error" -> Color(ERROR_ROLE_ARGB)
        else -> Color(SYSTEM_ROLE_ARGB)
    }

private const val USER_ROLE_ARGB = 0xFF8AB4F8
private const val MODEL_ROLE_ARGB = 0xFF9C27B0
private const val SYSTEM_ROLE_ARGB = 0xFFB0B0B0

/** Подпись роли: у модели вместо слова — её имя. */
private fun roleLabelOf(
    role: String,
    modelName: String,
): String =
    when (role) {
        "user" -> "Ты"
        "assistant" -> modelName
        // Отдельная роль, а не «Система»: ход, у которого осталась только
        // причина отказа, показываем как отказ, иначе он читается как
        // служебная реплика приложения.
        "error" -> "Ошибка"
        else -> "Система"
    }

/** Есть ли что подписывать: пустая реплика модели — это только tool-шаги. */
private fun showsHeader(m: ChatMsg): Boolean = m.text.isNotBlank() || m.notice != null

/** Расшифровка STT показывается только у своего голосового сообщения. */
private fun hasSttMeta(m: ChatMsg): Boolean = m.role == "user" && !m.sttMeta.isNullOrBlank()

/**
 * Ключ реплики для анимации печати.
 *
 * Ключ — идентификатор сообщения от сервера. Индекс в ленте для этого не годится:
 * лента обрезается до MAX_SHOWN, при каждом обновлении индексы прыгают, и уже
 * напечатанная реплика начинает печататься заново (жалоба пользователя 14.10).
 * Длина текста тоже не годится по той же причине — она меняется при дописывании.
 * У клиентских реплик (своё сообщение) идентификатора нет, поэтому fallback —
 * роль и длина: две такие реплики подряд дадут разные ключи, лишь одинаковые
 * тексты совпадут, и второй просто не напечатается.
 */
internal fun typedKeyOf(m: ChatMsg): String = m.id.ifBlank { "${m.role}:${m.text.length}" }

/** Ряд-переключатель в стиле панели STT: активен или нет. */
@Composable
internal fun TtsRadioRow(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(vertical = 6.dp),
    ) {
        Text(
            if (active) "● " else "○ ",
            color = Color(0xFFFF6D00),
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
        )
        Text(label, color = Color(0xFFE6E6E6), fontSize = 13.sp)
    }
}
