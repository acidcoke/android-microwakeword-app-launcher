// microWakeWord engine: TFLite Micro audio frontend + streaming int8 model.
//
// Design follows ESPHome's micro_wake_word component and the Home Assistant Android
// app (see docs/HA_REFERENCE.md): the same frontend settings, the same op set, the
// same input quantisation, and the same resource-variable handling. Unlike those, the
// frontend and the model are separate objects, so one frontend feeds every model
// (features are computed once), and the detection logic (sliding window, cutoff,
// cooldown) lives in Kotlin, where it can be changed at runtime.
#pragma once

#include <cstddef>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

namespace mww {

constexpr int kFeatureSize = 40;
constexpr int kSampleRateHz = 16000;
// uint16 frontend output -> float feature scale used during training (10/256).
constexpr double kFeatureScale = 0.0390625;

class Frontend {
 public:
  explicit Frontend(int step_size_ms = 10);
  ~Frontend();
  Frontend(const Frontend&) = delete;
  Frontend& operator=(const Frontend&) = delete;

  bool ok() const { return ok_; }

  // Consumes all `n` samples (16 kHz mono PCM16). Every time a new feature frame is
  // ready, its 40 uint16 values are written to `out` (row after row). Returns the
  // number of frames produced; frames beyond `max_frames` are counted but not stored.
  int Process(const int16_t* samples, size_t n, uint16_t* out, int max_frames);

  // Clears the window and the noise estimates, as on a fresh start.
  void Reset();

  int step_size_ms() const { return step_size_ms_; }

 private:
  struct Impl;
  std::unique_ptr<Impl> impl_;
  int step_size_ms_;
  bool ok_ = false;
};

enum class LoadError : int {
  kOk = 0,
  kTooLarge = 1,
  kInvalidModel = 2,
  kSchemaVersion = 3,
  kUnsupportedOp = 4,
  kAllocationFailed = 5,
  kBadInput = 6,
  kBadOutput = 7,
  kInvokeFailed = 8,
};

struct ModelInfo {
  int stride = 0;
  float input_scale = 0;
  int input_zero_point = 0;
  float output_scale = 0;
  int output_zero_point = 0;
  bool output_is_signed = false;
  size_t arena_size = 0;
  size_t arena_used = 0;
};

class Model {
 public:
  // Returned by ProcessFrame when the frame did not complete a stride.
  static constexpr int kNoInference = INT32_MIN;
  static constexpr size_t kMaxModelBytes = 4 * 1024 * 1024;

  // Copies `data`, verifies the flatbuffer, checks every op against the resolver,
  // allocates tensors and validates the input/output signature. On failure returns
  // nullptr and fills `error` and `message` with a readable reason.
  static std::unique_ptr<Model> Create(const uint8_t* data, size_t size,
                                       size_t arena_size, LoadError* error,
                                       std::string* message);
  ~Model();
  Model(const Model&) = delete;
  Model& operator=(const Model&) = delete;

  // Feeds one 40-value frontend frame. Once `stride` frames are buffered the model
  // runs and the raw quantised output (uint8: 0..255, int8: -128..127) is returned;
  // otherwise kNoInference.
  int ProcessFrame(const uint16_t* features);

  // Resets the streaming state (variables) and the partial stride.
  bool Reset();

  const ModelInfo& info() const { return info_; }
  float Probability(int raw) const {
    return (static_cast<float>(raw) - static_cast<float>(info_.output_zero_point)) *
           info_.output_scale;
  }

 private:
  Model() = default;
  struct Impl;
  std::unique_ptr<Impl> impl_;
  ModelInfo info_;
  int frames_buffered_ = 0;
};

// Quantises one frontend value the way the Python reference does:
// round_half_even(value * 10/256 / scale + zero_point), clamped to int8.
int8_t QuantizeFeature(uint16_t value, float scale, int zero_point);

// Last messages TFLM printed on this thread (cleared by Model::Create).
std::string TakeLog();

}  // namespace mww
