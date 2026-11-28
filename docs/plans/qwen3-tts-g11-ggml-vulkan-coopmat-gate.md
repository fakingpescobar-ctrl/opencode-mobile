# G11: ggml Vulkan coopmat gate (research-only)

## Goal

Проверить на живом TTS-пайплайне то, что G10 показал на микро bench: даёт ли
generic `VK_KHR_cooperative_matrix` в ggml ≥10% выигрыша по RTF med. Сравнение
делается **одним и тем же бинарём**: A — с `GGML_VK_DISABLE_COOPMAT=1`, B — без
переменной. Результат — решение, оставлять ли coopmat как рычаг или уходить в
сложный гейт G5-A.

## Non-goals

- Не трогать `release-apk.yml`, APK wiring, подпись, versionCode, теги `apk-*`, установку APK.
- Не менять дефолтный TTS (Supertonic) и `MOBILE_AGENT/*`.
- Не повторять G9 affinity (DROP) и не добавлять topology/threadpool.
- Не переносить кодек на Vulkan, не менять число потоков, не открывать G5-A:
  это отдельный гейт со своим планом, если G11 провалится.
- Не открывать полную матрицу 28 и A2 до прохождения скрининга.

## Constraints и точка решения

Фиксируется **до любых правок** к ggml/qwen/workflow:

- Единственная переменная между A и B — `GGML_VK_DISABLE_COOPMAT`. SHA бинаря
  и всех `libggml*.so` одинаковый; флаги сборки одинаковы.
- Сборка: `GGML_VULKAN=ON`, `GGML_STATIC=ON`, `GGML_BACKEND_DL=OFF`,
  `GGML_CPU=ON`, `GGML_CPU_KLEIDIAI=OFF`, `GGML_CPU_ARM_ARCH` не задаётся,
  G4 codec8 (8-поточный CPU-бэкенд только для `CodecDecode`).
- Патч в ggml — только условие в `get_device_architecture()` (Qualcomm-ветка):
  принять `VK_KHR_cooperative_matrix` без `VK_QCOM_cooperative_matrix_conversion`.
  Остальной код ggml не трогается, vendored дерево в llama-форке не заменяется.
- Screener PASS, только если в A1 и B по 6/6 HTTP 200, 0 crash/hang, формат
  s16le 24 kHz mono, peak >0.01, rms >0.001, и RTF med уменьшился **≥10%**
  и в `screen-short`, и в `screen-medium`.
- После PASS: A2 (again coop off) для проверки дрейфа. Если `|A2−A1|/A1 >10%`,
  скрининг нечистый → FAIL. Затем полная матрица 28: ≥10% RTF med во всех
  четырёх warm-категориях, 28/28 HTTP 200, 0 crash/hang, cold-first PCM
  ≤796.4 мс и те же пороги аудио.
- FAIL G11 **не** означает DROP всего Vulkan-направления: по решению пользователя
  открывается сложный гейт G5-A с отдельно зафиксированным планом.

## Evidence (до правок)

- G10 PASS (`docs/research/QWEN3_TTS_G10_ADRENO_COOPMAT.md`): coopmat на Adreno 840
  даёт 97.62–97.75% выигрыша над scalar при идентичных контрольных суммах,
  0 crash/hang. Сырые замеры — `docs/research/G10_COOPBENCH_RUN.json`.
- `ggml-vulkan.cpp:125-143`: QUALCOMM_ADRENO требует оба extension-а;
  `VK_QCOM_cooperative_matrix_conversion` в драйвере отсутствует.
- `ggml-vulkan.cpp:16852-16870`: вендорный гейт для Qualcomm возвращает true
  только при `arch == QUALCOMM_ADRENO`.
- `ggml-vulkan.cpp:4313-4314`: `GGML_VK_DISABLE_COOPMAT` отключает coopmat
  при перечислении extensions; `:4530-4532`, `:4810-4811`, `:5414-5418`
  дополнительно требуют `coopmat_features.cooperativeMatrix` и вендорный гейт.
- Других использований `QUALCOMM_ADRENO` в `ggml-vulkan.cpp` нет (только `:140`
  и `:16866`), поэтому патч arch не тянет QCOM-специфичный тюнинг.
- Workflow `build-qwentts-arm-affinity.yml:295-313`: флаги сборки и pin ggml
  `ef4555b7aede4467a5de803b103615e0a5f30dd8`; Vulkan сейчас не включён.
- `backend.h:166-170`: без `--device` используется `ggml_backend_init_best()`,
  то есть Vulkan выбирается автоматически; G4 codec8 в `pipeline-codec.cpp:24-37`
  оставляет `CodecDecode` на отдельном CPU-бэкенде.

## Steps

1. Записать этот план (сделано до правок). Verify: файл в git.
2. Новый research workflow `build-qwentts-arm-vulkan.yml` на базе affinity:
   - скачать Vulkan SDK 1.4.363.1 linux tarball
     (`https://sdk.lunarg.com/sdk/download/1.4.363.1/linux/vulkansdk-linux-x86_64-1.4.363.1.tar.xz`,
     SHA256 `b7867d8ca658563813af666f34b93db87f1b1c7d9d69d97e924c210c7ba33eb8`),
     экспортировать `VULKAN_SDK`;
   - патч QCOM-ветки `get_device_architecture()` в ggml-сабмодуле;
   - добавить `-DGGML_VULKAN=ON`;
   - проверить в логе cmake наличие `GGML_VULKAN_COOPMAT_GLSLC_SUPPORT`,
     наличие `libggml-vulkan.so*` в таре и записать SHA в manifest.
   Verify: workflow dispatch зелёный, артефакт содержит Vulkan-бэкенд.
3. Распаковать артефакт на устройстве в research-каталог, запустить A1 с
   `GGML_VK_DISABLE_COOPMAT=1` и B без неё. Очередь run-as, таймаут, `done`-сентинел,
   thermal log (зоны + `cpu0`/`cpu6`). Verify: 6/6 HTTP 200 в обеих сериях,
   одинаковый SHA `qwen-tts`, логи содержат Vulkan-устройство.
4. Посчитать RTF med, проверить пороги и дрейф A2. Verify: StructLog-таблица.
5. При PASS — полная матрица 28 по общим порогам. При FAIL — записать FAIL,
   открыть G5-A отдельным планом, полную матрицу не запускать.
6. Зафиксировать вердикт в `docs/research/QWEN3_TTS_G11_VULKAN_COOPMAT_GATE.md`,
   `git diff --check`, commit + push.

## Risks

- Adreno известен coopmat-крашами (`docs/ncnn-vulkan-crash-report.md`): при
  crash/hang в B — FAIL G11 без ретраев, переход к G5-A.
- Vulkan-SDK tarball 349 MB: таймаут шага 15 минут, проверка SHA обязательна.
- `backend_init_best()` может выбрать Vulkan не для всех операций: если лог
  покажет, что coopmat-шейдеры не вызывались, FAIL — это не «отрицательный
  результат», а «рычаг не применён».
- Температура на устройстве доходила до 95 °C: A1/B/A2 должны идти с
  зафиксированным thermal log; дрейф >10% делает скрининг нечистым.
