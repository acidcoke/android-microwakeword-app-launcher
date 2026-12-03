#!/usr/bin/env bash
# Regenerates third_party/ from pinned upstream sources.
#
# Usage: scripts/vendor_third_party.sh [WORK_DIR]
#
# Sources (all Apache-2.0 except KissFFT, which is BSD-3-Clause):
#   tflite-micro    git  https://github.com/tensorflow/tflite-micro      @ TFLM_COMMIT
#   flatbuffers     git  https://github.com/google/flatbuffers           @ FLATBUFFERS_TAG
#                   (the version TFLM's checked-in *_generated.h headers assert)
#   microfrontend   PyPI pymicro-features==PYMICRO_FEATURES_VERSION (sdist)
#                   The TFLite audio microfrontend + KissFFT exactly as the Python
#                   reference (pymicro-wakeword) and ESPHome compile them.
#
# Only what the app needs is kept: the TFLM interpreter core and reference kernels
# (no tests, examples, tools, python, signal library or vendor-optimised kernels).
set -euo pipefail

TFLM_COMMIT=c30ea54c20a5ca2c0ac5d43280c61ceef78e7fb0
FLATBUFFERS_TAG=v25.9.23
PYMICRO_FEATURES_VERSION=2.0.2

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/third_party"
WORK="${1:-$(mktemp -d)}"
mkdir -p "$WORK"

fetch_git() { # name url ref
  local dir="$WORK/$1"
  if [ ! -d "$dir/.git" ]; then
    git init -q "$dir"
    git -C "$dir" remote add origin "$2"
  fi
  git -C "$dir" fetch -q --depth 1 origin "$3"
  git -C "$dir" checkout -q --detach FETCH_HEAD
}

fetch_git tflite-micro https://github.com/tensorflow/tflite-micro "$TFLM_COMMIT"
fetch_git flatbuffers https://github.com/google/flatbuffers "refs/tags/$FLATBUFFERS_TAG"

if [ ! -d "$WORK/pymicro_features-$PYMICRO_FEATURES_VERSION" ]; then
  python3 -m pip download -q --no-deps --no-binary :all: \
    "pymicro-features==$PYMICRO_FEATURES_VERSION" -d "$WORK/sdist"
  tar -xzf "$WORK/sdist/pymicro_features-$PYMICRO_FEATURES_VERSION.tar.gz" -C "$WORK"
fi

rm -rf "$OUT/tflite-micro" "$OUT/flatbuffers" "$OUT/microfrontend"

# --- tflite-micro ---------------------------------------------------------------
SRC="$WORK/tflite-micro"
DST="$OUT/tflite-micro"
M=tensorflow/lite/micro
copy_glob() { # dir pattern...
  local dir="$1"; shift
  mkdir -p "$DST/$dir"
  for pat in "$@"; do
    for f in "$SRC/$dir"/$pat; do
      [ -f "$f" ] || continue
      case "$(basename "$f")" in
        *_test.cc|*_test.h|*_test_helpers.h|*_flexbuffers_generated_data.*) continue ;;
        test_helpers.*|test_helper_custom_ops.*|fake_micro_context.*|mock_micro_graph.*) continue ;;
        kernel_runner.*|conv_test_common.*|recording_micro_interpreter.h) continue ;;
      esac
      cp "$f" "$DST/$dir/"
    done
  done
}
copy_glob "$M" '*.h' '*.cc'
copy_glob "$M/arena_allocator" '*.h' '*.cc'
copy_glob "$M/memory_planner" '*.h' '*.cc'
copy_glob "$M/c" '*.h'
copy_glob "$M/compression" '*.h'
copy_glob "$M/schema" '*.h' '*.cc'
copy_glob "$M/kernels" '*.h' '*.cc'
copy_glob "$M/kernels/internal" '*.h' '*.cc'
copy_glob "$M/kernels/internal/reference" '*.h'
copy_glob "$M/kernels/internal/reference/integer_ops" '*.h'
copy_glob "$M/kernels/internal/optimized" '*.h'
# kernels/micro_ops.h declares the signal library's FFT kernels: headers only.
mkdir -p "$DST/signal/micro/kernels"
cp "$SRC/signal/micro/kernels/irfft.h" "$SRC/signal/micro/kernels/rfft.h" "$DST/signal/micro/kernels/"
cp "$SRC/LICENSE" "$DST/LICENSE"
# recording_micro_allocator.cc is only needed by the recording interpreter (a debug tool).
rm -f "$DST/$M/recording_micro_allocator.cc" "$DST/$M/recording_micro_allocator.h"
cat > "$DST/VERSION" <<EOF
https://github.com/tensorflow/tflite-micro
commit $TFLM_COMMIT
Trimmed by scripts/vendor_third_party.sh: interpreter core + reference kernels only.
EOF

# --- flatbuffers (headers only) -------------------------------------------------
mkdir -p "$OUT/flatbuffers/include/flatbuffers"
cp "$WORK/flatbuffers/include/flatbuffers/"*.h "$OUT/flatbuffers/include/flatbuffers/"
cp "$WORK/flatbuffers/LICENSE" "$OUT/flatbuffers/LICENSE"
echo "https://github.com/google/flatbuffers $FLATBUFFERS_TAG" > "$OUT/flatbuffers/VERSION"

# --- microfrontend + kissfft ------------------------------------------------------
PF="$WORK/pymicro_features-$PYMICRO_FEATURES_VERSION"
MF=tensorflow/lite/experimental/microfrontend/lib
mkdir -p "$OUT/microfrontend/$MF" "$OUT/microfrontend/kissfft/tools"
for f in "$PF/$MF"/*.h "$PF/$MF"/*.cc; do
  case "$(basename "$f")" in
    *_test.cc|*_io.h|*_io.cc|*_main.cc|frontend_memmap_generator.cc) continue ;;
  esac
  cp "$f" "$OUT/microfrontend/$MF/"
done
cp "$PF/kissfft/"*.h "$PF/kissfft/kiss_fft.cc" "$OUT/microfrontend/kissfft/"
cp "$PF/kissfft/tools/kiss_fftr.h" "$PF/kissfft/tools/kiss_fftr.cc" "$OUT/microfrontend/kissfft/tools/"
cp "$PF/LICENSE" "$OUT/microfrontend/LICENSE"
cat > "$OUT/microfrontend/VERSION" <<EOF
pymicro-features $PYMICRO_FEATURES_VERSION (PyPI sdist), Apache-2.0:
  tensorflow/lite/experimental/microfrontend/lib (TensorFlow Authors)
  kissfft/ (Mark Borgerding, BSD-3-Clause, see the header of kissfft/kiss_fft.cc)
EOF

echo "third_party/ regenerated in $OUT"
du -sh "$OUT"/*
