# G14: TransConv F32→F16 в кодере Qwen3-TTS (план фиксируется до правок)

Статус: **только план**. Код, workflow и артефакты в этом гейте ещё не менялись.

## Goal

Проверить на CPH2747, даёт ли ≥10% улучшения RTF med над ACCEPT-ed G4
`codec8` перевод **только pre-permuted весов `ConvTranspose1d`** кодера из
`GGML_TYPE_F32` в `GGML_TYPE_F16`. База — G4 `codec8`, 8 потоков только для
`CodecDecode`, Talker/CodePredictor остаются на 4.

## Почему это следующий гейт

- G7 показал, что оптимизация `ggml_vec_dot_f16_f32` сама по себе не даёт
  эффекта: `CodecDecode` на кадр `+0.5%` / `+5.3%` (хуже).
- G12/G13 показали, что Vulkan-ветка даёт мусорное аудио даже после устранения
  краша (`rms 0.0236 → 0.9687`, `mad/peak(A)=0.9714`) — DROP.
- G5b (`Q3_K_S`) и G5a (`Q8_0`) закрыли квант кодера; G6 — ширину чанка;
  G8/G9 — overlap и affinity; G1d/G2 — ISA и KleidiAI.
- Остался непротестированный класс: **объём весов transconv**. В пиновом
  `qwen-tokenizer-12hz-Q4_K_M.gguf` веса `conv_t` и `upsample.*.conv.weight`
  уже F16, но `qwen_load_ctw_f32()` расширяет их до F32 и переставляет в
  `[IC, K*OC]`. Суммарно это ≈26 718 208 элементов ≈102 МиБ F32 против
  ≈51 МиБ F16 (главный вклад — `dec.1.conv_t.weight`, 18 874 368 элементов).
  Гипотеза: `ggml_mul_mat` с F16 `src0` и F32 `src1` уменьшит traffic и даст
  ≥10% на `CodecDecode` без изменения модели и структуры графа.

## Правка (зафиксирована до CI; одна переменная)

В `src/causal-trans-conv.h`:

1. `qwen_load_ctw_f32()` создаёт `ggml_new_tensor_2d(..., GGML_TYPE_F16, IC, K*OC)`
   вместо F32; staging-буфер остаётся во владении `wctx->staging` (переиспользуем
   уже существующий `unique_ptr<float[]>` как память нужного размера, храня F16
   в его первой половине), `nbytes` в `pending` = `n * sizeof(ggml_fp16_t)`.
2. Источник F16 копируется побайтно, F32/BF16 конвертируется через
   `ggml_fp32_to_fp16()`. Перестановка индексов не меняется.
3. Имена/сигнатуры вызовов в `convnext-block.h` и `dac-decoder-v2.h` не меняются
   (функция переименовывается только при необходимости читаемости; это
   механическая часть той же правки).
4. Никаких изменений в ggml, потоков, affinity, квантования GGUF, env,
   эталонных текстов, модели и измерителя. G4 codec8 остаётся в базовом бинаре.

**Переменная A/B ровно одна:** dtype весов `w_perm` — F32 (A) против F16 (B).
Два бинаря собираются из одного пинованного исходника; в B применяется один
патч `causal-trans-conv.h`. Вовлечённые файлы исходника в B — ровно
`src/causal-trans-conv.h` (+ опционально механический rename в двух вызовах).

## Non-goals

- `release-apk.yml`, APK wiring, подпись, versionCode, теги `apk-*`, установка APK.
- Дефолтный TTS (Supertonic), `MOBILE_AGENT/*`, `README.md`.
- Повтор G1c/G1d, G2, G3, G4 (codec8 — база), G5a/G5b, G6, G7, G8, G9,
  G10/G11 coopmat, SME2/SME2P1 (на этом кремнии отсутствуют).
- Повтор Vulkan-направления G5-A/G12/G13 и правка ggml type checks/шейдеров.
- `GGML_CPU_ARM_ARCH`, KleidiAI, смена кванта кодера, `CODEC_STREAM_CLASSES`.
- Полная матрица 28 и A2 до прохождения скрининга.
- Пересмотр product-гейта `RTF ≤ 1.0`.

## База и эталон

- qwentts `2edb35f87b709a070b2d5379f77e5c52a1daa585`, ggml
  `ef4555b7aede4467a5de803b103615e0a5f30dd8`, codec GGUF SHA
  `cf3788b4d50aaa665fb6e57c170396aae03a3555fea52d2b5d0cda902d658039`.
- G4 best RTF med: short `1.7680`, short-2 `1.8367`, medium `1.9362`, long
  `2.1362`; cold-first `437 мс`; `28/28 HTTP 200`.
- G7 screen: base `CodecDecode` 68.30 / 63.53 мс/кадр; f16dot 68.62 / 66.90.
- Устройство CPH2747 `3B15AX00M9E00000`, WiFi ADB `192.168.1.230:5555`;
  без UI-автоматизации, без `kill-server`/`start-server`.

## Точка решения и пороги (фиксируются до правок)

