#include <cstring>

#include "mww_engine.h"

extern "C" {
#include "tensorflow/lite/experimental/microfrontend/lib/frontend.h"
#include "tensorflow/lite/experimental/microfrontend/lib/frontend_util.h"
}

namespace mww {

struct Frontend::Impl {
  FrontendConfig config{};
  FrontendState state{};
};

namespace {

// ESPHome micro_wake_word preprocessor_settings.h / pymicro-features.
void InitConfig(FrontendConfig* c, int step_size_ms) {
  c->window.size_ms = 30;
  c->window.step_size_ms = step_size_ms;
  c->filterbank.num_channels = kFeatureSize;
  c->filterbank.lower_band_limit = 125.0f;
  c->filterbank.upper_band_limit = 7500.0f;
  c->noise_reduction.smoothing_bits = 10;
  c->noise_reduction.even_smoothing = 0.025f;
  c->noise_reduction.odd_smoothing = 0.06f;
  c->noise_reduction.min_signal_remaining = 0.05f;
  c->pcan_gain_control.enable_pcan = 1;
  c->pcan_gain_control.strength = 0.95f;
  c->pcan_gain_control.offset = 80.0f;
  c->pcan_gain_control.gain_bits = 21;
  c->log_scale.enable_log = 1;
  c->log_scale.scale_shift = 6;
}

}  // namespace

Frontend::Frontend(int step_size_ms)
    : impl_(new Impl()), step_size_ms_(step_size_ms) {
  InitConfig(&impl_->config, step_size_ms);
  ok_ = FrontendPopulateState(&impl_->config, &impl_->state, kSampleRateHz) != 0;
}

Frontend::~Frontend() {
  if (ok_) FrontendFreeStateContents(&impl_->state);
}

void Frontend::Reset() {
  if (ok_) FrontendReset(&impl_->state);
}

int Frontend::Process(const int16_t* samples, size_t n, uint16_t* out,
                      int max_frames) {
  if (!ok_) return 0;
  int frames = 0;
  while (n > 0) {
    size_t read = 0;
    FrontendOutput o = FrontendProcessSamples(&impl_->state, samples, n, &read);
    if (read == 0) break;  // cannot happen with n > 0, guards against a loop
    samples += read;
    n -= read;
    if (o.values != nullptr && o.size == static_cast<size_t>(kFeatureSize)) {
      if (frames < max_frames && out != nullptr) {
        std::memcpy(out + static_cast<size_t>(frames) * kFeatureSize, o.values,
                    sizeof(uint16_t) * kFeatureSize);
      }
      frames++;
    }
  }
  return frames;
}

}  // namespace mww
