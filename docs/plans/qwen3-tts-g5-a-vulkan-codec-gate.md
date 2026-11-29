# G5-A: Vulkan CodecDecode gate (сложный гейт, план фиксируется до правок)

Статус: **только план**. Код, workflow и артефакты в этом гейте ещё не менялись.
План зафиксирован после FAIL G11 (`docs/research/QWEN3_TTS_G11_VULKAN_COOPMAT_GATE.md`)
и до каких-либо правок, как того требует решение пользователя.

## Goal

Проверить на живом TTS-пайплайне CPH2747, даёт ли перенос **только CodecDecode**
на отдельный Vulkan-бэкенд Adreno 840 ≥10% RTF med над зафиксированным G4
`codec8` (8-поточный CPU-бэкенд кодера). G11 показал, что простое включение
generic coopmat в Vulkan не даёт выигрыша (-13.85% в `screen-short`); G5-A
проверяет другую гипотезу — сам Vulkan-бэкенд для кодера.

## Почему гейт сложный (фиксируется до правок)

В отличие от G11, здесь **реализация** требует нескольких правок, и это честно
зафиксировано заранее:

1. Research-сборка с `GGML_VULKAN=ON` (уже отлажена в
   `.github/workflows/build-qwentts-arm-vulkan.yml`, bionic NDK clang + `libomp.so`).
2. В `src/pipeline-codec.cpp:23-37` вместо безусловного G4 `cpu8` выбрать бэкенд
   через runtime env `QWEN_CODEC_BACKEND`:
   - `cpu8` — сегодняшний путь: `cpu_backend_new(backend_cpu_n_threads() * 2, {0..5}, 6)`;
   - `vulkan` — отдельный `backend_init("Codec", "Vulkan0")` из `src/backend.h:166-200`.
3. В `pipeline_codec_load()` освободить новую пару на **всех** 7 early-return
   путях (`pipeline-codec.cpp:55-57, 60-63, 65-69, 71-76, 78-84, 92-100, 108-116`);
   в `pipeline_codec_free()` (:1027) уже есть `backend_release(pc->bp.backend, pc->bp.cpu_backend)`.
4. Подтвердить совместимость типов: по `qwen3-tts-g5-vulkan-codec-feasibility.md`,
   `CONV_TRANSPOSE_1D` в Vulkan поддерживается только для `F32`, а модель
   `qwen-tokenizer-12hz-Q4_K_M.gguf` квантована; streaming-путь
   (`pipeline-codec.cpp:639-673`) идёт через `ggml_backend_graph_compute(pc->backend, ...)`
   напрямую, без scheduler-fallback. Это отдельный guard, а не ожидаемый результат.

**Переменная A/B ровно одна** — `QWEN_CODEC_BACKEND` (`cpu8` против `vulkan`)
при байт-идентичном бинаре и всех `libggml*.so`. Оба путь собраны в одном бинаре;
никаких env-переключателей ggml, числа потоков, affinity или смены модели.

## Non-goals

- `release-apk.yml`, APK wiring, подпись, versionCode, теги `apk-*`, установка APK.
- Дефолтный TTS (Supertonic), `MOBILE_AGENT/*`, `README.md`.
- G1c/G1d, G2 KleidiAI, G3 глобальные потоки, G5a/G5b квантование, G6 chunk,
  G7 f16 dot, G8 overlap, G9 affinity, SME2/SME2P1 (на этом кремнии отсутствуют).
- Полная матрица 28 и A2 до прохождения скрининга.
- Пересмотр product-гейта `RTF ≤ 1.0` и замена эталонных текстов.

## База и эталон

- qwentts `2edb35f87b709a070b2d5379f77e5c52a1daa585`, ggml
  `ef4555b7aede4467a5de803b103615e0a5f30dd8`, codec GGUF SHA
  `cf3788b4d50aaa665fb6e57c170396aae03a3555fea52d2b5d0cda902d658039`.
- G4 best RTF med: short `1.7680`, short-2 `1.8367`, medium `1.9362`, long `2.1362`;
  cold-first `437 мс`; `28/28 HTTP 200`.
- G10: coopmat-шейдер на Adreno 840 даёт 97.62–97.75% над scalar (микробенч).
- G11: FAIL на живом пайплайне, `-13.85%` в `screen-short`, A2 не запускался.
- ADB: USB-сессия требует разовой авторизации после рестарта `adbd`; бенчи идут
  через `adb tcpip 5555` / `192.168.1.230:5555`, без UI-автоматизации.

## Точка решения и пороги (фиксируются до правок)

1. **Preflight (до бенча)**: SHA бинаря/библиотек/кодека совпали; при
   `QWEN_CODEC_BACKEND=vulkan` лог содержит `[Load] Codec backend: Vulkan`;
   `Vulkan0` создан, 0 Vulkan validation error, 0 crash/hang. Любой silent
   fallback на CPU в ветке `vulkan` = **FAIL** (не «почти Vulkan»).
