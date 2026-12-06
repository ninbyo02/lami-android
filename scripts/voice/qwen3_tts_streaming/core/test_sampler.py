"""Model-free parity checks against the original scalar sampler arithmetic."""
import math
import unittest
import warnings

import numpy as np

from streaming_tts import JavaRandom, sample_logits as candidate, _top_token_ids

# Frozen reference from the sampler before top-50 preselection was introduced.
def original(logits, random, allowed=None, seen=()):
    logits = np.array(logits, dtype=np.float32, copy=True)
    if logits.ndim != 1 or not np.isfinite(logits).all():
        raise ValueError("Sampler requires finite one-dimensional logits")
    for token in seen:
        logits[token] = (logits[token] * np.float32(1.05) if logits[token] < 0
                         else logits[token] / np.float32(1.05))
    if allowed is None:
        allowed = range(len(logits))
    candidates = sorted(((i, float(logits[i]) / 0.9) for i in allowed),
                        key=lambda item: (-item[1], item[0]))[:50]
    if not candidates:
        raise ValueError("No valid sampler tokens")
    peak = candidates[0][1]
    weights = [math.exp(score - peak) for _, score in candidates]
    target = random.next_double() * sum(weights)
    cumulative = 0.0
    for (token, _), weight in zip(candidates, weights):
        cumulative += weight
        if target < cumulative:
            return token
    return candidates[-1][0]


counts = dict(candidate_sets=0, seed_samples=0, boundary_samples=0, error_cases=0)


def prepared(logits, seen):
    values = np.array(logits, dtype=np.float32, copy=True)
    for token in seen:
        values[token] = (values[token] * np.float32(1.05) if values[token] < 0
                         else values[token] / np.float32(1.05))
    return values


def candidates(values, ids):
    if ids is None:
        ids = range(len(values))
    return sorted(((i, float(values[i]) / 0.9) for i in ids),
                  key=lambda item: (-item[1], item[0]))[:50]


def check(logits, allowed=None, seen=(), boundaries=False):
    snapshot = np.array(logits, copy=True)
    values = prepared(logits, seen)
    expected = candidates(values, allowed)
    actual = candidates(values, _top_token_ids(values, allowed))
    assert len(expected) == len(actual)
    for (i, score), (j, actual_score) in zip(expected, actual):
        assert i == j and type(i) is type(j), (i, j, type(i), type(j))
        assert score.hex() == actual_score.hex(), (score, actual_score)
    counts["candidate_sets"] += 1
    for seed in (42, -1, 0, 0x123456789ABC):
        a, b = JavaRandom(seed), JavaRandom(seed)
        left = original(logits, a, allowed, seen)
        right = candidate(logits, b, allowed, seen)
        assert left == right and type(left) is type(right), (seed, left, right)
        assert (a.state, a.draws) == (b.state, b.draws) and a.draws == 1
        counts["seed_samples"] += 1
    assert np.array_equal(snapshot, logits, equal_nan=True), "Input was modified"
    if boundaries:
        peak = expected[0][1]
        weights = [math.exp(score - peak) for _, score in expected]
        total = sum(weights)
        if math.isfinite(total):
            cumulative = 0.0
            probabilities = [0.0, math.nextafter(1.0, 0.0)]
            for weight in weights:
                cumulative += weight
                boundary = cumulative / total
                probabilities.extend((math.nextafter(boundary, 0.0), boundary,
                                      math.nextafter(boundary, math.inf)))
            for p in probabilities:
                a, b = FixedRandom(p), FixedRandom(p)
                assert original(logits, a, allowed, seen) == candidate(logits, b, allowed, seen), p
                assert a.draws == b.draws == 1
                counts["boundary_samples"] += 1


class FixedRandom:
    def __init__(self, p):
        self.p, self.draws = p, 0

    def next_double(self):
        self.draws += 1
        return self.p


