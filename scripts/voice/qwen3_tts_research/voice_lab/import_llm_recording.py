#!/usr/bin/env python3
"""Publish one complete actual LLM-to-TTS synthesis recording for human listening."""
from __future__ import annotations
import argparse
import html
import hashlib
import json
import wave
from pathlib import Path
from urllib.parse import quote
import numpy as np
from import_cp_comparison import apply, require, sha, wave_info

def prepare(run_dir, checkpoint):
    report_path = run_dir / "report.json"
    source = report_path.read_bytes()
    report = json.loads(source)
    require(report["status"] == "passed" and report["error"] is None, "Incomplete or failed source run")
    require(report["mode"] == "actual_llm_and_tts", "Not an actual LLM/TTS run")
    require(report["llm"]["status"] == "complete" and report["llm"]["terminal"]["done"] is True, "LLM did not complete")
    phrases, tts = report["phrases"], report["tts"]
    require(len(phrases) == len(tts) == 4, "Expected four complete phrases")
    text = report["llm"]["text"]
    require("".join(p["text"] for p in phrases) == text, "Phrase text does not cover the LLM output")
    require("".join(p["text"] for p in report["deltas"]) == text, "Received deltas differ from final text")
    phrase_proof = []
    total = 0
    for index, (phrase, utterance) in enumerate(zip(phrases, tts)):
        require(phrase["index"] == utterance["phrase_index"] == index, "Phrase order differs")
        require(phrase["text"] == utterance["text"], "Spoken phrase text differs")
        require(utterance["mode"] == "student" and utterance["student_sha256"] == checkpoint, "Unexpected voice checkpoint")
        require(utterance["eos_reached"] is True and utterance["pcm_before_eos"] is True, "Incomplete incremental phrase")
        state = utterance["decoder_state"]
        require(state["finished"] is True and state["failed"] is False, "Decoder did not finish")
        require(utterance["codebooks"] == state["codebooks"] == 16, "Missing acoustic codebooks")
        frames = utterance["pcm_samples"]
        require(frames == utterance["independent_callback_samples"] == utterance["codec_frames"] * 1920, "Phrase sample accounting differs")
        require(utterance["pcm_chunks"] == utterance["independent_callback_chunks"], "Phrase chunk count differs")
        require(utterance["independent_callback_out_of_range_samples"] == 0, "Out-of-range synthesis samples")
        require(state["decoded_frames"] == utterance["codec_frames"], "Decoded frames differ")
        phrase_proof.append({"index":index, "text":phrase["text"], "start_sample":total,
            "samples":frames, "eos_reached":True, "decoder_finished":True, "chunks":utterance["pcm_chunks"]})
        total += frames
    audio = report["audio"]
    path = run_dir / "speech.wav"
    raw = run_dir / "speech.f32"
    require(path.resolve() == Path(audio["wav"]).resolve(), "Audio path differs")
    require(sha(raw) == audio["pcm_f32_sha256"], "Saved float PCM hash differs")
    info = wave_info(path, {"samples":total, "eos_reached":True})
    floats = np.fromfile(raw, dtype="<f4")
    require(len(floats) == total == audio["frames"] and np.isfinite(floats).all(), "Nonfinite or incomplete PCM")
    require(np.max(np.abs(floats)) < 1 and audio["clipped_samples"] == 0, "Clipped samples")
    with wave.open(str(path), "rb") as reader:
        pcm_bytes = reader.readframes(reader.getnframes())
        require(hashlib.sha256(pcm_bytes).hexdigest() == audio["wav_pcm16_sha256"], "Saved PCM16 payload hash differs")
        integers = np.frombuffer(pcm_bytes, dtype="<i2")
    expected = np.rint(floats * 32767).astype(np.int16)
    require(np.array_equal(expected, integers), "PCM16 WAV differs from the raw synthesized samples")
    require(report["playout"]["audio_frames"] == report["playout"]["software_played_frames"] == total, "Playback sample count differs")
    require(report["playout"]["unplayed_accepted_frames"] == 0, "Unplayed accepted samples")
    require(sum(segment["frames"] for segment in report["playout"]["segments"]) == total, "Playback segments are incomplete")
    require(report["pulse_null"]["submitted_frames"] == report["pulse_null"]["parent_acknowledged_frames"] == total, "Audio-server submitted frames differ")
    verification_path = run_dir / "event-verification.json"
    verification = json.loads(verification_path.read_text())
    require(verification["passed"] is True and not verification["problems"], "Independent event verification failed")
    for key in ["accepted_pcm_frames", "available_pcm_frames", "stored_pcm_frames", "tts_pcm_frames"]:
        require(verification[key] == total, "Independent event sample balance differs")
    digest = sha(path)
    row = dict(info, filename="01-llm-continuous-candidate-" + digest[:10] + ".wav",
        sha256=digest, bytes=path.stat().st_size, pcm_f32_sha256=sha(raw),
        pcm16_payload_sha256=audio["wav_pcm16_sha256"],
        finite=True, clipped_samples=0, exact_float_to_pcm16_quantization=True)
    group = "lami-qwen-llm-pc-20261116"
    manifest = {"schema":1, "bundle_id":group, "audio_variants":["student"],
        "source_report_sha256":sha(report_path), "event_verification_sha256":sha(verification_path),
        "checkpoint_sha256":checkpoint, "source_kind":"actual_llm_and_tts",
        "scope":"Candidate-only complete synthesized PCM from an actual LLM/TTS run; different text from fixed comparisons; not microphone or server-loopback recording",
        "llm_model":report["llm_config"]["model"], "phrases":phrase_proof,
        "recorded_software_underruns":report["playout"]["underrun_count"],
        "recorded_null_sink_recovered_underruns":report["pulse_null"]["recovered_underrun_count"],
        "timing_scope":"Source run diagnostics only; saved Voice Lab playback does not reproduce request latency or scheduling gaps",
        "cases":[{"id":"llm-continuous-001", "text":text, "student":row}]}
    require(report_path.read_bytes() == source, "Report changed during validation")
    return manifest, [(path,row["filename"])], source, verification_path.read_bytes()

