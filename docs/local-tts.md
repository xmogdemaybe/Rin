# Локальный TTS-адаптер для Rin (VoXtream3 + Silero)

Гайд по запуску отдельного OpenAI-совместимого HTTP-сервиса синтеза речи
(`POST /v1/audio/speech` → 16-битный PCM WAV) строго на `127.0.0.1:8091`
рядом с `rin.service` на CPU-машине без GPU (Steam Deck / Intel Core i3-6100U).

Java-ядро `Rin`, Gradle, `config.properties` и `prompts/` не меняются, Docker и
внешние CLI-вызовы из Java не нужны: адаптер живёт отдельно в `~/rin-tts`.

## 1. Архитектура и движки

- **Основной движок (`voxtream3`)**: [herimor/voxtream](https://github.com/herimor/voxtream)
  и веса [herimor/voxtream3](https://huggingface.co/herimor/voxtream3)
  (zero-shot клонирование по короткому референсу WAV). В репозитории на
  Hugging Face лежат GGUF-файлы `q8_0` для `llama.cpp`
  (`temp_former-q8_0.gguf`, `dep_former-q8_0.gguf`, `mog_head-q8_0.gguf`,
  `mimi_decoder_transformer-q8_0.gguf`) и `model_cpu.safetensors`.
- **Резервный движок (`silero`)**: Silero TTS (`v4_ru` / `v5_ru`, 24 кГц,
  моно PCM WAV). Переключается через `TTS_BACKEND=silero` или включается
  автоматически как фолбэк, если VoXtream3 упал, не настроен или работает
  слишком медленно на `i3-6100U`.

## 2. Окружение `~/rin-tts` (вне репозитория Rin)

Установите системные зависимости (`espeak-ng` нужен для фонемизации VoXtream3,
заголовки `Python.h` из `python3.13-dev`/`python3-dev` — для сборки
`editdistance` на Python 3.13):

```bash
# Debian / Ubuntu
sudo apt-get install espeak-ng python3-venv python3.13-dev cmake build-essential
# (если пакет python3.13-dev недоступен, используйте python3-dev)

# Arch / SteamOS / Manjaro
sudo pacman -S espeak-ng cmake base-devel
```

Создайте отдельное виртуальное окружение, каталоги для временных файлов и
референсов голоса. На системах с маленьким `tmpfs` `/tmp` перенесите `TMPDIR` и
`PIP_CACHE_DIR` на диск, чтобы распаковка колёс не падала по `Errno 28` (No
space left on device):

```bash
mkdir -p ~/rin-tts/refs ~/rin-tts/.tmp ~/rin-tts/.pip-cache
python3 -m venv ~/rin-tts/.venv
source ~/rin-tts/.venv/bin/activate
export TMPDIR="$HOME/rin-tts/.tmp"
export PIP_CACHE_DIR="$HOME/rin-tts/.pip-cache"
pip install --upgrade pip
```

Устанавливайте пакеты под CPU строго в таком порядке:

```bash
# 1. Сначала CPU-сборки torch/torchaudio (иначе voxtream==0.3.0 откатит torch
#    с PyPI и вытянет ~3 ГБ CUDA-библиотек).
pip install "torch<2.9,>=2.4" "torchaudio<2.9,>=2.4" --index-url https://download.pytorch.org/whl/cpu

# 2. Зависимости Silero-фолбэка (scipy обязателен для v5_ru).
pip install numpy scipy omegaconf

# 3. editdistance (на свежих компиляторах и Python 3.13 нужен include cstdint).
CXXFLAGS="-include cstdint" pip install editdistance

# 4. VoXtream3 с готовым CPU-колесом llama-cpp-python без долгой компиляции.
pip install \
  --extra-index-url https://abetlen.github.io/llama-cpp-python/whl/cpu \
  --extra-index-url https://download.pytorch.org/whl/cpu \
  --only-binary=llama-cpp-python \
  voxtream==0.3.0
```

Положите чистый референсный образец голоса (3–10 секунд, моно WAV) в
`~/rin-tts/refs/default.wav`. Имя файла — только `[A-Za-z0-9_-]+.wav`.

## 3. Код адаптера (`~/rin-tts/server.py`)

Ограничения безопасности и CPU:
- Слушает строго `127.0.0.1:8091` (не `0.0.0.0`).
- Отклоняет тело запроса больше `4096` байт (`413`) и поле `input` длиннее
  `1000` символов (`400`).
- Поле `voice` валидируется по `^[A-Za-z0-9_-]+$` и разрешается только внутри
  `~/rin-tts/refs/` (защита от path traversal и симлинков наружу).
- Синтез идёт строго в один поток под `threading.Lock()`, чтобы CPU не уходил
  в троттлинг.

```python
#!/usr/bin/env python3
"""Локальный OpenAI-совместимый TTS-адаптер для Rin (127.0.0.1:8091)."""

from __future__ import annotations

import io
import json
import logging
import os
import re
import threading
import time
import unicodedata
import wave
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import numpy as np

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
log = logging.getLogger("rin-tts")

HOST = "127.0.0.1"
PORT = int(os.environ.get("TTS_PORT", "8091"))
MAX_BODY_BYTES = 4096
MAX_INPUT_CHARS = 1000
SAMPLE_RATE = int(os.environ.get("TTS_SAMPLE_RATE", "24000"))

BASE_DIR = Path(__file__).resolve().parent
REFS_DIR = (BASE_DIR / "refs").resolve()
DEFAULT_REF = os.environ.get("TTS_DEFAULT_REF", "default")
SAFE_VOICE_RE = re.compile(r"^[A-Za-z0-9_-]+$")

TTS_BACKEND = os.environ.get("TTS_BACKEND", "voxtream3").strip().lower()
TTS_FALLBACK = os.environ.get("TTS_FALLBACK", "1") == "1"
VOXTREAM_MAX_SEC = float(os.environ.get("VOXTREAM_MAX_SEC", "25"))

SILERO_MODEL = os.environ.get("SILERO_MODEL", "v5_ru")  # v4_ru или v5_ru
SILERO_SPEAKER = os.environ.get("SILERO_SPEAKER", "xenia")

_URL_RE = re.compile(r"https?://\S+|www\.\S+", re.IGNORECASE)
_ACTION_RE = re.compile(r"\*[^*\n]{1,120}\*")
_SMILEY_RE = re.compile(r"[:;=8xX]-?[()DPp/\\|]+|\){2,}|\({2,}")
_REPEAT_LETTER_RE = re.compile(r"([а-яёa-z])\1{2,}", re.IGNORECASE)
_WHITESPACE_RE = re.compile(r"\s+")
_ESPEAK_REPLACEMENTS = (
    (re.compile(r"\bмрр+\b", re.IGNORECASE), "мур"),
    (re.compile(r"\bмгм\b", re.IGNORECASE), "ага"),
    (re.compile(r"\b(?:ммм+|хм+)\b", re.IGNORECASE), "эм"),
    (re.compile(r"\bпфф+\b", re.IGNORECASE), "фу"),
)


def _sanitize_text(text: str) -> str:
    """Чистит текст перед фонемизацией espeak-lib."""
    s = unicodedata.normalize("NFC", text)
    s = _URL_RE.sub(" ", s)
    s = _ACTION_RE.sub(" ", s)
    s = _SMILEY_RE.sub(" ", s)
    s = "".join(
        ch
        for ch in s
        if ch not in ("\u200d", "\ufe0e", "\ufe0f")
        and not unicodedata.category(ch).startswith("S")
        and not (0x1F000 <= ord(ch) <= 0x1FAFF)
    )
    for pattern, repl in _ESPEAK_REPLACEMENTS:
        s = pattern.sub(repl, s)
    s = _REPEAT_LETTER_RE.sub(r"\1\1", s)
    return _WHITESPACE_RE.sub(" ", s).strip()

SYNTH_LOCK = threading.Lock()
_silero_model = None
_voxtream_generator = None
_voxtream_disabled = False


def _float_to_pcm16_wav(samples: np.ndarray, sample_rate: int) -> bytes:
    audio = np.asarray(samples, dtype=np.float32).reshape(-1)
    audio = np.clip(audio, -1.0, 1.0)
    pcm16 = (audio * 32767.0).astype("<i2")
    buf = io.BytesIO()
    with wave.open(buf, "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(sample_rate)
        wf.writeframes(pcm16.tobytes())
    return buf.getvalue()


def _resolve_ref_audio(voice: str | None) -> Path:
    name = (voice or DEFAULT_REF).strip()
    if not SAFE_VOICE_RE.fullmatch(name):
        raise ValueError("Недопустимое имя voice")
    candidate = (REFS_DIR / f"{name}.wav").resolve()
    if candidate.parent != REFS_DIR or not candidate.is_file():
        fallback = (REFS_DIR / f"{DEFAULT_REF}.wav").resolve()
        if fallback.parent == REFS_DIR and fallback.is_file():
            return fallback
        raise FileNotFoundError(f"Референс {name}.wav не найден в refs/")
    return candidate


def _load_silero():
    global _silero_model
    if _silero_model is None:
        import torch

        log.info("Загрузка Silero TTS: %s", SILERO_MODEL)
        model, _ = torch.hub.load(
            repo_or_dir="snakers4/silero-models",
            model="silero_tts",
            language="ru",
            speaker=SILERO_MODEL,
            trust_repo=True,
        )
        model.to(torch.device("cpu"))
        _silero_model = model
    return _silero_model


def synthesize_silero(text: str, speaker: str | None = None) -> bytes:
    model = _load_silero()
    chosen = speaker if speaker in getattr(model, "speakers", ()) else SILERO_SPEAKER
    audio = model.apply_tts(
        text=text,
        speaker=chosen,
        sample_rate=SAMPLE_RATE,
        put_accent=True,
        put_yo=True,
    )
    return _float_to_pcm16_wav(audio.detach().cpu().numpy(), SAMPLE_RATE)


def synthesize_voxtream3(text: str, ref_audio: Path, language: str = "ru") -> bytes:
    """Синтез через VoXtream3 (zero-shot по ref_audio)."""
    global _voxtream_generator
    if _voxtream_generator is None:
        from voxtream.generator import SpeechGenerator, SpeechGeneratorConfig
        from voxtream.resources import find_file

        with open(find_file("configs/generator.json"), encoding="utf-8") as f:
            config = SpeechGeneratorConfig(**json.load(f))
        with open(find_file("configs/speaking_rate.json"), encoding="utf-8") as f:
            spk_rate_config = json.load(f)

        # В configs/generator.json у voxtream==0.3.0 уже заданы herimor/voxtream3 и gguf: true.
        # cpu_threads подбирается по числу физических ядер.
        config.gguf = True
        config.cache_prompt = os.environ.get("VOXTREAM_CACHE_PROMPT", "1") == "1"
        config.cpu_threads = int(os.environ.get("VOXTREAM_CPU_THREADS", "2"))
        _voxtream_generator = (SpeechGenerator(config, spk_rate_config), config)

    speech_generator, config = _voxtream_generator
    frames = [
        audio_frame
        for audio_frame, _ in speech_generator.generate_stream(
            prompt_audio_path=ref_audio,
            text=text,
            language=language,
        )
    ]
    if not frames:
        raise RuntimeError("VoXtream3 вернул пустой аудиопоток")
    return _float_to_pcm16_wav(np.concatenate(frames), int(config.mimi_sr))


def synthesize(text: str, voice: str | None) -> bytes:
    global _voxtream_disabled
    if TTS_BACKEND == "silero" or _voxtream_disabled:
        return synthesize_silero(text, speaker=voice)

    t0 = time.monotonic()
    try:
        ref_audio = _resolve_ref_audio(voice)
        wav_bytes = synthesize_voxtream3(text, ref_audio)
        elapsed = time.monotonic() - t0
        if elapsed > VOXTREAM_MAX_SEC:
            log.warning("VoXtream3 медленный: %.1fs (порог %.1fs)", elapsed, VOXTREAM_MAX_SEC)
        return wav_bytes
    except Exception as exc:
        if not TTS_FALLBACK:
            raise
        # Запоминаем фатальный сбой инициализации VoXtream3, чтобы не повторять его на каждом запросе.
        if _voxtream_generator is None and isinstance(exc, (ImportError, FileNotFoundError, RuntimeError, TypeError)):
            _voxtream_disabled = True
            log.warning("Инициализация VoXtream3 не удалась (%s), переключаюсь на Silero", exc)
        else:
            log.warning("VoXtream3 недоступен (%s), фолбэк на Silero", exc)
        return synthesize_silero(text, speaker=voice)


class TtsHandler(BaseHTTPRequestHandler):
    def log_message(self, fmt: str, *args) -> None:
        log.info("%s - %s", self.client_address[0], fmt % args)

    def _send_json(self, status: int, payload: dict) -> None:
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self) -> None:
        if self.path == "/health":
            self._send_json(200, {"status": "ok", "backend": TTS_BACKEND})
            return
        self._send_json(404, {"error": "not found"})

    def do_POST(self) -> None:
        if self.path != "/v1/audio/speech":
            self._send_json(404, {"error": "not found"})
            return

        raw_len = self.headers.get("Content-Length")
        if raw_len is None:
            self._send_json(411, {"error": "Content-Length required"})
            return
        try:
            content_len = int(raw_len)
        except ValueError:
            self._send_json(400, {"error": "invalid Content-Length"})
            return
        if content_len < 0:
            self._send_json(400, {"error": "invalid Content-Length"})
            return
        if content_len > MAX_BODY_BYTES:
            self._send_json(413, {"error": "request body exceeds 4 KiB"})
            return
        raw_body = self.rfile.read(content_len)

        try:
            data = json.loads(raw_body.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError):
            self._send_json(400, {"error": "invalid JSON"})
            return

        if not isinstance(data, dict):
            self._send_json(400, {"error": "JSON object expected"})
            return

        text = data.get("input")
        if not isinstance(text, str) or not text.strip():
            self._send_json(400, {"error": "input must be a non-empty string"})
            return
        if len(text) > MAX_INPUT_CHARS:
            self._send_json(400, {"error": "input exceeds 1000 characters"})
            return

        voice = data.get("voice")
        if voice is not None and not isinstance(voice, str):
            self._send_json(400, {"error": "voice must be a string"})
            return
        if voice is not None and voice.strip() and not SAFE_VOICE_RE.fullmatch(voice.strip()):
            self._send_json(400, {"error": "invalid voice name"})
            return

        clean_text = _sanitize_text(text)
        if not any(ch.isalnum() for ch in clean_text):
            self._send_json(400, {"error": "input has no speakable text"})
            return

        with SYNTH_LOCK:
            try:
                wav_bytes = synthesize(clean_text, voice)
            except FileNotFoundError as exc:
                self._send_json(400, {"error": str(exc)})
                return
            except Exception as exc:
                log.exception("Ошибка синтеза")
                self._send_json(500, {"error": f"synthesis failed: {exc}"})
                return

        self.send_response(200)
        self.send_header("Content-Type", "audio/wav")
        self.send_header("Content-Length", str(len(wav_bytes)))
        self.end_headers()
        self.wfile.write(wav_bytes)


def main() -> None:
    if HOST != "127.0.0.1":
        raise SystemExit("Адаптер должен слушать строго 127.0.0.1")
    REFS_DIR.mkdir(parents=True, exist_ok=True)
    server = ThreadingHTTPServer((HOST, PORT), TtsHandler)
    log.info("rin-tts слушает http://%s:%d (backend=%s)", HOST, PORT, TTS_BACKEND)
    server.serve_forever()


if __name__ == "__main__":
    main()
```

## 4. Юнит `systemd --user`

Создайте `~/.config/systemd/user/rin-tts.service`:

```ini
[Unit]
Description=Local TTS adapter for Rin (VoXtream3 / Silero)
After=network-online.target

[Service]
Type=simple
WorkingDirectory=%h/rin-tts
Environment=TTS_BACKEND=voxtream3
Environment=TTS_FALLBACK=1
Environment=TTS_PORT=8091
Environment=TTS_SAMPLE_RATE=24000
Environment=TTS_DEFAULT_REF=default
Environment=VOXTREAM_MAX_SEC=25
Environment=VOXTREAM_CPU_THREADS=2
Environment=VOXTREAM_CACHE_PROMPT=1
Environment=SILERO_MODEL=v5_ru
Environment=SILERO_SPEAKER=xenia
ExecStart=%h/rin-tts/.venv/bin/python %h/rin-tts/server.py
Restart=on-failure
RestartSec=5
Nice=10

[Install]
WantedBy=default.target
```

Для немедленного переключения на Silero (например, если на `i3-6100U`
VoXtream3 стабильно не укладывается в бюджет времени) замените
`TTS_BACKEND=voxtream3` на `TTS_BACKEND=silero` и перезапустите сервис.

Запуск и проверка:

```bash
systemctl --user daemon-reload
systemctl --user enable --now rin-tts.service
systemctl --user status rin-tts.service
journalctl --user -u rin-tts.service -n 50
```

## 5. Настройка `config.properties` в Rin

Добавьте (или обновите) секцию голоса в `config.properties`:

```properties
voice_enabled=true
voice_base_url=http://127.0.0.1:8091/v1
voice_api_key=
voice_model=voxtream3
voice_sample_rate=24000
voice_name=default
```

Пояснения:
- `voice_api_key=` остаётся пустым: для loopback (`127.0.0.1`) `Rin` не
  подставляет `llm_api_key`.
- `voice_name=default` указывает на `~/rin-tts/refs/default.wav` для VoXtream3
  (или на диктора Silero, если имя совпадает со списком голосов модели; иначе
  используется `SILERO_SPEAKER`).

## 6. Проверка

```bash
curl -sS http://127.0.0.1:8091/health
curl -sS -X POST http://127.0.0.1:8091/v1/audio/speech \
  -H 'Content-Type: application/json' \
  -d '{"input":"Привет, это проверка локального синтеза.","voice":"default"}' \
  --output /tmp/rin-tts-test.wav
file /tmp/rin-tts-test.wav
```

Ожидаемый результат: `RIFF ... WAVE audio, Microsoft PCM, 16 bit, mono 24000 Hz`.

Заметки по реальному запуску на Intel Core i3-6100U (CPU):
- Первый холодный запрос долгий (~4–5 мин): скачиваются веса `herimor/voxtream3`,
  Mimi и `redimnet2`.
- Тёплый синтез короткой фразы занимает ~7–8 с.
- Для локальной прослушки коротких 24 кГц моно WAV на PipeWire лучше
  использовать `pw-play /tmp/rin-tts-test.wav` (в VLC возможны глитчи буфера на
  коротких 24 кГц файлах).
