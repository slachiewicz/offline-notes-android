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
| Polski | Whisper large-v3-turbo (or small), Parakeet TDT 0.6B v3, or tinyasr | Bielik 1.5B v3 Instruct, Q4_0 (0.91 GB) |
| English | Whisper large-v3-turbo (or small), Parakeet TDT 0.6B v3, or tinyasr | Gemma 3 1B Instruct, Q4_K_M (0.81 GB) |

Whisper runs with the chosen language forced, not detected. The Whisper files
are large-v3-turbo Q5_0 (0.57 GB) and small Q5_1 (0.19 GB). A run needs only the
models for its language and mode; the app names the missing ones.

Parakeet TDT 0.6B v3 (NVIDIA, int8 for sherpa-onnx, 0.67 GB in four files) is an
option in the settings, for live text and for files. It detects the language
itself among 25 European ones, adds punctuation, and decodes a chunk in one
encoder pass instead of word by word, so it is faster than Whisper.

Nemotron 3.5 ASR Streaming (NVIDIA, int8 with 560 ms chunks, 0.68 GB) is a choice
for live text only. It is a true streaming model: audio goes in as it is recorded
and text comes out every 0.56 s, with the language forced to the one picked. Its
Polish is weaker than Parakeet's (NVIDIA's FLEURS WER 16.6% against 7.3%), so
"Dokładna transkrypcja po spotkaniu" with Parakeet is a good pairing. The live
model is chosen per language, so Polish can use Parakeet and English Nemotron.

tinyasr (Telegram, int4) is a choice for live text and for files. Its two language
packs, Polish and English, are downloaded together (0.07 GB, against 0.67 GB for
Parakeet). The language is forced to the one picked. On an Apple M1, on 150 Polish
sentences read aloud (FLEURS), it made fewer errors than the Parakeet files used
here (WER 10.5% against 14.3%). On a phone with a Snapdragon SM8850 it transcribed
10 minutes of such sentences in 14 seconds, Parakeet in 34. In English meetings its
author reports more errors than Parakeet's (AMI, 27.7% against 18.3%).

It can leave out stretches of fast talk without a warning, up to about 50 words in
a 51-minute Polish conversation, and it can get large numbers wrong. Live mode needs
far more computation than file mode; its speed and battery use on a phone are
unmeasured.

The note has three parts: a summary, the decisions, and a table of action items
(who, what, by when). The model is told not to invent people, and the app
checks the "who" column: a name that does not occur in the transcript is
flagged above the note. A transcript too long for the model's context is split
into parts, each part gets its own note, and the part notes are merged.

Making the note runs in a foreground service with a notification and a partial
wake lock, so it continues with the screen off or the app closed. Recording
holds a wake lock too, so live transcription keeps up with the screen off.
Android 15 and later stop such a service after six hours; the note is then
cancelled and the recording kept.

The note model is loaded in the background while the recording is transcribed
(or, after a live recording, while its last chunks are), and stays loaded until
the note is done, so a long meeting noted in parts loads it once.

A file is transcribed in windows of about three minutes on one Whisper context.
Each window ends at the quietest 100 ms in its last 10 seconds, so a cut rarely
splits a word, and the end of the text so far is passed on as a prompt. The
decoded audio goes to a temporary file (115 MB per hour), not to memory, so the
length of the meeting does not matter.

## Live transcription

With live mode on (the default), the recording is cut at pauses in speech
(chunks of 3 to 12 seconds) and each chunk goes to the live model (Whisper small
or Parakeet) while the meeting continues; text appears after the pause that ends
its chunk. Near-silent chunks are skipped, because Whisper invents text for
silence. Both are measured against the background level, taken as the 10th
percentile of loudness over the last 30 seconds: a pause is below 2.5 times that
level, and a chunk is kept when at least five frames are above 1.5 times it. In
a meeting with no real silence the background is speech itself, and the single
2.5 bar dropped whole sentences. Nemotron and tinyasr get the audio as it is, with no cuts. When the meeting
ends, the note is written from the live transcript, or, with "popraw
transkrypcję", from a second pass over the whole recording with Whisper turbo.
If the phone cannot keep up, chunks queue and the text catches up after the
recording stops; the WAV file is always complete.

