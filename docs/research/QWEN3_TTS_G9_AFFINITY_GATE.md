# Qwen3-TTS G9: CPU affinity gate (CPH2747)

Статус: **DROP** (скрининг провален, полная матрица и A2 не открывались).
План и точка решения зафиксированы до правок в
`docs/plans/qwen3-tts-g9-cpu-affinity-gate.md`.

## Сборки

| Артефакт | Workflow run | qwen-tts SHA256 | tar SHA256 |
|---|---|---|---|
| base (G4 codec8, без threadpool) | 46197050499 | `595035cd49902412b1085f5a6cdeec5aa5cdf7ef7ae49f498fb3fa3d3921e202` | `8a983f884da68ed2ceaaba65025bd89bfdc536682e69e98ee9e00a50ec07a308` |
| affinity (codec 0-5 / AR 6-7) | 46197052693 | `429287bead9a3545a591673bb7ca6c07d5a15103b362a4a8f92ef565e7e761c9` | `dd955ede0843b84e7169d19b2fe243db6028bd52d1acb48f2b3f2514bce948c3` |

Пины: qwentts.cpp `2edb35f87b709a070b2d5379f77e5c52a1daa585`, ggml
`ef4555b7aede4467a5de803b103615e0a5f30dd8`, Codec GGUF
`cf3788b4d50aaa665fb6e57c170396aae03a3555fea52d2b5d0cda902d658039`.

Проверено: `libggml-cpu.so.1.0.0`, `libggml-base.so.1.0.0`, `libggml.so.1.0.0`
байт-идентичны в обоих тарах; `libqwen.so` отличается. base qwen-tts
байт-идентичен ACCEPT-ed G4 codec8.

## Проверка размещения потоков

На affinity-сервере (порт 4219) прочитаны `Cpus_allowed_list` из
`/proc/<pid>/task/*/status`: потоки `0-5` и `6-7` присутствуют, рабочих потоков
с `0-7` нет. Число потоков не менялось: codec 8, AR 4. То есть единственная
переменная гейта применена именно так, как планировалось, — падение не объясняется
неверным pinning.

## Скрининг

Fresh A1 baseline (base, порт 4215): 6/6 HTTP 200, 0 crash/hang, формат
s16le 24 kHz mono, peak/rms выше порогов. Медианный RTF:

- `screen-short`: **1.7586**
- `screen-medium`: **1.7213**

Affinity (порт 4219), три коротких запроса:

| run | HTTP | RTF | first PCM | PEAK | Примечание |
|---|---|---|---|---|---|
| 1 | 200 | **164.4484** | 13 131 мс | 0.3409 | Total 302 503 мс |
| 2 | 200 | **165.0675** | 13 033 мс | 0.3426 | Total 264 088 мс |
| 3 | 200 | — | — | — | socket closed после 427 568 мс, `STOP_FAIL` |

Разбор по этапам (affinity run 1, base run 1 в скобках): Prefill 3184.6 мс
(198.3 мс), TTFA 12 814.3 мс (269.5 мс), TalkerDecode 75 817.9 мс (519.1 мс),
CodePredictor 218 109.3 мс (9483 мс/кадр), CodecDecode 5310.0 мс, Total
302 502.7 мс (2673 мс у base). Регрессия ~94× по RTF, а не ускорение;
третий запрос ещё и оборвался. Temperature 95 °C во всех замерах, частоты
`cpu0`/`cpu6` записаны в JSON.

Точка решения сработала однозначно: порог ≥10% в short и medium не достигнут,
появился hang/crash. По правилу FAIL скрининга further work не открывалась:
медиум-запросы, полная матрица 28 и A2 не запускались.

## StructLog

| Команда | Метрика | Статус | Описание |
|---|---|---|---|
| `workflow_dispatch base` | qwen-tts `595035cd…` | keep | Exact G4 codec8, без threadpool |
| `workflow_dispatch affinity` | qwen-tts `429287be…` | keep | Только cpumask, ggmllibs идентичны |
| device `Cpus_allowed_list` | `0-5` + `6-7` | keep | Нет рабочих потоков `0-7` |
| screen base | RTF med 1.7586 / 1.7213 | keep | Fresh A1, 6/6 HTTP 200 |
| screen affinity | RTF 164.45 / 165.07, run 3 hang | **drop** | Регрессия ~94×, порог ≥10% не взят |
| полная матрица / A2 | не запускались | drop | FAIL скрининга закрывает гейт |

## Итог

G9 закрыт: привязка потоков к topology упорно ухудшает RTF на этом кремнии,
хотя маски применяются корректно. Общий ggml-контракт из
`docs/research/GGML_TOPOLOGY_CONTRACT.md` остаётся в силе как описание API, но
не как рекомендация включать affinity в research-сборки. База для дальнейших
гейтов — по-прежнему G4 codec8 в конфигурации без threadpool.
