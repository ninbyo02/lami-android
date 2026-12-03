import numpy as np
GROUPS, VOCAB, TOP_K = 15, 2048, 50

def java_draws(frames, seed=42, include_talker=False):
    multiplier, mask = 0x5DEECE66D, (1 << 48) - 1
    state = (seed ^ multiplier) & mask
    output = np.empty((frames, GROUPS + 1), dtype=np.float64)
    for index in np.ndindex(output.shape):
        state = (state * multiplier + 11) & mask
        hi = state >> 22
        state = (state * multiplier + 11) & mask
        lo = state >> 21
        output[index] = ((hi << 27) + lo) * 2.0**-53
    return output if include_talker else output[:, 1:]


def sample_scores(logits, draw):
    if not np.isfinite(logits).all():
        raise ValueError("Nonfinite draft score")
    order = np.lexsort((np.arange(VOCAB), np.signbit(logits), -logits))[:TOP_K]
    scaled = logits[order].astype(np.float64) / 0.9
    weights = np.cumsum(np.exp(scaled - scaled[0]))
    return int(order[min(TOP_K - 1, np.searchsorted(weights, draw * weights[-1], side="right"))])

