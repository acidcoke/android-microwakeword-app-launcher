# Third-party code, models and data

| What | Where | Source | Licence |
|---|---|---|---|
| TensorFlow Lite Micro (interpreter + reference kernels, trimmed) | `third_party/tflite-micro` | github.com/tensorflow/tflite-micro @ `c30ea54c` | Apache-2.0 (`third_party/tflite-micro/LICENSE`) |
| FlatBuffers headers | `third_party/flatbuffers` | github.com/google/flatbuffers `v25.9.23` | Apache-2.0 |
| TFLite audio microfrontend | `third_party/microfrontend/tensorflow/...` | PyPI `pymicro-features` 2.0.2 (TensorFlow Authors) | Apache-2.0 |
| KissFFT | `third_party/microfrontend/kissfft` | PyPI `pymicro-features` 2.0.2 (Mark Borgerding) | BSD-3-Clause (header of `kiss_fft.cc`) |
| Wake word models `okay_nabu`, `hey_jarvis`, `hey_mycroft`, `alexa` | `app/src/main/assets/wakeword` | PyPI `pymicro-wakeword` 2.5.0 (models by Kevin Ahrendt, from esphome/micro-wake-word-models) | Apache-2.0 |
| `stop` model | `app/src/main/assets/wakeword/stop.*` | github.com/kahrendt/microWakeWord, release `stop` | **To confirm before publishing** (plan §7.1): the file is a release asset of that repository; check its licence covers redistribution. |
| Vosk Android | Maven `com.alphacephei:vosk-android` | alphacephei.com | Apache-2.0 |
| Vosk speech models | downloaded on demand, not bundled | alphacephei.com/vosk/models | per model (mostly Apache-2.0) |
| Suggested near-miss phrases for the bundled wake words | `app/src/main/java/.../fp/SuggestedPhrases.kt` | github.com/OHF-Voice/voice-incubator @ `90fe2b6` (`wake.yaml`, `voice_incubator/wake_words.py`) | Apache-2.0 |
| Golden test clips | `core/wakeword/src/test/resources/golden` | synthesised with Piper, voice `en_US-ljspeech-medium` | LJ Speech dataset: public domain |

`scripts/vendor_third_party.sh` regenerates `third_party/` from these pinned versions.
