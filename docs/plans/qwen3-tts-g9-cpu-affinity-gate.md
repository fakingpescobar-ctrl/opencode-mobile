# Qwen3-TTS: G9 — топологический affinity кодера и AR (CPH2747, 29.11.2026)

## Goal

Проверить, даёт ли ≥10% улучшения med RTF размещение потоков по реальной топологии SM8850: 8 потоков `CodecDecode` закрепляются за ядрами 0–5 (3.6288 ГГц, capacity 762), 4 потока Talker/CodePredictor — за ядрами 6–7 (4.608 ГГц, capacity 1024). Число потоков, dtype, веса, ширина чанка и ggml остаются теми же; меняется **только маска affinity**. Это не повтор G3 (глобальные 8 потоков) и не G4 (отдельный 8-поточный бэкенд): база G4 сохраняется, добавляется размещение.

## Non-goals

- не трогать `release-apk.yml`, APK wiring, подпись, versionCode, теги `apk-*`, установку APK;
- не менять дефолтный TTS (Supertonic), `MOBILE_AGENT/*`, `README.md`;
- не повторять G1c/G1d, G2, G3, G5a, G5b, G6, G7, G8;
- не включать SME2/SME2P1 (на этом кремнии бит HWCAP2 = 0);
- не патчить ggml: используется уже существующий `ggml_threadpool_new` + `ggml_backend_cpu_set_threadpool`;
- не менять модель, GGUF-кодер, число потоков, dtype, attention, chunk size, порт сенсора температуры.

## Constraints

- База: ACCEPT-ed G4 codec8. Пины: `ServeurpersoCom/qwentts.cpp` `2edb35f87b709a070b2d5379f77e5c52a1daa585`, встроенный ggml `ef4555b7aede4467a5de803b103615e0a5f30dd8`, Codec GGUF `cf3788b4d50aaa665fb6e57c170396aae03a3555fea52d2b5d0cda902d658039`.
- Форки: `C:\Users\BIGBRO\projects\forks\qwen3-tts-cph2747` и `ggml-cph2747`, ветка `cph2747/base`; ggml остаётся на пине без правок.
- Сборка research-only workflow (копия рецепта `build-qwentts-arm-codec8.yml`): Zig 0.13 musl aarch64, `-DGGML_NATIVE=OFF -DGGML_STATIC=ON -DGGML_CPU=ON -DGGML_CPU_KLEIDIAI=OFF`, цели `qwen-tts qwen-codec tts-server qwen`, артефакт `qwentts-arm-<variant>.tar.gz` + sha256 + manifest. Варианты `base` и `affinity` отличаются одним патчем.
- Устройство: CPH2747 / OP611FL1, Android 17; только ADB/REST, без UI-автоматизации и без рестарта adb-демона. Фон — только device-side `nohup` + done-сентинел.
- Пороги фиксированы **до** правок; FAIL на скрининге → DROP без полной матрицы и без A2.

## Current behaviour

- `src/backend.h:30-33` — `backend_cpu_n_threads()` = `hardware_concurrency()/2` = 4 на этом телефоне (SMT нет, но эвристика делит пополам).
- `src/backend.h:39-62` — `cpu_backend_new(n_threads)` создаёт CPU-бэкенд и вызывает `ggml_backend_set_n_threads`; маска affinity не задаётся (наследуется `0-7`).
- `src/backend.h:134-166` — `backend_init("Talker", ...)` возвращает пару AR-бэкендов на 4 потока; вызывается один раз в `src/qwen.cpp:464`.
- Патч G4 в `src/pipeline-codec.cpp:23-31` (локальная копия `…\Temp\opencode\qwentts-src`) создаёт отдельный CPU-бэкенд кодера на `backend_cpu_n_threads() * 2 = 8` потоков; чистый форк в этой точке содержит только `pc->bp = bp;` (`src/pipeline-codec.cpp:24`).
- `ggml-cph2747/src/include/ggml.h:2795-2802` — `ggml_threadpool_params` уже имеет `cpumask[GGML_MAX_N_THREADS]` и `strict_cpu`.
- `ggml-cph2747/src/ggml-cpu/ggml-cpu.c:2729-2747` — `ggml_thread_cpumask_next()` при `strict_cpu=false` копирует общую маску всем рабочим; при `strict_cpu=true` раздаёт по одному биту (для 8 потоков и 6 ядер были бы коллизии).
- `ggml-cph2747/src/ggml-cpu/ggml-cpu.cpp:260-270` и `:685-693` — `ggml_backend_cpu_set_threadpool()` доступен через registry proc address, `ctx->threadpool` подаётся в `ggml_graph_plan()` (`:135`, `:173`).
- Замер топологии: `docs/research/CPH2747_DEVICE_ARCHITECTURE.md` §2 — ядра 0–5 @3.6288 ГГц / 762, ядра 6–7 @4.608 ГГц / 1024, SMT нет.

## Proposed design

В `backend.h` добавляется необязательный аргумент маски к `cpu_backend_new(int n_threads, const bool * cpumask)`:

1. Создать бэкенд как сейчас, установить `n_threads`.
2. Если `cpumask` задан, через registry CPU-бэкенда получить `ggml_threadpool_new`, заполнить `struct ggml_threadpool_params p = ggml_threadpool_params_default(n_threads)`, выставить `p.cpumask[i] = true` для указанных CPU, `p.strict_cpu = false` (все потоки бэкенда получают одну и ту же группу ядер; 8 потоков на 6 ядер без коллизий), вызвать `ggml_threadpool_new(&p)` и `ggml_backend_cpu_set_threadpool(cpu, pool)`.
3. Хранить созданные пулы в статическом массиве на время жизни процесса (осознанно: research-бинарник, один tts-server на прогон).

