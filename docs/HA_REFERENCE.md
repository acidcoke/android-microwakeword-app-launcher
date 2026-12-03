# How the Home Assistant Android app implements microWakeWord

Source: [home-assistant/android](https://github.com/home-assistant/android) at commit
`e70fb31369d33a165907bb90a4541f75d0c0318b` (3 Dec 2026). The licence is Apache-2.0, so the code
can be reused with attribution and the licence notice kept.

## 1. Module layout

| Piece | Path in HA repo | Role |
|---|---|---|
| Gradle library module | `microwakeword/` | Standalone Android library: NDK + CMake, no app dependencies |
| CMake build | `microwakeword/src/main/cpp/CMakeLists.txt` | Uses `FetchContent` to download **tflite-micro**, **kissfft**, flatbuffers, gemmlowp and ruy (pinned by URL and SHA256), then builds 2 static libs plus `libmicrowakeword.so` |
| Feature frontend | `MicroFrontendWrapper.{h,cpp}` | Wraps `tensorflow/lite/experimental/microfrontend/lib` with ESPHome's exact settings |
| Engine | `MicroWakeWordEngine.{h,cpp}` | Frontend → int8 quantisation → TFLM `MicroInterpreter` → sliding-window detection |
| JNI | `MicroWakeWord_jni.cpp` | `RegisterNatives` in `JNI_OnLoad`: `nativeCreate / ProcessAudio / Reset / Destroy` |
| Kotlin API | `microwakeword/.../MicroWakeWord.kt` | `Closeable` wrapper: `processAudio(ShortArray): Boolean`, `reset()`, `close()` |
| Model config | `app/.../assist/wakeword/MicroWakeWordModelConfig.kt` | `@Serializable` ESPHome manifest (`wake_word`, `model`, `micro.{probability_cutoff, feature_step_size, sliding_window_size}`) |
| Listener | `app/.../assist/wakeword/WakeWordListener.kt` | Coroutine loop: audio flow → engine, cooldown, warm-up, callbacks |
| Recorder | `common/.../util/VoiceAudioRecorder.kt` | `AudioRecord` as a shared `Flow<ShortArray>` of 10 ms chunks |
| Service | `app/.../assist/service/AssistVoiceInteractionService.kt` | The app is the **default assistant** (`VoiceInteractionService`). It runs the listener in the foreground (type microphone) and calls `showSession()` on detection |
| Bundled models | `app/src/main/assets/wakeword/` | `okay_nabu`, `hey_jarvis`, `hey_mycroft` (`.tflite` + `.json`) |

## 2. Answers to our Phase 0 questions

**Runtime:** HA does **not** use the TFLite/LiteRT Java interpreter. It compiles **TensorFlow Lite Micro**
from source with the NDK, the same runtime ESPHome uses. The streaming state ops
(`CALL_ONCE`, `VAR_HANDLE`, `READ_VARIABLE`, `ASSIGN_VARIABLE`) are handled with
`MicroResourceVariables` placed in a separate 4 KB variable arena. That settles our open question:
**use TFLM through the NDK.**

Op resolver (20 ops, the same list as ESPHome): CallOnce, VarHandle, Reshape, ReadVariable,
StridedSlice, Concatenation, AssignVariable, Conv2D, Mul, Add, Mean, FullyConnected,
Logistic, Quantize, DepthwiseConv2D, AveragePool2D, MaxPool2D, Pad, Pack, SplitV.

**Frontend settings** (copied from ESPHome `preprocessor_settings.h`):

```
window 30 ms, step = feature_step_size (10 ms), 40 channels, band 125–7500 Hz
noise reduction: smoothing_bits 10, even 0.025, odd 0.06, min_signal_remaining 0.05
PCAN: enabled, strength 0.95, offset 80, gain_bits 21
log scale: enabled, scale_shift 6
kissfft built with FIXED_POINT=16
uint16 output × 0.0390625 (=10/256) → float → quantise with the model input's scale and zero point → int8
```

**Inference:** the input tensor is `[1, stride, 40]` int8, and `stride` is read from the tensor's own
dimensions, not from the JSON. Frames are copied in at `stride` positions, and `Invoke()` runs once
`stride` frames have arrived. The output is `[1,1]` uint8 (probability × 255). Tensor arena: 64 KB per engine.

**Detection:** a ring of the last `sliding_window_size` uint8 probabilities. The engine fires when
`sum > cutoff*255 * window`. Startup and post-detection lockout is `MIN_SLICES_BEFORE_DETECTION = 100`
inferences, and it only counts down on frames below the cutoff. After a detection the window is cleared.

**App-level details worth copying:**
- **Warm-up:** each new engine is fed 4 s (400 × 160 samples) of seeded Gaussian noise
  (σ = 25), faster than real time, so the noise-reduction filter is primed. Without this, a wake word
  spoken right after startup is often missed.
- **Cooldown:** after a detection, the listener skips 200 chunks (2 s) and calls `reset()` on the engine.
- **Audio:** `AudioSource.MIC`, 16 kHz mono PCM16, read in 10 ms chunks. If the device refuses 16 kHz,
  the recorder falls back to 44.1 kHz and **downsamples**. The output is a `MutableSharedFlow` with 1 s of
  buffer (`DROP_OLDEST`). Recording starts and stops with the number of subscribers, which lets the
  mic be shared between the wake word listener and the Assist pipeline.
- **Mic handoff:** the listener is stopped before the Assist session opens, because before
  Android 10 only one `AudioRecord` can be open at a time. It is resumed through a broadcast.
- **Model loading:** the `.tflite` file is memory-mapped from assets into a direct `ByteBuffer`, and the native side copies it.
- **16 KB page sizes:** `-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON` (required for Android 15+ devices).
- **Debug:** HWASan on arm64 debug builds.
- **Tests:** an instrumented test validates every bundled JSON and runs every model on audio without crashing.
  HA has **no golden-audio detection test**, so we should add one.

**Background start:** HA avoids the background-activity-launch problem by being the
**default digital assistant**. The system keeps its `VoiceInteractionService` alive, and on detection
it calls `showSession()`, which the system always allows. The service is declared with
`android:permission="BIND_VOICE_INTERACTION"`, `foregroundServiceType="microphone"`, and
`@xml/voice_interaction_service` (`sessionService`, a dummy `recognitionService`, `supportsAssist`,
`supportsLaunchVoiceAssistFromKeyguard`).

## 3. What we can reuse directly vs. what we must change

| Reuse almost as is | Change for the launcher |
|---|---|
| `CMakeLists.txt` (pinned deps, op list, flags) | `processAudio` returns only a boolean. Expose the **per-inference probability** (for the score meter and the false-positive UI) and the **last N feature frames** (for the DTW reject set). |
| `MicroFrontendWrapper` (exact ESPHome config) | Multiple wake words: HA runs one model at a time. Simplest first step: **one engine per wake word**, all fed the same chunk (the frontend is cheap). Later, split the frontend from the model so features are computed once (§3 of the plan). |
| Engine stride / quantisation / sliding-window logic | Make the cutoff and window adjustable at runtime (per-word sensitivity slider) without rebuilding the engine. |
| Warm-up, cooldown, recorder with 44.1 kHz fallback | Load models from app storage (user imports) as well as assets. |
| `MicroWakeWordModelConfig` JSON | On detection: launch the target app instead of opening the Assist session (see the plan's §5 options). |
