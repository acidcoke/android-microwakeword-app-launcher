# Android microWakeWord App Launcher: Plan

## 1. Goal

An Android app that listens in the background for one or more wake words using
[microWakeWord](https://github.com/OHF-Voice/micro-wake-word) models and launches
a user-selected app when one is detected. Like Home Assistant's Voice Incubator
experiments, the user can:

- configure **several wake words**, each with its own sensitivity and action;
- **flag false positives**, so the same kind of sound is suppressed later;
- map each wake word straight to an app (**direct mode**). This is the only mode in v1.
  A spoken-command mode with classical intent matching ("hey jarvis … open maps")
  is planned for later (see §6).

Everything runs on the device. Nothing needs a network connection or a Home Assistant server.

## 2. User-facing features

| Feature | Description |
|---|---|
| Wake word library | Bundled models (okay_nabu, hey_jarvis, hey_mycroft) **plus custom wake words** installed by the user (see §13). |
| Per-wake-word settings | Enabled, probability cutoff, sliding window size, cooldown, and the action to run. |
| Actions | v1: launch an app picked from the installed launcher apps (direct mode). Later: "listen for command" (§6). |
| False-positive handling | An editable **false-positive list** in settings: captured from "Not me" / undo / "Stop", recorded, imported or typed by the user (see §7.2). |
| Detection history | Time, wake word, peak score, action taken, outcome (launched / rejected / flagged). Clips can be played back. |
| Microphone | Selectable input: built-in, wired/USB, Bluetooth headset, with automatic fallback (see §14.1). |
| Conditions | Optional: only while charging, only while the screen is on, pause during calls, quiet hours. Wake words **stay active while media plays** (echo cancellation, §14.2). |
| Export | False-positive recordings are **kept** (§7.3) and exported, together with true positives, as WAV files for improving custom models with the microWakeWord training notebook. |

## 3. Architecture

```
:app            Compose UI, settings, app picker, history, permissions onboarding
:core:data      Room DB + DataStore (wake words, bindings, intents, history, false positives)
:core:audio     AudioRecord capture, mic selection, echo cancellation, ring buffer, VAD gate
:core:wakeword  Feature frontend (JNI) + streaming TFLite inference + detection logic
:core:intents   (later) Template parser + matcher + slot lists (app names)
:core:kaldi     Vosk (Kaldi) grammar recogniser: optional typed false-positive phrase check (§7.4); later used for command mode
```

The runtime flow:

```
AudioRecord (16 kHz, mono, PCM16, VOICE_RECOGNITION, preferred device, AcousticEchoCanceler)
   └─► RingBuffer (last ~3 s kept for clips)
   └─► MicroFrontend (30 ms window / 10 ms step → 40 features, int8)   ← computed ONCE
         ├─► [optional] microWakeWord VAD model (gate)
         ├─► WakeWordModel #1 (streaming int8 tflite) ─► SlidingWindow ─┐
         ├─► WakeWordModel #2 ...                                       ├─► DetectionArbiter
         └─► WakeWordModel #n ...                                       ┘     │
                                                                              ▼
                                          FalsePositiveFilter ─► BindingResolver ─► AppLauncher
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
  with the highest normalised score. If we ever listen on two mics at once, break ties by how far the
  wake word stands above the background (90th minus 10th percentile of 20 ms frame levels, in dB), as the
  Voice Incubator chooses between satellites (`voice_incubator/arbitration.py`).

### 4.4 Models
- Use the ESPHome manifest format (`wake_word`, `micro.probability_cutoff`,
  `micro.sliding_window_size`, `micro.feature_step_size`), so the many existing
  models (okay_nabu, hey_jarvis, hey_mycroft, community models) import unchanged.
- Check each bundled model's licence before shipping it.
- **Per-word defaults for the bundled models.** The words are not equally prone to false wakes. The Voice Incubator measured
  false wakes per hour at cutoff 0.2 on 12 h of speech and music: okay_nabu 0.25, hey_jarvis 2.6, hey_mycroft 16.7
  (at 0.5: hey_jarvis 0.8, hey_mycroft 5.1). The Low / Medium / High presets (§12.4) are therefore set per word from
  these figures, not shared. Their own defaults are 0.4, 0.5 and 0.7, chosen with a second check behind them, so ours
  (without one by default) sit somewhat higher. Confirm on our golden set.
- **Near-miss phrases shipped with them:** the Voice Incubator's `wake.yaml` (Apache-2.0) lists measured near-miss phrases for
  each bundled word (okay_nabu: "okay now", "okay about", "okay bamboo", …; hey_jarvis: 38, such as "hey travis", "hey janice",
  "hey chavez"; hey_mycroft: "hey microsoft", "hey microphone", …) plus pronunciations ("mycroft" said three ways). They
  pre-fill the typed false-positive list of each bundled word (§7.4), switched off until verification is turned on.
  Attribute them in THIRD_PARTY.md.

## 5. Android platform constraints

| Constraint | Mitigation |
|---|---|
| Background mic access needs a foreground service (Android 14+: `FOREGROUND_SERVICE_MICROPHONE`, and the service must start while the app is visible). | Start the service from the UI. Show a persistent notification with Pause and "Not me" actions. |
| A microphone foreground service can't be started from `BOOT_COMPLETED` on Android 15+. | **Hands-free is a must**, so the primary path is the **default assistant** role: the system binds the `VoiceInteractionService` by itself after boot and user unlock, and starts listening from `onReady()` (HA does this). A "tap to resume" notification is only the fallback for users who don't grant the role. |
| **Background activity launch restrictions** (Android 10+) block `startActivity` from a service. | **Primary: default assistant** (`VoiceInteractionService`, as HA does). On detection, `showSession()` opens an invisible session that launches the target app. Secondary: **"Display over other apps"** (`SYSTEM_ALERT_WINDOW`) for users who keep another assistant. Fallback: a full-screen-intent notification. Phase 1 must prove the launch from the session works. |
| Package visibility (Android 11+). | `<queries>` for `ACTION_MAIN`/`CATEGORY_LAUNCHER`, then `getLaunchIntentForPackage()`. Avoid `QUERY_ALL_PACKAGES`. |
| Concurrent capture: other apps (calls, Voice Access, recorders) can silence the mic. | See §12.3. Never use a privacy-sensitive source or `setPrivacySensitive(true)`. Register `AudioRecordingCallback`, check `isClientSilenced()`, and show the status. **Yield, never fight:** don't restart capture just to become the most recent recorder, because that could silence Voice Access. |
| Battery: Doze and OEM app killers. | Foreground service, a battery-optimisation exemption prompt, and a dontkillmyapp.com link in onboarding. |

Suggested minimum SDK: 26. Target SDK: latest.

## 6. Wake word → app mapping

### 6.1 v1: direct mode (in scope)
Each wake word is bound straight to one app ("hey_jarvis" → Spotify). The mapping is
**many-to-one**: one or several wake words can be enabled at once, and each can open its own app or share an app
with other wake words.

| Example | Wake words → app |
|---|---|
| One word, one app | `okay_nabu` → Spotify |
| Several words, different apps | `okay_nabu` → Spotify, `hey_jarvis` → Maps |
| Several words, same app | `okay_nabu` → Spotify, `hey_mycroft` → Spotify |
| Mixed groups | `okay_nabu` + `hey_mycroft` → Spotify, `hey_jarvis` + `alexa` → Maps |

- Exactly **one app per wake word** (unique index on `Binding.wakeWordId`). The same
  `packageName` can appear in any number of bindings.
- If two wake words that open the **same app** fire within the arbiter window (§4.3),
  launch the app only once.
- Settings UI: a wake word list, where each row has an on/off switch, the bound app, and a sensitivity
  setting. Below it is an optional "by app" view that groups wake words under each app.

- `BindingResolver` looks up the `Binding` for the detected wake word id. If the binding
  is missing or the app was uninstalled, show a notification instead of failing silently.
- `AppLauncher` calls `getLaunchIntentForPackage(pkg)` and adds `FLAG_ACTIVITY_NEW_TASK`, then
  launches through whichever background-launch path is chosen (§5).
- App picker: a list of `ACTION_MAIN`/`CATEGORY_LAUNCHER` activities with icon and label,
  plus search. A `PACKAGE_REMOVED` receiver flags bindings that no longer resolve.
- No STT and no extra audio capture after the wake word: the mic stays with the
  wake word engine, and latency is only the detection plus the app launch.
- Keep a `mode` column on `WakeWord` (always `DIRECT` in v1) so command mode can be added
  later without a destructive migration.

### 6.2 Later: command mode (out of scope for v1)
After the wake word, record up to about 5 s (end on VAD silence),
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
- Open questions for later: STT engine (on-device `SpeechRecognizer` depends on the device;
  Vosk is consistent but adds about 50 MB per language) and handing the mic over from the
  wake word engine to STT.

## 7. False positives

microWakeWord models can't realistically be retrained on the phone, so suppression uses layers:

1. **Capture:** every detection saves the ring buffer (about 2 s before and 1 s after) plus the
   per-frame score trace.
2. **Flag:** "Not me" (notification action, history entry, "undo" within N seconds
   of a launch, or the spoken **"Stop"** word, see §7.1) marks the clip as a false positive for that wake word.
3. **Reject set:** for each flagged clip, store the feature matrix around the peak.
   On a new detection, compare its features against the reject set (DTW distance on the
   40-dim feature sequence, which is cheap at about 100 frames). If it is within the distance threshold,
   suppress the detection. This catches repeated sources such as a TV jingle or a song.
4. **Adaptive threshold (optional):** if one wake word collects ≥ N false positives in a week, suggest
   raising its cutoff. Show the scores of the flagged clips so the user can see where the
   cutoff should sit.
5. **Context rules:** no "ignore while media is playing" rule, because the user must still be heard over music.
   Echo cancellation (§14.2) removes the phone's own playback instead.
6. **Export:** zip of WAV files for retraining the model offline (see §7.3).

### 7.2 False-positive list in settings
False positives are a **list the user can see and edit**, not only something collected in the background.
Settings → wake word → *False positives* (plus one global list for entries that apply to all wake words).

Each entry has a **label**, **source**, **applies to** (one wake word / several / all), an **on/off switch**, play, rename and delete.
Entries can come from:

| Source | How |
|---|---|
| Captured | Added automatically when a detection is flagged ("Not me", undo, "Stop"). |
| Recorded | "Record false trigger": the user records the sound or phrase (up to 5 s) with the selected mic (§14.1). Example: "okay, no problem" for `okay_nabu`. |
| Imported | Audio file through SAF (WAV/MP3/OGG/M4A, decoded and resampled to 16 kHz mono). Example: a TV jingle or a podcast intro. |
| **Typed phrase** | The user types a phrase (e.g. "okay no problem"). If the optional verification is on, it is matched by a **Kaldi** speech recogniser with a fixed list of allowed phrases, as a second check after the wake word fires (§7.4). |

What happens with every **audio** entry (captured, recorded, imported):
1. Run it through the frontend → store its feature sequence in the **reject set** (§7, step 3).
2. **Test button:** run the entry through the wake word model and show its peak score next to the cutoff
   ("would trigger: yes/no"). The user sees at once whether this sound is a problem at the current sensitivity.
3. All audio entries are included in the training export (§7.3) as negatives.

**Typed phrases** go through the Kaldi check instead (§7.4). Their test button lets the user say the phrase once and shows
whether Kaldi recognises it.

Checks: when an entry is added, it's checked against the stored true positives. If it would also block the user's own
wake word, warn ("this sample is very close to your wake word and may block real detections").

### 7.3 Keeping false-positive recordings for model training
False-positive recordings are training data, so they are **kept** and not auto-deleted:
- **Kept until the user deletes them:** every clip flagged as a false positive (via "Not me", undo or "Stop").
  Save a longer clip than for normal detections: about 3 s before and 1 s after the peak.
- **Auto-deleted after 7 days** (configurable): ordinary detections that weren't flagged. Users can "pin" good
  detections to keep them as positive samples.
- **Format:** 16 kHz, mono, 16-bit WAV, the input format microWakeWord training expects. A `metadata.csv` holds the
  wake word id, timestamp, peak score, model version, microphone used, whether media was playing, and echo cancellation on/off.
- **Export** for each wake word or for all: a zip with `negatives/` and `positives/` folders, through the system share sheet / SAF.
  Optionally "delete after export".
- Storage cap (for example 200 MB) with a warning before it's reached. Flagged clips are never deleted silently.
- Privacy: first-run consent ("recordings of false triggers are stored on this device to improve the model"),
  a "delete all recordings" button, and recordings never leave the device except through the user's own export.

**Recorded takes of the wake phrase** from practice mode (§12.4) go into `positives/` too, by person. A model trained on
several people's takes hears all of them: in micro-wake-word's and the Voice Incubator's measurements, about 25 takes each from
four people matched or beat the shipped okay_nabu, while many takes from one person helped almost only that person. So the export
suggests "a few from everyone, not many from one", and the in-app links (§13.1) point to micro-wake-word's
`POOLING_AND_PERSONALIZATION.md` recipe (max-pooled head), which they measured as best. Its `MaxPool2D` is in our op list.

Also store **true positives** (detections that were not undone). They keep the DTW
threshold from suppressing the user's own voice. Calibrate it so that no stored true positive
would have been rejected.

### 7.1 Spoken "Stop" (hands-free undo)
A microWakeWord **"Stop"** model exists: `kahrendt/microWakeWord` release `stop`
(`stop.json` / `stop.tflite`, English, cutoff 0.5, window 5, step 10 ms). Home Assistant Voice PE
loads it as an `internal` model and enables it **only for a short time**: while a timer rings or an
announcement plays. It is disabled the rest of the time. There is no "nevermind" model; one could be trained as a custom wake word (§13).

The same pattern applies here:
- Bundle `stop` as an internal model. It is hidden from the wake word list and can't be bound to an app.
- "Stop" stays a permanent feature with two jobs, chosen by context:
  1. **Within about 8 s (configurable) of one of our launches** → undo the launch (below).
  2. **While Voice Access is listening** → pause Voice Access (§12.5).
  If both apply, undo the launch first.
- The model runs only in those two windows, so its low cutoff causes no false triggers and costs no CPU
  the rest of the time.
- When "Stop" is heard within the window:
  1. Go to the home screen (`ACTION_MAIN` + `CATEGORY_HOME`). We can't close another app or press Back in it
     without an AccessibilityService, so returning home is the realistic "undo".
  2. Mark the triggering detection as a **false positive** (§7, step 2) using the clip already captured.
  3. Give feedback ("Cancelled") through the enabled channels (§12.4).
- Setting: "Say *Stop* to cancel a launch" (on by default; it's English-only, so the setting shows that).
- Before bundling `stop.tflite`, check its licence. The ESPHome model repository is Apache-2.0, but this
  file is hosted in a release of `kahrendt/microWakeWord`.

### 7.4 Typed false-positive phrases matched with Kaldi (optional)
**Optional, off by default.** Setting *"Verify detections with speech recognition"*, globally and per wake word.
- **Off** (default): no Kaldi model is downloaded or loaded, there's no extra latency, and no memory is used. Typed phrases can still be
  entered but are greyed out with "needs verification turned on". Audio entries (§7.2) keep working as before.
- **On:** the first time, the app asks to download or import the Kaldi model for the chosen language. Then the check below runs
  for every wake word that has verification on.
- If verification is on but the model is missing or fails to load, the app accepts detections without the check (never blocks
  the user's wake word) and shows a warning.

When enabled, it is a second check that runs **only when a wake word fires**. It uses a Kaldi speech recogniser restricted to a fixed list of
allowed phrases (the same idea as OHF's Kaldi-based *Speech-to-Phrase*).

**Engine:** [Vosk](https://alphacephei.com/vosk/) (`com.alphacephei:vosk-android`, Apache-2.0), an offline
Kaldi wrapper for Android. Its `Recognizer(model, 16000f, grammarJson)` accepts a list of allowed phrases, so recognition can only
choose between those phrases and `[unk]`. That makes it fast and accurate for this job. Small models are about 40–50 MB per language
(English, German, …) and are **downloaded or imported on demand**, not bundled.

**Flow on each detection:**
1. Take the ring-buffer audio around the peak: about 2.5 s before (configurable, long enough for the phrase) and 0.3 s after.
2. Grammar = this wake word's enabled typed phrases (for bundled words, pre-filled from §4.4) + global typed phrases + the wake word's own phrase (when its words are in the
   model's vocabulary, see below) + `"[unk]"`.
3. Run Vosk on that audio (with `setWords(true)` for word confidences).
4. Decide:
   - Result is a **false-positive phrase** with average confidence ≥ threshold → **reject**, log it as a false positive
     (the clip is kept, §7.3), with optional quiet feedback.
   - Result is the wake word, `[unk]` or low confidence → **accept** and launch.
   - Optional **strict mode:** accept only when the wake word phrase itself is recognised.
5. Latency budget: ≤ 300 ms on a mid-range phone (Vosk on 3 s of audio with a tiny grammar). Measure it. If it's too slow,
   feed the ring buffer into the recogniser continuously while any wake word score is rising, instead of starting after the peak.

**Vocabulary:** grammar words must exist in the Vosk model's lexicon.
- Typed phrases: when a phrase is saved, check each word against the model vocabulary. Mark unknown words and suggest
  respelling them with known words that sound the same.
- Wake word phrases: names like "nabu", "jarvis" and "mycroft" may be missing. Each wake word gets an editable
  "spoken as" field (e.g. `okay nah boo`). If it can't be expressed, leave it out of the grammar. Rejection still works,
  because false-positive phrases compete with `[unk]`.

**Language:** the Kaldi model language is chosen in settings and defaults to the system language. A wake word's typed phrases are
tied to one language.

**Cost:** nothing runs between detections. The model is loaded lazily and kept in memory while any typed phrase is enabled
(about 50–100 MB RAM. Measure it, and offer "unload when idle" on low-RAM phones).

**Reuse later:** the same Vosk + grammar stage is the speech-to-text engine for command mode (§6.2). Template sentences
expand into a Kaldi grammar, so the original "classical intent matching" idea builds on this work.

### 7.5 How the Voice Incubator handles false positives and negatives
Reference: the four [OHF-Voice](https://github.com/OHF-Voice) repositories `voice-incubator` (design and server),
`integration-voice-incubator` (user guide), `firmware-voice-incubator` and `app-voice-incubator`, at their commits of
25 Nov–3 Dec 2026. The figures below are theirs (mostly from `voice-incubator/DESIGN.md`), not measured here.

**Design rule: the first stage is generous, the second strict.** The 46 kB microWakeWord model on the satellite only
decides whether to open a call. A much heavier check on the server then removes false positives. Tuning the first stage
for precision does the second stage's job and loses recall the second stage can never get back.

| Stage | Where | Job |
|---|---|---|
| 1. microWakeWord, low cutoff | satellite | avoid false negatives |
| 2. Kaldi verifier on the 1.5 s before the detection | server | remove false positives |
| 2b. "Second opinion" from the speech recognition model | server | recover real wake words that stage 2 refused |
| 3. After the call starts | server | make a remaining false wake harmless |

**Stage 1: the detector.**
- Cutoffs are 0.4 for okay_nabu, 0.5 for hey_jarvis and 0.7 for hey_mycroft, not the stock 0.85 ("assumes a voice
  at the device"). At about 0.2 a child's detections nearly doubled (27.6% → 42.8%), and the verifier still accepted
  90–93% of the extra ones, so they were real wake words.
- At 0.2 the detector fired up to about 5 times an hour on TV, speech and music. The verifier refused all of them
  (22 of 22 over 88 channel-hours). Each refused firing still lights the ring and ducks the music, which is why the
  cutoffs went back up to 0.4–0.7.
- The **VAD gate was removed**: it lost about 2% of wake words and stopped no false accepts (TV test and 91 h of
  dinner-party recordings).

**Stage 2: the Kaldi verifier** (`wyoming_wake_kaldi/`). Three tests, each with its own threshold:
- `prefix`: does the start of the phrase fit better than ordinary speech (`theta_prefix`)?
- `last`: does the last word fit (`theta_last`)?
- `confusable`: does a similar phrase ("okay **now**", "okay natalie") beat the wake word by more than `theta_competitor`?

Whole-phrase matching alone is not enough: a near miss that differs only in the last word scores well on the rest of
the phrase. A refused wake word ends the call before the command is decoded, and its audio is saved as
`rejected-*.wav` for diagnosis.

**Stage 2b: the second opinion** (`wake_ratio.py`). The verifier refused about two-thirds of one child's real wake
words. So a refusal on `prefix` or `last` (never on `confusable`) can be overturned when the speech recognition model,
already loaded for commands, scores "the wake phrase" close enough to "ordinary speech" (threshold 1.3, per word). An
overturn is blocked if one of 37 listed near misses (`RATIO_RIVALS`) beats the wake phrase. Result: 88–93% of every
speaker's detections reach the command, and the spread across speakers went from 48 points to 4.

**Stage 3: after the call starts.** No speech within 8 s ends the call. No words at all ends it silently ("most
likely a false wake") instead of saying "Sorry, I didn't understand". When several satellites hear the same wake word,
only the one that heard it best answers.

**Other measures against false negatives:**
- **Tail retry:** the audio ends at the detection, so a fast detector can cut off the last sound of the phrase. Only
  when the verifier's split point lands on the edge is the window extended by 0.3 s and decoded again. Cut-off phrases
  fell from 68.8% to 0.3% of one speaker's detections, with no one worse off.
- **Verify on the echo-cancelled audio:** the gain-controlled channel sometimes drops about 35 dB, and then near misses
  get through.
- **Train with the household's voices:** recordings of the wake phrase from several people (about 25 each) matched the
  shipped model. One person's recordings helped almost only that person: "collect a few from everyone, not many from one".

**Other measures against false positives:**
- **Prune confusables the detector never fires on.** "okay no" peaked at 0.08, below the cutoff, so it could only
  refuse real wake words; removing it gave one speaker 8 points. "okay now" peaked at 0.59 and stays.
- **Per-word tuning in the UI:** cutoff, confusables (typed phrases, "a phrase people say near the satellite that wakes
  it by mistake"), pronunciations suggested by espeak-ng, the verifier's thresholds and the second opinion's threshold.
  There is **no "Not me" button and no list of recorded clips**: the user-maintained false-positive list is typed phrases only.
- **The household's own audio as training negatives,** heavily weighted (sampling 15, penalty 100). 36 h of it raised
  recall under loud music from 30% to 41% at one false wake an hour. It seems to be added by hand; no collection code was found.
- Custom wake words are **not verified** until confusables are added; a word trained in the app starts at cutoff 0.8.

**Observability:** each session shows the detector's score against its cutoff and the verifier's verdict with its reason;
"Listen live" shows every model's probability in real time; kept sessions can be replayed as a dry run. Developer
scripts measure false wakes per hour on audio without the wake word (`false_accepts.py`, `ambient_false_accepts.py`),
run the whole chain over labelled recordings (`bench_wake_words.py`, `bench_corpus.py`) and sweep the second opinion's
threshold (`calibrate_wake_ratio.py`). Wrong labels matter: correcting prompts the speaker didn't actually say moved
one child's score by 11 points.

**What this means for this app.** Our approach stays different on purpose: recorded and flagged clips (§7.2), not only
typed phrases. Points to adopt:
1. **Kaldi check (§7.4): weigh the last word separately.** A Vosk grammar match over the whole phrase lets a near miss
   such as "okay *now*" through. Decide on the last word's evidence as well, as their `last` and `confusable` tests do.
2. **Prune list entries the detector never fires on.** The test button (§7.2) already shows the peak score; an entry
   below the cutoff can only block real wake words, so mark it "has no effect at this sensitivity".
3. **Recover refusals, not only make them.** If the DTW reject set (§7, step 3) or the Kaldi check rejects a
   detection, a cheap second opinion may overturn it, but never a rejection by a close match to a flagged near miss.
   This keeps recall up for children and quiet speakers.
4. **No VAD gate**, and keep feeding warm-up noise at start (`MIN_SLICES_BEFORE_DETECTION` otherwise drops wake words
   said in the first 3 s).
5. **Show why a detection was rejected** in the history (which layer, score against threshold), as their Sessions page does.
6. **Export (§7.3) fits their training recipe:** the household's own audio as heavily weighted negatives is the change
   they measured as most useful, so our exported false-positive WAVs are the right input for offline retraining.

## 8. Data model (Room)

```
// v1
WakeWord(id, name, modelPath, manifestJson, cutoff, windowSize, cooldownMs, enabled, mode = DIRECT)
Binding(id, wakeWordId UNIQUE, packageName, activityName?)   // N wake words → 1 app allowed
Detection(id, wakeWordId, ts, peakScore, clipPath, outcome, micDeviceType, mediaPlaying, aecOn, pinned)
FalsePositive(id, label, source[CAPTURED|RECORDED|IMPORTED|TYPED], detectionId?, audioPath?, featurePath?, text?, language?, enabled, ts)
WakeWord.spokenAs (text for the Kaldi grammar), WakeWord.verifyEnabled, KaldiModel(language, path, version)
// DataStore: verificationEnabled (global, default false), verificationLanguage, strictMode
FalsePositiveWakeWord(falsePositiveId, wakeWordId?)   // null wakeWordId = applies to all

// later, for command mode
IntentTemplate(id, intentName, sentence)
SlotValue(id, listName, phrase, value)          // app aliases
Detection.transcript
```
Settings such as global conditions and onboarding state go in DataStore.

## 9. Milestones

| Phase | Scope | Done when |
|---|---|---|
| **0 – Spike** | Vendor HA's `microwakeword` module + one bundled model; add a probability callback; replay a WAV in an instrumented test; compare scores against Python `micro-wake-word` | Android scores are within ±1 quantisation step of the Python reference for the same audio |
| **1 – MVP** | Default-assistant service, one wake word, app picker, launch from the session, lock-screen flow (§12.2), mic-sharing test matrix (§12.3) | Fully hands-free: the screen is off and locked (Smart Lock / face), the user says the wake word, and the app opens with no touch |
| **2 – Multi + custom wake words** | N models, arbiter, custom wake word install and validation (§13), per-word settings, live score meter, practice mode | 3 models run together with no extra CPU cost from features (measure it) |
| **3 – False positives** | Ring buffer clips, history, "Not me", false-positive list, DTW reject set, Kaldi typed-phrase check (§7.4), export | A flagged TV clip no longer triggers when replayed |
| **4 – Polish** | Conditions, battery tuning (VAD gating), onboarding, OEM-killer guidance, Play policy text | Battery use over 24 h is measured and documented |
| *Later – Command mode* | STT adapter, template engine, aliases UI (§6.2) | "hey jarvis … open maps" launches Maps; matcher unit tests pass |

## 10. Testing

- **Golden-audio tests:** a WAV corpus (positive, negative, noisy) is replayed through the full
  pipeline on the JVM or an emulator, and detections are asserted with frame accuracy.
- **Bit-exact reference test:** compare the **per-frame probabilities** (not only detect / no-detect) with the Python
  reference (`pymicro-wakeword`) on the golden WAVs and on a few thousand frames of random features, as the Voice Incubator's
  `scripts/check_mixednet.py` does. It found catalog models that differ by rounding, and it catches drift in the frontend or
  quantisation before it shows up as lost detections. Include one model trained with a max-pooled head (§7.3).
- **Binding tests:** wake word id → launch intent, including an uninstalled app, a missing binding,
  two wake words bound to the same app, and the same-app double fire launching only once.
- *(Later)* **Matcher unit tests:** a table of utterances mapped to the intent and slot each should produce.
- **Performance:** CPU per inference and total power draw (Battery Historian) on a low-end device.

## 11. Risks and open questions

- ~~Which runtime to use~~: decided, TFLM via the NDK (proven by the HA app).
- Default assistant vs. overlay permission: which one launches apps more reliably across OEMs (test both in Phase 1).
- Voice Access control (§12.5): there is no public API, so it depends on an opt-in AccessibilityService and Voice Access's UI staying the same.
- Background launch policy keeps tightening. Watch each new Android release.
- Google Play policy for always-on mic apps: needs a prominent disclosure and a justification
  for the foreground service type.
- Kaldi check (§7.4): latency on low-end phones, RAM use, vocabulary gaps for invented wake word names.
- Command mode risks (mic handoff) are deferred with the feature (§6.2). The STT engine is Vosk/Kaldi (§7.4).

## 12. Accessibility and hands-free (must have)

Hands-free use, **including from the lock screen**, is a hard requirement and not a polish item.

### 12.1 Fully hands-free
- No tap anywhere between the wake word and the open app. Any confirmation is optional and off by default.
- Listening comes back by itself after a reboot (default-assistant role, §5). Exception: Android
  requires one unlock after every reboot before any app data is available (Direct Boot), so the
  first unlock after a reboot can't be avoided.
- If listening stops for any reason (mic taken, service killed, permission revoked), say so through
  every enabled feedback channel, not only through a silent notification.
- Hands-free undo: the spoken "Stop" word cancels a launch (§7.1).
- Alternative triggers that need no speech: a Quick Settings tile, the accessibility shortcut, and a
  home-screen shortcut for each binding (for switch and eye-tracking users).

### 12.2 Lock screen
1. Detection keeps running while the screen is off or locked. The service doesn't depend on the UI being visible.
2. On detection, open a small trampoline activity with `setShowWhenLocked(true)` +
   `setTurnScreenOn(true)` (or the assistant session, which already shows over the keyguard).
3. Call `KeyguardManager.requestDismissKeyguard()` and launch the target app when the callback reports success.
   - No secure lock, or **Smart Lock / Extend Unlock** active: no extra step, fully hands-free.
   - **Face unlock:** the unlock prompt appears, and the face unlocks the phone without a touch.
   - PIN, pattern or fingerprint only: the unlock prompt appears and the user must unlock. Onboarding
     must explain this and suggest Smart Lock or face unlock to users who need hands-free use.
4. Setting: "Wake the screen on detection" (on by default).
5. Must be tested on Pixel, Samsung and one more OEM, with each lock type.

### 12.3 Microphone sharing with Voice Access and other assistants
According to the Android audio-sharing documentation (Android 10/11 rules):
- Accessibility services (Voice Access) and the pre-installed Assistant are *privileged* for capture.
- **While Voice Access's UI is on top, both it and our app receive audio.**
- When Voice Access is not on top, it is treated like an ordinary app. Then the app with the UI on top
  wins, or if neither has one, the one that started recording most recently. The loser gets
  **silence**, not an error.
- A source marked privacy-sensitive (`VOICE_COMMUNICATION`, `CAMCORDER`, `setPrivacySensitive`) silences everyone else.
- The documentation describes the Assistant privilege only for *pre-installed* role holders, and it doesn't
  cover Android 12+. Whether a user-installed default assistant gets the same privilege has to be **measured**.

Plan: a Phase 1 test matrix (Voice Access listening / idle / bar shown × our app as default assistant /
as an ordinary app × Android 12, 14, 15, 16) that records whether each side gets audio. Product rules:
- Never silence Voice Access. If our app is silenced, show "Paused while Voice Access is listening".
  Resume automatically when `AudioRecordingCallback` reports that capture is no longer silenced.
- Voice Access can already open apps by itself ("Open Spotify"), so a pause while it is listening is acceptable.
- **While Voice Access is active, its overlay is on top**, so under the rules above both apps should get audio.
  That means our wake words and "Stop" stay usable while Voice Access listens. The test matrix still has to confirm this on Android 12+,
  because the documentation only covers 10 and 11.

### 12.4 Feedback and UI
- Feedback channels are configurable on their own: a sound, vibration, a spoken confirmation
  ("Opening Spotify") via TextToSpeech, and a visual flash.
- **Feedback only after the final verdict.** No sound, vibration or ducking until the reject set (§7) and, if on, the Kaldi
  check (§7.4) have accepted the detection. In the Voice Incubator every first-stage firing lights the ring and ducks the music
  until it is refused, which is why they raised their cutoffs although the second check caught every false wake.
- Ignore detections while accessibility speech is playing (`USAGE_ASSISTANCE_ACCESSIBILITY` in
  `AudioManager.getActivePlaybackConfigurations()`), so TalkBack reading "okay nabu" aloud doesn't open an app.
- TalkBack labels on every control, touch targets of at least 48 dp, font scaling, and the score meter shown as text, not only colour.
- Sensitivity uses Low / Medium / High presets, set per wake word (§4.4), with the raw slider under "Advanced".
- **Practice mode:** "say your wake word 10 times" shows the detection rate and suggests a preset. This helps
  users with atypical speech. Each try is kept as a **take** for training (§7.3): speech cut out by the VAD, 0.4–2.5 s long,
  tagged with the person's name and whether the current model heard it. Other household members can record their own.
- **Live score graph:** the score meter shows the last few seconds of each model's probability as a line against its cutoff,
  with a mark at each detection (like the Voice Incubator's "Listen live"), so users can see how close their voice and the TV come.

### 12.5 Voice Access control (optional, opt-in)
Two hands-free actions:
- **Start Voice Access by wake word:** this is an ordinary binding (wake word → Voice Access app) in direct
  mode. To verify: does opening the app start listening, or only open its settings? If only settings, look for a
  start action/shortcut.
- **Stop Voice Access with "Stop":** keep the `stop` model (§7.1) running **for as long as Voice Access is
  listening**, and not only after our own launches.
  - The timing lines up: "Stop" is only needed while Voice Access is active, which is exactly when its overlay
    is on top and the microphone is shared. So "Stop" is heard when it matters, and it is switched off (no false triggers,
    no CPU) the rest of the time.
  - Detect "Voice Access is listening" by checking that its accessibility overlay window is present (via our accessibility service, below), with
    `AudioManager.getActiveRecordingConfigurations()` showing another active recorder as a cross-check.
  - Act: Android has no public API to pause another app's listening. Options, best first:
    1. **Our own AccessibilityService** finds the Voice Access overlay or notification action in
       `getWindows()` and performs a click on its pause/stop control. This is feasible, but it breaks when Voice Access changes its UI.
       It needs a dedicated, opt-in service declared with `android:isAccessibilityTool="true"`, plus a Play
       accessibility declaration. The same service also gives a reliable background launch path.
    2. An undocumented Voice Access intent: only if one is found and is stable across versions.
    3. Turning Voice Access off in secure settings (`WRITE_SECURE_SETTINGS` via adb): **rejected**. It disables the
       service completely, which is dangerous for users who depend on it.
  - Watch for collisions: Voice Access also hears "Stop". Check that it doesn't run its own command first
    (for example, stop scrolling) before ours.
  - Feedback: "Voice Access paused" through the enabled channels (§12.4).

## 13. Custom wake words

Users can install their own microWakeWord models next to the bundled ones.

### 13.1 Sources
- **File import** through the Storage Access Framework (`ACTION_OPEN_DOCUMENT`, no storage permission):
  pick a `.json` manifest + `.tflite` model, or a single `.zip` that contains both.
- **URL import:** paste a link to a manifest JSON. Its `model` field is resolved against the URL's
  directory, as ESPHome does (e.g. `esphome/micro-wake-word-models` or a GitHub raw URL). Needs the
  `INTERNET` permission, used for this only.
- **"Open with" / share:** an intent filter for `.zip` / `application/json`, so a model can be installed
  from a file manager or a browser download.
- In-app links to the microWakeWord training notebook, plus export of the user's recorded clips (§7) as training data.

### 13.2 Validation before installing
1. Parse the manifest: `type == "micro"`, plus `wake_word`, `model`, `micro.probability_cutoff`,
   `micro.sliding_window_size`, and `micro.feature_step_size` (default 10 ms if absent, for v1 manifests).
2. Check the manifest's values:
   - `feature_step_size` must match our frontend (10 ms); otherwise reject with a reason.
   - A cutoff of 1.0 is stored as 0.99, since it would fire only when every frame scores 255 (the Voice Incubator found a
     model that heard nothing at 1.0 and all of its test clips at 0.99). Catalog cutoffs range from 0.02 to 1.0, so show the
     manifest's value as a starting point, not as a tested default.
   - The id may not equal "stop" or a bundled word's id.
   - If both a `.json` and an `.esphome.json` manifest are in one zip (Tater's catalog ships both), use one.
   - Check the size limit (for example 1 MB) and that the file is a valid flatbuffer (the engine already verifies it).
3. **Trial load in the native engine:** input `[1, stride, 40]` int8, output `[1,1]` uint8, every op present in
   the resolver, and the model fits the tensor arena. `nativeCreate` returning 0 means rejected, with a readable reason.
   For that, extend the JNI to return an error code instead of only 0.
4. Run the model on 2 s of noise: it must not detect anything (sanity check).
   Then say its own phrase (`wake_word`) with Android `TextToSpeech` in a few voices and run that through the model at its
   cutoff ("hears its own phrase: 4 of 6"). This only **warns**, never rejects: in the Voice Incubator's tests some TTS voices
   (Piper) never reached the cutoff even for good models.
5. Only then copy it into `filesDir/wakewords/<uuid>/` and add a `WakeWord` row.

### 13.3 Management
- Rename the display name, delete (this also deletes its bindings, after a confirmation), and replace it with a newer version
  (same `wake_word` → offer to update and keep its bindings and sensitivity).
- Bundled and custom models appear in one list. Custom ones get a "custom" badge, plus the author and languages from the manifest.
- After installing, go straight to the practice mode (§12.4) to tune sensitivity.
- Security: models run inside TFLM in our own process. Validation and the size limit are the only safeguards, so
  treat imported files as untrusted input, and keep HWASan and fuzzing of the loader in debug/CI.

## 14. Audio input

### 14.1 Selectable microphone
- List the inputs with `AudioManager.getDevices(GET_DEVICES_INPUTS)`: built-in mic, wired headset, USB mic, Bluetooth
  headset (SCO), and BLE Audio headset / hearing aid with a mic. Show them by name and type in settings, plus "Automatic".
- Apply the choice with `AudioRecord.setPreferredDevice()`. Watch `AudioDeviceCallback` for plug and unplug: if the
  chosen mic disappears, fall back to the built-in mic, announce it (§12.4), and switch back when it reappears.
- **Classic Bluetooth (SCO) caveats:** the headset has to be switched into its "call" profile
  (`setCommunicationDevice()` on API 31+, `startBluetoothSco()` before that). That:
  - may lower music quality on the headset while listening, and uses more headset battery;
  - is often 8 kHz narrowband (16 kHz only with mSBC/wideband). Narrowband audio upsampled to 16 kHz loses the top
    frequency bands the model uses, so detection gets worse.
  So show a warning in the UI and test it. BLE Audio and USB mics don't have this problem.
- Store the chosen device by type + product name (IDs change between connections).
- Each saved recording stores which mic it came from (§7.3), so models can be improved per mic.
- **Fixed input gain per mic**, no AGC (§14.2). Measured once (from practice-mode takes) and stored with the mic. In the
  Voice Incubator a fixed gain on the echo-cancelled channel beat the auto-gain channel (18/20 against 11/20 detections),
  and a single fixed scalar took one quiet channel from 31% to 74%. Useful for quiet Bluetooth and USB mics.

### 14.2 Echo cancellation (staying audible while media plays)
**What it does:** acoustic echo cancellation (AEC) uses the audio the phone itself is playing as a
reference and subtracts its echo from the mic signal. The user's voice remains, and the song or video
from the phone's own speaker is largely removed. This is the right tool here: it makes the phone's
own media unlikely to trigger a wake word, *without* muting detection.

**On Android:**
- Attach `AcousticEchoCanceler.create(audioRecord.audioSessionId)` (check `isAvailable()` first), and optionally
  `NoiseSuppressor`. **Don't** use `AutomaticGainControl`, because the frontend's PCAN already does gain control, and AGC changes the features.
- Audio source **`VOICE_RECOGNITION`**: unprocessed by default, tuned for speech recognition, and *not*
  privacy-sensitive, so it doesn't silence Voice Access (§12.3). HA uses `MIC`, so compare both in Phase 0/1.
- **Don't** use `VOICE_COMMUNICATION`, even though it gives the strongest AEC on most phones. It is a
  privacy-sensitive source and would silence Voice Access and other apps.

**Limits to plan for:**
- How well AEC works on non-call sources depends on the phone maker. Some phones expose the effect but barely cancel
  outside calls. That needs measuring per device (Pixel, Samsung, one budget phone).
- AEC only removes sound **the phone itself plays**. A TV or radio in the room is not cancelled. That case is handled
  by the false-positive handling (§7) and by the model's own noise robustness (microWakeWord is trained with
  background-noise augmentation, and the frontend does noise reduction + PCAN).
- Media played over Bluetooth speakers or headphones produces little echo at the phone's mic in the first place.
- AEC can slightly change the user's voice. Golden-audio tests run with AEC on and off, and the per-wake-word
  setting "Echo cancellation: Auto / On / Off" stays available.

**Two additions that help while media plays:**
- **Ducking after detection:** on a detection, request `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK` for the
  "Stop" window (§7.1). Music gets quieter, so "Stop" is heard more reliably, and the user gets clear feedback.
- **Sensitivity while media plays (optional):** one sensitivity preset for "media playing" (`AudioManager.isMusicActive`)
  and one for quiet. Some users need it *more* sensitive over music, others less.

### 14.3 Testing
- Golden-audio set recorded with music mixed in at several volumes, and a test on real devices playing music
  through the phone's speaker while the wake word is spoken from 0.5, 1 and 2 m away.
- Matrix: mic type (built-in / USB / BT SCO / BLE) × AEC on/off × source `VOICE_RECOGNITION`/`MIC`.