Вариант `affinity`: `backend_init("Talker", ...)` получает маску `{6,7}`, G4-бэкенд кодера — маску `{0,1,2,3,4,5}`. Вариант `base` — тот же код без вызовов threadpool (чистый G4). ggml не меняется вообще, поэтому оба варианта линкуются с бит-в-бит одинаковыми `libggml*.so`.

От rejected альтернатив:
- `taskset` на весь процесс — не позволяет разделить кодер и AR внутри одного процесса;
- `strict_cpu=true` — при 8 потоках и 6 ядрах `ggml_thread_cpumask_next()` раздаст два потока на одно ядро, т.е. это уже вторая переменная;
- патч ggml-планировщика — дублирует готовый API и ломает требование «один закреплённый ggml».

## Interfaces

```c
// изменённая сигнатура, вызовы без маски работают как раньше
static ggml_backend_t cpu_backend_new(int n_threads, const bool * cpumask = nullptr);

// только в варианте affinity, backend.h
static ggml_threadpool_t cpu_backend_new_threadpool(ggml_backend_t cpu,
                                                    int n_threads,
                                                    const int * cpus,
                                                    int n_cpus);
```

Переменные окружения раннера (без изменений): `QWEN_BIN`, `QWEN_CODEC_MODEL`, `QWEN_OUT`, `QWEN_VARIANT`, `QWEN_PORT`, `QWEN_LOADER`, `QWEN_NATIVE_LIB`. Новых env-флагов нет: вариант зашит в бинарник патчем.

## Steps

1. Создать workflow `.github/workflows/build-qwentts-arm-affinity.yml` по образцу `build-qwentts-arm-codec8.yml`, variant ∈ {base, affinity}; verify: `gh workflow view build-qwentts-arm-affinity.yml`, dry-run `actionlint` при наличии.
2. В форке `qwen3-tts-cph2747` на ветке `cph2747/g9-affinity` применить патч G4 codec8 (как в workflow `build-qwentts-arm-codec8.yml`) + патч affinity из Proposed design; verify: `git diff --stat`, assert `backend_cpu_n_threads()*2 == 8`, assert в diff только `backend.h`, `pipeline-codec.cpp`, `qwen.cpp`.
3. Прогнать `workflow_dispatch` дважды (base, affinity); verify: оба job зелёные, sha256 артефактов зафиксированы в `docs/research/QWEN3_TTS_G9_AFFINITY_GATE.md`, `libggml-cpu.so.1.0.0` идентичен в обоих.
4. Стейдить на устройство: `/data/user/0/org.opencode.mobile.debug/files/qwen3-tts-arm-research/g9-affinity/{bin-base,bin-affinity,out/base,out/affinity}`; verify: `sha256sum` на устройстве совпал с манифестом, `adb shell run-as … ls`.
5. Проверить размещение потоков: поднять `tts-server` variant=affinity, прочитать `/proc/<pid>/task/*/status` → `Cpus_allowed_list`; verify: есть потоки с `0-5` и `6-7`, нет рабочих потоков с `0-7`.
6. Свежий A1 baseline (base, порт 4215) и screening affinity (порт 4219), 3×`warm-short` + 3×`warm-medium` каждый; verify: `bench-arm-resident.mjs screen`, 6/6 HTTP 200, done=0, s16le 24k mono, peak>0.01, rms>0.001, 0 crash/hang, med RTF посчитан `gate-calc.py`.
7. Точка решения: OPEN полную матрицу только если RTF med affinity лучше A1 **≥10% и в short, и в medium**, а Talker/CodePredictor не регрессируют >10%. Иначе записать DROP и остановиться.
8. Полная матрица: 28 запросов (cold-first 1, short 2, short-2 10, medium 10, long 5) A1 → affinity → A2 (A2 только при дрейфе A1→variant >10%); verify: ≥10% во всех четырёх warm-категориях, 28/28 HTTP 200, ±30% по аудио, cold-first PCM ≤796.4 мс, 0 crash/hang.
9. Записать вердикт в `docs/research/QWEN3_TTS_G9_AFFINITY_GATE.md` (StructLog: команда, метрика, статус keep/drop/crash, описание); verify: `git diff --check`, commit + push.

## Risks

- `ggml_threadpool_new()` запускает потоки сразу; два пула с непересекающимися масками могут конфликтовать с main-потоком, если он остаётся на `0-7` — это ожидаемо и не меняет число потоков. При hang/DROP проверять сначала `done`-сентинел, не UI.
- `strict_cpu=false` означает «все потоки бэкенда видят всю группу», а не жёсткое one-core-per-thread; если planar-планировщик Android всё равно мигрирует потоки, эффект может быть <10% → DROP.
- `sys.thermal.enable=false`: без логирования температуры «выигрыш» может оказаться холодным стартом; все замеры пишут `thermal_zone*/temp`, `cpu0/cpufreq/scaling_cur_freq`, `cpu6/...`.
-.graph_compute с threadpool меняет внутренний путь планировщика ggml даже при той же маске `0-7`; поэтому baseline обязан быть отдельным бинарником **без** threadpool, а не «тем же бинарником с маской» — иначе проверяются две переменные.
- Локальные ветки форков — не основ product-репозиторий: любые правки идут только в `C:\Users\BIGBRO\projects\forks\`, не в APK wiring.

## Open questions

Нет блокирующих вопросов: порты, пины, пороги, стейджинг и точка решения зафиксированы выше до начала правок.
