#!/usr/bin/env python3
"""Train the small, PCM-driven Japanese vowel classifier used by sprite lip sync.

Supply synthesized Japanese speech WAVs (training and evaluation directories must
contain different utterances). The app's existing HuBERT phoneme model supplies
frame-level labels during training only. Requires numpy, scipy, soundfile,
onnxruntime and scikit-learn on the training host.
"""

import argparse
import hashlib
import json
from pathlib import Path
import struct

import numpy as np
import onnxruntime as ort
from scipy.signal import resample_poly
from scipy.special import softmax
import soundfile as sf
from sklearn.neural_network import MLPClassifier
from sklearn.preprocessing import StandardScaler


RATE = 8_000
WINDOW = 256
FFT = 512
BANDS = 32
HIDDEN = (48, 32)
LABELS = ("other", "a", "i", "u", "e", "o")
PROBABILITY_THRESHOLD = 0.60


def filters():
    mel = lambda frequency: np.log1p(frequency / 700)
    edges = 700 * np.expm1(np.linspace(mel(80), mel(3900), BANDS + 2))
    frequencies = np.arange(FFT // 2 + 1) * RATE / FFT
    return np.maximum(0, np.minimum(
        (frequencies[None, :] - edges[:-2, None]) / (edges[1:-1] - edges[:-2])[:, None],
        (edges[2:, None] - frequencies[None, :]) / (edges[2:] - edges[1:-1])[:, None],
    ))


FILTERS = filters()
HANN = np.hanning(WINDOW)


def features(wave):
    power = np.abs(np.fft.rfft((wave - wave.mean()) * HANN, n=FFT)) ** 2
    bands = FILTERS @ power
    return np.log(np.maximum(bands / max(bands.sum(), 1e-12), 1e-7)).astype(np.float32)


def downsample(wave, rate):
    # Same streaming, area-average decimation as the Android classifier.
    ends = (np.arange(1, len(wave) * RATE // rate + 1) * rate + RATE - 1) // RATE
    starts = np.r_[0, ends[:-1]]
    sums = np.r_[0.0, np.cumsum(wave, dtype=np.float64)]
    return np.asarray((sums[ends] - sums[starts]) / (ends - starts), dtype=np.float32)


def collect_files(dirs, limit, rng, seen):
    paths = []
    for folder in dirs:
        candidates = sorted(Path(folder).rglob("*.wav"))
        rng.shuffle(candidates)
        accepted = 0
        for path in candidates:
            digest = hashlib.sha256(path.read_bytes()).digest()
            if digest in seen:
                continue
            seen.add(digest)
            paths.append(path)
            accepted += 1
            if accepted >= limit:
                break
    return paths


def collect_examples(paths, session, vocabulary, rng, augment):
    examples, labels = [], []
    vowel_ids = {vocabulary[letter]: index for index, letter in enumerate(LABELS) if index}
    excluded = {vocabulary[key] for key in ("PAD", "SOS", "EOS", "UNK")}
    for index, path in enumerate(paths):
        wave, rate = sf.read(path, dtype="float32")
        if wave.ndim == 2:
            wave = wave.mean(axis=1)
        if rate < RATE or not 0.25 <= len(wave) / rate <= 15 or not np.isfinite(wave).all():
            continue
        pcm = downsample(wave, rate)
        teacher_pcm = resample_poly(wave, 16_000, rate).astype(np.float32)
        logits = session.run(None, {"input_values": np.pad(teacher_pcm, (8_000, 8_000))[None]})[0][0]
        probabilities = softmax(logits, axis=1)
        best_phones = probabilities.argmax(axis=1)
        for frame, probs in enumerate(probabilities):
            phone = int(probs.argmax())
            if phone in excluded or probs[phone] < 0.65:
                continue
            label = vowel_ids.get(phone, 0)
            # The HuBERT receptive field spans 25 ms; its output stride is 20 ms.
            center = frame * (RATE // 50) + 100 - RATE // 2
            if center < WINDOW // 2 or center + WINDOW // 2 >= len(pcm):
                continue
            variations = [(0, 1)]
            if augment:
                variations += [(-40, 1), (40, 1), (0, rng.uniform(0.82, 1.18))]
                if label:
                    # CTC usually emits a vowel early within its audible interval. Include
                    # the following voiced windows up to the next phoneme or 80 ms.
                    following = best_phones[frame + 1:frame + 5]
                    next_phone = next((i + 1 for i, value in enumerate(following)
                                       if value != phone and value not in excluded), 5)
                    variations += [(shift, 1) for shift in range(80, min(640, next_phone * (RATE // 50) - 80) + 1, 160)]
            for shift, scale in variations:
                positions = center + shift + (np.arange(WINDOW) - WINDOW // 2) * scale
                if positions[0] < 0 or positions[-1] >= len(pcm):
                    continue
                if scale == 1:
                    start = center + shift - WINDOW // 2
                    sample = pcm[start:start + WINDOW]
                else:
                    low, high = np.floor(positions).astype(int), np.ceil(positions).astype(int)
                    sample = pcm[low] + (positions - low) * (pcm[high] - pcm[low])
                if np.std(sample) < 0.004:
                    continue
                examples.append(features(sample))
                labels.append(label)
        if (index + 1) % 50 == 0:
            print(f"Processed {index + 1}/{len(paths)} WAVs ({len(labels)} labelled windows)", flush=True)
    return np.asarray(examples, dtype=np.float32), np.asarray(labels)


def isolated_examples(paths, rng):
    """Known sustained vowels generated using the TTS engine, named a-*.wav etc."""
    examples, labels = [], []
    for path in paths:
        label = LABELS.index(path.stem.split("-")[0])
        if label == 0:
            continue
        wave, rate = sf.read(path, dtype="float32")
        if wave.ndim == 2:
            wave = wave.mean(axis=1)
        if rate < RATE or len(wave) * RATE // rate < WINDOW or not np.isfinite(wave).all():
            continue
        pcm = downsample(wave, rate)
        windows = np.lib.stride_tricks.sliding_window_view(pcm, WINDOW)[::RATE // 100]
        volume = windows.std(axis=1)
        audible = np.flatnonzero(volume >= max(0.004, volume.max() * 0.12))
        if len(audible) < 5:
            continue
        # The central part is the sustained vowel; avoid the TTS onset and release.
        trim = max(1, len(audible) // 8)
        for index in audible[trim:-trim]:
            sample = windows[index]
            examples.append(features(sample))
            labels.append(label)
            center = index * (RATE // 100) + WINDOW // 2
            positions = center + (np.arange(WINDOW) - WINDOW // 2) * rng.uniform(0.83, 1.17)
            if positions[0] >= 0 and positions[-1] < len(pcm):
                altered = np.interp(positions, np.arange(len(pcm)), pcm)
                examples.append(features(altered))
                labels.append(label)
    return np.asarray(examples, dtype=np.float32), np.asarray(labels)


def write_model(path, model, scaler):
    first = model.coefs_[0] / scaler.scale_[:, None]
    biases = list(model.intercepts_)
    biases[0] = biases[0] - scaler.mean_ @ first
    weights = [first, *model.coefs_[1:]]
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("wb") as output:
        output.write(b"LVW1")
        output.write(struct.pack(">4I", BANDS, *HIDDEN, len(LABELS)))
        for weight, bias in zip(weights, biases):
            output.write(weight.astype(">f4").tobytes())
            output.write(bias.astype(">f4").tobytes())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--teacher", type=Path, required=True, help="Existing Japanese HuBERT ONNX model")
    parser.add_argument("--vocab", type=Path, required=True)
    parser.add_argument("--train-dir", action="append", required=True)
    parser.add_argument("--eval-dir", action="append", required=True)
    parser.add_argument("--isolated-train-dir", action="append", default=[], help="Known synthesized vowel WAVs named a-*.wav etc.")
    parser.add_argument("--limit", type=int, default=250, help="Maximum unique WAVs per directory")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    rng = np.random.default_rng(42)
    options = ort.SessionOptions()
    options.intra_op_num_threads = 2
    options.inter_op_num_threads = 1
    teacher = ort.InferenceSession(str(args.teacher), sess_options=options, providers=["CPUExecutionProvider"])
    vocabulary = json.loads(args.vocab.read_text())
    seen = set()
    validation = collect_files(args.eval_dir, min(args.limit, 80), rng, seen)
    training = collect_files(args.train_dir, args.limit, rng, seen)
    print(f"Training WAVs: {len(training)}, held-out WAVs: {len(validation)}", flush=True)
    x, y = collect_examples(training, teacher, vocabulary, rng, augment=True)
    if args.isolated_train_dir:
        isolated = collect_files(args.isolated_train_dir, args.limit, rng, seen)
        ix, iy = isolated_examples(isolated, rng)
        print(f"Isolated vowel WAVs: {len(isolated)}, labelled windows: {len(iy)}", flush=True)
        # The labelled sustained vowels compensate for the CTC model's short, sparse emissions.
        x, y = np.concatenate((x, np.tile(ix, (3, 1)))), np.concatenate((y, np.tile(iy, 3)))
    vx, vy = collect_examples(validation, teacher, vocabulary, rng, augment=False)
    counts = np.bincount(y, minlength=len(LABELS))
    if min(counts) < 100 or len(vy) == 0:
        raise RuntimeError(f"Insufficient acoustic training/validation examples: {counts}")
    # Balance the vowels and the non-vowel class so rare /u/ and /e/ are visible.
    target = min(18_000, int(np.median(counts)))
    balanced = np.concatenate([rng.choice(np.flatnonzero(y == i), target, replace=counts[i] < target)
                               for i in range(len(LABELS))])
    scaler = StandardScaler().fit(x[balanced])
    model = MLPClassifier(hidden_layer_sizes=HIDDEN, activation="relu", batch_size=128,
                          learning_rate_init=0.001, max_iter=80, early_stopping=True,
                          validation_fraction=0.1, n_iter_no_change=10, random_state=42)
    model.fit(scaler.transform(x[balanced]), y[balanced])
    probabilities = model.predict_proba(scaler.transform(vx))
    predictions = probabilities.argmax(axis=1)
    accepted = (predictions != 0) & (probabilities.max(axis=1) >= PROBABILITY_THRESHOLD)
    print("Training windows by class:", dict(zip(LABELS, counts.tolist())))
    print("Held-out window accuracy:", float((predictions == vy).mean()))
    print("Accepted vowel precision:", float((predictions[accepted] == vy[accepted]).mean()))
    print("Correct vowel coverage:", float(((predictions == vy) & accepted).sum() / (vy != 0).sum()))
    for index in range(1, len(LABELS)):
        mask = vy == index
        if mask.any():
            print(LABELS[index], "held-out count", int(mask.sum()), "correct selected fraction",
                  float((accepted[mask] & (predictions[mask] == index)).mean()))
    write_model(args.output, model, scaler)
    print(f"Wrote {args.output} ({args.output.stat().st_size} bytes)")


if __name__ == "__main__":
    main()
