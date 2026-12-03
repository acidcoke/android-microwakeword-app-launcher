#include <cmath>
#include <cstring>
#include <new>

#include "mww_engine.h"
#include "tensorflow/lite/micro/micro_allocator.h"
#include "tensorflow/lite/micro/micro_interpreter.h"
#include "tensorflow/lite/micro/micro_mutable_op_resolver.h"
#include "tensorflow/lite/micro/micro_resource_variable.h"
#include "tensorflow/lite/micro/micro_utils.h"
#include "tensorflow/lite/micro/schema/schema_generated.h"
#include "tensorflow/lite/micro/flatbuffer_utils.h"

namespace mww {

namespace {

// The op set ESPHome registers for microWakeWord streaming models.
constexpr int kNumOps = 20;
using OpResolver = tflite::MicroMutableOpResolver<kNumOps>;

bool RegisterOps(OpResolver* r) {
  return r->AddCallOnce() == kTfLiteOk && r->AddVarHandle() == kTfLiteOk &&
         r->AddReshape() == kTfLiteOk && r->AddReadVariable() == kTfLiteOk &&
         r->AddStridedSlice() == kTfLiteOk &&
         r->AddConcatenation() == kTfLiteOk &&
         r->AddAssignVariable() == kTfLiteOk && r->AddConv2D() == kTfLiteOk &&
         r->AddMul() == kTfLiteOk && r->AddAdd() == kTfLiteOk &&
         r->AddMean() == kTfLiteOk && r->AddFullyConnected() == kTfLiteOk &&
         r->AddLogistic() == kTfLiteOk && r->AddQuantize() == kTfLiteOk &&
         r->AddDepthwiseConv2D() == kTfLiteOk &&
         r->AddAveragePool2D() == kTfLiteOk && r->AddMaxPool2D() == kTfLiteOk &&
         r->AddPad() == kTfLiteOk && r->AddPack() == kTfLiteOk &&
         r->AddSplitV() == kTfLiteOk;
}

// Resource variables keep their metadata in a small separate arena (ESPHome and HA
// use 4 KB on 32-bit targets; pointers are wider here).
constexpr size_t kVariableArenaSize = 8 * 1024;
constexpr int kMaxResourceVariables = 32;
constexpr size_t kArenaAlignment = 16;

struct AlignedBuffer {
  std::unique_ptr<uint8_t[]> raw;
  uint8_t* data = nullptr;
  size_t size = 0;

