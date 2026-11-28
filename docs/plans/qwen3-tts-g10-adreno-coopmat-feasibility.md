# G10: Adreno coopmat feasibility screen (research-only)

## Goal

Ответить на go/no-go вопрос: даёт ли generic `VK_KHR_cooperative_matrix` на
Adreno 840 измеримый выигрыш над обычным scalar-матричным шейдером, прежде чем
вкладываться в полную Vulkan-сборку ggml и TTS-пайплайн. Результат — не RTF сам
по себе, а выбор следующего шага: PASS ускоряет переход к G11, FAIL означает
переход к сложной полной Vulkan-сборке (G5 вариант A), но не автоматический DROP
всего направления.

## Non-goals

- Не трогать `release-apk.yml`, APK wiring, подпись, versionCode, теги `apk-*`, установку APK.
- Не менять дефолтный TTS (Supertonic) и `MOBILE_AGENT/*`.
- Не патчить ggml и не собирать Vulkan-бэкенд в research-бинар Qwen: G5 уже отклонил
  вариант «Vulkan codec offload» как много-переменный и высокорисковый.
- Не открывать полную матрицу 28 запросов и A2 внутри G10: сложный гейт G5-A
  при отрицательном результате G10 планируется и фиксируется отдельно.

## Constraints

- Устройство CPH2747 (`3B15AX00M9E00000`), только ADB/REST, без UI-автоматизации,
  без `kill-server`/`start-server` и фоновых `adb shell … &`.
- Хост-инструменты: NDK `27.1.12297006` (clang 18.0.2), `glslc` shaderc **v2026.4**
  из Vulkan SDK 1.4.363.1. Штатный shaderc NDK v2022.3 для coopmat не годен.
- Одна переменная между вариантами: **только шейдер** (scalar против coopmat).
  Буферы, размеры, grid, число итераций, очередь, таймеры и тепловой лог одинаковы.
- Жёсткий таймаут device-прогона; при hang/crash — FAIL G10 без ретраев.

## Current behaviour (evidence)

- `forks/ggml-cph2747/src/ggml-vulkan/ggml-vulkan.cpp:125-143`: Qualcomm-архитектура
  присваивается только при наличии **обеих** ext; `VK_QCOM_cooperative_matrix_conversion`
  на устройстве отсутствует → arch `OTHER`.
- Там же `:16852-16870`: `ggml_vk_khr_cooperative_matrix_support()` для
  `VK_VENDOR_ID_QUALCOMM` возвращает true только при `arch == QUALCOMM_ADRENO`.
- Там же `:4530-4532` и `:5414-5418`: `coopmat_support` принудительно false.
  Значит generic coopmat-шейдеры ggml на этом кремнии никогда не запускаются.
- `docs/research/CPH2747_DEVICE_ARCHITECTURE.md`: Adreno 840, Vulkan 1.4.295,
  subgroup 64, 18 coop-матричных комбинаций, `VK_KHR_cooperative_matrix v2` есть,
  `VK_QCOM_cooperative_matrix_conversion` нет, timestamp valid bits = 48.
- `docs/plans/qwen3-tts-g5-vulkan-codec-feasibility.md`: вариант A (Vulkan codec)
  признан много-переменным и не открыт; это ограничение сохраняется.

## Proposed design

Самостоятельный Vulkan-микробенч `vk-coopbench` (C, aarch64, без ggml) с двумя
compute-шейдерами:

1. `scalar.comp`: int8 A×B, аккумуляция в int32, запись int16, 64 потока на группу.
2. `coop.comp`: `coopmat<int8_t, gl_ScopeSubgroup, 64, 64, gl_MatrixUseA/B>`,
   `coopmat<int16_t, gl_ScopeSubgroup, 64, 64, gl_MatrixUseAccumulator>`,
   `coopMatMulAdd`, та же запись. Форма `64×64×32` есть в device properties (`cm[3]`).

Оба варианта читают одинаковые A/B и пишут C в отдельные буферы. Замер —
`vkCmdWriteTimestamp` вокруг dispatch, `vkGetQueryPoolResults`, медиана по N
итерациям после warmup; дополнительно снимается контрольная сумма C для проверки
корректности. Тепловой лог: `thermal_zone*/temp` и `cpu0/cpu6 scaling_cur_freq`.

Конфигурации grid: `1×1`, `2×1`, `4×1`, `1×4` тайлов — четыре независимых
измерения, чтобы один случайно удачный размер не открыл гейт.

Отклонённые альтернативы: (а) сразу патчить детекцию ggml — меняет и coopmat, и
QCOM-тюнинг, и требует полной Vulkan-сборки (две переменные); (б) сравнивать
coopmat с ggml CPU — разные бэкенды и форматы, вывод не переносим.

## Interfaces

- `vk-coopbench [--iters N] [--warmup N] [--out FILE]`; по умолчанию `iters=200`,
  `warmup=20`.
- JSON-строки на stdout: `{"variant":"scalar|coop","grid":"1x1","median_ns":…,
  "min_ns":…,"max_ns":…,"checksum":…,"thermal":{…}}`.
- Шейдеры компилируются в `.spv` и встраиваются в бинарник как C-массивы:
  запуск на устройстве не зависит от внешних файлов.

## Steps

1. Написать оба шейдера, скомпилировать `glslc v2026.4`. Verify: оба `.spv` созданы,
   `spirv-dis` показывает `OpCooperativeMatrixMulAddKHR` только в `coop.spv`.
2. Написать C-харнесс, скомпилировать под aarch64 NDK clang 18.0.2. Verify: бинарник
   создан, `readelf -h` показывает `AArch64`, линковка с NDK-заглушкой `libvulkan.so`.
3. Запустить на устройстве через `run-as`, забрать JSON base64-каналом (не `adb pull`
   из приватного каталога). Verify: 4 grid × 2 варианта, все контрольные суммы совпали,
   0 Vulkan-ошибок, 0 crash/hang.
4. Посчитать медианы и процент выигрыша, зафиксировать вердикт в
   `docs/research/QWEN3_TTS_G10_ADRENO_COOPMAT.md`, запушить. Verify: `git diff --check`,
   commit/push.

## Decision point (фиксируется до правок)

PASS, только если для **каждого** из четырёх grid:

- median GPU time coop ≤ **90%** от scalar (≥10% выигрыш);
- checksum coop == checksum scalar;
- нет Vulkan-ошибок, crash/hang, таймаута.

При PASS открывается G11: патч только вендорного гейта
`ggml_vk_khr_cooperative_matrix_support()` для Qualcomm, сборка research-Vulkan и
свежий A1/скрининг. При FAIL G10 не закрывает Vulkan-направление: открывается
сложный гейт G5-A (полная Vulkan-сборка ggml + перенос кодека на Vulkan) со своим
заранее зафиксированным планом, переменными и порогами; внутри G10 матрица 28
и A2 по-прежнему не запускаются.

## Risks

- Adreno 840 известен SIGSEGV/coopmat-проблемами (`docs/ncnn-vulkan-crash-report.md`):
  харнесс может упасть. Митигация — жёсткий таймаут и FAIL G10 без ретраев.
- Наивный scalar может быть слишком медленным и создать ложный выигрыш. Митигация —
  int8-арифметика, одинаковые stride буферов и одинаковый grid.
- glslc v2026.4 может отвергнуть синтаксис coopmat → проверка на шаге 1, до device.
- Timestamp query может быть недоступен в transfer-очереди — использовать compute-очередь
  с `tsBits=48` из probe.

## Open questions

Нет: все шаги обратимы и находятся в research-песочнице.
