# Test recordings

Add an audio or video file here, with its language in the name: `talk.fr.mp3` or `talk.en.m4a`. When you push it, the **Try an audio file** workflow transcribes and translates it. Open the run in the **Actions** tab to read the result.

Two are ready to use: `jfk.en.wav` (public domain) and `common-voice.fr.wav` (Mozilla Common Voice, CC0).

```sh
./whispervi samples/jfk.en.wav --lang en
./whispervi samples/common-voice.fr.wav --lang fr
```

This repository is public, so anyone can hear what you add. For private recordings, run `./whispervi` on your own computer instead.
