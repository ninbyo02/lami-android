import argparse
import concurrent.futures
import json
from pathlib import Path

import numpy as np
from extract_corpus import decode, run_features


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--count", type=int, default=480)
    p.add_argument("--seed", type=int, default=2051)
    p.add_argument("--serial", required=True)
    p.add_argument("--root", type=Path, required=True)
    p.add_argument("--selection", default="corpus-selection.json")
    p.add_argument("--base-features", default="features-expanded.npz")
    p.add_argument("--snr-min", type=float, default=5)
    p.add_argument("--snr-max", type=float, default=25)
    p.add_argument("--gain-jitter", action="store_true")
    a = p.parse_args()
    if a.snr_min > a.snr_max or a.count < 1:
        p.error("augmentation requires a positive count and an ordered SNR range")
    root = a.root
    files = json.loads((root / "corpus" / a.selection).read_text())["train"]
    rng = np.random.default_rng(a.seed)
    selected = rng.choice(len(files), a.count, replace=False)
    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as workers:
        clips = list(
            workers.map(decode, [root / "corpus" / files[i] for i in selected])
        )
    aug = []
    for i, pcm in enumerate(clips):
        signal = pcm[8000:-8000].astype(np.float64)
        tempo = rng.uniform(0.85, 1.15)
        signal = np.interp(
            np.arange(int(len(signal) / tempo)) * tempo, np.arange(len(signal)), signal
        )
        # Independently generated room reflections and speech babble from the training split.
        if rng.random() < 0.6:
            tap = np.zeros(int(16000 * rng.uniform(0.04, 0.17)) + 1)
            tap[0] = 1
            for _ in range(3):
                j = int(rng.integers(1, len(tap)))
                tap[j] += rng.uniform(0.1, 0.35) * (-1 if rng.random() < 0.5 else 1)
            signal = np.convolve(signal, tap, mode="full")
        signal = np.pad(signal, (8000, 8000))
        if rng.random() < 0.8:
            other = clips[(i + int(rng.integers(1, len(clips)))) % len(clips)][
                8000:-8000
            ].astype(float)
            noise = np.resize(other, len(signal))
        else:
            noise = rng.standard_normal(len(signal))
            noise = np.convolve(noise, np.array([0.15, 0.35, 0.35, 0.15]), mode="same")
        noise_rms = max(np.sqrt(np.mean(noise**2)), 1e-5)
        speech_rms = np.sqrt(np.mean(signal[8000:-8000] ** 2))
        snr = rng.uniform(a.snr_min, a.snr_max)
        signal += noise * (speech_rms / noise_rms) * 10 ** (-snr / 20)
        gain = rng.uniform(0.5, 1.0) if a.gain_jitter else 1.0
        signal = np.rint(
            signal * (16384 * gain / max(1, np.max(np.abs(signal))))
        ).astype("<i2")
        aug.append(signal)
    features = run_features(root, a.serial, aug)
    offsets = np.r_[0, np.cumsum([len(x) for x in features])]
    out = root / "results" / "features-augmented-only.npz"
    np.savez_compressed(
        out,
        frames=np.concatenate(features),
        offsets=offsets,
        names=np.array([files[i] for i in selected]),
        sample_counts=np.array([len(x) for x in aug]),
    )
    base = np.load(root / "results" / a.base_features)
    np.savez_compressed(
        root / "results" / "features-robust.npz",
        frames=np.concatenate([base["frames"], np.concatenate(features)]),
        offsets=np.r_[base["offsets"], offsets[1:] + len(base["frames"])],
        names=np.r_[base["names"], np.array([files[i] + "#aug" for i in selected])],
        sample_counts=np.r_[base["sample_counts"], [len(x) for x in aug]],
    )
    print(
        "Augmented",
        len(features),
        "utterances",
        int(offsets[-1]),
        "additional frames",
        flush=True,
    )


if __name__ == "__main__":
    main()
