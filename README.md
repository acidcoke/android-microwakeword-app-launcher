# Wake Word Launcher

An Android app that listens for [microWakeWord](https://github.com/OHF-Voice/micro-wake-word) wake words on the
device and opens the app you bound to each one. Hands-free, also from the lock screen. Nothing leaves the phone.

- Several wake words at once, each bound to an app (many-to-one: several words may open the same app).
- Bundled models: *Okay Nabu*, *Hey Jarvis*, *Hey Mycroft*, *Alexa*, plus the internal *Stop* model. Custom models
  install from files, a zip, a link or "Open with".
- Say **"Stop"** right after an unwanted launch: it returns to the home screen and records a false positive.
- A false-positive list you can edit: captured, recorded, imported and typed entries. Audio entries suppress
  similar sounds (DTW over the frontend features). Typed phrases are checked by an optional Kaldi (Vosk) recogniser.
- Default-assistant integration (listening resumes after a reboot and apps open from the background), a lock-screen
  trampoline, microphone selection with fallback, echo cancellation, conditions, history with clips, export for
  training, practice mode, a Quick Settings tile, home-screen shortcuts, and optional Voice Access control.

The design is in [docs/PLAN.md](docs/PLAN.md). What is implemented, what was verified and what still needs a device
is in [docs/IMPLEMENTATION.md](docs/IMPLEMENTATION.md).

## Building

Requirements: JDK 17+, Android SDK with platform `android-37.1`, NDK `30.0.16248370`, CMake 3.31 (from the SDK).

```bash
./gradlew :app:assembleDebug
```

The APK is in `app/build/outputs/apk/debug/`. Release builds (`assembleRelease`) are minified and need your signing config.

## Tests

```bash
./gradlew testDebugUnitTest
```

The `:core:wakeword` JVM tests build the **real native engine for the host** with the system CMake (same
`CMakeLists.txt` as the Android build) and load it through JNI. They need `cmake`, a C++17 compiler and JNI headers
(a JDK). They check:

- the frontend against `pymicro-features`, value for value;
- every model's output against the TensorFlow Lite Micro Python runtime, **exactly** (7,920 inferences, 5 models × 9 clips);
- detections against `pymicro-wakeword` (full TensorFlow Lite): identical;
- multi-model streaming, chunk-size independence, cooldown, activation catch-up, model validation, DTW thresholds.

The golden clips in `core/wakeword/src/test/resources/golden/` were synthesised with Piper's public-domain LJSpeech
voice. To regenerate them and the reference outputs:

```bash
pip install piper-tts scipy numpy pymicro-wakeword==2.5.0 pymicro-features==2.0.2 tflite-micro
python3 tools/golden/generate_audio.py --voice en_US-ljspeech-medium.onnx --out core/wakeword/src/test/resources/golden
python3 tools/golden/reference.py --models app/src/main/assets/wakeword --audio core/wakeword/src/test/resources/golden
```

## Layout

```
app/              Compose UI, services (assistant + foreground), launching, runtime pipeline, notifications
core/wakeword/    Native engine (TFLM + microfrontend + JNI), detection logic, arbiter, DTW reject set, validation
core/audio/       AudioRecord capture (device selection, AEC, resampling), ring buffer, WAV, decoding
core/data/        Room database + DataStore settings
core/kaldi/       Optional Vosk phrase check and model download
third_party/      Vendored TensorFlow Lite Micro (trimmed), FlatBuffers headers, microfrontend + KissFFT
scripts/          vendor_third_party.sh regenerates third_party/ from pinned upstream versions
tools/golden/     Golden-audio generation and Python reference
```

## Third-party code and models

See [THIRD_PARTY.md](THIRD_PARTY.md).