def check_error(logits, allowed=None, seen=()):
    outcomes = []
    for function in (original, candidate):
        random = JavaRandom(42)
        try:
            result = function(logits, random, allowed, seen)
            outcomes.append(("ok", result, random.state, random.draws))
        except Exception as error:
            outcomes.append((type(error).__name__, str(error), random.state, random.draws))
    assert outcomes[0] == outcomes[1], outcomes
    counts["error_cases"] += 1


def run_correctness():
    generator = np.random.default_rng(320431)
    for n in (1, 2, 49, 50, 51, 64, 2048, 3072):
        for kind in ("normal", "equal", "ties", "signedzero", "extreme"):
            if kind == "normal":
                values = generator.normal(size=n).astype(np.float32)
            elif kind == "equal":
                values = np.full(n, -3, np.float32)
            elif kind == "ties":
                values = generator.integers(-3, 4, n).astype(np.float32)
            elif kind == "signedzero":
                values = np.zeros(n, np.float32)
                values[::2] = -0.0
            else:
                values = generator.choice(np.array([-np.finfo(np.float32).max,
                    -np.finfo(np.float32).tiny, -np.nextafter(np.float32(0), np.float32(1)),
                    0, np.nextafter(np.float32(0), np.float32(1)),
                    np.finfo(np.float32).tiny, np.finfo(np.float32).max], np.float32), n)
            check(values, boundaries=n in (51, 2048) and kind in ("normal", "equal", "ties"))
            check(values, list(range(n - 1, -1, -1)), seen=[0, 0, -1])
    for case in range(180):
        n = int(generator.choice([51, 64, 2048, 3072]))
        values = generator.normal(0, 8, n).astype(np.float32)
        if case % 3 == 0:
            values = np.round(values)
        ids = generator.integers(-n, n, int(generator.integers(51, n + 100)))
        if case % 4 == 0:
            allowed = [int(i) for i in ids]
        elif case % 4 == 1:
            allowed = tuple(int(i) for i in ids)
        elif case % 4 == 2:
            allowed = ids
        else:
            allowed = range(n - 1, -1, -1)
        seen = [int(i) for i in generator.integers(-n, n, int(generator.integers(0, 25)))]
        check(values, allowed, seen, boundaries=case < 3)
    # Actual main-mask shape, complete ties, repeated indices, and penalty overflow.
    for frame in (0, 2):
        check(generator.normal(size=3072).astype(np.float32),
              list(range(2048)) + ([2150] if frame >= 2 else []), set(range(30)))
    check(np.zeros(100, np.float32), list(range(-100, 100))[::-1], boundaries=True)
    check(np.zeros(100, np.float32), [7] * 100 + list(range(100)), boundaries=True)
    check(np.full(64, -np.finfo(np.float32).max, np.float32), seen=list(range(64)))
    check(np.array([-0.0, 0.0] * 32, np.float32), seen=[0, 0, -1])
    for values in ([], [float("nan")], [float("inf")], [[1.0, 2.0]]):
        check_error(values)
    for allowed in ([], [True] + list(range(63)), [False] * 64, np.ones(64, bool),
                    list(range(63)) + [64], list(range(63)) + [-65],
                    np.array([0] * 63 + [2**64-1], dtype=np.uint64),
                    list(range(63)) + [1.5], list(range(63)) + [10**100],
                    np.array(1), np.ones((64, 1), dtype=np.int64)):
        check_error(np.arange(64, dtype=np.float32), allowed)
    for seen in ([64], [-65], [1.5]):
        check_error(np.arange(64, dtype=np.float32), seen=seen)
    # Iterable fallback must consume the same IDs and draw exactly once.
    for make in (lambda: (i for i in range(64)), lambda: iter(range(63, -1, -1))):
        a, b = JavaRandom(42), JavaRandom(42)
        assert original(np.arange(64), a, make()) == candidate(np.arange(64), b, make())
        assert (a.state, a.draws) == (b.state, b.draws)
        counts["seed_samples"] += 1



class SamplerParityTests(unittest.TestCase):
    def test_runtime_sampler_matches_original_candidates_rng_and_boundaries(self):
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", RuntimeWarning)
            run_correctness()


if __name__ == "__main__":
    unittest.main(verbosity=2)
