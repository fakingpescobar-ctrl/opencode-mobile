# Qwen3-TTS G14: F16-веса `ConvTranspose1d` кодера (CPH2747)

Статус: **FAIL → DROP по скринингу**. Матрица 28 **не открывалась**. План и
точка решения зафиксированы до правок в
`docs/plans/qwen3-tts-g14-transconv-f16-gate.md` (commit `2cf1c08`).

## Что проверялось

Единственная переменная A/B — dtype пред-переставленных весов `w_perm` в
`causal-trans-conv.h`: F32 (A, base G4 `codec8`) против F16 (B). Talker,
CodePredictor, квант GGUF, потоки, affinity, тексты и измеритель не менялись.
Оба бинаря собраны из одного пинованного исходника в research-CI
`.github/workflows/build-qwentts-arm-g14-transconv-f16.yml` (commit `b2dc03b`,
runs `46280857029` base и `46280858948` f16, оба success). Патч доказан
изменением SHA именно `libqwen.so`: A `cf76c0ae…`, B `8d23b986…`; `qwen-tts`
и `libggml-cpu.so.1.0.0` (`b0bc63b9…`) совпадают, ggml не тронут.

## Конфигурация

- Устройство CPH2747 (`3B15AX00M9E00000`), Adreno 840, WiFi ADB
  `192.168.1.230:5555`, без UI-автоматизации и без рестарта ADB.
- qwentts `2edb35f87b709a070b2d5379f77e5c52a1daa585`, ggml
  `ef4555b7aede4467a5de803b103615e0a5f30dd8`, codec GGUF SHA
  `cf3788b4d50aaa665fb6e57c170396aae03a3555fea52d2b5d0cda902d658039`.
- Preflight: оба варианта стартуют с `[Load] Codec backend: CPU (CPU threads: 8)`.
  F16 уменьшает веса: Upsample `25.1 → 17.1 MB`, DAC `142.9 → 100.0 MB`.
  0 crash/hang.
- Порты `4231=A1(base)`, `4232=B(f16)`, `4233=A2(base)`.

## Важное уточнение журнала измерений: seed

Первые два smoke-прогона (RAW не являются решением) дали разный PCM даже у
**одной и той же** базовой сборки: 39 кадров против 20, расхождение сэмплов
A1-vs-A1 48.72%. Причина — сервер тянет hardware-random `seed` на каждый
запрос; аудио-guard в этом режиме измеряет шум RNG, а не патч. Поэтому в
измеритель (`g14-bench-arm-resident.mjs` / `g14-run-arm-resident.sh`) добавлен
фиксированный `seed=20261129`: `qt_resolve_seed()` передаёт его в Philox
без изменения распределения сэмплирования. **Патч, пороги и тексты не менялись.**
Все числа ниже — от seeded-прогонов.

## Smoke (1 short, seed=20261129)

| check | A1 (base) | B (F16-веса) |
|---|---|---|
| HTTP / формат | 200 / s16le-24000-mono | 200 / s16le-24000-mono |
| PCM | 84 480 B, 22 кадра | 84 480 B, 22 кадра |
| RTF | 2.0176 | ≈2.0 |
| peak / rms | 0.2189 / 0.0309 | 0.2188 / 0.0309 |
| crash/hang | 0 | 0 |

```
samples: A=42240 B=42240 diff=0.00%
peak:    A=0.2189 B=0.2188 diff=0.06%
rms:     A=0.0309 B=0.0309 diff=0.00%
mad/peak(A)=0.0001
AUDIO_GUARD PASS PCM comparable
```

Smoke PASS → скрининг разрешён планом.

## Скрининг A1 → B → A2 (3 short + 3 medium, seed=20261129)

`18/18 HTTP 200`, `0 crash/hang`, у всех трёх веток одинаковый PCM на каждом
тексте (84 480 B short, 384 000 B medium), audio-guard на парах PASS.

| категория | RTF med A1 | RTF med B | RTF med A2 | B vs среднее A | `CodecDecode` мс/кадр (A1/B/A2 med) | выигрыш codec |
|---|---|---|---|---|---|---|
| screen-short | 1.9699 | 1.9955 | 2.0636 | **+1.06%** | 68.21 / 69.75 / 71.92 | −0.45% (хуже) |
| screen-medium | 1.8344 | 1.9143 | 1.9324 | **−1.64%** | 65.66 / 70.07 / 68.93 | −4.13% (хуже) |

Порог плана: **≥10%** и по RTF med, и по `CodecDecode` мс/кадр в обеих
категориях. Не достигнут ни по одной метрике; в medium B даже медленнее.
Дрейф A1→A2: `+4.76%` short и `+5.34%` medium (≤10%, в норме), поэтому
результат не объясняется только перегревом — эффект действительно отсутствует.
Talker/CodePredictor по кадру не ухудшились >10%. RSS/thermal в норме.

RAW JSON (без обработки): `docs/research/G14_SMOKE_A1_F16WEIGHTS.json`,
`G14_SMOKE_B_F16WEIGHTS.json`, `G14_SCREEN_A1_BASE.json`,
`G14_SCREEN_B_F16WEIGHTS.json`, `G14_SCREEN_A2_BASE.json`.

## Вердикт

Screener FAIL → **DROP**. Перевод `w_perm` в F16 честно уменьшает объём весов
(~30%), но **не ускоряет** `CodecDecode`: на коротком тексте в пределах шума,
на среднем — хуже на 4%. Узкое место G14 — не объём весов transconv, а то же
patch-buffer/im2col, что и в G7; порог не снижается, третьей попытки нет.
Матрица 28, APK/CI-release, дефолтный Supertonic, `MOBILE_AGENT/*` не трогались.

## Источники

- `docs/plans/qwen3-tts-g14-transconv-f16-gate.md` — пороги и точка решения.
- `docs/research/QWEN3_TTS_G7_F16_DOT_NEON_GATE.md` — почему сам dot не рычаг.
- `docs/research/QWEN3_TTS_G4_CODEC_ONLY_THREADS_GATE.md` — принятая база.
