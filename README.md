# WhisperVi

Listens to English or French, shows the transcript, and translates it into Vietnamese. Everything runs **on the phone, offline**, even with the screen locked.

> **Status:** version 0.3 is feature-complete and passes automated tests on an Android emulator. It has not been measured on its target phone, the Galaxy S25, yet.

## Features

- Live transcript and Vietnamese translation, with provisional text while you speak
- **Imports audio and video files** (MP3, M4A, WAV, MP4 and more), chosen in the app or shared from another one
- Keeps recording when the screen is locked or another app is open
- Saves text line by line, so a crash loses at most one sentence
- Optional audio recording, off by default
- Searchable history, sharing, and text or WAV export
- Works in airplane mode after one 1.2 GB download
- Built-in self-test that measures speed, memory, battery and heat on your phone

## How it works

```mermaid
flowchart LR
    A[Microphone<br/>16 kHz mono] --> B[Silero VAD<br/>finds speech]
    B --> C[Parakeet TDT v3<br/>INT8]
    C --> D[Transcript]
    C --> E[NLLB-200 600M<br/>INT8]
    E --> F[Vietnamese]
```

- **Recognition and translation run on separate threads**, so a slow translation never delays the transcript.
- **The audio queue is limited to one minute.** If the phone falls behind, the app says how much was skipped instead of filling the memory.
- **The translator is trimmed for this job.** Its decoder only scores word pieces used in Vietnamese, about a tenth of the original 256,000. In testing this cost under one chrF point.

Parakeet had a word error rate of 5.7% in English and 6.1% in French. See the [full comparison](docs/benchmarks.md), including why MarianMT and Hy-MT3 were not chosen.

## Install

Download the APK from [Releases](https://github.com/phuockhanhle/whispervi/releases) on an Android 11+ phone and open it. Start the model download on Wi-Fi.

Development builds are in the [Build workflow](https://github.com/phuockhanhle/whispervi/actions/workflows/build.yml): open the latest run and download `whispervi-debug-apk`.

## Try it on your computer

The CLI runs the same pipeline as the app. It needs Java 17+, and [ffmpeg](https://ffmpeg.org) for anything other than 16-bit WAV.

```sh
git clone https://github.com/phuockhanhle/whispervi && cd whispervi
./whispervi samples/jfk.en.wav --lang en
./whispervi talk.mp3 --lang fr
./whispervi --text "Good morning, everyone." --lang en
```

```
[0:00:00] Ne vous demandez pas ce que votre pays peut faire pour vous. Demandez-vous plutôt ce que vous pouvez faire pour lui.
          Bạn đừng tự hỏi đất nước của bạn có thể làm gì cho bạn. Thay vào đó, hãy tự hỏi mình có thể làm gì cho anh ta.
```

| Option | Effect |
|---|---|
| `--out result.txt` | Also save the result |
| `--realtime` | Play the file at normal speed and report the delay |
| `--lines file.txt` | Translate each line of a text file |

On Windows, use `whispervi.bat`. No computer? Add a recording to [`samples/`](samples) and GitHub runs it for you.

## Measure your phone

Open **Details** and choose **2 min** or **30 min** under Self-test. The app plays built-in speech into the real pipeline at normal speed, so the microphone is not needed and you can lock the screen. The report can be shared as text and contains no personal data.

## Known limits

- Recording must be started with the app open. Android does not allow starting the microphone from the background.
- During a call, or when another app takes the microphone, Android may send silence. The app shows this as muted.
- Each sentence is translated alone, so pronouns can be wrong. In the example above, "lui" means the country, but became "anh ta" (him).
- Samsung may stop long recordings. If so, set the app's battery use to **Unrestricted**.

## Code

| Folder | Contents |
|---|---|
| `core` | Pipeline, tokenizer, beam search, storage and downloads. Plain Kotlin, shared by both apps |
| `app` | Android app. `WorkService` keeps a `Work` alive in the background: `TranscriptionWork` (microphone or file) or `SelfTestWork` |
| `cli` | Command-line tool |
| `tools` | Model conversion and comparison, in Python |

## Models and licences

| Model | Licence |
|---|---|
| [NVIDIA Parakeet TDT 0.6B v3](https://huggingface.co/nvidia/parakeet-tdt-0.6b-v3) | CC-BY-4.0 |
| [Meta NLLB-200 distilled 600M](https://huggingface.co/facebook/nllb-200-distilled-600M) | CC-BY-NC-4.0, **non-commercial only** |
| [Silero VAD](https://github.com/snakers4/silero-vad) | MIT |

The self-test and samples use a public-domain recording of President Kennedy and three CC0 clips from [Mozilla Common Voice](https://commonvoice.mozilla.org).

Speech models run on [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx), and translation on [ONNX Runtime](https://onnxruntime.ai).
