# Qwen3-TTS G12: Vulkan CodecDecode через scheduler-fallback (CPH2747)

Статус: **FAIL → DROP** на smoke. Скрининг A1→B→A2 и полная матрица 28
**не запускались**: план прямо запрещает продолжать после FAIL smoke.
План и точка решения зафиксированы до правок в
`docs/plans/qwen3-tts-g12-vulkan-codec-sched-gate.md` (commit `c591ee9`).

## Что проверялось

Попытка исправить корень FAIL G5-A. В G5-A прямой
`ggml_backend_graph_compute(pc->backend, sg->gf)` тихо пропускал conv-узлы,
которые `ggml_vk_device_supports_op()` не поддерживает (F16/квантованные
входы). G12 направляет streaming-граф кодера через
`ggml_backend_sched_reset()` → `ggml_backend_sched_alloc_graph()` →
`ggml_backend_sched_graph_compute()`, чтобы неподдерживаемые узлы ушли на
CPU-бэкенд из той же `BackendPair`. В Vulkan-ветке `sg->galloc` пропускается:
предварительная аллокация на Vulkan-буфере привязала бы все узлы к GPU и
убила бы фолбэк. Ветка `cpu8` оставлена на прямом compute (поведение G4).

Единственная переменная A/B — `QWEN_CODEC_BACKEND` (`cpu8` против `vulkan`)
при байт-идентичном бинаре. `GGML_VK_DISABLE_COOPMAT=1` зафиксирован в обеих
ветках (G11 FAIL: −13.85%).

## Конфигурация

- Устройство: CPH2747 (`3B15AX00M9E00000`), Adreno 840, Android 17.
- ADB: WiFi `192.168.1.230:5555`, без UI-автоматизации.
- qwentts `2edb35f87b709a070b2d5379f77e5c52a1daa585`, ggml
  `ef4555b7aede4467a5de803b103615e0a5f30dd8`, codec GGUF SHA
  `cf3788b4d50aaa665fb6e57c170396aae03a3555fea52d2b5d0cda902d658039`.
- Research workflow `.github/workflows/build-qwentts-arm-v12-codec-sched.yml`
  (commit `593ced9`), CI run `46267190229` (**success**), артефакт
  `qwentts-arm-v12-codec-sched`.
- SHA бинарей из манифеста, проверены на устройстве перед прогоном:
  `qwen-tts cc584679…`, `tts-server 6e7c871f…`,
  `libggml-vulkan.so aac47810…`, `libggml-cpu.so 6a09c58f…`,
  `libqwen.so b3ea5b37…`, `libomp.so a207169a…`.
- Порты: 4221=A1(`cpu8`), 4222=B(`vulkan`), 4223=A2 (не использовался).

## Preflight

- SHA всех шести бинарей и codec GGUF совпали в обеих ветках.
- В логе B действительно выбран Vulkan, тихого CPU-fallback на уровне
  бэкенда нет:

```
[GGML] ggml_vulkan: 0 = Adreno (TM) 840 ... matrix cores: none
[Load] Talker backend: Vulkan0 (CPU threads: 4)
[Load] Codec backend: Vulkan0 (CPU threads: 4)
[Load] Codec backend: Vulkan0 (Vulkan0)
```

## Smoke (1 short-запрос на ветку)

| check | A1 (`cpu8`) | B (`vulkan`, scheduler) |
|---|---|---|
| HTTP / формат | 200 / s16le-24000-mono | 200 / s16le-24000-mono |
| завершение стрима | полное, 7 169 280 B | **оборвано**: socket closed |
| crash/hang | 0 | **1 SIGSEGV** |
| `firstPcmMs` | 5 754 | — (PCM не добран) |
| RTF | 2.1449 | — (неизмерим) |
| peak / rms | 1.0000 / 0.0246 | — (PCM не добран) |
| кадров в логе | 1867 (EOS) | 1550 (EOS), затем краш |

RAW: `docs/research/G12_SMOKE_A1_CPU8.json`,
`docs/research/G12_SMOKE_B_VULKAN.json` (partial: `err` от fetch).

### Краш

Из `logcat -d` на устройстве (18:38:14.873, `tts-server` pid 25042, tid 25067):

```
F libc: Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0
esr: 0000000082000005 (Instruction Abort Exception 0x20)
#01 pc 0000000000022d28 libggml-base.so (offset 0x5b000)
tombstone_19
```

Стек указывает на `libggml-base.so` — то есть на сам scheduler
(`ggml_backend_sched_*`), а не на Vulkan-драйвер. Гипотеза (не доказана):
scheduler переаллоцирует intermediate-тензоры streaming-графа через свой
`galloc`, тогда как state/веса кодера аллоцированы отдельно через
`ggml_backend_alloc_ctx_tensors(..., pc->backend)`; при повторном
`sched_alloc_graph` на каждом flush часть указателей остаётся невалидной.
Расследование этой гипотезы — отдельная research-ветка, здесь не делается.

Аудио-guard из G5-A вычислить невозможно: B не вернул полный PCM (сокет
закрылся вместе с процессом). Сам по себе crash — самостоятельный FAIL по
preflight и smoke-порогам плана.

## Вердикт

Smoke FAIL → **DROP**. Скрининг A1→B→A2, замер ≥10% RTF med, дрейф и матрица
28 не запускались. Никаких ретраев и ослабления порогов. Прямой Vulkan codec
(G5-A) и Vulkan codec через scheduler (G12) оба провалены: дальнейшие попытки
в этом направлении требуют отдельного плана с исправлением владения
памятью streaming-графа в ggml, а не подгонки этого гейта.

Ничего не менялось: `release-apk.yml`, APK wiring, подпись, versionCode,
теги `apk-*`, установка APK, дефолтный Supertonic, `MOBILE_AGENT/*`.

## Источники

- `docs/plans/qwen3-tts-g12-vulkan-codec-sched-gate.md` — пороги и точка решения.
- `docs/research/QWEN3_TTS_G5_A_VULKAN_CODEC_GATE.md` — предшествующий FAIL.
- `ggml-backend.cpp:2403-2414, 2447-2461, 2472-2484` — семантика
  `sched_reset` / `sched_alloc_graph` / `sched_graph_compute`.
- `pipeline-codec.cpp` (пин `2edb35f`): `:283, :385` — state через
  `ggml_backend_alloc_ctx_tensors`; `:592-609` — streaming galloc;
  `:637-657` — прямой compute, заменённый в G12 на scheduler.
- Device-артефакты:
  `/data/user/0/org.opencode.mobile.debug/files/qwen3-tts-arm-research/g12-vulkan-sched/out/`.
