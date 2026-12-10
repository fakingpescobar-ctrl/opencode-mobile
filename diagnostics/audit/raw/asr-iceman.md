# Сырой отчёт: ASR-конвейер (модель iceman-free, 2026-12-10)

Модель: opencode/iceman-free. Бриф: аудит diagnostics/stt/run-stt.sh, stt-check.yml,
README, wav16k.mjs, push-bin.mjs, путь записи WAV в TtsSelfTest.kt. READ-ONLY.

## Находки

### 1. HIGH — GigaAM ест 44.1 кГц «как есть»
- diagnostics/stt/run-stt.sh:25-28, :52, :82, :123-129
- Цитата:
  sample_rate=16000, ... s.accept_waveform(rate, seg)   # rate из WAV, может быть 44100
  if rate != 16000: import soxr; samples = soxr.resample(samples, rate, 16000)
- Сценарий: tts-test.wav 44.1 кГц идёт в GigaAM с rate=44100 при модели sample_rate=16000.
- Как искажает: GigaAM и Whisper слушают разные входы; расхождение можно списать на синтез.
- Как доказать: прогнать один WAV сырым и через wav16k.mjs, сравнить.

### 2. HIGH — падение одного распознавателя убивает весь прогон
- run-stt.sh:11, :36-99; stt-check.yml:31-34
- set -eu; два python-блока подряд. Любой exception в первом — второй не стартует.
  Exception во втором — job красный, хотя GigaAM уже напечатал результат.
- Как доказать: битый файл в STT_GLOB перед валидным.

### 3. MEDIUM — GigaAM молча выбрасывает хвост < 0.5 с и короткие файлы
- run-stt.sh:77-86, :132-137
- if len(seg) < rate // 2: break
- Файл 0.4 с → пустой транскрипт без предупреждения; хвост 28.1-28.3 с теряется.
- Whisper порога не имеет — разъезд на коротких файлах.

### 4. MEDIUM — один битый/пустой WAV роняет весь набор
- run-stt.sh:66-69, :89-92, :116-119, :132-137
- wave.open() бросит на 0-байтном/обрезанном WAV; цикл прервётся, остальные не распознаются.

### 5. MEDIUM — wav16k.mjs: линейная интерполяция без антиалиасинга
- diagnostics/tools/wav16k.mjs:54-66
- v = a*(1-frac) + b*frac — нет ФНЧ выше 8 кГц; шипящие заворачиваются в речь.

### 6. MEDIUM — пустой/неверный glob даёт зелёный прогон без транскриптов
- run-stt.sh:15, :89-92; stt-check.yml:11-12, :20
- glob.glob('нет_такого') → [], оба цикла пустые, exit 0.
- Дефолт *.wav тянет все исторические эталоны в один отчёт.

### 7. LOW — README сильнее метода; в выводе нет rate/длительности/пропуска хвоста
- README:43-49, :90-92; run-stt.sh:90-92

## Проверено, дефектов нет
- TtsSelfTest.kt:165-196 — RIFF размер 36+dataBytes, PCM16 mono, byteRate/blockAlign верные,
  данные clamped int16 LE, поток закрыт.
- wav16k.mjs:19-34, :68-83 — padding RIFF, заголовок выхода консистентен.
- run-stt.sh:71-72, :121-122 — стерео → моно усреднением, ожидаемо.
- run-stt.sh:89, :132 — sorted(), порядок детерминирован.
- stt-check.yml:14-16, :31-34 — только workflow_dispatch, APK не трогает, env без инъекций.
- Других писателей tts-test.wav/RIFF в app/src/main/java не найдено.
