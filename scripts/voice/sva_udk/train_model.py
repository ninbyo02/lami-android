"""Train independent diagonal Gaussian acoustic models and export a legacy UDK base model.

No Qualcomm model parameters are inputs. Features come from separately licensed
speech and the target device's existing front end.
"""

import argparse
import hashlib
import itertools
import json
import struct
import time
from pathlib import Path

import numpy as np
from sklearn.cluster import MiniBatchKMeans
from sklearn.mixture import GaussianMixture

DIM = 39
SILENCE_NAMES = ["ST_sp_2_1", "ST_sp_3_1", "ST_sp_4_1"]


def int_bytes(values):
    return np.asarray(values, dtype="<i4").tobytes()


def float_bytes(values):
    return np.asarray(values, dtype="<f4").tobytes()


def bank(means, variances, counts, weights):
    """Serialize one bank of diagonal Gaussian distributions."""
    means = np.asarray(means, dtype=np.float64)
    variances = np.asarray(variances, dtype=np.float64)
    assert means.shape == variances.shape and means.shape[1] == DIM
    assert np.isfinite(means).all() and (variances > 0).all()
    counts = np.asarray(counts, dtype=np.int32)
    assert sum(counts) == len(means)
    offsets = np.concatenate(([0], np.cumsum(counts[:-1])))
    weights = np.asarray(weights, dtype=np.float64)
    assert (weights > 0).all() and np.isfinite(weights).all()
    # -2 times the log density's data-independent part.
    constant = (
        DIM * np.log(2 * np.pi) + np.log(variances).sum(axis=1) - 2 * np.log(weights)
    )
    return (
        struct.pack("<3I", len(counts), len(means), DIM)
        + int_bytes(offsets)
        + int_bytes(counts)
        + float_bytes(constant)
        + float_bytes(means)
        + float_bytes(1 / variances)
    )


def fst(transitions, initial, names, penalty=1.0, silence_chain=False, max_arcs=None):
    """Create a small independently learned state-loop graph.

    Output labels advance the acoustic-state sequence only when a state changes.
    Each state can stay active for multiple frames.
    """
    states = len(names) - 1
    links = []
    offsets = []
    arc_specs = []
    # State zero is the initial graph node and does not have an acoustic Gaussian.
    for source in range(states + 1):
        targets = list(range(1, states + 1))
        if silence_chain:
            if source == 0:
                targets = [1]
            elif source in (1, 2):
                targets = [source, source + 1]
            elif source == 3:
                targets = [3] + list(range(4, states + 1))
            else:
                targets = [1] + list(range(4, states + 1))
        if max_arcs and source > 3 and len(targets) > max_arcs:
            distribution = transitions[source - 1]
            allowed = np.asarray(targets)
            best = allowed[np.argsort(distribution[allowed - 1])[-max_arcs:]]
            targets = sorted(set(best.tolist() + [source, 1]))
        offsets.append(len(links))
        links.append(len(targets))
        for target in targets:
            if silence_chain and source in (1, 2):
                probability = 0.85 if target == source else 0.15
            elif silence_chain and source == 0:
                probability = 1.0
            else:
                distribution = initial if not source else transitions[source - 1]
                probability = (
                    distribution[target - 1]
                    / distribution[np.asarray(targets) - 1].sum()
                )
            output = target if target != source else 0
            # Arc cost is negative log probability. The SVA decoder converts cost
            # to a score using its runtime language-model scale.
            score = float(-np.log(max(probability, 1e-12)) * penalty)
            links.append(len(arc_specs))
            arc_specs.append((target, output, score, target))
    finals = [offsets[3]] if silence_chain else offsets[1:]
    arcs = b"".join(
        struct.pack("<hhfi", inp, out, score, offsets[target])
        for inp, out, score, target in arc_specs
    )
    stringbuf = bytearray()
    stringoffs = []
    for name in names:
        stringoffs.append(len(stringbuf))
        stringbuf.extend(name.encode("ascii") + b"\0")
    return (
        struct.pack("<2I", len(offsets), len(links))
        + int_bytes(links)
        + struct.pack("<I", len(finals))
        + int_bytes(finals)
        + struct.pack("<I", len(arc_specs))
        + arcs
        + struct.pack("<I", len(names))
        + int_bytes(stringoffs)
        + struct.pack("<I", len(stringbuf))
        + stringbuf
    )