1. **Preflight**: SHA бинарей/библиотек/кодека совпали; `qwen-tts` A ==
   `595035cd49902412b1085f5a6cdeec5aa5cdf7ef7ae49f498fb3fa3d3921e202` (G4);
   `libqwen.so` A == `cf76c0ae49fe31a4989ccb3c4b3defd661c34429f053d7ecc8b01b3a49a9fe54`,
   `libqwen.so` B ≠ G4 (патч `causal-trans-conv.h` линкуется именно в эту
   библиотеку; `qwen-tts` может остаться байт-идентичным); `libggml-cpu.so.1.0.0`
   у обоих == `b0bc63b9...` (G4), то есть ggml не тронут; 0 crash/hang; лог
   содержит `[Load] Codec backend` с 8 потоками.
2. **Smoke** (1 short, одинаковый текст в A и B): HTTP 200, полный PCM
   `s16le-24000-mono`, 0 crash/hang. Обязателен аудио-guard: сэмплы ±1%,
   peak/rms ±30%, `mean(|A−B|)/peak(A) < 0.3`. Любой FAIL → **DROP** без
   скрининга и матрицы, даже при лучшем RTF (урок G5-A/G13).
3. **Screener**: A1(base) → B(f16) → A2(base), 6/6 (3 short + 3 medium) с
   thermal log. PASS только если одновременно:
   - `CodecDecode` мс/кадр уменьшился **≥10%** и в `screen-short`, и в
     `screen-medium`;
   - RTF med уменьшился **≥10%** в обеих категориях;
   - Talker/CodePredictor мс/кадр не ухудшились более чем на 10%;
   - audio-guard PASS на всех парах одного текста;
   - thermal drift ≤10%, RSS growth ≤10%, 0 crash/hang.
   FAIL → **DROP**, матрицу не открывать.
4. **Full matrix (только после PASS скрининга)**: 28 запросов A1→B→A2,
   `warm-short`, `warm-short-2`, `warm-medium`, `warm-long`; ≥10% RTF med
   против **обоих** эталонов A1 и A2; 28/28 HTTP 200; audio-guard;
   cold-first PCM ≤796.4 мс; 0 crash/hang.
5. PASS → вердикт в `docs/research/QWEN3_TTS_G14_TRANSCONV_F16_GATE.md`, RAW
   JSON, `git diff --check`, commit + push. FAIL/DROP → APK/CI-release не трогать.

## Протокол измерений

- Два бинаря, три резидентных прогона (`A1`, `B`, `A2`), три порта
  `4231/4232/4233`; один codec GGUF; одинаковые потоки/affinity.
- Очистка stale-процессов и out-файлов перед каждым прогоном; partial-файлы
  прерванного прогона не смешивать с новым.
- `CodecDecode` мс/кадр берётся из `[Perf] CodecDecode … ms` и
  `[Perf] Total … ms (N frames)` в `stderrTail`, как в G7.
- Thermal log обязателен (`tempC`, `cpu0`, `cpu6`); PCM тянуть только
  `adb exec-out` (text-mode `adb shell cat` портит бинарные данные).
- SHA-пины — device-side `install-files.sh` и LF; `Set-Content` не использовать.

## Риски и guard

- F16 `mul_mat` использует другой kernel, чем F32; возможны численные отличия
  в младших битах. guard на аудио проверяет, что они не стали мусором.
- `src0=F16` требует корректной alignment/contiguity `w_perm`; tensors из
  `wctx_alloc` contiguous. При_drop'е без third attempt.
- Выигрыш может быть меньше 10%, если bottleneck — patch-buffer im2col, а не
  веса; порог не снижается.
- Сборка в B обязана отличаться от G4 по SHA `libqwen.so`; `qwen-tts` может
  совпадать, потому что патч линкуется в библиотеку.

## Steps

1. Этот план в git — **до** правок. Verify: файл запушен в `main`.
2. Research-workflow на базе `build-qwentts-arm-f16dot.yml` с одним патчем
   `causal-trans-conv.h`, SHA-guard'ами и dispatch; дождаться зелёного CI.
3. Device preflight + smoke (A/B) с аудио-guard.
4. Screener A1→B→A2 с расчётом RTF и стадий на кадр.
5. При PASS — матрица 28; при FAIL — DROP без матрицы.
6. Вердикт, RAW JSON, `git diff --check`, commit + push и запись в память.

## Источники

- `docs/research/QWEN3_TTS_G4_CODEC_ONLY_THREADS_GATE.md` — принятая база.
- `docs/research/QWEN3_TTS_G7_F16_DOT_NEON_GATE.md` — почему сам dot не рычаг.
- `docs/research/QWEN3_TTS_G13_VULKAN_STREAM_SCHED_GATE.md` — почему Vulkan DROP.
- `src/causal-trans-conv.h` (пин `2edb35f`): `:34-80` — принудительный F32,
  `:93-136`, `:287-337` — `ggml_mul_mat(w_perm, xt)`.
- Пиновый GGUF: `dec.1.conv_t.weight` F16 `(16, 768, 1536)`,
  `upsample.0/1.conv.weight` F16 `(2, 1024, 1024)`.
