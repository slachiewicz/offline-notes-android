# Notatki offline

Android app that records a meeting (or imports a recording, for example from a
Plaud device) and writes a meeting note on the phone: summary, decisions and
action items (who, what, by when). Audio, transcript and note never leave the
device; the network is used only to download the models once.

The user picks the meeting language before each recording or import:

| Language | Speech to text | Note model |
|---|---|---|
| Polski | Whisper large-v3-turbo (or small) | Bielik 1.5B v3 Instruct, Q5_K_M (1.14 GB) |
| English | Whisper large-v3-turbo (or small) | Gemma 3 1B Instruct, Q4_K_M (0.81 GB) |

Native code: [whisper.cpp](https://github.com/ggml-org/whisper.cpp) v1.9.6 and
[llama.cpp](https://github.com/ggml-org/llama.cpp) v1.1.1, fetched by CMake at
build time and sharing one copy of ggml.

## Build

Needs the Android SDK with NDK and CMake 3.31.6.

```bash
./gradlew assembleDebug
```

## Import from Plaud

Export the recording as an audio file in the Plaud app and share it to
"Notatki offline", or use "Importuj nagranie". Plaud's own transcription and
summaries run in Plaud's cloud; this app only needs the audio file.

## Licences

Bielik: Apache 2.0. Gemma: Gemma Terms of Use. Whisper: MIT.
