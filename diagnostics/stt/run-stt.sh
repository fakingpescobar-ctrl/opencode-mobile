#!/bin/sh
# Распознаёт все WAV-ы из diagnostics/stt/wav моделью GigaAM v3 (sherpa-onnx).
#
# Запускается лаунчером .github/workflows/stt-check.yml на ubuntu-latest: там есть
# python3 и сеть до huggingface.co. Локально на телефоне этот скрипт не нужен —
# телефон снимает WAV, распознаёт CI.
#
# Почему nemo_transducer + feature_dim=64: модель выложена в формате sherpa-onnx как
# NeMo Transducer, и без явного feature_dim загрузка падает
# («'vocab_size' does not exist in the metadata» — проверено 09.12).
set -eu

# Маска WAV-ов. По умолчанию — все; отдельный набор гонять быстрее:
#   STT_GLOB='diagnostics/stt/wav/ch_*.wav' sh diagnostics/stt/run-stt.sh
export STT_GLOB="${STT_GLOB:-diagnostics/stt/wav/*.wav}"

MODEL_DIR=/tmp/model
mkdir -p "$MODEL_DIR"

# Пустой набор — это ошибка измерения, а не «всё чисто». Раньше glob не совпал,
# цикл сделал ноль итераций, и прогон заканчивался зелёным без транскриптов.
FILES=$(ls $STT_GLOB 2>/dev/null || true)
if [ -z "$FILES" ]; then
  echo "STT: под маску '$STT_GLOB' не подошёл ни один WAV" >&2
  exit 1
fi
echo "STT: файлов под маску — $(printf '%s\n' "$FILES" | wc -l | tr -d ' ')"

python3 -m pip install --quiet --upgrade pip
# sherpa-onnx + GigaAM — основной распознаватель. faster-whisper — второй,
# независимый: GigaAM только русская и на латинском куске внутри фразы срывается
# сама, поэтому её вывод нельзя считать приговором синтезу. Whisper многоязычный
# и такие фразы держит.
# soxr — ресемплинг 44,1 кГц → 16 кГц для Whisper: движок речи на телефоне
# пишет 44,1 кГц, а faster-whisper ждёт 16 кГц. Простое прореживание без
# фильтра заворачивает верхние частоты в речь, поэтому берём soxr.
python3 -m pip install --quiet sherpa-onnx numpy faster-whisper soxr

for f in encoder.int8.onnx decoder.onnx joiner.onnx tokens.txt; do
  curl -fL --retry 3 --retry-delay 2 -o "$MODEL_DIR/$f" \
    "https://huggingface.co/Alexxerm/gigaam-v3-e2e-rnnt-sherpa-onnx/resolve/main/$f"
done
ls -l "$MODEL_DIR"

# Два распознавателя независимы: падение одного не отменяет второй. Итоговый
# код — 1, если хоть один не смог обработать набор: раньше первый упавший
# python под `set -e` убивал прогон, и второго мнения не появлялось вовсе.
status=0

python3 - <<'PY' || status=1
import glob
import os
import wave

import numpy as np
import sherpa_onnx

GLOB = os.environ.get("STT_GLOB", "diagnostics/stt/wav/*.wav")

rec = sherpa_onnx.OfflineRecognizer.from_transducer(
    tokens="/tmp/model/tokens.txt",
    encoder="/tmp/model/encoder.int8.onnx",
    decoder="/tmp/model/decoder.onnx",
    joiner="/tmp/model/joiner.onnx",
    num_threads=4,
    sample_rate=16000,
    feature_dim=64,
    decoding_method="greedy_search",
    model_type="nemo_transducer",
)

# Окно 29 с с перекрытием 1 с: длиннее модель не держит контекст, короче — теряет
# границы фраз. Перекрытие даёт возможный повтор последней фразы на стыке, это
# артефакт нарезки, а не дубль в речи.
STEP_SEC = 29
OVERLAP_SEC = 1


