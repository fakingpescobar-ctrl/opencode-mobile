# Общий topology-aware ggml-контракт форков (29.11.2026)

## Зачем

Оба research-форка — `qwen3-tts-cph2747` и `llama-cpp-cph2747` — должны использовать
один и тот же способ размещения потоков по топологии CPH2747, но **не обязаны**
иметь бит-идентичную копию ggml: версии ggml в форках разные.

## Контракт

Общий слой — не патч ggml, а уже существующий публичный API:

```c
struct ggml_threadpool_params ggml_threadpool_params_default(int n_threads);
// p.cpumask[cpu] = true; p.strict_cpu = false;
ggml_threadpool_t ggml_threadpool_new(struct ggml_threadpool_params * p);
void ggml_backend_cpu_set_threadpool(ggml_backend_t cpu, ggml_threadpool_t pool);
```

Все три точки доступны через registry CPU-бэкенда:

- `ggml_backend_reg_get_proc_address(reg, "ggml_threadpool_new")`
- `ggml_backend_reg_get_proc_address(reg, "ggml_backend_cpu_set_threadpool")`
- `ggml_backend_reg_get_proc_address(reg, "ggml_backend_set_n_threads")`

`strict_cpu = false` означает: все потоки одного бэкенда получают одну и ту же
группу ядер. Это важно для CPH2747: 8 потоков кодера на 6 ядрах `0-5` не должны
раздаваться по одному ядру на поток.

## Подтверждённое наличие в форках

| Форк | Версия ggml | Evidence |
|---|---|---|
| `qwen3-tts-cph2747` / `ggml-cph2747` @ `ef4555b` | 1.0.0 | `include/ggml.h:2795-2802` (`cpumask`, `strict_cpu`), `include/ggml-cpu.h:58,136`, `src/ggml-cpu/ggml-cpu.cpp:260,685-692`, `src/ggml-cpu/ggml-cpu.c:2729-2747` |
| `llama-cpp-cph2747` @ `918fe46` (vendored ggml) | 1.1.1 | `ggml/include/ggml.h:2867-2882`, `ggml/include/ggml-cpu.h:58,136`, `ggml/src/ggml-cpu/ggml-cpu.cpp:260,693-703` |

## Решение

Не заменять vendored ggml в llama-форке на `ef4555b`: там другая мажорная версия
(1.1.1 против 1.0.0), замена дерева целиком ломает сборку и добавляет лишнюю
переменную. Вместо этого оба форка используют одинаковую **процедуру pinning**:

1. получить CPU-бэкенд;
2. установить то же число потоков через `ggml_backend_set_n_threads`;
3. если нужна изоляция, создать threadpool с `cpumask` и `strict_cpu=false`;
4. привязать его через `ggml_backend_cpu_set_threadpool`.

G9 реализует эту процедуру только в Qwen3-TTS (`src/backend.h`,
`src/pipeline-codec.cpp`); llama-форк остаётся на том же контракте без правок,
пока не появится отдельный гейт с замерами.

## Ограничение

`ggml_threadpool_new()` запускает рабочие потоки сразу, а `ggml_backend_free()`
не освобождает пул. В research-бинарнике это безопасно: один `tts-server` на
прогон. Для продакшн-кода нужен явный `ggml_threadpool_free()` в lifecycle.
