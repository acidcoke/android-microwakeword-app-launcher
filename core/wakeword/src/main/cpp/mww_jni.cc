// JNI bindings for io.github.acidcoke.wwlauncher.wakeword.engine.NativeEngine.
// Handles are raw pointers in a jlong. 0 means "no object"; pointers can look negative
// on arm64 (tagged heap pointers), so errors are never encoded in the handle.
#include <jni.h>

#include <cstring>
#include <memory>
#include <string>

#include "mww_engine.h"

namespace {

constexpr const char* kClassName = "io/github/acidcoke/wwlauncher/wakeword/engine/NativeEngine";

thread_local std::string g_last_error;

template <typename T>
T* FromHandle(jlong h) {
  return reinterpret_cast<T*>(static_cast<intptr_t>(h));
}

jlong FrontendCreate(JNIEnv*, jclass, jint step_ms) {
  auto* f = new mww::Frontend(step_ms);
  if (!f->ok()) {
    delete f;
    return 0;
  }
  return reinterpret_cast<intptr_t>(f);
}

void FrontendDestroy(JNIEnv*, jclass, jlong h) { delete FromHandle<mww::Frontend>(h); }

void FrontendReset(JNIEnv*, jclass, jlong h) {
  if (h) FromHandle<mww::Frontend>(h)->Reset();
}

jint FrontendProcess(JNIEnv* env, jclass, jlong h, jshortArray samples, jint offset,
                     jint length, jshortArray out, jint max_frames) {
  if (!h || samples == nullptr) return 0;
  jsize n = env->GetArrayLength(samples);
  if (offset < 0 || length < 0 || offset + length > n) return 0;
  jsize out_len = out ? env->GetArrayLength(out) : 0;
  if (max_frames * mww::kFeatureSize > out_len) max_frames = out_len / mww::kFeatureSize;

  jshort* in = static_cast<jshort*>(env->GetPrimitiveArrayCritical(samples, nullptr));
  jshort* dst = out ? static_cast<jshort*>(env->GetPrimitiveArrayCritical(out, nullptr))
                    : nullptr;
  int frames = FromHandle<mww::Frontend>(h)->Process(
      reinterpret_cast<const int16_t*>(in + offset), static_cast<size_t>(length),
      reinterpret_cast<uint16_t*>(dst), max_frames);
  if (dst) env->ReleasePrimitiveArrayCritical(out, dst, 0);
  env->ReleasePrimitiveArrayCritical(samples, in, JNI_ABORT);
  return frames;
}

jlong ModelCreate(JNIEnv* env, jclass, jbyteArray model, jint arena_size,
                  jintArray error_out) {
  g_last_error.clear();
  if (model == nullptr) return 0;
  jsize n = env->GetArrayLength(model);
  jbyte* bytes = env->GetByteArrayElements(model, nullptr);
  mww::LoadError err = mww::LoadError::kOk;
  std::string message;
  std::unique_ptr<mww::Model> m = mww::Model::Create(
      reinterpret_cast<const uint8_t*>(bytes), static_cast<size_t>(n),
      static_cast<size_t>(arena_size), &err, &message);
  env->ReleaseByteArrayElements(model, bytes, JNI_ABORT);
  if (error_out != nullptr && env->GetArrayLength(error_out) > 0) {
    jint code = static_cast<jint>(err);
    env->SetIntArrayRegion(error_out, 0, 1, &code);
  }
  if (!m) {
    g_last_error = message;
    return 0;
  }
  return reinterpret_cast<intptr_t>(m.release());
}

jstring ModelLastError(JNIEnv* env, jclass) {
  if (g_last_error.empty()) return nullptr;
  return env->NewStringUTF(g_last_error.c_str());
}

void ModelDestroy(JNIEnv*, jclass, jlong h) { delete FromHandle<mww::Model>(h); }

jboolean ModelReset(JNIEnv*, jclass, jlong h) {
  return h && FromHandle<mww::Model>(h)->Reset() ? JNI_TRUE : JNI_FALSE;
}

// out: [stride, inputScale, inputZeroPoint, outputScale, outputZeroPoint, arenaSize, arenaUsed]
void ModelInfo(JNIEnv* env, jclass, jlong h, jfloatArray out) {
  if (!h || out == nullptr || env->GetArrayLength(out) < 7) return;
  const mww::ModelInfo& i = FromHandle<mww::Model>(h)->info();
  jfloat v[7] = {static_cast<jfloat>(i.stride),
                 i.input_scale,
                 static_cast<jfloat>(i.input_zero_point),
                 i.output_scale,
                 static_cast<jfloat>(i.output_zero_point),
                 static_cast<jfloat>(i.arena_size),
                 static_cast<jfloat>(i.arena_used)};
  env->SetFloatArrayRegion(out, 0, 7, v);
}

// Feeds `frames` frames starting at frame index `first_frame` of `features`. Writes the
// raw output of every inference that ran to `raw_out` and, if given, the index of the
// frame that completed it to `frame_out`. Returns the number of inferences.
jint ModelProcess(JNIEnv* env, jclass, jlong h, jshortArray features, jint first_frame,
                  jint frames, jintArray raw_out, jintArray frame_out) {
  if (!h || features == nullptr || frames <= 0) return 0;
  jsize n = env->GetArrayLength(features);
  if (first_frame < 0 || (first_frame + frames) * mww::kFeatureSize > n) return 0;
  jsize raw_cap = raw_out ? env->GetArrayLength(raw_out) : 0;
  jsize frame_cap = frame_out ? env->GetArrayLength(frame_out) : 0;
  auto* model = FromHandle<mww::Model>(h);

  jshort* f = static_cast<jshort*>(env->GetPrimitiveArrayCritical(features, nullptr));
  jint* raw = raw_out ? static_cast<jint*>(env->GetPrimitiveArrayCritical(raw_out, nullptr))
                      : nullptr;
  jint* idx = frame_out
                  ? static_cast<jint*>(env->GetPrimitiveArrayCritical(frame_out, nullptr))
                  : nullptr;
  int count = 0;
  for (int i = 0; i < frames; i++) {
    int frame = first_frame + i;
    int r = model->ProcessFrame(
        reinterpret_cast<const uint16_t*>(f + static_cast<size_t>(frame) * mww::kFeatureSize));
    if (r == mww::Model::kNoInference) continue;
    if (raw && count < raw_cap) raw[count] = r;
    if (idx && count < frame_cap) idx[count] = frame;
    count++;
  }
  if (idx) env->ReleasePrimitiveArrayCritical(frame_out, idx, 0);
  if (raw) env->ReleasePrimitiveArrayCritical(raw_out, raw, 0);
  env->ReleasePrimitiveArrayCritical(features, f, JNI_ABORT);
  return count;
}

const JNINativeMethod kMethods[] = {
    {const_cast<char*>("frontendCreate"), const_cast<char*>("(I)J"),
     reinterpret_cast<void*>(FrontendCreate)},
    {const_cast<char*>("frontendDestroy"), const_cast<char*>("(J)V"),
     reinterpret_cast<void*>(FrontendDestroy)},
    {const_cast<char*>("frontendReset"), const_cast<char*>("(J)V"),
     reinterpret_cast<void*>(FrontendReset)},
    {const_cast<char*>("frontendProcess"), const_cast<char*>("(J[SII[SI)I"),
     reinterpret_cast<void*>(FrontendProcess)},
    {const_cast<char*>("modelCreate"), const_cast<char*>("([BI[I)J"),
     reinterpret_cast<void*>(ModelCreate)},
    {const_cast<char*>("modelLastError"), const_cast<char*>("()Ljava/lang/String;"),
     reinterpret_cast<void*>(ModelLastError)},
    {const_cast<char*>("modelDestroy"), const_cast<char*>("(J)V"),
     reinterpret_cast<void*>(ModelDestroy)},
    {const_cast<char*>("modelReset"), const_cast<char*>("(J)Z"),
     reinterpret_cast<void*>(ModelReset)},
    {const_cast<char*>("modelInfo"), const_cast<char*>("(J[F)V"),
     reinterpret_cast<void*>(ModelInfo)},
    {const_cast<char*>("modelProcess"), const_cast<char*>("(J[SII[I[I)I"),
     reinterpret_cast<void*>(ModelProcess)},
};

}  // namespace

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
  JNIEnv* env = nullptr;
  if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
  jclass cls = env->FindClass(kClassName);
  if (cls == nullptr) return JNI_ERR;
  if (env->RegisterNatives(cls, kMethods, sizeof(kMethods) / sizeof(kMethods[0])) != 0) {
    return JNI_ERR;
  }
  env->DeleteLocalRef(cls);
  return JNI_VERSION_1_6;
}
