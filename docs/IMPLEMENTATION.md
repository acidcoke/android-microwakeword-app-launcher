# Implementation status

What is built, how it maps to [PLAN.md](PLAN.md), what was verified and what still needs a real device.

## Verified (in CI-able tests, without a device)

| Check | Result |
|---|---|
| Frontend features vs `pymicro-features` | Identical, value for value |
| Model outputs vs the TFLite Micro Python runtime (`tflite-micro`) | Identical: 7,920 of 7,920 inferences (5 models × 9 clips) |
| Model outputs vs `pymicro-wakeword` (full TFLite) | 98 % identical; the rest differ by up to 14/255 (full TFLite's int8 kernels round differently) |
| Detections vs `pymicro-wakeword` | Identical for every model and clip, no detection on the negatives |
| Every model detects its own phrase in synthetic speech | Yes (`okay_nabu` needs the spelling "Okay Naboo" with this TTS voice) |
| Multi-model streaming, chunk-size independence, cooldown, "Stop" catch-up on activation | `WakeWordEngineTest` |
| Model validation (bad flatbuffer, truncated, bad manifest, noise check) | `ModelValidatorTest` |
| DTW reject set: replays (other volume/noise) ≤ 9.8, other phrases ≥ 13.3, threshold 11.5 | `RejectSetTest` |
| Binding rules: missing binding, uninstalled app, two wake words → same app launches once | `AppLogicTest` |
| Kaldi decision rule (reject / accept / strict) | `PhraseMatcherTest` |
| Resampler, WAV, ring buffer | `AudioUtilTest` |
| Debug and release APKs build (R8, native libs stripped, 16 KB page alignment) | Yes |
| Android lint | No errors |

**Phase 0 note.** The plan's criterion was "within ±1 quantisation step of the Python reference". Against the TFLite
Micro runtime (the one ESPHome and the app use) the match is exact. Against `pymicro-wakeword`, which runs full
TFLite, single outputs can differ by more, but the detections are identical. Both references are stored in
`reference.json`, and the tests check both.

**Not run here:** the Room DAO tests in `core/data` (`DatabaseTest`). They need Robolectric's native runtime jar,
which Maven Central refused to serve in this environment (HTTP 429). Run `./gradlew :core:data:testDebugUnitTest` locally.

## Needs a device (plan Phase 1 test matrix)

Nothing below could be run without a device. The code follows the platform documentation, but each item needs testing:

- **Launch paths** (§5): assistant session (`showSession` → `startAssistantActivity` → trampoline), accessibility
  service, overlay window (Android 15 needs a visible overlay; a 1-px window is used), full-screen notification.
  A blocked background start is not reported by Android, so check that each path really opens the app.
- **Foreground service from the assistant service** on Android 14+: the app starts it in `onReady()`, as HA does.
  If Android refuses, the app shows "tap to resume".
- **Lock screen** (§12.2) with no lock, Smart Lock, face unlock, PIN; screen off; Pixel, Samsung, one more OEM.
- **Microphone sharing with Voice Access** (§12.3) on Android 12/14/15/16, and the Voice Access pause button lookup
  (§12.5): its labels are matched in English (`pause`, `stop listening`, …).
- **Echo cancellation** strength on non-call sources, `VOICE_RECOGNITION` vs `MIC`, Bluetooth SCO / BLE / USB mics.
- **Battery** over 24 h (Phase 4).
- **Real voices**: the golden set is synthetic. Record real positives/negatives and add them to the golden tests.

## Plan coverage

| Plan | Status |
|---|---|
| §3 Architecture | `:app`, `:core:wakeword`, `:core:audio`, `:core:data`, `:core:kaldi`. The frontend runs once per chunk, and every model consumes its features. `:core:intents` is later (command mode). |
| §4.1–4.2 Engine | TFLM via the NDK, vendored from upstream (`scripts/vendor_third_party.sh`), ESPHome's frontend settings and 20-op resolver, resource variables in a separate arena, readable load errors (unsupported op names etc.). |
| §4.3 Detection | Sliding-window mean > cutoff (cutoff/window/cooldown changeable at runtime), 4 s noise warm-up, arbiter (≈300 ms, highest normalised score). See "Deviations". |
| §4.4 Models | ESPHome manifest format; 4 bundled models + internal `stop`. |
| §5 Platform | Default assistant (`VoiceInteractionService`, session, dummy recognition service), foreground service fallback, overlay / accessibility / full-screen paths, `<queries>`, "tap to resume", battery and OEM guidance. |
| §6.1 Direct mode | Many-to-one bindings (unique per wake word), same-app double fire launches once, missing/uninstalled app notifications, app picker with search, "by app" view, `mode` column. |
| §7 False positives | Clip capture (3 s before, 1 s after) and probability trace, "Not me" (notification and history), undo, spoken "Stop", DTW reject set with per-entry thresholds calibrated against true positives, close-to-wake-word warning, "would trigger?" test, export zip with `negatives/`, `positives/`, `metadata.csv`, retention, storage cap, delete all, consent. |
| §7.4 Kaldi | Optional and off by default. Vosk grammar with typed phrases + "spoken as" + `[unk]`, confidence threshold, strict mode, vocabulary check, model list download with MD5 check or zip import. If the model is missing or fails, detections are accepted and a warning is shown. |
| §8 Data | Room entities as planned (cross-ref table + `appliesToAll` instead of a nullable key), settings as one JSON document in DataStore. |
| §12 Accessibility | Feedback channels (sound, vibration, speech, torch flash), screen-reader speech is ignored, Quick Settings tile, accessibility button, home-screen shortcut per binding, Low/Medium/High presets plus Advanced, practice mode, score meter as text. |
| §13 Custom wake words | Files / zip / URL (GitHub blob links rewritten to raw) / "Open with", size limits, manifest checks, trial load, noise check, update in place keeping binding and sensitivity, rename, delete. |
| §14 Audio | `VOICE_RECOGNITION` (or `MIC`), 16 kHz with a 48/44.1 kHz fallback and resampling, preferred device with plug/unplug fallback, SCO routing, AEC, optional noise suppression, AGC forced off, silenced-capture status ("Paused while Voice Access is listening"), ducking during the Stop window, optional media-playing cutoff. |

## Deviations from the plan (and why)

- **No model reset on detection.** HA zeroes the model after a detection and then needs a 100-inference lockout.
  Here the model keeps running on real audio through a 2 s cooldown, and must drop below its cutoff once before it
  can fire again (re-arm). The streaming state stays primed, so a second, real wake word right after the cooldown is not missed.
- **Arbiter latency.** A detection is released at once unless another model in the group is above half its cutoff.
  Only then does it wait for the 300 ms window. This keeps single-word launches as fast as possible.
- **DTW preprocessing.** Background-only frames vary more from frame to frame than two different words do. So each
  window is smoothed (5 frames) and each channel's 40th percentile is subtracted before DTW (see `FeatureDtw`).
  The default threshold (11.5) comes from the synthetic golden set and should be re-checked with real recordings.
- **Echo cancellation is global**, not per wake word. All words share one `AudioRecord`.
- **"Stop" model bundled** without a confirmed licence. Confirm before publishing (see THIRD_PARTY.md).
- **Strings** are inline in Compose (English only). Move them to resources before translating.

## Size

The release APK is about 33 MB for three ABIs. About 28 MB of that is Vosk's native library, which is only used when
the optional speech check is on. An App Bundle (per-ABI split) brings the download to about 14 MB. A build flavour
without `:core:kaldi` would be about 5 MB.
