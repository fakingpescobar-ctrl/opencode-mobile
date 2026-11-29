# G12: Vulkan CodecDecode через scheduler-fallback (план фиксируется до правок)

Статус: **только план**. Код, workflow и артефакты в этом гейте ещё не менялись.

## Goal

Проверить на живом пайплайне CPH2747, даёт ли ≥10% RTF med над G4 `codec8`
конфигурация, в которой CodecDecode идёт на Vulkan, а **неподдерживаемые Vulkan
conv-узлы маршрутизируются scheduler'ом на CPU**. G5-A показал, что прямой Vulkan
даёт фиктивное ускорение и мусорное аудио; G12 проверяет, можно ли получить
реальное ускорение, сохранив корректность.

## Почему это следующий гейт (разбор FAIL G5-A)

- G5-A: A1 `cpu8` RTF 2.1921, B `vulkan` RTF 1.7354, но `rms` 0.0242 → 0.9687,
  `mad/peak(A)=1.1857` ⇒ DROP по аудио-guard.
- Probe доказал, что Vulkan выбран реально (`[Load] Codec backend: Vulkan0 (Vulkan0)`) —
  не тихий CPU-fallback.
- Корень: `ggml-vulkan.cpp:16415-17` (`CONV_2D_DW`: src0 F32/F16, src1 F32) и
  `:16515-16` (`CONV_TRANSPOSE_1D`: src0 и src1 только F32). Квантованные/F16
  входы дают `ggml_vk_build_graph() == false` (`:13236-37`), но
  `ggml_backend_graph_compute()` всё равно возвращает SUCCESS (`:15250`) —
  узел просто не исполняется, downstream читает неинициализированный буфер.
- **Ключевое**: эти же проверки находятся внутри
  `ggml_backend_vk_device_supports_op()` (`:15895`, switch от `:15926`).
  Значит `ggml_backend_sched` видит неподдерживаемые узлы и способен
  маршрутизировать их на CPU. G5-A обошёл scheduler: streaming-путь
  `codec_stream_run()` (`pipeline-codec.cpp:669`) вызывает
  `ggml_backend_graph_compute(pc->backend, sg->gf)` напрямую. One-shot decode
  (`:174-193`) и encode (`:893-911`) уже идут через scheduler.
- `backend_init("Codec", "Vulkan0")` (`backend.h:166-200`) создаёт
  `bp.backend = Vulkan0` **и** `bp.cpu_backend = cpu_backend_new(n_threads)`;
  `backend_sched_new(bp, 4096)` (`pipeline-codec.cpp:118`) уже содержит оба.
  Новый BackendPair не нужен.

## Три правки кода (зафиксированы до CI; A/B остаётся одним runtime env)

1. `pipeline-codec.cpp:23-37` — тот же выбор `QWEN_CODEC_BACKEND=cpu8|vulkan`,
   что в G5-A: `cpu8` = G4-путь (`cpu_backend_new(..., codec_cpus, 6)`),
   `vulkan` = `backend_init("Codec","Vulkan0")`. Сохранить все 10 early-return
   `backend_release()` и освобождение в `pipeline_codec_free()`.
2. Завести в `PipelineCodec` флаг `codec_use_sched` (только для ветки `vulkan`;
   в `cpu8` оставить прямой compute, чтобы A1 был поведенчески равен G4).
3. В `codec_stream_run()` (`pipeline-codec.cpp:639-684`) для `vulkan`:
   `ggml_backend_sched_reset(pc->sched)` →
   `ggml_backend_sched_alloc_graph(pc->sched, sg->gf)` →
   `ggml_backend_sched_graph_compute(pc->sched, sg->gf)`; при ошибке — reset
   и `return false`. galloc-аллокацию весов оставить как есть (тензоры уже
   аллоцированы; scheduler вставит копии туда, где узел ушёл на CPU).
   Альтернатива, если `GGML_ASSERT(!sched->is_alloc)`: вынести scheduler для
   streaming в отдельный `BackendPair` — фиксируется как риск ниже, не как
   новая переменная A/B.

**Переменная A/B ровно одна** — `QWEN_CODEC_BACKEND` (`cpu8` против `vulkan`)
при байт-идентичном бинаре. `GGML_VK_DISABLE_COOPMAT=1` зафиксирован в обеих
ветках (G11 FAIL: −13.85%). Никаких смен потоков, affinity, квантования,
модели, эталонных текстов и env ggml сверх этого флага.

## Non-goals

- `release-apk.yml`, APK wiring, подпись, versionCode, теги `apk-*`, установка APK.
- Дефолтный TTS (Supertonic), `MOBILE_AGENT/*`, `README.md`.
- Повтор G1c/G1d, G2, G3, G4 (codec8 — база), G5a/G5b, G6, G7, G8, G9,
  G10/G11 coopmat, SME2/SME2P1 (на этом кремнии отсутствуют).
