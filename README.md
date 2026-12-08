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

## Live transcription

With live mode on (the default), the recording is cut at pauses in speech
(chunks of 5 to 20 seconds) and each chunk goes to Whisper small while the
meeting continues; text appears a few seconds after it is spoken. Near-silent
chunks are skipped, because Whisper invents text for silence. When the meeting
ends, the note is written from the live transcript, or, with "popraw
transkrypcję", from a second pass over the whole recording with Whisper turbo.
If the phone cannot keep up, chunks queue and the text catches up after the
recording stops; the WAV file is always complete.

A Plaud device cannot be a live source: it stores audio on the device and its
SDK syncs finished files only. Use the phone microphone or a USB-C microphone.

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