def section_for(manifest):
    group = manifest["bundle_id"]
    row = manifest["cases"][0]["student"]
    url = "/audio/" + quote(group + "/" + row["filename"], safe="/")
    sentences = "".join("<li>" + html.escape(item["text"].strip()) + "</li>" for item in manifest["phrases"])
    return "\n".join([f"<!-- BEGIN {group} -->",
        f'<section class="card voice-preview" id="{group}" style="scroll-margin-top:240px">',
        '<h2 style="font-size:18px;margin-top:0">LAMI — PC・LLM逐次連携の音声（2026-11-16）</h2>',
        '<p>LLMが生成した4文を順に読み上げた、高速化候補の合成音声です。文のつながりと、続けて話したときの声色をご確認ください。</p>',
        '<p>以前の固定文の比較とは別の文章です。合成した音声をそのまま保存しており、生成開始までの待ち時間は含まれません。</p>',
        f'<p><a href="/?character={group}#summary">この音声の評価・メモを開く</a></p>',
        f'<div id="{group}-candidate">高速化候補（PC・LLM逐次連携）</div>',
        f'<div class="meta">4文 · 音声 {row["audio_seconds"]:.2f}秒</div>',
        f'<audio controls preload="none" aria-labelledby="{group}-candidate" data-src="{url}"></audio>',
        '<details><summary>読み上げた文章</summary><ol>' + sentences + '</ol></details>',
        '</section>', f"<!-- END {group} -->", ""])

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run-dir", required=True, type=Path)
    parser.add_argument("--lab-root", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--expected-checkpoint-sha256", required=True)
    args = parser.parse_args()
    manifest,copies,source,verification = prepare(args.run_dir,args.expected_checkpoint_sha256)
    result = apply(args.lab_root,args.output,manifest,copies,section_for(manifest))
    if result["status"] == "imported":
        (args.output/"report.snapshot.json").write_bytes(source)
        (args.output/"event-verification.snapshot.json").write_bytes(verification)
    print(json.dumps(result,ensure_ascii=False,indent=2))

if __name__ == "__main__":
    main()
