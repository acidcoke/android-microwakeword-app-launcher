// TFLM's logging hooks (replaces tensorflow/lite/micro/debug_log.cc). Messages go to
// logcat on Android (stderr on the host when MWW_LOG_STDERR is set) and are kept per
// thread, so a failed model load can report what TFLM complained about.
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <string>

#include "mww_engine.h"

#ifdef __ANDROID__
#include <android/log.h>
#endif

namespace {
thread_local std::string g_log;
constexpr size_t kMaxLog = 2048;
}  // namespace

namespace mww {
std::string TakeLog() {
  std::string s;
  s.swap(g_log);
  while (!s.empty() && (s.back() == '\n' || s.back() == '\r')) s.pop_back();
  return s;
}
}  // namespace mww

extern "C" void DebugLog(const char* format, va_list args) {
  char buf[512];
  vsnprintf(buf, sizeof(buf), format, args);
  if (g_log.size() < kMaxLog) g_log.append(buf);
#ifdef __ANDROID__
  __android_log_write(ANDROID_LOG_WARN, "microwakeword", buf);
#else
  static const bool to_stderr = std::getenv("MWW_LOG_STDERR") != nullptr;
  if (to_stderr) std::fputs(buf, stderr);
#endif
}

extern "C" int DebugVsnprintf(char* buffer, size_t buf_size, const char* format,
                              va_list vlist) {
  return vsnprintf(buffer, buf_size, format, vlist);
}