  bool Allocate(size_t n) {
    raw.reset(new (std::nothrow) uint8_t[n + kArenaAlignment]);
    if (!raw) return false;
    auto addr = reinterpret_cast<uintptr_t>(raw.get());
    uintptr_t aligned = (addr + kArenaAlignment - 1) & ~(kArenaAlignment - 1);
    data = reinterpret_cast<uint8_t*>(aligned);
    size = n;
    std::memset(data, 0, n);
    return true;
  }
};

}  // namespace

struct Model::Impl {
  AlignedBuffer model_data;
  AlignedBuffer arena;
  AlignedBuffer variable_arena;
  OpResolver resolver;
  const tflite::Model* model = nullptr;
  tflite::MicroAllocator* variable_allocator = nullptr;
  tflite::MicroResourceVariables* variables = nullptr;
  std::unique_ptr<tflite::MicroInterpreter> interpreter;
  TfLiteTensor* input = nullptr;
  TfLiteTensor* output = nullptr;
};

int8_t QuantizeFeature(uint16_t value, float scale, int zero_point) {
  // Same arithmetic as pymicro-wakeword: float64, numpy's round-half-to-even.
  double q = std::nearbyint(static_cast<double>(value) * kFeatureScale /
                                static_cast<double>(scale) +
                            static_cast<double>(zero_point));
  if (q < -128.0) q = -128.0;
  if (q > 127.0) q = 127.0;
  return static_cast<int8_t>(q);
}

std::unique_ptr<Model> Model::Create(const uint8_t* data, size_t size,
                                     size_t arena_size, LoadError* error,
                                     std::string* message) {
  auto fail = [&](LoadError e, const std::string& m) -> std::unique_ptr<Model> {
    if (error) *error = e;
    if (message) {
      *message = m;
      std::string log = TakeLog();
      if (!log.empty()) *message += "\n" + log;
    }
    return nullptr;
  };
  TakeLog();

  if (data == nullptr || size == 0) return fail(LoadError::kInvalidModel, "Empty model file");
  if (size > kMaxModelBytes) {
    return fail(LoadError::kTooLarge, "Model is larger than " +
                                          std::to_string(kMaxModelBytes / 1024) + " KB");
  }

  std::unique_ptr<Model> m(new Model());
  m->impl_.reset(new Impl());
  Impl* d = m->impl_.get();

  if (!d->model_data.Allocate(size)) return fail(LoadError::kAllocationFailed, "Out of memory");
  std::memcpy(d->model_data.data, data, size);

  flatbuffers::Verifier verifier(d->model_data.data, size);
  if (!tflite::VerifyModelBuffer(verifier)) {
    return fail(LoadError::kInvalidModel, "Not a valid TensorFlow Lite model");
  }
  d->model = tflite::GetModel(d->model_data.data);
  if (d->model->version() != TFLITE_SCHEMA_VERSION) {
    return fail(LoadError::kSchemaVersion,
                "Unsupported model schema version " + std::to_string(d->model->version()));
  }

  if (!RegisterOps(&d->resolver)) return fail(LoadError::kAllocationFailed, "Op resolver full");
  const auto* codes = d->model->operator_codes();
  if (codes != nullptr) {
    for (const auto* code : *codes) {
      tflite::BuiltinOperator op = tflite::micro::GetBuiltinCode(code);
      if (op == tflite::BuiltinOperator_CUSTOM) {
        std::string name = code->custom_code() ? code->custom_code()->str() : "?";
        return fail(LoadError::kUnsupportedOp, "Unsupported custom operation: " + name);
      }
      if (d->resolver.FindOp(op) == nullptr) {
        return fail(LoadError::kUnsupportedOp,
                    std::string("Unsupported operation: ") + tflite::EnumNameBuiltinOperator(op));
      }
    }
  }

  if (!d->variable_arena.Allocate(kVariableArenaSize) || !d->arena.Allocate(arena_size)) {
    return fail(LoadError::kAllocationFailed, "Out of memory");
  }
  d->variable_allocator =
      tflite::MicroAllocator::Create(d->variable_arena.data, d->variable_arena.size);
  if (d->variable_allocator == nullptr) {
    return fail(LoadError::kAllocationFailed, "Could not create the variable allocator");
  }
  d->variables = tflite::MicroResourceVariables::Create(d->variable_allocator,
                                                        kMaxResourceVariables);
  if (d->variables == nullptr) {
    return fail(LoadError::kAllocationFailed, "Could not create resource variables");
  }
  d->interpreter.reset(new (std::nothrow) tflite::MicroInterpreter(
      d->model, d->resolver, d->arena.data, d->arena.size, d->variables));
  if (!d->interpreter) return fail(LoadError::kAllocationFailed, "Out of memory");
  if (d->interpreter->AllocateTensors() != kTfLiteOk) {
    return fail(LoadError::kAllocationFailed,
                "The model does not fit in the " + std::to_string(arena_size / 1024) +
                    " KB tensor arena");
  }

  d->input = d->interpreter->input(0);
  d->output = d->interpreter->output(0);
  if (d->input == nullptr || d->input->type != kTfLiteInt8 || d->input->dims == nullptr ||
      d->input->dims->size != 3 || d->input->dims->data[0] != 1 ||
      d->input->dims->data[2] != kFeatureSize || d->input->dims->data[1] < 1 ||
      d->input->dims->data[1] > 64) {
    return fail(LoadError::kBadInput, "Expected an int8 input of shape [1, stride, 40]");
  }
  if (d->output == nullptr ||
      (d->output->type != kTfLiteUInt8 && d->output->type != kTfLiteInt8) ||
      tflite::micro::ElementCount(*d->output->dims) != 1) {
    return fail(LoadError::kBadOutput, "Expected a single uint8 or int8 output value");
  }

  ModelInfo& info = m->info_;
  info.stride = d->input->dims->data[1];
  info.input_scale = d->input->params.scale;
  info.input_zero_point = d->input->params.zero_point;
  info.output_scale = d->output->params.scale;
  info.output_zero_point = d->output->params.zero_point;
  info.output_is_signed = d->output->type == kTfLiteInt8;
  info.arena_size = arena_size;
  info.arena_used = d->interpreter->arena_used_bytes();
  if (!(info.input_scale > 0) || !(info.output_scale > 0)) {
    return fail(LoadError::kBadInput, "The model is not quantised");
  }

  if (error) *error = LoadError::kOk;
  if (message) message->clear();
  return m;
}

Model::~Model() {
  if (impl_) impl_->interpreter.reset();
}

int Model::ProcessFrame(const uint16_t* features) {
  Impl* d = impl_.get();
  int8_t* dst = d->input->data.int8 + frames_buffered_ * kFeatureSize;
  for (int i = 0; i < kFeatureSize; i++) {
    dst[i] = QuantizeFeature(features[i], info_.input_scale, info_.input_zero_point);
  }
  if (++frames_buffered_ < info_.stride) return kNoInference;
  frames_buffered_ = 0;
  if (d->interpreter->Invoke() != kTfLiteOk) return kNoInference;
  return info_.output_is_signed ? static_cast<int>(d->output->data.int8[0])
                                : static_cast<int>(d->output->data.uint8[0]);
}

bool Model::Reset() {
  frames_buffered_ = 0;
  return impl_->interpreter->Reset() == kTfLiteOk;
}

}  // namespace mww
