// Host tool: runs a model over a WAV file and prints JSON, for the golden-audio tests.
//   mww_cli <model.tflite> <audio.wav> [--features]
// Output: {"stride":3,"frames":N,"raw":[...],"frame":[...],"features":[[40 values],...]}
#include <cstdio>
#include <cstring>
#include <fstream>
#include <iterator>
#include <string>
#include <vector>

#include "mww_engine.h"

namespace {

bool ReadFile(const char* path, std::vector<uint8_t>* out) {
  std::ifstream f(path, std::ios::binary);
  if (!f) return false;
  out->assign(std::istreambuf_iterator<char>(f), std::istreambuf_iterator<char>());
  return true;
}

uint32_t U32(const uint8_t* p) { return p[0] | (p[1] << 8) | (p[2] << 16) | (uint32_t(p[3]) << 24); }
uint16_t U16(const uint8_t* p) { return static_cast<uint16_t>(p[0] | (p[1] << 8)); }

// Minimal RIFF/WAVE reader: PCM16, mono, 16 kHz only.
bool ReadWav(const std::vector<uint8_t>& b, std::vector<int16_t>* pcm, std::string* err) {
  if (b.size() < 12 || std::memcmp(b.data(), "RIFF", 4) || std::memcmp(b.data() + 8, "WAVE", 4)) {
    *err = "not a RIFF/WAVE file";
    return false;
  }
  size_t pos = 12;
  bool fmt_ok = false;
  while (pos + 8 <= b.size()) {
    uint32_t len = U32(&b[pos + 4]);
    const uint8_t* body = &b[pos + 8];
    if (!std::memcmp(&b[pos], "fmt ", 4)) {
      if (U16(body) != 1 || U16(body + 2) != 1 || U32(body + 4) != 16000 || U16(body + 14) != 16) {
        *err = "expected PCM16 mono 16 kHz";
        return false;
      }
      fmt_ok = true;
    } else if (!std::memcmp(&b[pos], "data", 4)) {
      if (!fmt_ok) break;
      size_t n = std::min<size_t>(len, b.size() - pos - 8) / 2;
      pcm->resize(n);
      for (size_t i = 0; i < n; i++) (*pcm)[i] = static_cast<int16_t>(U16(body + 2 * i));
      return true;
    }
    pos += 8 + len + (len & 1);
  }
  *err = "no fmt/data chunk";
  return false;
}

}  // namespace

int main(int argc, char** argv) {
  if (argc < 3) {
    std::fprintf(stderr, "usage: %s model.tflite audio.wav [--features]\n", argv[0]);
    return 2;
  }
  bool dump_features = argc > 3 && !std::strcmp(argv[3], "--features");
  std::vector<uint8_t> model_bytes, wav_bytes;
  if (!ReadFile(argv[1], &model_bytes) || !ReadFile(argv[2], &wav_bytes)) {
    std::fprintf(stderr, "cannot read input files\n");
    return 1;
  }
  std::vector<int16_t> pcm;
  std::string err;
  if (!ReadWav(wav_bytes, &pcm, &err)) {
    std::fprintf(stderr, "%s: %s\n", argv[2], err.c_str());
    return 1;
  }

  mww::LoadError load_error;
  std::string message;
  auto model = mww::Model::Create(model_bytes.data(), model_bytes.size(), 128 * 1024,
                                  &load_error, &message);
  if (!model) {
    std::fprintf(stderr, "load failed (%d): %s\n", static_cast<int>(load_error), message.c_str());
    return 1;
  }

  mww::Frontend frontend;
  std::vector<uint16_t> features(static_cast<size_t>(pcm.size() / 160 + 4) * mww::kFeatureSize);
  int frames = frontend.Process(pcm.data(), pcm.size(), features.data(),
                                static_cast<int>(features.size() / mww::kFeatureSize));

  std::vector<int> raw, frame_index;
  for (int i = 0; i < frames; i++) {
    int r = model->ProcessFrame(&features[static_cast<size_t>(i) * mww::kFeatureSize]);
    if (r == mww::Model::kNoInference) continue;
    raw.push_back(r);
    frame_index.push_back(i);
  }

  const mww::ModelInfo& info = model->info();
  std::printf("{\"stride\":%d,\"input_scale\":%.9g,\"input_zero_point\":%d,"
              "\"output_scale\":%.9g,\"output_zero_point\":%d,\"arena_used\":%zu,\"frames\":%d,",
              info.stride, info.input_scale, info.input_zero_point, info.output_scale,
              info.output_zero_point, info.arena_used, frames);
  std::printf("\"raw\":[");
  for (size_t i = 0; i < raw.size(); i++) std::printf(i ? ",%d" : "%d", raw[i]);
  std::printf("],\"frame\":[");
  for (size_t i = 0; i < frame_index.size(); i++) std::printf(i ? ",%d" : "%d", frame_index[i]);
  std::printf("]");
  if (dump_features) {
    std::printf(",\"features\":[");
    for (int i = 0; i < frames; i++) {
      std::printf(i ? ",[" : "[");
      for (int j = 0; j < mww::kFeatureSize; j++) {
        std::printf(j ? ",%u" : "%u", features[static_cast<size_t>(i) * mww::kFeatureSize + j]);
      }
      std::printf("]");
    }
    std::printf("]");
  }
  std::printf("}\n");
  return 0;
}
