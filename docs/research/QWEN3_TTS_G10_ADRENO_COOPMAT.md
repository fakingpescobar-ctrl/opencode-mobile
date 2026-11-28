# Qwen3-TTS G10: Adreno coopmat feasibility (CPH2747)

Статус: **PASS** (микро-гейт пройден, открывается G11 — патч детекции в ggml).
План и точка решения зафиксированы до правок в
`docs/plans/qwen3-tts-g10-adreno-coopmat-feasibility.md`.

## Что проверялось

Не RTF, а go/no-go: есть ли на Adreno 840 измеримый выигрыш generic
`VK_KHR_cooperative_matrix` над scalar-реализацией того же matmul. Полная
Vulkan-сборка ggml, TTS-пайплайн, матрица 28 и A2 в G10 **не** запускались.

Источник problems: ggml требует для Qualcomm-архитектуры сразу два extension-а
(`ggml-vulkan.cpp:125-143`); `VK_QCOM_cooperative_matrix_conversion` в драйвере
отсутствует, поэтому `arch=OTHER` и `coopmat_support=false` (`:4530-4532`,
`:16852-16870`). Это расширение поставляется только внутри проприетарного ICD
`/vendor/lib64/hw/vulkan.adreno.so`; доставить его нельзя. Может быть патч гейта —
но только после того, как микробенч покажет, что coopmat реально быстрее.

## Устройство и конфигурация

- `3B15AX00M9E00000`, Adreno 840 (`vendor=0x5143`, `deviceID=0x44050a31`),
  Vulkan 1.4.295, subgroup 64, 18 coop-матричных комбинаций.
- Выбрана `cm[3]`: `M=64 N=64 K=32`, A/B = SINT8, C/Result = SINT32.
- Харнесс: `tools/research/g10-coopbench/`, NDK clang 18.0.2,
  `glslc` shaderc v2026.4 (`--target-env=vulkan1.3`).
- Единственная переменная — шейдер (scalar против coopmat). Входные A/B,
  int32-выход, размеры, grid, 200 итераций, 20 warmup, compute-очередь с
  `tsBits=48`, `vkCmdWriteTimestamp` — одинаковы.
- Проверка корректности: FNV-1a контрольная сумма выходного буфера.

## Результат (200 итераций, warmup 20)

| grid | scalar median, ns | coop median, ns | выигрыш | checksum scalar == coop |
|---|---:|---:|---:|---|
| 1×1 | 154 791 | 3 489 | **97.75%** | `fa49c7b6453af59f` |
| 2×1 | 154 895 | 3 645 | **97.65%** | `e1163204f06aee0e` |
| 4×1 | 155 104 | 3 697 | **97.62%** | `0b766a1af3246a4c` |
| 1×4 | 155 104 | 3 697 | **97.62%** | `0b766a1af3246a4c` |

Порог ≥10% в каждом из четырёх grid взят с большим запасом. Выходной exit
код 0, `done=0`, 16/16 строк `variant`, 0 Vulkan-ошибок, 0 crash/hang,
тепловой дрейф отсутствует (43–44 °C до и после). Сырой лог:
`docs/research/G10_COOPBENCH_RUN.json`.

## Оговорка

Scalar-шейдер намеренно прямой (64×64×32 скалярный цикл), поэтому 40× — это
верхняя оценка для Hardware MMA, а не ожидаемый RTF-выигрыш TTS. G10 отвечает
только на вопрос «кооперативная матрица на этом кремнии работает и быстрее»;
перенос на ggml и реальный RTF проверяются в G11.

## StructLog

| Команда | Метрика | Статус | Описание |
|---|---|---|---|
| `glslc v2026.4` scalar/coop | 2840 / 2560 байт SPIR-V | keep | `OpCooperativeMatrixMulAddKHR` только в coop |
| NDK clang aarch64 | ELF64 AArch64, 30 504 байт | keep | Линковка с NDK `libvulkan.so` |
| device features probe | coop=1, storage8=1, uniform8=0 | keep | Убраны неподдерживаемые features |
| 4 grid × 200 итераций | 97.62–97.75% выигрыш | keep | Все checksum совпали |
| thermal / done | 43–44 °C, done=0, 0 crash | keep | Нет дрейфа и зависаний |
| полная матрица / A2 | не запускались | drop | Оговорено планом G10 |

## Итог и следующий шаг

G10 PASS. Открывается G11: патч **только** вендорного гейта
`ggml_vk_khr_cooperative_matrix_support()` для Qualcomm (принять generic KHR
coopmat без `VK_QCOM_cooperative_matrix_conversion`), research-сборка Vulkan и
свежий A1/скрининг по общим порогам. Если G11 не даст ≥10% RTF, остаётся
сложный гейт G5-A с отдельным планом — по решению пользователя FAIL G10 не
закрывал Vulkan-направление автоматически.
