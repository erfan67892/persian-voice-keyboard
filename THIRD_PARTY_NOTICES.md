# Third-Party Notices

## TinyASR (library & models)
- Repository: https://github.com/dkaraush/tinyasr
- Models: https://huggingface.co/TelegramMessenger/TinyASR
- License: **GNU General Public License v3.0 or later (GPL-3.0-or-later)**
- Models were trained primarily on **YODAS v3** (ESPnet, CC BY 3.0). See the HuggingFace model card for per-source dataset attribution.
- Because this application links against TinyASR (`GPL-3.0-or-later`), distributing the compiled APK requires making the corresponding source code available under GPL-3.0-compatible terms.

## Silero VAD
- Used for voice activity detection (`silero_vad.onnx`).
- License: **MIT License**.

## FrequencyWords (word suggestion dictionaries)
- Source: https://github.com/hermitdave/FrequencyWords (2018 OpenSubtitles Persian & English 50k lists, cleaned and normalized).
- License: **Creative Commons Attribution-ShareAlike 4.0 International (CC BY-SA 4.0)**.
- Files included: `app/src/main/assets/fa_words.tsv` and `app/src/main/assets/en_words.tsv`.