## Storage

The recorder writes 16 kHz mono WAV (about 115 MB per hour) so that a recording
cut short by a dead battery is still readable. Once the note is saved, the WAV is
compressed to Opus in OGG at 24 kb/s (about 11 MB per hour), or to AAC in M4A on
a phone without an Opus encoder. With "Usuń nagranie po zrobieniu notatki" the
audio is deleted and only the note and transcript stay. A run that fails or is
cancelled keeps the WAV. The "Nagrania" list shows every recording kept in the
app, marks WAVs that have no note yet, and can make a note from any of them
again or delete it.

An imported file is read where it is; the app does not copy, compress or delete
it.

A Plaud device cannot be a live source: it stores audio on the device and its
SDK syncs finished files only. Use the phone microphone or a USB-C microphone.

Native code: [whisper.cpp](https://github.com/ggml-org/whisper.cpp) v1.9.6 and
[llama.cpp](https://github.com/ggml-org/llama.cpp) v1.1.1, fetched by CMake at
build time and sharing one copy of ggml. Parakeet runs on
[sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) v2.0.3 (ONNX Runtime), from JitPack.
[tinyasr](https://github.com/dkaraush/tinyasr) is pinned to a commit and built with cargo.

## Build

The app runs on Android 10 or later (API 29), on arm64 phones only.

Needs JDK 17 or later and the Android SDK; the Android Gradle plugin installs
the NDK and CMake 3.31.6 on first build. The first build also downloads
llama.cpp, whisper.cpp and tinyasr.

tinyasr is written in Rust, so the build also needs
[rustup](https://rustup.rs) with the Android target (Homebrew's `rust` has no
Android target):

```bash
rustup target add aarch64-linux-android
```

```bash
./gradlew assembleDebug
```

The native code is built for one CPU generation. The default targets ARMv8.6
with the int8 matrix (`i8mm`) and `bf16` instructions: Snapdragon 8 Gen 1,
Tensor G2, Dimensity 9000 and newer. For older phones, build the portable
variant (ARMv8.2 with `dotprod` and `fp16`, phones from about 2018 on):

```bash
./gradlew assembleDebug -PcpuArch=portable
```

On a phone without the instructions its build needs, the app shows a message
instead of starting the models.

Each push to `main` and each pull request builds a debug APK in GitHub Actions
and attaches it to the run as an artifact.

## Import from Plaud

Export the recording as an audio file in the Plaud app and share it to
"Notatki offline", or use "Importuj nagranie". Plaud's own transcription and
summaries run in Plaud's cloud; this app only needs the audio file.

Any audio file Android can decode works (MP3, M4A, OGG, WAV); it is converted
to 16 kHz mono for Whisper. The app accepts shared files marked as audio, Ogg
or generic binary (`application/octet-stream`), which some apps use for
recordings; a file with no audio track is refused with a message.

## Privacy

The app has the INTERNET permission only to download models from Hugging Face.
Each model file is pinned to a commit and checked against its SHA-256 before
use.
Recordings, transcripts and notes stay in the app's private storage and leave
the phone only when you share a note yourself.

## Licence

The app is licensed under the [Apache License 2.0](LICENSE).

The models are downloaded at first use and are not part of this repository. They
come under their own terms: Bielik (SpeakLeash) under Apache 2.0, Gemma under the
Gemma Terms of Use, Whisper (OpenAI) under MIT, and Parakeet (NVIDIA) under
CC-BY-4.0, Nemotron (NVIDIA) under OpenMDW-1.1, tinyasr (Telegram) under Apache 2.0
with Silero VAD under MIT. whisper.cpp and llama.cpp are MIT-licensed, sherpa-onnx and tinyasr Apache 2.0.

Thanks to [SpeakLeash](https://speakleash.org) for the open Polish Bielik model.
