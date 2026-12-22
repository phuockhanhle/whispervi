# WhisperVi

An Android app that will listen to English or French, show the transcript, and translate it into Vietnamese, entirely on the phone. Target device: Samsung Galaxy S25.

**Status: step 1 of 7.** The app records in the background and measures whether any audio is lost. It does not transcribe or translate yet.

## Why

Live translation usually sends your voice to a server. WhisperVi aims to work in airplane mode, with the screen locked, using under 2 GB of RAM. The current version has no internet permission and saves no audio.

## Planned pipeline

```mermaid
flowchart LR
    A[Microphone<br/>16 kHz mono] --> B[Silero VAD]
    B --> C[Parakeet TDT v3]
    C --> D[Transcript]
    C --> E[Translation model]
    E --> F[Vietnamese]
```

Only the microphone stage exists today.

## Roadmap

- [ ] 1. Background recording: code written, S25 test pending
- [ ] 2. Offline speech recognition
- [ ] 3. Translation model comparison
- [ ] 4. Full pipeline: under 2 GB RAM, p95 latency under 3 s
- [ ] 5. Bilingual screen, history and export
- [ ] 6. One-hour endurance, heat and battery tests
- [ ] 7. Public release

## Install

1. Open the latest successful run in the **Actions** tab and download `whispervi-debug-apk`.
2. Unzip it, copy the APK to your phone and open it.

Or open the project in Android Studio and press Run. Android 11 or later is required.

Each Actions build is signed with a different debug key, so uninstall the old version before installing a new one.

## Background recording test

1. Press **Start**, open another app, then lock the screen for 30 minutes.
2. Reopen WhisperVi and read **Recording check**.

| Result | Pass |
|---|---|
| Captured | 99% or more |
| Time muted | 0:00:00 |
| Mic restarts | 0 |

If it fails, set the app's battery use to **Unrestricted** in Android settings and repeat. Record both results.

### Known limits

- Recording must be started with the app open. Android does not allow starting the microphone from the background.
- During a call, or when another app takes the microphone, Android may send silence. The app shows this as muted.

## Code

| File | Role |
|---|---|
| `RecordingService.kt` | Foreground service, notification, wake lock |
| `MicCapture.kt` | Microphone thread, recovery, mute detection |
| `CaptureStats.kt` | Level and lost-audio measurement, unit tested |
| `MainActivity.kt` | Permissions and screen |