def fit_clusters(x, k, seed):
    # Normalize dimensions for the clustering initialization, then use the
    # original compatible feature coordinates in the exported likelihoods.
    scales = np.maximum(x.std(axis=0), 1e-4)
    km = MiniBatchKMeans(
        n_clusters=k,
        n_init=3,
        batch_size=4096,
        random_state=seed,
        max_iter=100,
        reassignment_ratio=0.005,
    )
    labels = km.fit_predict(x / scales)
    means = []
    variances = []
    floor = np.maximum(x.var(axis=0) * 0.035, 1e-5)
    for i in range(k):
        features = x[labels == i]
        if len(features) < 4:
            means.append(km.cluster_centers_[i] * scales)
            variances.append(np.maximum(x.var(axis=0), floor))
        else:
            means.append(features.mean(axis=0))
            variances.append(np.maximum(features.var(axis=0), floor))
    return np.asarray(means), np.asarray(variances), scales


def classify(x, means, vars):
    # Streaming diagonal Gaussian maximum-likelihood state assignment.
    x = np.asarray(x, dtype=np.float32)
    means = np.asarray(means, dtype=np.float32)
    vars = np.asarray(vars, dtype=np.float32)
    inverse = 1 / vars
    linear = means * inverse
    const = np.log(vars).sum(axis=1) + (means * linear).sum(axis=1)
    pieces = []
    for start in range(0, len(x), 4096):
        batch = x[start : start + 4096]
        squared = (batch * batch) @ inverse.T - 2 * (batch @ linear.T) + const
        pieces.append(np.argmin(squared, axis=1))
    return np.concatenate(pieces)


