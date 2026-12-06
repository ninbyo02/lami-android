#!/usr/bin/env python3
"""Check exported corpus and real playback separately; PCM is not a microphone recording."""
import argparse
import hashlib
import itertools
import json
from pathlib import Path
import re
import sys
import wave


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("run_dir", type=Path)
    parser.add_argument("--module-path", type=Path, action="append", default=[])
    parser.add_argument("--require-playback", action="store_true")
    parser.add_argument("--terms-file", type=Path,
                        default=Path(__file__).resolve().parents[2] / "app/src/androidTest/assets/tts/terms.tsv",
                        help="Terms for this run; pass the archived corpus when reviewing an older run")
    args = parser.parse_args()
    sys.path[:0] = [str(p) for p in args.module_path]
    import numpy as np
    root = args.run_dir.resolve()
    rate, window = 24000, 240
    summary = {"scope": "Generated PCM, not acoustic microphone measurement", "corpus": {}, "playback": {}, "review": []}
    wav_cache = {}

    def load(path):
        if path not in wav_cache:
            with wave.open(str(path), "rb") as source:
                assert (source.getframerate(), source.getnchannels(), source.getsampwidth()) == (rate, 1, 2), path
                wav_cache[path] = np.frombuffer(source.readframes(source.getnframes()), dtype="<i2")
        return wav_cache[path]

    def quiet(pcm, start, end):
        return float(np.mean((pcm[start:end].astype(float) / 32768) ** 2)) < .00001

    def inspect(pcm, segments, label):
        assert not (abs(pcm.astype(np.int32)) >= 32767).any(), (label, "clipping")
        pauses, edges = [], []
        assert segments[0]["start_frame"] == 0, (label, "unrequested opening padding")
        assert segments[-1]["end_frame"] == len(pcm), (label, "extra trailing samples")
        for index, segment in enumerate(segments):
            start, end = segment["start_frame"], segment["end_frame"]
            assert 0 <= start < end <= len(pcm)
            assert pcm[start] == pcm[end - 1] == 0, (label, "unfaded phrase edge", segment)
            edges.append([int(pcm[start]), int(pcm[end - 1])])
            part = pcm[start:end]
            energies = [quiet(part, i, min(i + window, len(part))) for i in range(0, len(part), window)]
            runs = []
            for flag, values in itertools.groupby(enumerate(energies), key=lambda item: item[1]):
                group = list(values)
                if flag and group[0][0] > 0 and group[-1][0] < len(energies) - 1:
                    runs.append(len(group) * 10)
            if runs and max(runs) > 260:
                summary["review"].append({"case": label, "phrase": segment["text"], "internal_quiet_ms": max(runs)})
            if not index:
                continue
            previous_end = segments[index - 1]["end_frame"]
            assert start >= previous_end and not pcm[previous_end:start].any(), (label, "nonzero padding")
            left = right = start
            while left >= window and quiet(pcm, left - window, left):
                left -= window
            while right + window <= len(pcm) and quiet(pcm, right, right + window):
                right += window
            measured = (right - left) * 1000 / rate
            breaks = segment["preceding_breaks"]
            target = max(650 if breaks >= 2 else 400 if breaks else 0,
                         350 if segment["preceding_example"] else 0, 250 if segment["preceding_comma"] else 0)
            if target:
                assert target <= measured <= target + 60, (label, "pacing", target, measured, segment)
                kind = "paragraph" if breaks >= 2 else "line" if breaks else "example" if segment["preceding_example"] else "comma"
                pauses.append({"kind": kind, "minimum_ms": target, "measured_ms": measured})
            elif measured > 260:
                summary["review"].append({"case": label, "phrase": segment["text"], "unmarked_join_quiet_ms": measured})
        return {"segments": len(segments), "zero_phrase_edges": len(edges), "pauses": pauses, "clipped_samples": 0}

    for backend in ["cpu", "npu"]:
        directory = root / (backend + "-corpus-wav")
        if not (directory / "report.json").exists():
            continue
        report = json.loads((directory / "report.json").read_text())
        assert not report["failures"] and len(report["cases"]) == report["source_cases"] > 0
        rows, seen = [], set()
        for row in report["cases"]:
            assert not row.get("error") and row["pcm_bit_exact"] and row["clipped_samples"] == 0, row
            if row["wav"] in seen:
                continue
            seen.add(row["wav"])
            pcm = load(directory / row["wav"])
            assert len(pcm) == row["samples"]
            rows.append({"id": row["id"], **inspect(pcm, row["segments"], backend + "/" + row["id"])})
        summary["corpus"][backend] = {"source_cases": report["source_cases"], "unique_plans": len(seen), "unique_phrases": report["unique_phrases"], "cases": rows}
    assert summary["corpus"], "No exported CPU/NPU corpus reports were found"
    if args.require_playback:
        assert set(summary["corpus"]) == {"cpu", "npu"}, "Both final provider corpora are required"

    def kana(text):
        return "".join(chr(ord(char) - 96) if "ァ" <= char <= "ヶ" else char for char in text)

    corpus = args.terms_file
    terms, aliases = [], {}
    for line in corpus.read_text().splitlines()[1:]:
        key, surface, reading, extra, _ = line.split("\t")
        terms.append(key)
        for word in [surface, reading] + extra.split("|"):
            if word:
                aliases[kana(word)] = key
    for backend in ["cpu", "npu"]:
        directory = root / (backend + "-pairs-wav")
        if not (directory / "report.json").exists():
            assert not args.require_playback, directory
            continue
        report = json.loads((directory / "report.json").read_text())
        assert report["pcm_bit_exact"] and report["text_complete"]
        assert report["tracks"] == 1 and report["output_type"] == 2 and report["underruns"] == 0
        assert report["played_frames"] >= report["samples"] and report["audio_before_text_finished_ms"] > 0
        pcm = load(directory / "reported-reply.wav")
        assert len(pcm) == report["samples"]
        words, compared = [], 0
        for segment in report["segments"]:
            phrase = segment["text"]
            word = re.sub(r"[\s（）()。！？!?「」『』【】\[\]]", "", phrase)
            words.append(aliases[kana(word)])
            key = hashlib.sha256(phrase.encode()).hexdigest()[:20]
            reference = load(root / (backend + "-corpus-wav") / "phrases" / (key + ".wav"))
            assert np.array_equal(pcm[segment["start_frame"]:segment["end_frame"]], reference), (backend, phrase)
            compared += 1
        pairs = set(zip(words, words[1:]))
        assert len(words) == len(terms) ** 2 + 1 and pairs == set(itertools.product(terms, repeat=2)), (backend, len(words), len(pairs))
        log = (root / (backend + "-pairs-logcat.txt")).read_text()
        assert ("reason=geniex_npu_reply" if backend == "cpu" else "backend=npu ") in log
        summary["playback"][backend] = {"words": len(words), "ordered_pairs": len(pairs), "corpus_reference_matches": compared,
                                       "samples": len(pcm), "seconds": len(pcm) / rate, "tracks": 1, "underruns": 0,
                                       "played_frames": report["played_frames"], **inspect(pcm, report["segments"], backend + "-pairs")}
    if args.require_playback:
        device = json.loads((root / "summary.json").read_text())
        home = device["tests"]["home"]
        assert home["passed"] and len(home["rounds"]) == 2
        log = (root / "home-logcat.txt").read_text()
        requests = {}
        for stage, rid, stamp in re.findall(r"(geniex_[a-z_]+) request_id=(\d+) elapsed_ms=(\d+)", log):
            requests.setdefault(rid, {})[stage] = int(stamp)
        requests = [row for row in requests.values() if "geniex_generation_done" in row]
        plays = re.findall(r"trace_id=(\d+) stage=audio_track_play elapsed_ms=\d+ realtime_ms=(\d+)", log)
        drains = re.findall(r"trace_id=(\d+) stage=audio_track_drained elapsed_ms=\d+ realtime_ms=(\d+) underruns=(\d+)", log)
        assert len(requests) == len(plays) == 2
        timings = []
        for request, (trace, play), row in zip(requests, plays, home["rounds"]):
            assert request["geniex_first_token"] < int(play) < request["geniex_generation_done"]
            assert any(key in request for key in ["geniex_session_prepared_used", "geniex_session_reused"])
            assert "geniex_session_open_start" not in request
            assert [int(u) for rid, _, u in drains if rid == trace] == [0]
            assert row["text_during_inference"] and row["audio_during_inference"]
            timings.append({**row, "underruns": 0,
                            "session": "prepared" if "geniex_session_prepared_used" in request else "reused",
                            "native_audio_before_generation_end_ms": request["geniex_generation_done"] - int(play)})
        assert "AudioTrack started; output_type=2 " in log
        summary["home"] = timings
    (root / "audio-review.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n")
    print(json.dumps({"corpus": {k: {a: b for a, b in v.items() if a != "cases"} for k, v in summary["corpus"].items()},
                      "playback": {k: {a: b for a, b in v.items() if a != "pauses"} for k, v in summary["playback"].items()},
                      "review": summary["review"], "home": summary.get("home")}, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
