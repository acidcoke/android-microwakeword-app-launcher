# Android microWakeWord App Launcher: Plan

## 1. Goal

An Android app that listens in the background for one or more wake words using
[microWakeWord](https://github.com/OHF-Voice/micro-wake-word) models and launches
a user-selected app when one is detected. Like Home Assistant's Voice Incubator
experiments, the user can:

- configure **several wake words**, each with its own sensitivity and action;
- **flag false positives**, so the same kind of sound is suppressed later;
- route detections through **classical intent matching** (sentence templates),
  so either the wake word itself or a short spoken command after it picks the app.

Everything runs on the device. Nothing needs a network connection or a Home Assistant server.

## 2. User-facing features

| Feature | Description |
|---|---|
| Wake word library | Import microWakeWord models (`.tflite` + ESPHome-style `.json` manifest) from a file or URL; ship 1–2 bundled defaults. |
| Per-wake-word settings | Enabled, probability cutoff, sliding window size, cooldown, and the action to run. |
| Actions | Launch an app (picked from installed launcher apps), or "listen for command" (intent mode, see §6). |
| False-positive handling | "Not me" button on the detection notification and in the history; stores the clip, adds it to a reject set, and can tune the threshold (see §7). |
| Detection history | Time, wake word, peak score, action taken, outcome (launched / rejected / flagged). Clips can be played back. |
| Conditions | Optional: only while charging, only while the screen is on, pause during calls or media playback, quiet hours. |
| Export | Export flagged false positives and true positives as WAV files so the user can retrain the model with the microWakeWord training notebook. |

## 3. Architecture

```
:app            Compose UI, settings, app picker, history, permissions onboarding
:core:data      Room DB + DataStore (wake words, bindings, intents, history, false positives)
:core:audio     AudioRecord capture, ring buffer, VAD gate
:core:wakeword  Feature frontend (JNI) + streaming TFLite inference + detection logic
:core:intents   Template parser + matcher + slot lists (app names)
:core:stt       Speech-to-text adapter (Android SpeechRecognizer on-device / Vosk), intent mode only
```

The runtime flow:

```
AudioRecord (16 kHz, mono, PCM16, VOICE_RECOGNITION)
   └─► RingBuffer (last ~3 s kept for clips)
   └─► MicroFrontend (30 ms window / 10 ms step → 40 features, int8)   ← computed ONCE
         ├─► [optional] microWakeWord VAD model (gate)
         ├─► WakeWordModel #1 (streaming int8 tflite) ─► SlidingWindow ─┐
         ├─► WakeWordModel #2 ...                                       ├─► DetectionArbiter
         └─► WakeWordModel #n ...                                       ┘     │
                                                                              ▼
                                          FalsePositiveFilter ─► IntentRouter ─► ActionExecutor
```

The **foreground service** (`foregroundServiceType="microphone"`) owns the pipeline.
The UI talks to it through a bound interface and a `StateFlow` of live scores, which
can drive a debug meter in settings.

## 4. Wake-word engine (the hard part)

### 4.1 Feature frontend
microWakeWord models are trained on features from the TFLite Micro
*microfrontend* (via `pymicro-features`): 30 ms window, 10 ms step, 40 channels,
noise reduction, PCAN, log scale. **The Android features must match these
bit for bit**, or accuracy collapses.

- Plan: compile the microfrontend C sources
  (`tensorflow/lite/experimental/microfrontend/lib`, the same code
  `pymicro-features` wraps) with the NDK, and expose
  `processSamples(short[]) → byte[40]?` through JNI.
- Quantise the features the way ESPHome does (uint16 → int8 with the model's input scale and zero point).

### 4.2 Inference
Streaming models keep internal state across calls (they use `VAR_HANDLE`,
`READ_VARIABLE` and `ASSIGN_VARIABLE` ops).

**Decision: TFLite Micro compiled with the NDK**, the same approach as the Home Assistant Android app
(see [HA_REFERENCE.md](HA_REFERENCE.md)). Start by vendoring HA's Apache-2.0
`microwakeword` module (CMake + frontend + engine + JNI), then extend it to expose
per-inference probabilities and recent feature frames. Each model's input is
`[1, stride, 40]`, where `stride` is the `feature_step_size` from its manifest
(often 3). The output is a uint8 probability (÷255).

### 4.3 Detection logic (per model)
- Average the last `sliding_window_size` probabilities and fire when the average is ≥ `probability_cutoff`.
- After a detection, apply a cooldown (about 2 s: skip 200 chunks) and call `reset()` on the engine, as HA does.
- Warm up each new engine with about 4 s of seeded low-level noise, as HA does, so the noise filter is primed.
- `DetectionArbiter`: if several models fire within about 300 ms, keep the one
  with the highest normalised score.

### 4.4 Models
- Use the ESPHome manifest format (`wake_word`, `micro.probability_cutoff`,
  `micro.sliding_window_size`, `micro.feature_step_size`), so the many existing
  models (okay_nabu, hey_jarvis, hey_mycroft, community models) import unchanged.
- Check each bundled model's licence before shipping it.

## 5. Android platform constraints

| Constraint | Mitigation |
|---|---|
| Background mic access needs a foreground service (Android 14+: `FOREGROUND_SERVICE_MICROPHONE`, and the service must start while the app is visible). | Start the service from the UI. Show a persistent notification with Pause and "Not me" actions. |
| A microphone foreground service can't be started from `BOOT_COMPLETED` on Android 15+. | After a reboot, show a "tap to resume listening" notification. Document this limitation. |
| **Background activity launch restrictions** (Android 10+) block `startActivity` from a service. | Option A: **"Display over other apps"** (`SYSTEM_ALERT_WINDOW`), which exempts the app. Option B: become the **default assistant** (`VoiceInteractionService`), as HA does; the system keeps the service alive and `showSession()` is always allowed, so a transparent session can launch the target app. Check that the launch from the session works in Phase 1. Fallback: a full-screen-intent notification. |
| Package visibility (Android 11+). | `<queries>` for `ACTION_MAIN`/`CATEGORY_LAUNCHER`, then `getLaunchIntentForPackage()`. Avoid `QUERY_ALL_PACKAGES`. |
| Concurrent capture: other apps (calls, the assistant, recorders) can silence the mic. | Detect silence or `AudioRecordingCallback` and show "paused: mic in use" in the notification. |
| Battery: Doze and OEM app killers. | Foreground service, a battery-optimisation exemption prompt, and a dontkillmyapp.com link in onboarding. |

Suggested minimum SDK: 26. Target SDK: latest.

## 6. Intent matching

Two modes per wake word. The user picks one:

- **Direct mode:** the wake word is bound straight to an app ("hey_jarvis" → Spotify).
  The wake word id acts as the intent name, so the router has a single code path.
- **Command mode:** after the wake word, record up to about 5 s (end on VAD silence),
  run STT, and match the text against templates:

```yaml
intents:
  LaunchApp:
    sentences:
      - "(open|start|launch) [the] {app}"
      - "{app} [please]"
lists:
  app:                       # auto-filled from installed apps + user aliases
    values:
      - in: "spotify|music"
        out: com.spotify.music
```

- The matcher is a small hassil-style template engine: alternatives `(a|b)`, optional
  parts `[x]`, slots `{list}`, and text normalisation (lowercase, strip punctuation,
  numbers to words). For tolerance, add Levenshtein or token-ratio fuzzy matching on slot values,
  with a confidence threshold. It is deterministic, has no ML, and is easy to unit test.
- Users can add aliases ("music" → Spotify) and custom sentences in the UI.
- If nothing matches, play an error earcon and show a toast. This counts as an implicit
  "maybe a false positive" signal in the history.

## 7. False positives

microWakeWord models can't realistically be retrained on the phone, so suppression uses layers:

1. **Capture:** every detection saves the ring buffer (about 2 s before and 1 s after) plus the
   per-frame score trace.
2. **Flag:** "Not me" (notification action, history entry, or "undo" within N seconds
   of a launch) marks the clip as a false positive for that wake word.
3. **Reject set:** for each flagged clip, store the feature matrix around the peak.
   On a new detection, compare its features against the reject set (DTW distance on the
   40-dim feature sequence, which is cheap at about 100 frames). If it is within the distance threshold,
   suppress the detection. This catches repeated sources such as a TV jingle or a song.
4. **Adaptive threshold (optional):** if one wake word collects ≥ N false positives in a week, suggest
   raising its cutoff. Show the scores of the flagged clips so the user can see where the
   cutoff should sit.
5. **Context rules:** "ignore while media is playing on this device" uses
   `AudioManager.isMusicActive`.
6. **Export:** zip of WAV files for retraining the model offline (see §2).

Also store **true positives** (detections that were not undone). They keep the DTW
threshold from suppressing the user's own voice. Calibrate it so that no stored true positive
would have been rejected.

## 8. Data model (Room)

```
WakeWord(id, name, modelPath, manifestJson, cutoff, windowSize, cooldownMs, enabled, mode)
Binding(id, wakeWordId, intentName?, actionType, packageName?, extras?)
IntentTemplate(id, intentName, sentence)
SlotValue(id, listName, phrase, value)          // app aliases
Detection(id, wakeWordId, ts, peakScore, clipPath, transcript?, outcome)
FalsePositive(id, detectionId, wakeWordId, featurePath, ts)
```
Settings such as global conditions and onboarding state go in DataStore.

## 9. Milestones

| Phase | Scope | Done when |
|---|---|---|
| **0 – Spike** | Vendor HA's `microwakeword` module + one bundled model; add a probability callback; replay a WAV in an instrumented test; compare scores against Python `micro-wake-word` | Android scores are within ±1 quantisation step of the Python reference for the same audio |
| **1 – MVP** | Foreground service, one wake word, app picker, launch through `SYSTEM_ALERT_WINDOW`, notification | The phone launches the chosen app from the lock screen or background |
| **2 – Multi wake word** | Shared frontend, N models, arbiter, model import, per-word settings, live score meter | 3 models run together with no extra CPU cost from features (measure it) |
| **3 – False positives** | Ring buffer clips, history, "Not me", DTW reject set, export | A flagged TV clip no longer triggers when replayed |
| **4 – Intent mode** | STT adapter, template engine, aliases UI | "hey jarvis … open maps" launches Maps; matcher unit tests pass |
| **5 – Polish** | Conditions, battery tuning (VAD gating), onboarding, OEM-killer guidance, Play policy text | Battery use over 24 h is measured and documented |

## 10. Testing

- **Golden-audio tests:** a WAV corpus (positive, negative, noisy) is replayed through the full
  pipeline on the JVM or an emulator, and detections are asserted with frame accuracy.
- **Matcher unit tests:** a table of utterances mapped to the intent and slot each should produce.
- **Performance:** CPU per inference and total power draw (Battery Historian) on a low-end device.

## 11. Risks and open questions

- ~~Which runtime to use~~: decided, TFLM via the NDK (proven by the HA app).
- Default assistant vs. overlay permission: which one launches apps more reliably across OEMs (test both in Phase 1).
- Background launch policy keeps tightening. Watch each new Android release.
- Google Play policy for always-on mic apps: needs a prominent disclosure and a justification
  for the foreground service type.
- STT in command mode: on-device `SpeechRecognizer` depends on the device. Vosk is
  consistent but adds about 50 MB per language.