def refine_clusters(features, means, variances, iterations):
    """Refine acoustic states in their original diagonal-Gaussian feature space."""
    if iterations == 0:
        return means, variances

    # A variance floor learned from the full training corpus keeps sparse states
    # useful for new speakers and prevents a state from collapsing on a few frames.
    floor = np.maximum(features.var(axis=0) * 0.035, 1e-5)
    count_states = len(means)
    for _ in range(iterations):
        labels = classify(features, means, variances)
        counts = np.bincount(labels, minlength=count_states)
        sums = np.zeros(means.shape, dtype=np.float64)
        squares = np.zeros(means.shape, dtype=np.float64)
        np.add.at(sums, labels, features)
        np.add.at(squares, labels, features.astype(np.float64) ** 2)
        reliable = counts >= 16
        updated_means = sums[reliable] / counts[reliable, None]
        updated_variances = (
            squares[reliable] / counts[reliable, None] - updated_means**2
        )
        means[reliable] = updated_means
        variances[reliable] = np.maximum(updated_variances, floor)
    return means, variances


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--features", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--states", type=int, default=64)
    parser.add_argument("--background", type=int, default=16)
    parser.add_argument("--background-samples", type=int, default=50000)
    parser.add_argument("--refine-iterations", type=int, default=0)
    parser.add_argument("--penalty", type=float, default=1.0)
    parser.add_argument("--seed", type=int, default=2048)
    parser.add_argument("--silence-floor", type=float, default=0.035)
    parser.add_argument("--speech-scale", type=float, default=1.0)
    parser.add_argument("--silence-chain", action="store_true")
    parser.add_argument("--max-arcs", type=int)
    args = parser.parse_args()
    if args.refine_iterations < 0 or args.background_samples < 1:
        parser.error(
            "refine iterations must be nonnegative and background samples positive"
        )
    start = time.monotonic()
    data = np.load(args.features, allow_pickle=False)
    frames = data["frames"]
    offsets = data["offsets"]
    assert frames.shape[1] == DIM and np.isfinite(frames).all()
    # Features at the ends of the padded utterances are independent silence examples.
    speech = []
    silence = []
    for a, b in itertools.pairwise(offsets):
        section = frames[a:b]
        if len(section) < 100:
            continue
        silence.extend([section[:30], section[-30:]])
        speech.append(section[40:-40])
    silence = np.concatenate(silence)
    speech = np.concatenate(speech)
    print("Train features:", len(speech), "speech", len(silence), "silence", flush=True)
    sm, sv, _ = fit_clusters(silence, 3, args.seed)
    am, av, _ = fit_clusters(speech, args.states, args.seed + 1)
    am, av = refine_clusters(speech, am, av, args.refine_iterations)
    if args.silence_floor > 0.035:
        sm[:] = silence.mean(axis=0)
        sv[:] = np.maximum(silence.var(axis=0), args.silence_floor)
    am_var = np.maximum(av * args.speech_scale, 0.001)
    means = np.concatenate([sm, am])
    variances = np.concatenate([sv, am_var])
    states = len(means)
    print("Fit", states, "independent acoustic states", flush=True)
    # Background density is shared by all personalized keyword models.
    rng = np.random.default_rng(args.seed)
    bg = frames[
        rng.choice(
            len(frames), size=min(args.background_samples, len(frames)), replace=False
        )
    ]
    bgmodel = GaussianMixture(
        n_components=args.background,
        covariance_type="diag",
        reg_covar=1e-5,
        max_iter=80,
        random_state=args.seed,
    )
    bgmodel.fit(bg)
    print(
        "Background converged:",
        bgmodel.converged_,
        "iterations:",
        bgmodel.n_iter_,
        flush=True,
    )
    # Learn transition priors from the independent training recordings.
    transitions = np.full((states, states), 0.25, dtype=np.float64)
    initial = np.full(states, 0.5, dtype=np.float64)
    labels = classify(frames, means, variances)
    for a, b in itertools.pairwise(offsets):
        sequence = labels[a:b]
        if len(sequence):
            initial[sequence[0]] += 1
            np.add.at(transitions, (sequence[:-1], sequence[1:]), 1)
    transitions /= transitions.sum(axis=1, keepdims=True)
    initial /= initial.sum()
    names = (
        ["<eps>"]
        + SILENCE_NAMES
        + [f"LAMI_acoustic_{i:04d}" for i in range(args.states)]
    )
    data_bytes = (
        b"LMFORUDK"
        + struct.pack("<4H", 0x0409, 1, 0, 0)
        + bank(means, variances, [0] + [1] * states, np.ones(states))
        + bank(
            bgmodel.means_, bgmodel.covariances_, [0, args.background], bgmodel.weights_
        )
        + fst(
            transitions,
            initial,
            names,
            args.penalty,
            silence_chain=args.silence_chain,
            max_arcs=args.max_arcs,
        )
    )
    args.output.write_bytes(data_bytes)
    np.savez(
        args.output.with_suffix(".parameters.npz"),
        means=means,
        variances=variances,
        background_means=bgmodel.means_,
        background_variances=bgmodel.covariances_,
        background_weights=bgmodel.weights_,
        transitions=transitions,
        initial=initial,
    )
    meta = {
        "source_feature_sha256": hashlib.sha256(args.features.read_bytes()).hexdigest(),
        "sha256": hashlib.sha256(data_bytes).hexdigest(),
        "file_size": len(data_bytes),
        "independent_acoustic_states": states,
        "background_gaussians": args.background,
        "background_samples": min(args.background_samples, len(frames)),
        "refine_iterations": args.refine_iterations,
        "training_frames": len(frames),
        "recording_count": len(offsets) - 1,
        "seed": args.seed,
        "transition_penalty": args.penalty,
        "silence_floor": args.silence_floor,
        "speech_scale": args.speech_scale,
        "silence_chain": args.silence_chain,
        "max_arcs": args.max_arcs,
        "training_seconds": round(time.monotonic() - start, 3),
    }
    args.output.with_suffix(".json").write_text(json.dumps(meta, indent=2) + "\n")
    print(json.dumps(meta, indent=2), flush=True)


if __name__ == "__main__":
    main()