- Исправление самой ggml Vulkan (новые шейдеры) — отдельная research-ветка.
- Полная матрица 28 и A2 до прохождения скрининга.
- Пересмотр product-гейта `RTF ≤ 1.0`.

## База и эталон

- qwentts `2edb35f87b709a070b2d5379f77e5c52a1daa585`, ggml
  `ef4555b7aede4467a5de803b103615e0a5f30dd8`, codec GGUF SHA
  `cf3788b4d50aaa665fb6e57c170396aae03a3555fea52d2b5d0cda902d658039`.
- G4 best RTF med: short `1.7680`, short-2 `1.8367`, medium `1.9362`, long
  `2.1362`; cold-first `437 мс`; `28/28 HTTP 200`.
- G5-A A1 (`cpu8`, один short): RTF `2.1921`, peak `0.8045`, rms `0.0242`,
  3 573 120 сэмплов; B (`vulkan`): RTF `1.7354`, rms `0.9687` — аудио мусор.
- ADB: WiFi `192.168.1.230:5555`, без UI-автоматизации, без `kill-server`.

## Точка решения и пороги (фиксируются до правок)

1. **Preflight**: SHA бинаря/библиотек/кодека совпали; для `vulkan` лог содержит
   `[Load] Codec backend: Vulkan0`; 0 crash/hang; 0 ошибок `sched_alloc_graph`.
   Silent CPU-fallback на уровне бэкенда = FAIL.
2. **Smoke** (1 short, оба тоже текста): HTTP 200, `s16le-24000-mono`,
   `graph_compute`/`sched_graph_compute` SUCCESS, 0 crash/hang. Аудио-guard из
   G5-A обязателен: сэмплы ±1%, peak/rms ±30%,
   `mean(|A−B|)/peak(A) < 0.3`. Любой FAIL → DROP, даже при лучшем RTF.
3. **Screener**: A1(`cpu8`) → B(`vulkan`) → A2(`cpu8`), 6/6 (3 short + 3 medium)
   с thermal log. PASS только если RTF med уменьшился **≥10%** и в
   `screen-short`, и в `screen-medium`, и `|A2−A1|/A1 ≤ 10%`. FAIL → DROP,
   матрицу и A2 не запускать.
4. **Full matrix (только после PASS)**: 28 запросов, ≥10% RTF med в
   `warm-short`, `warm-short-2`, `warm-medium`, `warm-long`; 28/28 HTTP 200;
   0 crash/hang; peak/rms в ±30% от G4-эталона; cold-first PCM ≤796.4 мс.
5. PASS → вердикт в `docs/research/QWEN3_TTS_G12_VULKAN_CODEC_SCHED_GATE.md`,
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

- `ggml_backend_sched_alloc_graph` на каждый streaming-flush может добавить
  заметный overhead и/или уронить `GGML_ASSERT(!sched->is_alloc)` из-за
  параллельно живущих staging-графов → FAIL/DROP по измерению, без rerun.
- Копии Vulkan↔CPU на каждый неподдерживаемый узел могут съесть выигрыш —
  это и есть предмет замера, порог +10% не снижается.
- CPU-fallback для conv работает на 4 потоках (`backend.h:180,189`), а не на 8,
  как G4; это часть конфигурации ветки `vulkan`, не вторая переменная.
- Vulkan-краш/нагрев → 0 crash/hang и thermal-порог; ретраев нет.
- ADB-авторизация → WiFi-транспорт; логи снять без UI.

## Steps

1. Этот план в git — **до** правок. Verify: файл запушен в `main`.
2. Research-workflow на базе `build-qwentts-arm-v5a-vulkan.yml` с тремя правками
   выше и guard'ами; dispatch зелёный, артефакт с SHA-манифестом.
3. Device preflight + smoke для `cpu8` и `vulkan` + аудио-guard.
4. Screener A1→B→A2, медианы и дрейф по зафиксированным порогам.
5. При PASS — матрица 28; при FAIL — DROP без матрицы.
6. Вердикт, RAW JSON, `git diff --check`, commit + push.

## Источники

- `docs/research/QWEN3_TTS_G5_A_VULKAN_CODEC_GATE.md` — FAIL и аудио-guard.
- `docs/plans/qwen3-tts-g5-a-vulkan-codec-gate.md` — три правки и протокол.
- `ggml-vulkan.cpp:15895, 15926, 16415-17, 16515-16, 13236-37, 15250`.
- `pipeline-codec.cpp:23-37, 118, 174-193, 604-605, 639-684, 893-911, 1027`.
- `backend.h:166-200`; `gguf-weights.h:271-293` (conv-ядра уже F16).
