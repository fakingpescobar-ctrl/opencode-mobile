# stt — что реально слышно в синтезированной речи

Телефонный `WhisperTranscribeService` для этой задачи не поднимается: `am
start-foreground-service` от `untrusted_app` отбивается `SecurityException`. Поэтому
звук распознаётся на CI моделью **GigaAM v3** (`gigaam-v3-e2e-rnnt` в формате
sherpa-onnx), а сюда складываются WAV-ы, снятые с телефона.

## Как прогнать

1. Получить WAV с телефона. Боевой путь — самопроверка озвучки через мост:

   ```sh
   TOKEN=$(cat opencode/opencode-cache/opencode/_bridge.tok)
   curl -s -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
     -d '{"text":"Проверка озвучки с числами: 188 790 211 байт и 44 100 герц."}' \
     http://127.0.0.1:4202/v1/ui/tts/test
   # файл: /data/user/0/org.opencode.mobile.debug/files/tts-test.wav (44.1 кГц mono PCM16)
   ```

   В ответе смотреть `synth_text` — это ровно то, что ушло в синтез (после чанкера,
   фильтра, `RuNumbers` и ударений). Расхождение `synth_text` и транскрипта — это уже
   дефект синтеза, а не фильтра.

2. Пересжать в 16 кГц mono PCM16 (GigaAM ждёт 16 кГц):

   ```sh
   NATIVE=$(dirname "$(pm path org.opencode.mobile.debug | sed 's/package://' | head -1)")/lib/arm64
   APPF=/data/user/0/org.opencode.mobile.debug/files
   LD_LIBRARY_PATH="$APPF/musl:$NATIVE" "$NATIVE/libldmusl.so" "$NATIVE/libbun-musl.so" \
     diagnostics/tools/wav16k.mjs вх.wav diagnostics/stt/wav/имя_16k.wav
   ```

3. Закоммитить WAV в `diagnostics/stt/wav/` (бинарник — через
   `diagnostics/tools/push-bin.mjs`, текстовый пушер base64 не умеет) и запустить
   workflow **STT check** (`workflow_dispatch`).

4. Прочитать транскрипт. Он печатается как `=== FILE … ===` / текст / `=== END FILE ===`.

## Как читать результат

- Русские фразы, которых нет в транскрипте, — **потеря озвучки** (баг чанкера/фильтра).
- Латиница искажена (`SentenceChunker` → «Sentence chancer») — это ASR, не синтез:
  GigaAM русскоязычная. Не считать дефектом.
- Цифры в транскрипте цифрами (`1 090 тестов`) — норма: ASR сам нормализует числа
  обратно, хотя в звуке были слова («тысяча девяносто»).
- Прогон режет WAV на окна по 29 с с перекрытием 1 с, поэтому на стыке возможен
  повтор последней фразы — это артефакт нарезки, не дубль в речи.

## Что здесь лежит

| Файл | Что это |
|---|---|
| `run-stt.sh` | ставит `sherpa-onnx`, качает модель GigaAM, распознаёт все `wav/*.wav` |
| `wav/numbers16k.wav` | «Числа: rtf 0.36, 188 790 211 байт и 44 100 герц» — эталон чисел |
| `wav/names16k.wav` | латинские имена и числа вперемешку — видно, что портит ASR |
| `wav/probe16k.wav` | длинная фраза со стыком кусков, блоком кода и фразой после него |
| `wav/accept16k.wav` | боевой прогон APK 220: код-блок, таблица, числа, латиница |
| `wav/final221_16k.wav` | приёмка APK 221: «Шаг 1:» / «Шаг 2:» отдельными чанками |

История: 09.12 этими прогонами найдены и подтверждены четыре причины пропусков в
озвучке (см. `MOBILE_AGENT/ЖУРНАЛ.md`, запись про APK 218–221).
