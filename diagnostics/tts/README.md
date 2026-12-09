# tts — измерения озвучки без слуха

Четыре инструмента, которыми находили пропуски слов в TTS. Все чистые: ничего не
пишут в приложение, не трогают prefs и не требуют root.

| Скрипт | Что меряет | Чем запускать |
|---|---|---|
| `chunk-check.mjs` | порт боевого пути (снапшоты → `SpeechFilter.delta` → `SentenceChunker` + `FenceSkipper` → `speechableText`): сколько слов исходника не дошло до синтеза и сколько лишних добавилось | `libbun-musl.so chunk-check.mjs` |
| `ratio-check.mjs` | старая и новая метрика «доля произносимых символов» на реальных логах: сколько строк стало/перестало читаться | `… ratio-check.mjs файл.log [ещё.log]` |
| `short-check.mjs` | сколько строк реальных логов станет читаемыми, если разрешить короткие слова рядом с числами (`Шаг 1:`) | `… short-check.mjs файл.log` |
| `accept.mjs` | боевой прогон через мост `:4202`: реалистичный ответ агента (текст, код-блок, таблица, числа) синтезируется и сохраняет WAV + `synth_text` | `… accept.mjs` |

Общее для всех: раннер bun берётся из установленного APK, путь не заучивать —
обновление APK меняет каталог:

```sh
NATIVE=$(dirname "$(pm path org.opencode.mobile.debug | sed 's/package://' | head -1)")/lib/arm64
APPF=/data/user/0/org.opencode.mobile.debug/files
LD_LIBRARY_PATH="$APPF/musl:$NATIVE" "$NATIVE/libldmusl.so" "$NATIVE/libbun-musl.so" <скрипт.mjs>
```

`accept.mjs` и любой другой прогон через мост требуют свежий токен: при установке APK
`MOBILE_INSTALL_TOKEN` генерируется заново, поэтому он читается из
`/proc/<pid>/environ` (файл `opencode/opencode-cache/opencode/_bridge.tok` — только
зеркало).

Почему это порт, а не сам Kotlin: прогнать боевой `SpeechFilter` на телефоне можно
только через приложение, а потери надо видеть до установки и на любом тексте. Порт
обязан совпадать с Kotlin по константам: `maxChars=220`, `firstChunkChars=90`,
`MIN_CONTENT_RATIO=0.5`, `MIN_LETTERS=4`, `MIN_LETTERS_WITH_DIGITS=3`. Меняешь
константу в Kotlin — меняй и здесь, иначе замер врёт.
