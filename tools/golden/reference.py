#!/usr/bin/env python3
"""Computes reference outputs for every model x clip and writes them as JSON next to
the clips. Two references per clip:

* "raw":      pymicro-wakeword 2.5.0 (pymicro-features frontend + full TensorFlow Lite).
              The Python stack Home Assistant uses. Full TFLite's int8 kernels round
              differently from TFLite Micro, so single outputs can differ by a few steps;
              the tests require the same *detections* (sliding window over the cutoff).
* "raw_tflm": the official TFLite Micro Python runtime (pip "tflite-micro"), the same
              runtime family as ESPHome and the app. The app must match it exactly.

    pip install pymicro-wakeword==2.5.0 pymicro-features==2.0.2 numpy tflite-micro
    python3 tools/golden/reference.py --models app/src/main/assets/wakeword \
        --audio core/wakeword/src/test/resources/golden
"""
import argparse
import ctypes
import json
import wave
from pathlib import Path

import numpy as np
from pymicro_wakeword import MicroWakeWord, MicroWakeWordFeatures


RANDOM_SEED = 1234
RANDOM_FRAMES = 3000


def read_wav(path: Path) -> bytes:
    with wave.open(str(path), "rb") as w:
        assert w.getframerate() == 16000 and w.getnchannels() == 1 and w.getsampwidth() == 2
        return w.readframes(w.getnframes())


def raw_outputs(model: MicroWakeWord, features):
    """Runs the model exactly like MicroWakeWord.process_streaming_prob, but keeps the
    raw quantised output of every inference and the frame index that triggered it."""
    raw, frame_index, pending = [], [], []
    lib = model.lib
    for i, f in enumerate(features):
        pending.append(f)
        if len(pending) < model.stride:
            continue
        quant = np.round(
            np.concatenate(pending, axis=1) / model.input_scale + model.input_zero_point
        ).astype(model.input_dtype)
        pending.clear()
        lib.TfLiteTensorCopyFromBuffer(
            model.input_tensor, quant.ctypes.data_as(ctypes.c_void_p), quant.nbytes)
        lib.TfLiteInterpreterInvoke(model.interpreter)
        out = np.empty(1, dtype=model.output_dtype)
        lib.TfLiteTensorCopyToBuffer(
            model.output_tensor, out.ctypes.data_as(ctypes.c_void_p), out.nbytes)
        raw.append(int(out[0]))
        frame_index.append(i)
    return raw, frame_index


def tflm_raw_outputs(model_path: Path, features):
    """Same input path, run by the TFLite Micro Python interpreter."""
    from tflite_micro.python.tflite_micro import runtime  # pylint: disable=import-outside-toplevel

    interpreter = runtime.Interpreter.from_file(str(model_path), arena_size=256 * 1024)
    details = interpreter.get_input_details(0)
    scale = details["quantization_parameters"]["scales"][0]
    zero_point = details["quantization_parameters"]["zero_points"][0]
    stride = details["shape"][1]
    raw, pending = [], []
    for f in features:
        pending.append(f)
        if len(pending) < stride:
            continue
        quant = np.clip(
            np.round(np.concatenate(pending, axis=1) / scale + zero_point), -128, 127
        ).astype(np.int8)
        pending.clear()
        interpreter.set_input(quant, 0)
        interpreter.invoke()
        raw.append(int(interpreter.get_output(0).reshape(-1)[0]))
    return raw


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--models", required=True, help="directory with <name>.json + .tflite")
    parser.add_argument("--audio", required=True, help="directory with *.wav clips")
    args = parser.parse_args()

    audio_dir = Path(args.audio)
    reference = {}
    for manifest in sorted(Path(args.models).glob("*.json")):
        name = manifest.stem
        reference[name] = {}
        for wav in sorted(audio_dir.glob("*.wav")):
            model = MicroWakeWord.from_config(manifest)
            frontend = MicroWakeWordFeatures()
            features = list(frontend.process_streaming(read_wav(wav)))
            raw, frame_index = raw_outputs(model, features)
            reference[name][wav.stem] = {
                "stride": model.stride,
                "frames": len(features),
                "output_scale": model.output_scale,
                "output_zero_point": model.output_zero_point,
                "raw": raw,
                "raw_tflm": tflm_raw_outputs(manifest.parent / f"{name}.tflite", features),
                "frame": frame_index,
            }
            peak = max(raw) if raw else 0
            print(f"{name:12s} {wav.stem:22s} frames={len(features):4d} peak_raw={peak}")
            model.close()

    # Frontend features for one clip, to check the frontend bit for bit.
    frontend = MicroWakeWordFeatures()
    wav = audio_dir / "okay_nabu.wav"
    feats = [
        [int(round(v / 0.0390625)) for v in f.reshape(-1)]
        for f in frontend.process_streaming(read_wav(wav))
    ]
    (audio_dir / "reference_features_okay_nabu.json").write_text(json.dumps(feats))
    (audio_dir / "reference.json").write_text(json.dumps(reference, indent=1))

    # Random features (as the Voice Incubator's check_mixednet.py does): inputs no speech
    # produces, including values that saturate the int8 quantisation, to catch rounding
    # differences the clips never reach. Stored as uint16 little-endian, frames x 40, in the
    # frontend's own units (x 0.0390625 = the float features the model sees).
    # Half are uniform noise; half are the wake word clips' own features with noise added,
    # so the outputs cover the whole 0..255 range and not only "no wake word".
    rng = np.random.default_rng(RANDOM_SEED)
    speech = []
    for clip in ("okay_nabu", "hey_jarvis", "hey_mycroft", "alexa", "stop"):
        for f in MicroWakeWordFeatures().process_streaming(read_wav(audio_dir / f"{clip}.wav")):
            speech.append(np.round(f.reshape(40) / 0.0390625))
    speech = np.array(speech)
    half = RANDOM_FRAMES // 2
    noisy = np.tile(speech, (half // len(speech) + 1, 1))[:half] + rng.integers(-60, 61, size=(half, 40))
    uniform = rng.integers(0, 1024, size=(RANDOM_FRAMES - half, 40))
    random_u16 = np.concatenate([noisy, uniform]).clip(0, 4095).astype(np.uint16)
    extremes = rng.random(size=random_u16.shape)
    random_u16[extremes < 0.01] = 0
    random_u16[extremes > 0.99] = 4095
    (audio_dir / "random_features.bin").write_bytes(random_u16.astype("<u2").tobytes())
    random_features = [row.reshape(1, 1, 40).astype(np.float32) * np.float32(0.0390625) for row in random_u16]
    random_reference = {
        manifest.stem: tflm_raw_outputs(manifest.parent / f"{manifest.stem}.tflite", random_features)
        for manifest in sorted(Path(args.models).glob("*.json"))
    }
    (audio_dir / "reference_random.json").write_text(json.dumps(random_reference))


if __name__ == "__main__":
    main()
