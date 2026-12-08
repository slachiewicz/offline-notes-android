# Notatki offline

> **Status: early prototype.** The code has not yet run on a device, and
> transcription speed and note quality are unmeasured.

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

## Storage

The recorder writes 16 kHz mono WAV (about 115 MB per hour) so that a recording
cut short by a dead battery is still readable. Once the note is saved, the WAV is
compressed to Opus in OGG at 24 kb/s (about 11 MB per hour), or to AAC in M4A on
a phone without an Opus encoder. With "Usuń nagranie po zrobieniu notatki" the
audio is deleted and only the note and transcript stay. A run that fails keeps
the WAV, so it can be tried again.

A Plaud device cannot be a live source: it stores audio on the device and its
SDK syncs finished files only. Use the phone microphone or a USB-C microphone.

Native code: [whisper.cpp](https://github.com/ggml-org/whisper.cpp) v1.9.6 and
[llama.cpp](https://github.com/ggml-org/llama.cpp) v1.1.1, fetched by CMake at
build time and sharing one copy of ggml.

## Build

Needs JDK 17 or later and the Android SDK; the Android Gradle plugin installs
the NDK and CMake 3.31.6 on first build. The first build also downloads
llama.cpp and whisper.cpp.

```bash
./gradlew assembleDebug
```

Each push to `main` builds a debug APK in GitHub Actions and attaches it to the
run as an artifact.

## Import from Plaud

Export the recording as an audio file in the Plaud app and share it to
"Notatki offline", or use "Importuj nagranie". Plaud's own transcription and
summaries run in Plaud's cloud; this app only needs the audio file.

## Privacy

The app has the INTERNET permission only to download models from Hugging Face.
Recordings, transcripts and notes stay in the app's private storage and leave
the phone only when you share a note yourself.

## Licence

The app is licensed under the [Apache License 2.0](LICENSE).

The models are downloaded at first use and are not part of this repository. They
come under their own terms: Bielik (SpeakLeash) under Apache 2.0, Gemma under the
Gemma Terms of Use, and Whisper (OpenAI) under MIT. whisper.cpp and llama.cpp are
MIT-licensed.

Thanks to [SpeakLeash](https://speakleash.org) for the open Polish Bielik model.
