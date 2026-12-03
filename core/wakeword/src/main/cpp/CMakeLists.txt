# Builds libmicrowakeword.so: TFLite Micro + the TFLite audio microfrontend + JNI.
#
# The same file builds for Android (through the Gradle externalNativeBuild) and for the
# host (unit tests on the JVM and the golden-audio tool):
#   cmake -S core/wakeword/src/main/cpp -B build/host -DMWW_HOST_TOOLS=ON && cmake --build build/host
cmake_minimum_required(VERSION 3.22)
project(microwakeword LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
if(NOT CMAKE_BUILD_TYPE)
  set(CMAKE_BUILD_TYPE Release)
endif()

option(MWW_HOST_TOOLS "Build the host command-line tool used by the golden-audio tests" OFF)

get_filename_component(REPO_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../.." ABSOLUTE)
set(THIRD_PARTY "${REPO_ROOT}/third_party")
set(TFLM_DIR "${THIRD_PARTY}/tflite-micro")
set(MICRO "${TFLM_DIR}/tensorflow/lite/micro")
set(FRONTEND_DIR "${THIRD_PARTY}/microfrontend")

# --- TensorFlow Lite Micro (reference kernels) ----------------------------------------
file(GLOB TFLM_SRCS CONFIGURE_DEPENDS
  "${MICRO}/*.cc"
  "${MICRO}/arena_allocator/*.cc"
  "${MICRO}/memory_planner/*.cc"
  "${MICRO}/schema/*.cc"
  "${MICRO}/kernels/*.cc"
  "${MICRO}/kernels/internal/*.cc")
# Logging hooks are provided by mww_log.cc.
list(REMOVE_ITEM TFLM_SRCS "${MICRO}/debug_log.cc")

add_library(tflm STATIC ${TFLM_SRCS})
target_include_directories(tflm PUBLIC "${TFLM_DIR}")
target_include_directories(tflm SYSTEM PUBLIC "${THIRD_PARTY}/flatbuffers/include")
target_compile_definitions(tflm PUBLIC
  TF_LITE_STATIC_MEMORY
  TF_LITE_DISABLE_X86_NEON
  FLATBUFFERS_LOCALE_INDEPENDENT=0)
target_compile_options(tflm PRIVATE
  -O3 -fno-exceptions -fno-rtti -fno-threadsafe-statics
  -ffunction-sections -fdata-sections
  -Wno-unused-parameter -Wno-sign-compare -Wno-deprecated-declarations)

# --- Audio microfrontend (fixed-point KissFFT) ----------------------------------------
set(MF "${FRONTEND_DIR}/tensorflow/lite/experimental/microfrontend/lib")
add_library(microfrontend STATIC
  "${MF}/kiss_fft_int16.cc"
  "${MF}/fft.cc"
  "${MF}/fft_util.cc"
  "${MF}/filterbank.cc"
  "${MF}/filterbank_util.cc"
  "${MF}/frontend.cc"
  "${MF}/frontend_util.cc"
  "${MF}/log_lut.cc"
  "${MF}/log_scale.cc"
  "${MF}/log_scale_util.cc"
  "${MF}/noise_reduction.cc"
  "${MF}/noise_reduction_util.cc"
  "${MF}/pcan_gain_control.cc"
  "${MF}/pcan_gain_control_util.cc"
  "${MF}/window.cc"
  "${MF}/window_util.cc")
target_include_directories(microfrontend PUBLIC "${FRONTEND_DIR}" "${FRONTEND_DIR}/kissfft")
target_compile_options(microfrontend PRIVATE -O3 -Wno-unused-parameter)

# --- Engine + JNI -----------------------------------------------------------------------
add_library(mww_engine STATIC mww_frontend.cc mww_model.cc mww_log.cc)
target_link_libraries(mww_engine PUBLIC tflm microfrontend)
target_include_directories(mww_engine PUBLIC "${CMAKE_CURRENT_SOURCE_DIR}")
target_compile_options(mww_engine PRIVATE -O3 -Wall -Wextra -Wno-unused-parameter)

if(ANDROID)
  add_library(microwakeword SHARED mww_jni.cc)
  find_library(log-lib log)
  target_link_libraries(microwakeword PRIVATE mww_engine ${log-lib} m)
  target_link_options(microwakeword PRIVATE
    -Wl,--gc-sections -Wl,--exclude-libs,ALL
    # 16 KB page sizes (required for Android 15+ devices).
    -Wl,-z,max-page-size=16384)
else()
  find_package(JNI)
  if(JNI_FOUND)
    add_library(microwakeword SHARED mww_jni.cc)
    target_include_directories(microwakeword PRIVATE ${JNI_INCLUDE_DIRS})
    target_link_libraries(microwakeword PRIVATE mww_engine m)
    target_link_options(microwakeword PRIVATE -Wl,--gc-sections)
  else()
    message(WARNING "JNI headers not found: skipping the host JNI library")
  endif()
endif()

if(MWW_HOST_TOOLS)
  add_executable(mww_cli tools/mww_cli.cc)
  target_link_libraries(mww_cli PRIVATE mww_engine m)
endif()
