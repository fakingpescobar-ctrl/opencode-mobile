# Qwen3-TTS G5-A: Vulkan CodecDecode gate (CPH2747)

Статус: **FAIL → DROP**. Полная матрица 28 и A2 **не запускались** по порогу
из плана (FAIL smoke ⇒ DROP). План и точка решения зафиксированы до правок в
`docs/plans/qwen3-tts-g5-a-vulkan-codec-gate.md`.

## Что проверялось

Перенос **только CodecDecode** на отдельный Vulkan-бэкенд Adreno 840.
Talker/CodePredictor остаются на Vulkan во всех ветках. Единственная
переменная — `QWEN_CODEC_BACKEND` (`cpu8` против `vulkan`) при байт-идентичном
бинаре. `GGML_VK_DISABLE_COOPMAT=1` зафиксирован во всех ветках, чтобы не
смешивать с проваленным G11 (−13.85% на живом пайплайне).

## Конфигурация

- Устройство: CPH2747 (`3B15AX00M9E00000`), Adreno 840, Android 17.
- ADB: WiFi `192.168.1.230:5555` (USB требует разовую авторизацию после `tcpip`).
- qwentts `2edb35f87b709a070b2d5379f77e5c52a1daa585`, ggml
  `ef4555b7aede4467a5de803b103615e0a5f30dd8`, codec GGUF SHA
  `cf3788b4d50aaa665fb6e57c170396aae03a3555fea52d2b5d0cda902d658039`.
- Research workflow `.github/workflows/build-qwentts-arm-v5a-vulkan.yml`,
  CI run `46264533679` (success), артефакт `qwentts-arm-v5a-vulkan`.
- SHA бинарей из манифеста: `qwen-tts 87150749…`, `tts-server a6295565…`,
  `libggml-vulkan.so aac47810…`, `libggml-cpu.so 6a09c58f…`, `libqwen.so 0efd8de4…`,
  `libomp.so a207169a…`. Все проверены на устройстве перед прогоном.
- Порты: 4221=A1(`cpu8`), 4222=B(`vulkan`), 4223=A2 (не использовался).

## Preflight: бэкенд действительно выбран

Прямой probe с `QWEN_CODEC_BACKEND=vulkan` (порт 4231, строки из лога
устройства):

```
[GGML] ggml_vulkan: 0 = Adreno (TM) 840 ... matrix cores: none
[Load] Talker backend: Vulkan0 (CPU threads: 4)
[Load] Codec backend: Vulkan0 (Vulkan0)
```

То есть **тихого CPU-fallback не было**: Vulkan-бэкенд кодера реально создан.
FAIL ниже — не «почти Vulkan», а честный результат Vulkan-пути.

## Smoke (1 short-запрос на ветку)

| check | A1 (`cpu8`) | B (`vulkan`) |
|---|---|---|
| HTTP / формат | 200 / s16le-24000-mono | 200 / s16le-24000-mono |
| PCM, сэмплов | 3 573 120 | 3 488 640 |
| crash/hang | 0 | 0 |
| `firstPcmMs` | 4 591 | 12 423 |
| RTF | 2.1921 | 1.7354 |
| peak | 0.8045 | 1.0000 |
| rms | 0.0242 | **0.9687** |

RAW: `docs/research/G5_A_SMOKE_A1_CPU8.json`,
`docs/research/G5_A_SMOKE_B_VULKAN.json`.

### Аудио-guard (защита от тихого пропуска квантованных conv-узлов)

Порог из плана: число сэмплов в ±1%, peak/rms в ±30%,
`mean(|A−B|) / peak(A) < 0.3`. Замер:

```
samples: A=3573120 B=3488640 diff=2.36%
peak:    A=0.8045  B=1.0000  diff=24.30%
rms:     A=0.0242  B=0.9687  diff=3902.42%
mad/peak(A)=1.1857
AUDIO_GUARD FAIL: sample count diff >1%; rms diff >30%; mad/peak >=0.3
```

B-аудио почти full-scale (rms 0.9687 против 0.0242) — типичная картина
пропущенного GPU-узла: `ggml_vk_build_graph` возвращает false для
`CONV_TRANSPOSE_1D`/`CONV_2D_DW` с квантованными входами, но
`ggml_backend_graph_compute` всё равно отдаёт SUCCESS. Кажущееся ускорение
RTF 1.735 против 2.192 — **не выигрыш, а отсутствие части работы**.

## Вердикт

Smoke FAIL → **DROP**. Скрининг A1→B→A2 и полная матрица 28 не запускались:
порог из плана прямо запрещает продолжать при FAIL smoke. Новый гейт потребовал
бы исправления неподдерживаемых conv-узлов в ggml Vulkan — это отдельная
ветка research и здесь не делается.

Ничего не менялось: `release-apk.yml`, APK wiring, подпись, versionCode,
теги `apk-*`, установка APK, дефолтный Supertonic, `MOBILE_AGENT/*`.

## Источники

- `docs/plans/qwen3-tts-g5-a-vulkan-codec-gate.md` — пороги и точка решения.
- `docs/research/QWEN3_TTS_G11_VULKAN_COOPMAT_GATE.md` — FAIL coopmat на живом
  пайплайне (−13.85%), отсюда фиксированный `GGML_VK_DISABLE_COOPMAT=1`.
- `docs/research/QWEN3_TTS_G10_ADRENO_COOPMAT.md` — микро-доказательство coopmat.
- `ggml-vulkan.cpp`: `CONV_TRANSPOSE_1D` требует F32 (:16515-16),
  `CONV_2D_DW` F32/F16 (:16415-17), неподдерживаемый узел → build_graph false
  (:13236-37) при SUCCESS от graph_compute (:15250).
- Device-артефакты:
  `/data/user/0/org.opencode.mobile.debug/files/qwen3-tts-arm-research/g5a-vulkan/out/`.
