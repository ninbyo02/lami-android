#!/usr/bin/env python3
"""Import a completed original/candidate PC streaming pair, without synthesis."""
from __future__ import annotations
import argparse
import html
import json
import math
import wave
from pathlib import Path
from urllib.parse import quote
import numpy as np
from import_cp_comparison import apply, sha, require, wave_info

def pcm16(path):
    with wave.open(str(path), "rb") as reader:
        return np.frombuffer(reader.readframes(reader.getnframes()), dtype="<i2").astype(np.int32)

def checked_run(run, case, role, checkpoint):
    report = run["report"]
    require(run["mode"] == report["mode"] == role and run["warmup"] is False, "Need selected warm run of the requested model")
    require(report["text"] == case["text"], "Streaming text differs from previous comparison")
    require(report["codebooks"] == 16 and report["pcm_before_eos"] is True, "Not a full-codebook incremental output")
    state = report["decoder_state"]
    require(state["finished"] is True and state["failed"] is False, "Decoder did not finish successfully")
    require(report["eos_reached"] is True, "Model did not reach EOS")
    if role == "student":
        require(report["student_sha256"] == checkpoint, "Unexpected student checkpoint")
    else:
        require(report["student_sha256"] is None, "Teacher reference uses a student")
    path, reference = Path(run["wav"]), Path(run["reference_wav"])
    require(sha(path) == run["wav_sha256"] and sha(reference) == run["reference_wav_sha256"], "Saved waveform differs from profile")
    metadata = {"samples": report["pcm_samples"], "eos_reached": report["eos_reached"]}
    info = wave_info(path, metadata)
    wave_info(reference, metadata)
    require(abs(info["audio_seconds"] - report["duration_seconds"]) < 1e-9, "Waveform duration differs from report")
    require(report["codec_frames"] * 1920 == info["samples"], "Frame/sample accounting differs")
    require(state["decoded_frames"] == report["codec_frames"], "Decoded frame count differs")
    codes = np.asarray(report["codes"])
    require(codes.shape == (report["codec_frames"], 16), "Unexpected acoustic-code shape")
    previous = np.load(case[role]["codes"], allow_pickle=False)
    require(np.array_equal(codes, previous), "Streaming codes differ from prior selected comparison")
    emitted = [event for event in run["events"] if event["event"] == "pcm_emitted"]
    require(len(emitted) == report["pcm_chunks"] == len(run["callback_monotonic_ns"]), "PCM chunk accounting differs")
    total = 0
    for index, event in enumerate(emitted):
        total += event["samples"]
        require(event["chunk"] == index and event["total_samples"] == total, "Non-contiguous PCM chunk accounting")
    require(total == info["samples"], "PCM chunks do not cover the whole WAV")
    timestamps = run["callback_monotonic_ns"]
    require(timestamps == sorted(timestamps), "Callback timestamps are not monotonic")
    require(timestamps[0] < report["codec_eos_ns"], "No callback before synthesis EOS")
    first_ms = (timestamps[0] - report["started_ns"]) / 1e6
    require(abs(first_ms - run["first_callback_ms"]) < 0.001, "Reported first callback timing differs")
    require(math.isclose(run["rtf"], report["elapsed_ms"] / 1000 / info["audio_seconds"], rel_tol=1e-8), "Reported RTF differs")
    difference = int(np.max(np.abs(pcm16(path) - pcm16(reference))))
    require(difference == run["stream_full_pcm16_max_units"] and difference <= 1, "Streaming/full-decode waveform difference exceeds recorded bound")
    return path, dict(info, sha256=sha(path), bytes=path.stat().st_size,
        run_index=run["index"], reference_wav_sha256=sha(reference),
        codes_sha256=sha(Path(case[role]["codes"])), codes_equal_previous_closedloop=True,
        full_decode_max_pcm16_units=difference, first_callback_ms=run["first_callback_ms"],
        rtf=run["rtf"], timing_scope="Recorded warm PC callback timings, not browser playback or Android timings",
        pcm_chunks=report["pcm_chunks"])

def section_for(manifest):
    group = manifest["bundle_id"]
    case = manifest["cases"][0]
    parts = [f"<!-- BEGIN {group} -->", f'<section class="card voice-preview" id="{group}" style="scroll-margin-top:240px">',
        '<h2 style="font-size:18px;margin-top:0">LAMI — PC逐次出力版（2026-11-16）</h2>',
        '<p>PCで生成しながら出力した、元のLAMIと高速化候補の音声です。声の可愛らしさ、ノイズ、トーンの変化を聴き比べられます。</p>',
        '<p>以下は逐次出力を保存した音声です。生成中の待ち時間や出力間隔は、この再生には含まれません。</p>',
        f'<p><a href="/?character={group}#summary">2音声の評価・メモを開く</a></p>',
        f'<p>{html.escape(case["text"])}</p>',
        '<div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(230px,1fr));gap:12px">']
    for role, label in [("teacher", "元のLAMI（PC逐次出力）"), ("student", "高速化候補（PC逐次出力・試作）")]:
        row = case[role]
        element = group + "-" + role
        url = "/audio/" + quote(group + "/" + row["filename"], safe="/")
        parts.append(f'<div><div id="{element}">{label}</div><div class="meta">音声 {row["audio_seconds"]:.2f}秒</div><audio controls preload="none" aria-labelledby="{element}" data-src="{url}"></audio></div>')
    parts += ["</div></section>", f"<!-- END {group} -->", ""]
    return "\n".join(parts)

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--lab-root", required=True, type=Path)
    parser.add_argument("--profile", required=True, type=Path)
    parser.add_argument("--closedloop-report", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--expected-checkpoint-sha256", required=True)
    args = parser.parse_args()
    source_bytes = args.profile.read_bytes()
    profile = json.loads(source_bytes)
    previous = json.loads(args.closedloop_report.read_text())
    cases = [row for row in previous["cases"] if row["id"] == "dev-000"]
    require(len(cases) == 1 and cases[0]["split"] == "dev", "Expected unique development comparison")
    case = cases[0]
    require(profile["config"]["seed"] == case["seed"] == 1100, "Seed differs")
    require(previous["checkpoint_sha256"] == args.expected_checkpoint_sha256, "Previous comparison has a different student")
    group = "lami-qwen-stream-pc-20261116"
    manifest = {"schema":1, "bundle_id":group, "source_report_sha256":sha(args.profile),
        "closedloop_report_sha256":sha(args.closedloop_report),
        "checkpoint_sha256":args.expected_checkpoint_sha256,
        "scope":"Complete saved original and candidate streaming PCM; same development text and seed. Full-decode references validate each model separately.",
        "cases":[{"id":case["id"], "text":case["text"], "split":"dev", "seed":case["seed"]}]}
    copies = []
    for index, role, label in [(2,"teacher","01-original-stream"),(3,"student","02-candidate-stream")]:
        selected = [run for run in profile["runs"] if run["index"] == index]
        require(len(selected) == 1, "Missing or duplicate selected run")
        path, row = checked_run(selected[0], case, role, args.expected_checkpoint_sha256)
        row["filename"] = label + "-" + row["sha256"][:10] + ".wav"
        manifest["cases"][0][role] = row
        copies.append((path, row["filename"]))
    require(args.profile.read_bytes() == source_bytes, "Profile changed while validating")
    result = apply(args.lab_root, args.output, manifest, copies, section_for(manifest))
    if result["status"] == "imported":
        (args.output / "profile.snapshot.json").write_bytes(source_bytes)
    print(json.dumps(result, ensure_ascii=False, indent=2))

if __name__ == "__main__":
    main()
