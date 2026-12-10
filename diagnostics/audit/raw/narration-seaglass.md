# Сырой отчёт: курсор озвучки и лента (модель seaglass-alpha#high, 2026-12-10)

Модель: opencode/seaglass-alpha-free#high. Бриф: TtsNarration.kt, тесты, ChatFeed.kt,
ChatOverlay.kt (данные + вызовы озвучки), TtsNarrator.kt. READ-ONLY.
Тесты не запускались (в среде нет java/kotlinc), все выводы — чтение исходника.

## 1. HIGH — stop() не сбрасывает курсор, ответ читается заново
tts/TtsNarrator.kt:221
    consumedPrefix = ""
    chunker.reset()
Сценарий: TTS читает a1, пользователь жмёт Stop → ChatOverlay.stopGen() (ChatOverlay.kt:522-538)
вызывает TtsNarrator.stop(). Он чистит очередь, consumedPrefix, chunker, НО не трогает
TtsNarration.liveId/spoken/skippedId. Следующий поллинг: thinking=true, тот же liveId →
liveText = a1.text → onAssistantText(isFinal=true) → delta(text, "") = весь текст →
чанкер получает всё с начала. Слышанное начало и весь накопленный текст ставятся заново.
Тот же корень через speakPreview/chooseEngine/выключение TTS.

## 2. HIGH — switchLive проверяет spoken, но не skippedId
ui/chat/TtsNarration.kt:121
    if (last.id in spoken) return NarrationPlan(stop = stop, speak = true)
Сценарий: a1 прочитан; новый вопрос u2 → startQuestion чистит spoken/liveId и ставит
skippedId=a1; появляется пустая tool-реплика a2 → liveId=a2 (и onNewAssistantMessage
сбрасывает consumedPrefix); a2 исчезает из ленты (keepInFeed выбрасывает пустой
завершённый шаг) → последняя снова a1; switchLive: a1 ∉ spoken → collectBetween(a2,a1)=∅,
spoken+=a2, liveId=a1, planFor(a1) → a1 читается целиком второй раз.

## 3. HIGH — ensureSpeaker отдаёт старый speaker при незавершённой загрузке
tts/TtsNarrator.kt:309
    if (key == loadedFor) return speaker
Сценарий: speakerA при loadedFor=keyA; юзер меняет движок/голос/ключ ElevenLabs →
chooseEngine.stop() (speaker не обнуляется) → ключ keyB. Первый ensureSpeaker(keyB):
loadedFor=keyB, loader запущен, return null. Второй поллинг до конца загрузки:
keyB == loadedFor → return speakerA. Текст уходит в старый движок и может исчезнуть
при release(); consumedPrefix считает его отданным, новый движок его не получит.

## 4. HIGH (гипотеза runtime) — snapshotChanged не сравнивает activeId
ui/chat/ChatSnapshotDelta.kt:34, feedChanged :46-58, headerChanged :69-76
Комментарий обещает «все поля», но session id не сравнивается. Если при смене сессии
A→B совпали messages/thinking/liveTool/subagents/notice/ask/mcp/reachable/label/modelName,
publish=null: лента остаётся от A, речь из A не гаснет, send() берёт sessionId из
ui.snapshot.activeId = A. Unit-условие snapshotChanged(x, x.copy(activeId="B"))==false
воспроизводимо прямо по коду.

## 5. MEDIUM — Rewritten логируется, но чанкер не сбрасывается
tts/TtsNarrator.kt:168
    if (delta is SpeechFilter.Delta.Rewritten) { Log.i(TAG, "текст перезаписан...") }
Дальше chunker.push(delta.text) без reset. SpeechFilter.Rewritten(text.substring(common),
common) прямо говорит caller'у решать про сброс. Состояние: chunker="abcde",
consumed="abcde", новый text="abXYZ" → Rewritten("XYZ", from=2) → chunker получает
"abcdeXYZ". Слышны лишние/искажённые слова. Метка from в логе не соответствует поведению.

## 6. MEDIUM — deferred: один слот, preview вытесняет финальный ответ
tts/TtsNarrator.kt:266
    stop()
    val sp = ensureSpeaker(context, cfg)
    if (sp == null) { deferred = text to true }
Сценарий: движок грузится, answerFinal ушёл в deferred; юзер жмёт голос в настройках →
VoicePanels.stop() + speakPreview → stop() чистит deferred, preview занимает слот.
Loader проигрывает только preview; финальный ответ теряется. Плюс deferred не хранит
sid, а loader использует cfg первого вызова.

## 7. MEDIUM — автопрокрутка не следует за streaming (дубль UI-отчёта)
ui/ChatOverlay.kt:992 — ключи lastMsgKey/thinking/liveTool не меняются при росте текста.

## 8. MEDIUM — уход из ChatOverlay не гасит озвучку
ui/ChatOverlay.kt:279 — onDispose уничтожает speechRecognizer, но TtsNarrator.stop()
не зовёт; TtsNarrator — singleton, очередь/синтез/deferred переживают removal.
Пользователь слышит ответ после ухода; на возврате новый TtsNarration с пустым spoken,
старая очередь не очищена.

## Проверено, дефектов нет
- Обычный append-only стрим: delta/Tail, consumedPrefix, чанкер сохраняют хвост,
  reset на stop/onNewAssistantMessage/startQuestion — повторной озвучки нет.
- spoken/skippedId в обычном случае не залипают и не блокируют следующую реплику;
  отдельный дефект только в switchLive (п.2).
- Ключи ChatFeed: id уникальны, local:i уникален в кадре, конфликтов не найдено;
  дубликат non-blank id от сервера теоретически уронил бы LazyColumn, но источника нет.
- Позиция/анимация: server-id ключи защищают слоты от сдвига; typedKeyOf id-based.
- Фон: poll пауза, не stop; startSession/startQuestion/resetCursor корректны, если
  publish вызывается (проблема прохода sessionId — п.4).
- Корутины: LaunchedEffect/rememberCoroutineScope отменяются, polling-коллектор не течёт.
- speakPreview: отдельный чанкер, shared state чистит; гонка только в deferred (п.6).
- stopGen → TtsNarrator.stop() вызывается в нормальном пути отмены.