2. **Smoke**: 1 short-запрос, HTTP 200, `s16le-24000-mono`, peak >0.01,
   rms >0.001, 0 crash/hang, `graph_compute status=SUCCESS`. Дополнительная
   guard от silent-skip: по `ggml-vulkan.cpp` неподдерживаемые квантованные
   `CONV_TRANSPOSE_1D`/`CONV_2D_DW` не дают ошибки — `ggml_vk_build_graph`
   возвращает false, но `graph_compute` всё равно возвращает SUCCESS. Поэтому
   тот же short-текст прогоняется в `cpu8` и `vulkan`: число сэмплов PCM должно
   совпадать в ±1%, peak/rms — быть в ±30%, а `mean(|A−B|) / peak(A) < 0.3`.
   Иначе FAIL/DROP, даже если статус успешен.
3. **Screener**: A1 (`cpu8`) → B (`vulkan`) → A2 (`cpu8`), по 6/6
   (3 short + 3 medium) с thermal log (`tempC`, `cpu0`, `cpu6`). PASS только если
   RTF med уменьшился **≥10%** и в `screen-short`, и в `screen-medium`,
   и `|A2−A1|/A1 ≤ 10%`. FAIL → DROP, полную матрицу и A2 не запускать
   (если FAIL уже на A1/B, A2 не имеет смысла).
4. **Full matrix (только после PASS скрининга)**: 28 запросов, ≥10% RTF med в
   `warm-short`, `warm-short-2`, `warm-medium`, `warm-long`; 28/28 HTTP 200;
   0 crash/hang; peak/rms в ±30% от G4-эталона и выше порогов; cold-first PCM
   ≤796.4 мс.
5. PASS → вердикт в `docs/research/QWEN3_TTS_G5_A_VULKAN_CODEC_GATE.md`,
   `git diff --check`, commit + push. FAIL → записать FAIL и DROP; APK/CI не трогать.

## Протокол измерений

- Один и тот же бинарь, один резидентный `tts-server`, один и тот же codec GGUF,
  одинаковый `--device`/потоки/affinity во всех ветках; меняется только env.
- Очистка stale `tts-server` и старых out-файлов перед каждым прогоном; порты
  4221/4222/4223; partial-файлы прерванного прогона не смешивать с новым.
- Thermal log обязателен; дрейф >10% делает скрининг нечистым → FAIL.
- Наблюдаемый в G11 разброс тактов (`cpu0 1555` против `1324`, `cpu6 1267`
  против `1382` МГц) показывает, что порядок прогонов важен: A2 обязателен.
- Проверка утечек: RSS резидентного сервера не должен расти >10% между
  первым и последним запросом серии.

## Риски и guard

- Неподдерживаемые квантованные ops в streaming-графе → **не** hard fail, а
  тихий пропуск узла (`ggml_vk_build_graph` false + SUCCESS на выходе); ловится
  только аудио-сравнением A/B из smoke, иначе → DROP.
- `backend_init("Codec","Vulkan0")` вернул NULL → FAIL, без тихого CPU-fallback.
- Утечка BackendPair при early return → guard на 7 путей + RSS-проверка.
- Vulkan-краш/нагрев → 0 crash/hang и thermal-порог; ретраев нет.
- ADB-авторизация → WiFi-транспорт; снятие логов с устройства без UI.

## Steps

1. Этот план в git — **до** правок. Verify: файл запушен в `main`.
2. Research workflow на базе `build-qwentts-arm-vulkan.yml` с явным списком
   4 правок выше и guard'ами; dispatch зелёный, артефакт с SHA-манифестом.
   `release-apk.yml` не трогается.
3. Device preflight + smoke для `cpu8` и `vulkan`. Verify: лог бэкенда, 0 ошибок.
4. Screener A1→B→A2, расчёт медиан/дрейфа по зафиксированным порогам.
5. При PASS — полная матрица 28; при FAIL — DROP без матрицы.
6. Вердикт, RAW JSON, commit + push.

## Источники

- `docs/plans/qwen3-tts-g5-vulkan-codec-feasibility.md` — статический go/no-go.
- `docs/research/QWEN3_TTS_G10_ADRENO_COOPMAT.md` — микро-доказательство coopmat.
- `docs/research/QWEN3_TTS_G11_VULKAN_COOPMAT_GATE.md` — FAIL на живом пайплайне.
- `src/pipeline-codec.cpp`, `src/pipeline-tts.cpp`, `src/backend.h` в
  `C:\Users\BIGBRO\projects\forks\qwen3-tts-cph2747` — цитируемые строки.
- `ggml-vulkan.cpp`: Q4_K MUL_MAT поддерживается (:16006), get_rows (:3333/3363),
  но `CONV_TRANSPOSE_1D` требует F32 (:16515-16) и `CONV_2D_DW` F32/F16 (:16415-17);
  при неподдерживаемом узле `ggml_vk_build_graph` возвращает false (:13236-37),
  а `graph_compute` всё равно SUCCESS (:15250) — отсюда аудио-guard в smoke.
