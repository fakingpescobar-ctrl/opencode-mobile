# G13: Vulkan CodecDecode с отдельным streaming-scheduler (план фиксируется до правок)

Статус: **только план**. Код, workflow и артефакты в этом гейте ещё не менялись.

## Goal

Проверить на CPH2747, даёт ли ≥10% RTF med над G4 `codec8` конфигурация,
в которой CodecDecode идёт на Vulkan через **отдельный scheduler для
streaming-графа**, с CPU-fallback для conv-узлов, которые
`ggml_vk_device_supports_op()` отвергает.

## Почему это следующий гейт (разбор FAIL G12)

- G5-A (прямой Vulkan compute) дал RTF 1.7354 против 2.1921, но аудио-мусор:
  `rms 0.0242 → 0.9687`, `mad/peak(A)=1.1857` → DROP.
- G12 (тот же Vulkan, но streaming-граф через общий `pc->sched`) прошел
  preflight (реально `[Load] Codec backend: Vulkan0 (Vulkan0)`), но B упал
  `SIGSEGV` (fault addr `0x0`, `libggml-base.so`, tombstone_19) после 1550
  кадров против 1867 в A1; PCM оборван → DROP на smoke.
- Причина (гипотеза, не доказана, но устранимая узкой правкой): `pc->sched`
  обслуживает **три разных графа** — one-shot decode, streaming flush и
  encode — и его единственный `galloc` переиспользует буферы между ними.
  `ggml_backend_sched_alloc_graph()` на каждом streaming-flush переаллоцирует
  intermediate-тензоры, пока state/веса кодера живут в отдельном
  `ggml_backend_alloc_ctx_tensors(..., pc->backend)`, что даёт висячие
  указатели внутри scheduler. G12 также оставил общий `hash_set` для всех
  трёх графов.
- Исправление: дать streaming-графу **собственный scheduler** с собственным
  `galloc`/`hash_set`. One-shot и encode остаются на прежнем `pc->sched`.

## Правки кода (зафиксированы до CI; A/B остаётся одним runtime env)

1. На базе G5-A (выбор `QWEN_CODEC_BACKEND=cpu8|vulkan`) и G12 (Vulkan-
   ветка streaming через `sched_reset/alloc_graph/graph_compute`,
   `sg->galloc` пропускается). Все эти хуки сохраняются без изменений.
2. В `PipelineCodec` (`src/pipeline-codec.h`) добавить
   `ggml_backend_sched_t stream_sched = nullptr;`.
3. В `pipeline_codec_load()` сразу после создания `pc->sched` создать
   `pc->stream_sched = backend_sched_new(pc->bp, 4096);` с той же проверкой
   на nullptr и release при early-return; в `pipeline_codec_free()` освободить.
   Оба scheduler'а строятся из одной `BackendPair` (Vulkan + CPU fallback),
   но имеют независимые аллокаторы.
4. В `codec_stream_run()` (`pipeline-codec.cpp`, ветка `codec_use_sched`)
   использовать **только** `pc->stream_sched` для reset/alloc/compute.
   Ветка `cpu8` не меняется: прямой compute, как в G4.

**Переменная A/B ровно одна** — `QWEN_CODEC_BACKEND` (`cpu8` против `vulkan`)
при байт-идентичном бинаре. `GGML_VK_DISABLE_COOPMAT=1` зафиксирован в обеих
ветках (G11 FAIL: −13.85%). Никаких смен потоков, affinity, квантования,
модели, эталонных текстов и env ggml сверх этого флага.

## Non-goals

- `release-apk.yml`, APK wiring, подпись, versionCode, теги `apk-*`, установка APK.
- Дефолтный TTS (Supertonic), `MOBILE_AGENT/*`, `README.md`.
- Повтор G1c/G1d, G2, G3, G4 (codec8 — база), G5a/G5b, G6, G7, G8, G9,
  G10/G11 coopmat, SME2/SME2P1 (на этом кремнии отсутствуют).
- Повтор G5-A (прямой compute) и G12 (общий scheduler) как таковых: G13 —
  проверка только гипотезы о разделении аллокаторов.
- Новые Vulkan-шейдеры/изменение ggml type checks — отдельная research-ветка.
- Полная матрица 28 и A2 до прохождения скрининга.
- Пересмотр product-гейта `RTF ≤ 1.0`.

## База и эталон

- qwentts `2edb35f87b709a070b2d5379f77e5c52a1daa585`, ggml
  `ef4555b7aede4467a5de803b103615e0a5f30dd8`, codec GGUF SHA
  `cf3788b4d50aaa665fb6e57c170396aae03a3555fea52d2b5d0cda902d658039`.
