# Qwen3-TTS G13: Vulkan CodecDecode с отдельным streaming-scheduler (CPH2747)

Статус: **FAIL → DROP** на smoke. Скрининг A1→B→A2 и полная матрица 28
**не запускались**: план прямо запрещает продолжать после FAIL smoke.
План и точка решения зафиксированы до правок в
`docs/plans/qwen3-tts-g13-vulkan-stream-sched-gate.md` (commit `dc89bd2`).

## Что проверялось

Узкая проверка гипотезы о краше G12. В G12 streaming-граф кодера делил
`pc->sched` с one-shot decode и encode; `SIGSEGV` в `libggml-base.so`
указывал на scheduler. G13 добавляет `pc->stream_sched` с собственными
`galloc`/`hash_set`; streaming prelude/compute идут только через него,
one-shot decode и encode остаются на `pc->sched`. Ветка `cpu8` — прямой
compute, как в G4. Переменная A/B ровно одна: `QWEN_CODEC_BACKEND`,
`GGML_VK_DISABLE_COOPMAT=1` зафиксирован в обеих ветках.

## Конфигурация

- Устройство: CPH2747 (`3B15AX00M9E00000`), Adreno 840, Android 17.
- ADB: WiFi `192.168.1.230:5555`, без UI-автоматизации.
- qwentts `2edb35f87b709a070b2d5379f77e5c52a1daa585`, ggml
  `ef4555b7aede4467a5de803b103615e0a5f30dd8`, codec GGUF SHA
  `cf3788b4d50aaa665fb6e57c170396aae03a3555fea52d2b5d0cda902d658039`.
- Research workflow `.github/workflows/build-qwentts-arm-v13-stream-sched.yml`
  (commit `8d697f5`), CI run `46270065888` (**success**), артефакт
  `qwentts-arm-v13-stream-sched`. Guard в workflow отвергает SHA G4/G12.
- SHA `qwen-tts` на устройстве `438ff113…` — отличается и от G4 `595035cd…`,
  и от G12 `cc584679…`: G13-патч реально прошит.
- Порты: 4221=A1(`cpu8`), 4222=B(`vulkan`), 4223=A2 (не использовался).

## Preflight

- SHA всех бинарей и codec GGUF совпали в обеих ветках.
- B действительно выбрал Vulkan, тихого CPU-fallback на уровне бэкенда нет:

```
[GGML] ggml_vulkan: 0 = Adreno (TM) 840 ... matrix cores: none
[Load] Talker backend: Vulkan0 (CPU threads: 4)
[Load] Codec backend: Vulkan0 (CPU threads: 4)
[Load] Codec backend: Vulkan0 (Vulkan0)
```

- **0 crash/hang, 0 ошибок `sched_alloc_graph` в обеих ветках**. Гипотеза о
  причине SIGSEGV G12 (общий `galloc`/`hash_set`) подтверждена: отдельный
  scheduler убрал краш.

## Smoke (1 short-запрос на ветку)

| check | A1 (`cpu8`) | B (`vulkan`, stream_sched) |
|---|---|---|
| HTTP / формат | 200 / s16le-24000-mono | 200 / s16le-24000-mono |
| завершение стрима | полное, 6 946 560 B | полное, 6 942 720 B |
| crash/hang | 0 | 0 |
| `firstPcmMs` | 30 039 | 13 693 |
| RTF | 3.3275 | 2.0726 |
| peak / rms | 0.9818 / 0.0236 | 1.0000 / **0.9687** |
| кадров в логе | 1809 (EOS) | 1808 (EOS) |

RAW: `docs/research/G13_SMOKE_A1_CPU8.json`,
`docs/research/G13_SMOKE_B_VULKAN.json`.

### Аудио-guard

```
samples: A=3473280 B=3471360 diff=0.06%
peak:    A=0.9818 B=1.0000 diff=1.85%
rms:     A=0.0236 B=0.9687 diff=4001.01%
mad/peak(A)=0.9714
AUDIO_GUARD FAIL rms diff 4001.01% >30%; mad/peak 0.9714 >=0.3
```

## Вердикт

Smoke FAIL → **DROP**. Несмотря на устранение краша G12 и лучший RTF,
Vulkan-ветка снова выдаёт аудиомусор — тот же симптом, что и G5-A:
`rms 0.0242 → 0.9687`. Отдельный scheduler решает проблему владения
памятью, но **не решает проблему корректности conv-узлов/F16/квантованных
входов** в Vulkan-бэкенде. Порогguard нарушен по трём из четырёх метрик.
Скрининг A1→B→A2, замер ≥10% RTF med, дрейф и матрица 28 не запускались.
Никаких ретраев и ослабления порогов.

Ничего не менялось: `release-apk.yml`, APK wiring, подпись, versionCode,
теги `apk-*`, установка APK, дефолтный Supertonic, `MOBILE_AGENT/*`.

## Источники

- `docs/plans/qwen3-tts-g13-vulkan-stream-sched-gate.md` — пороги и точка решения.
- `docs/research/QWEN3_TTS_G12_VULKAN_CODEC_SCHED_GATE.md` — FAIL и краш.
- `docs/research/QWEN3_TTS_G5_A_VULKAN_CODEC_GATE.md` — тот же аудио-FAIL.
- Device-артефакты:
  `/data/user/0/org.opencode.mobile.debug/files/qwen3-tts-arm-research/g13-vulkan-stream-sched/out/`.
