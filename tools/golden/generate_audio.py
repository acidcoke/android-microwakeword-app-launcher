#!/usr/bin/env python3
"""Generates the golden-audio test clips (16 kHz, mono, PCM16 WAV).

Speech comes from Piper TTS with the public-domain LJSpeech voice
(en_US-ljspeech-medium), so the clips can be committed. microWakeWord models are
trained largely on Piper samples, which makes synthetic speech a fair positive.

Each clip: seeded low-level noise, 0.6 s lead-in, the phrase, 1.2 s tail.

    pip install piper-tts scipy numpy
    python3 tools/golden/generate_audio.py --voice en_US-ljspeech-medium.onnx \
        --out core/wakeword/src/test/resources/golden
"""
import argparse
import wave
from math import gcd
from pathlib import Path

import numpy as np
from scipy.signal import resample_poly

# name -> phrase. Positives first, then negatives.
CLIPS = {
    # Piper reads "Nabu" as "nab-you"; this spelling gives the intended "nah-boo".
    "okay_nabu": "Okay Naboo.",
    "hey_jarvis": "Hey Jarvis.",
    "alexa": "Alexa.",
    "hey_mycroft": "Hey Mycroft.",
    "stop": "Stop!",
    "neg_okay_no_problem": "Okay, no problem.",
    "neg_weather": "The weather is quite nice today, isn't it?",
    "neg_hey_there": "Hey there, how are you doing?",
}

RATE = 16000


def synthesize(voice, text: str) -> np.ndarray:
    chunks = []
    rate = None
    for chunk in voice.synthesize(text):
        rate = chunk.sample_rate
        chunks.append(np.frombuffer(chunk.audio_int16_bytes, dtype=np.int16))
    audio = np.concatenate(chunks).astype(np.float64)
    g = gcd(RATE, rate)
    return resample_poly(audio, RATE // g, rate // g)


def write_wav(path: Path, audio: np.ndarray) -> None:
    pcm = np.clip(np.round(audio), -32768, 32767).astype("<i2")
    with wave.open(str(path), "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(RATE)
        w.writeframes(pcm.tobytes())


def main() -> None:
    from piper import PiperVoice  # pylint: disable=import-outside-toplevel

    parser = argparse.ArgumentParser()
    parser.add_argument("--voice", required=True)
    parser.add_argument("--out", required=True)
    args = parser.parse_args()

    voice = PiperVoice.load(args.voice)
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    rng = np.random.default_rng(1234)

    sequence = []
    for name, text in CLIPS.items():
        speech = synthesize(voice, text)
        speech *= 0.5 * 32767 / max(1.0, np.max(np.abs(speech)))
        clip = np.concatenate([np.zeros(int(0.6 * RATE)), speech, np.zeros(int(1.2 * RATE))])
        clip += rng.normal(0.0, 30.0, clip.shape)
        write_wav(out / f"{name}.wav", clip)
        sequence.append(clip)
        print(f"{name}: {len(clip) / RATE:.2f} s")

    # One long clip with every phrase, for multi-model and streaming tests.
    write_wav(out / "sequence.wav", np.concatenate(sequence))


if __name__ == "__main__":
    main()