- G4 best RTF med: short `1.7680`, short-2 `1.8367`, medium `1.9362`, long
  `2.1362`; cold-first `437 мс`; `28/28 HTTP 200`.
- G12 A1 (`cpu8`): RTF `2.1449`, peak `1.0000`, rms `0.0246`, 3 584 640
  сэмплов, 1867 кадров. G12 B: `SIGSEGV` в `libggml-base.so`, PCM оборван.
- ADB: WiFi `192.168.1.230:5555`, без UI-автоматизации, без `kill-server`.

## Точка решения и пороги (фиксируются до правок)

1. **Preflight**: SHA бинаря/библиотек/кодека совпали; для `vulkan` лог содержит
   `[Load] Codec backend: Vulkan0`; 0 crash/hang; 0 ошибок `sched_alloc_graph`.
   Silent CPU-fallback на уровне бэкенда = FAIL.
2. **Smoke** (1 short, оба тоже текста): HTTP 200, полный PCM
   `s16le-24000-mono`, 0 crash/hang. Аудио-guard обязателен: сэмплы ±1%,
   peak/rms ±30%, `mean(|A−B|)/peak(A) < 0.3`. Любой FAIL → DROP, даже при
   лучшем RTF.
3. **Screener**: A1(`cpu8`) → B(`vulkan`) → A2(`cpu8`), 6/6 (3 short + 3
   medium) с thermal log. PASS только если RTF med уменьшился **≥10%** и в
   `screen-short`, и в `screen-medium`, и `|A2−A1|/A1 ≤ 10%`. FAIL → DROP,
   матрицу и A2 не запускать.
4. **Full matrix (только после PASS)**: 28 запросов, ≥10% RTF med в
   `warm-short`, `warm-short-2`, `warm-medium`, `warm-long`; 28/28 HTTP 200;
   0 crash/hang; peak/rms в ±30% от G4-эталона; cold-first PCM ≤796.4 мс.
5. PASS → вердикт в `docs/research/QWEN3_TTS_G13_VULKAN_STREAM_SCHED_GATE.md`,
   RAW JSON, `git diff --check`, commit + push. FAIL → FAIL/DROP, APK/CI не трогать.

## Протокол измерений

- Один бинарь, один резидентный `tts-server`, один codec GGUF, одинаковые
  потоки/affinity/порты 4221/4222/4223; меняется только `QWEN_CODEC_BACKEND`.
- Очистка stale-процессов и out-файлов перед каждым прогоном; partial-файлы
  прерванного прогона не смешивать с новым.
- Thermal log обязателен (`tempC`, `cpu0`, `cpu6`); дрейф >10% → FAIL.
- PCM тянуть только `adb exec-out` (text-mode `adb shell cat` портит CRLF).
- RSS резидентного сервера не должен расти >10% между первым и последним
  запросом серии (проверка утечки при `sched_alloc_graph` на каждый flush).

## Риски и guard

- Раздельный scheduler удваивает memory pool и hash set — это может уронить
  RTF; порог +10% не снижается.
- Краш G12 может иметь другую причину (например, несовместимость буферов
  state и scheduler). Повтор `SIGSEGV` в `libggml-base.so` → FAIL/DROP без
  third attempt и без изменения плана.
- Копии Vulkan↔CPU на каждый неподдерживаемый узел могут съесть выигрыш —
  это предмет замера, не повод ослаблять порог.
- Vulkan-краш/нагрев → 0 crash/hang и thermal-порог; ретраев нет.
- ADB-авторизация → WiFi-транспорт; логи снять без UI.

## Steps

1. Этот план в git — **до** правок. Verify: файл запушен в `main`.
2. Research-workflow на базе `build-qwentts-arm-v12-codec-sched.yml` с правкой
   `stream_sched` и guard'ами; dispatch зелёный, артефакт с SHA-манифестом.
3. Device preflight + smoke для `cpu8` и `vulkan` + аудио-guard.
4. Screener A1→B→A2, медианы и дрейф по зафиксированным порогам.
5. При PASS — матрица 28; при FAIL — DROP без матрицы.
6. Вердикт, RAW JSON, `git diff --check`, commit + push.

## Источники

- `docs/research/QWEN3_TTS_G12_VULKAN_CODEC_SCHED_GATE.md` — FAIL и краш.
- `docs/plans/qwen3-tts-g12-vulkan-codec-sched-gate.md` — три правки и протокол.
- `ggml-backend.cpp:2364, 2403-2414, 2447-2484` — общий `galloc`/`hash_set`
  scheduler и семантика reset/alloc/compute.
- `backend.h:166-200, 218-235` — BackendPair и `backend_sched_new()`.
- `pipeline-codec.cpp` (пин `2edb35f`): `:106, 162, 181, 283, 385, 592-609,
  637-657, 881-911` — три графа на одном scheduler.