def transcribe(path):
    with wave.open(path, "rb") as w:
        rate = w.getframerate()
        total = w.getnframes()
        frames = w.readframes(total)
        channels = w.getnchannels()
    samples = np.frombuffer(frames, dtype=np.int16).astype(np.float32) / 32768.0
    if channels > 1:
        samples = samples.reshape(-1, channels).mean(axis=1)
    step = STEP_SEC * rate
    overlap = OVERLAP_SEC * rate
    parts = []
    windows = 0
    i = 0
    while i < len(samples):
        seg = samples[i : i + step]
        if len(seg) == 0:
            break
        # Хвост короче полсекунды раньше молча выбрасывался — вместе с последней
        # фразой. Пусть лучше модель распознает его хуже, чем не услышит вовсе.
        s = rec.create_stream()
        s.accept_waveform(rate, seg)
        rec.decode_stream(s)
        parts.append(s.result.text)
        windows += 1
        i += step - overlap
    return rate, channels, total / rate, windows, " ".join(parts)


failed = False
for path in sorted(glob.glob(GLOB)):
    try:
        rate, channels, seconds, windows, text = transcribe(path)
        # Шапка с параметрами файла: по ней видно, был ли ресемплинг и сколько
        # окон нарезалось. Без них «фраза пропала» не отличить от «файл был
        # 8 кГц» или «нарезка дала одно окно» (аудит 10.12).
        print(f"=== FILE {path} rate={rate} ch={channels} dur={seconds:.2f}s windows={windows} ===")
        print(text)
    except Exception as error:  # noqa: BLE001
        # Один битый WAV не должен ронять весь набор: помечаем файл и идём
        # дальше, но прогон в целом — неуспешный (иначе дефект снова молчит).
        print(f"=== FILE {path} ===")
        print(f"!!! ERROR {type(error).__name__}: {error}")
        failed = True
    print("=== END FILE ===")

if failed:
    raise SystemExit(1)
PY

# Второй распознаватель, независимый от GigaAM. Нужен именно для смешанных
# фраз: GigaAM русская и на латинском токене внутри предложения срывается, а
# Whisper многоязычный и такой текст держит. Без второго мнения нельзя понять,
# «движок сказал кашу» или «наша мера не расслышала».
python3 - <<'PY' || status=1
import glob
import os
import wave

import numpy as np
from faster_whisper import WhisperModel

GLOB = os.environ.get("STT_GLOB", "diagnostics/stt/wav/*.wav")

model = WhisperModel("small", device="cpu", compute_type="int8")


def read16k(path):
    # Читаем WAV сами: тогда faster-whisper не трогает PyAV, а именно его
    # несовместимая версия роняла прогон 10.12
    # (`open() got an unexpected keyword argument 'metadata_errors'`).
    with wave.open(path, "rb") as w:
        rate = w.getframerate()
        raw = w.readframes(w.getnframes())
        channels = w.getnchannels()
    samples = np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0
    if channels > 1:
        samples = samples.reshape(-1, channels).mean(axis=1)
    if rate != 16000:
        # Ресемплим, а не падаем: телефонный движок пишет 44,1 кГц, и такой WAV
        # для приёмки так же легитимен, как 16 кГц из диктофона.
        import soxr

        samples = soxr.resample(samples, rate, 16000)
    return samples


failed = False
for path in sorted(glob.glob(GLOB)):
    print(f"=== WHISPER {path} ===")
    try:
        segments, _ = model.transcribe(read16k(path), language="ru", beam_size=1, vad_filter=False)
        text = " ".join(s.text.strip() for s in segments).strip()
        print(text)
    except Exception as error:  # noqa: BLE001
        print(f"!!! ERROR {type(error).__name__}: {error}")
        failed = True
    print("=== END WHISPER ===")

if failed:
    raise SystemExit(1)
PY

exit $status
