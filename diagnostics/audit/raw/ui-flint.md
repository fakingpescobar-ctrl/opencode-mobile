# Сырой отчёт: отрисовка чата (модель flint-v1.1, 2026-12-10)

Модель: opencode/flint-v1.1. Бриф: ChatFeed.kt, MessageBubbles.kt, ChatOverlay.kt
(вёрстка и связь с состоянием), общие хелперы. READ-ONLY.

## Находки

### 1. [HIGH] Автопрокрутка не следует за ростом последней реплики во время печати
ChatOverlay.kt:992
    LaunchedEffect(lastMsgKey, ui.snapshot?.thinking, ui.snapshot?.liveTool) {
        delay(90)
        ...
        val target = if (snap.thinking) n else n - 1
        scrollToBottomFull(listState, target)
Сценарий: ответ печатается по символам, текст растёт, но ключи эффекта не меняются
(lastMsgKey — id реплики, thinking/liveTool те же), эффект не перезапускается.
Хвост печатающегося ответа уходит за нижний край. При завершении ответа (thinking
сбрасывается) эффект срабатывает и список дёргается вниз.
Доказательство: Layout Inspector — viewportEndOffset и offset/size последнего элемента
не меняются при росте текста.

### 2. [MEDIUM] «Последняя реплика» считается по индексу, а не по последней непустой
ChatFeed.kt:134, :140
    val last = idx == msgs.lastIndex
    val printable = last && m.role == "assistant" && m.text.isNotBlank()
Сценарий: под печатающимся ответом появляется tool-only assistant шаг (text пуст).
Предыдущая реплика перестаёт быть last → printable=false → onTyped=null →
animate=false → TypewriterText показывает текст целиком, без курсора.
Что видно: длинный ответ «выпрыгивает» целиком вместо печати.

### 3. [MEDIUM] Branch flip при появлении картинки mid-stream
MessageBubbles.kt:63
    val segments = remember(m.text) { splitPictures(m.text) }
    if (segments.none { it is ChatSegment.Picture }) { TypewriterText(...) }
    else { LaunchedEffect(...) { onTyped?.invoke() }; PictureSegments(...) }
Сценарий: текст печатается, затем в нём появляется [[pic:...]] → ветка меняется,
TypewriterText выбрасывается из композиции вместе с remember прогресса, текст
становится полным. Сообщение прыгает по высоте.
Примечание проверяющего: комментарий над веткой утверждает обратное («один и тот
же composable… меняется только флаг»), то есть комментарий врёт про свой код.

### 4. [MEDIUM, гипотеза] Ключ live-чипа содержит hashCode от mutable detail
ChatFeed.kt:169
    item(key = "livetool_${t.name}_${t.detail.hashCode()}")
Сценарий: detail меняется (команда/параметр наращивается) → ключ item меняется →
LiveToolRow пересоздаётся, rememberInfiniteTransition пульса стартует заново.
Что видно: мерцание живого чипа на каждом изменении detail.

### 5. [MEDIUM] Обрезка до 120 сдвигает индексы, коррекции скролла нет
ChatApi.kt:440
    val take = if (out.size > MAX_SHOWN) out.subList(out.size - MAX_SHOWN, out.size) else out
Сценарий: >120 сообщений, новые добавляются, первые выпадают. Ключи стабильны, но
firstVisibleItemIndex остаётся числом, а содержимое под ним другое → лента прыгает
вверх на высоту выпавших строк.

### 6. [MEDIUM] Уход пользователя вверх определяется только по firstVisibleItemIndex
ChatOverlay.kt:1029
    snapshotFlow { listState.firstVisibleItemIndex }.collect { idx -> ... }
Сценарий: пользователь чуть тянет вверх, индекс не меняется → userScrolledUp=false →
автоскролл по thinking/liveTool дёргает вниз, ручная прокрутка съедается.

### 7. [LOW] Markdown перепарсивается на каждый тик
MessageBubbles.kt:111-112, Typewriter.kt:106
    remember(text, style.color, highlight) { highlightMarkdown(...) }
Сценарий: при каждом обновлении text длинная реплика заново прогоняется через
regex-подсветку; при 120 элементах это O(total) на тик ~2.5 Гц.
Видно только в профайлере.

### 8. [LOW, гипотеза] scrollToBottomFull: 4 итерации без ожидания перелayoutа
ChatOverlay.kt:1385
    state.scrollToItem(target); repeat(4) { val info = state.layoutInfo; ... scrollBy(...) }
Сценарий: layoutInfo читается синхронно после scrollBy, без кадра; возможен лишний
докрут или остановка до низа. Требует проверки Layout Inspector.

## Проверено, дефектов нет
- Ключ элемента ChatFeed.kt:125 — id, fallback "local:$idx", осознанно.
- showsHeader(m) = text.isNotBlank() || notice != null (MessageBubbles.kt:216).
- typedKeyOf и LastAnswer идут по ключу, а не по индексу.
- remember с ключами; derivedStateOf в chat/ui не используется.
- ChatMsg/ChatTool/SubagentWork/ChatNotice — data class, стабильные.
- Infinite-анимации только в индикаторах и курсоре печати (курсор под условием animate).
- SelectionContainer на текстовых блоках — штатно.
- Гипотеза вне лимита: notice рисуется и внутри MessageRow (MessageBubbles.kt:160),
  и отдельным item (ChatFeed.kt:184) — проверить, что источники не совпадают.
