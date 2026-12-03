#!/usr/bin/env python3
"""Import complete paired development speech into the existing local Voice Lab."""
from __future__ import annotations
import argparse
import hashlib
import html
import json
import os
import re
import shutil
import tempfile
import wave
from pathlib import Path
from urllib.parse import quote

def sha(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()

def require(condition: bool, message: str) -> None:
    if not condition:
        raise ValueError(message)

def wave_info(path: Path, metadata: dict) -> dict:
    with wave.open(str(path), "rb") as reader:
        channels, width, rate, frames = reader.getnchannels(), reader.getsampwidth(), reader.getframerate(), reader.getnframes()
        require(channels == 1 and width == 2 and rate == 24000 and frames > 0, f"Need nonempty mono PCM16 24 kHz WAV: {path}")
        require(len(reader.readframes(frames)) == frames * channels * width, f"Truncated WAV: {path}")
    if "samples" in metadata:
        require(frames == metadata["samples"], f"Reported sample count differs: {path}")
    require(metadata.get("eos_reached") is True, f"Natural completion must be observed: {path}")
    return {"samples": frames, "sample_rate": rate, "audio_seconds": frames / rate, "eos_reached": True}

def prepare(report: Path, bundle_id: str, expected: int) -> tuple[dict, list[tuple[Path, str]]]:
    source = json.loads(report.read_text())
    cases = source["cases"]
    require(len(cases) == expected and expected > 0, "Incomplete or unexpected case collection")
    require(len({row["id"] for row in cases}) == len(cases), "Duplicate case IDs")
    require(all(row.get("split") == "dev" for row in cases), "Only development samples may be imported")
    manifest = {
        "schema": 1, "bundle_id": bundle_id, "source_report_sha256": sha(report),
        "source_report_name": report.parent.name + "/" + report.name,
        "source_kind": source.get("kind"), "checkpoint_sha256": source.get("checkpoint_sha256"),
        "scope": "Complete unmodified PC development WAVs for human listening, not live latency evidence",
        "candidate": "Expanded GRU256 Code Predictor; experimental, not a saved voice default",
        "cases": [],
    }
    copies = []
    for number, case in enumerate(cases, 1):
        require(re.fullmatch(r"[a-zA-Z0-9_-]+", case["id"]) is not None, "Unsafe case ID")
        require(isinstance(case["text"], str) and case["text"].strip(), "Missing text")
        entry = {"id": case["id"], "text": case["text"], "split": "dev", "seed": case.get("seed")}
        for variant, label in [("teacher", "01-original-lami"), ("student", "02-experimental-gru")]:
            metadata = case[variant]
            path = Path(metadata["wav"])
            if not path.is_absolute():
                path = report.parent / path
            info = wave_info(path, metadata)
            digest = sha(path)
            filename = f"{number:02d}-{case['id']}-{label}-{digest[:10]}.wav"
            entry[variant] = dict(info, filename=filename, sha256=digest, bytes=path.stat().st_size)
            copies.append((path, filename))
        manifest["cases"].append(entry)
    return manifest, copies

def section_for(manifest: dict) -> str:
    bundle = manifest["bundle_id"]
    escape = html.escape
    parts = [
        f"<!-- BEGIN {bundle} -->",
        f'<section class="card voice-preview" id="{bundle}" style="scroll-margin-top:240px">',
        '<h2 style="font-size:18px;margin-top:0">LAMI — PC高速化候補の声を比較（2026-11-16）</h2>',
        f'<p>同じ{len(manifest["cases"])}文を、元のLAMIと今回の高速化候補で聴き比べられます。声の可愛らしさ、ノイズ、途中のトーンの変化をご確認ください。</p>',
        '<p>候補は試作版です。以下は保存済みの音声で、読み上げ開始の待ち時間はこの再生では比較できません。</p>',
        f'<p><a href="/?character={bundle}#summary">{len(manifest["cases"]) * 2}音声の評価・メモを開く</a></p>',
    ]
    for number, case in enumerate(manifest["cases"], 1):
        opened = " open" if number <= 2 else ""
        parts.extend([
            f'<details{opened} style="margin-top:16px">',
            f'<summary style="cursor:pointer;font-weight:700">{number}. {escape(case["text"])}</summary>',
            '<div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(230px,1fr));gap:12px;margin-top:12px">',
        ])
        for variant, label in [("teacher", "元のLAMI（PC合成）"), ("student", "高速化候補（PC合成・試作）")]:
            row = case[variant]
            element = f"{bundle}-{case['id']}-{variant}"
            url = "/audio/" + quote(bundle + "/" + row["filename"], safe="/")
            parts.append(f'<div><div id="{element}">{label}</div><div class="meta">音声 {row["audio_seconds"]:.2f}秒</div><audio controls preload="none" aria-labelledby="{element}" data-src="{url}"></audio></div>')
        parts.append("</div></details>")
    parts.extend(["</section>", f"<!-- END {bundle} -->", ""])
    return "\n".join(parts)

def apply(lab_root: Path, output: Path, manifest: dict, copies: list, section: str) -> dict:
    index = lab_root / "voice-review/index.html"
    samples = lab_root / "samples"
    reviews = lab_root / "voice_reviews.json"
    require(index.is_file() and samples.is_dir(), "Not an existing Voice Lab layout")
    bundle = manifest["bundle_id"]
    destination = samples / bundle
    variants = manifest.get("audio_variants", ["teacher", "student"])
    require(bool(variants) and len(set(variants)) == len(variants), "Invalid audio variants")
    current = index.read_bytes()
    require(b"function setupVoiceAudio(audio)" in current, "Voice Lab needs the lazy audio playback controller before importing data-src audio")
    marker = f"<!-- BEGIN {bundle} -->".encode()
    desired = json.dumps(manifest, ensure_ascii=False, indent=2) + "\n"
    if destination.exists():
        require((destination / "manifest.json").is_file(), "Existing destination is not this import")
        require((destination / "manifest.json").read_text() == desired, "Existing import provenance differs")
        require(section.encode() in current, "Existing import comparison section differs or is missing")
        for case in manifest["cases"]:
            for variant in variants:
                row = case[variant]
                require(sha(destination / row["filename"]) == row["sha256"], "Previously imported WAV changed")
        return {"status": "already_imported", "bundle_id": bundle, "source_report_sha256": manifest["source_report_sha256"]}
    require(marker not in current and current.count(b"<main>") == 1, "Ambiguous index insertion")
    require(not output.exists(), "Use a fresh output directory to retain the original index")
    output.mkdir(parents=True)
    (output / "index.before.html").write_bytes(current)
    (output / "section.html").write_text(section)
    (output / "manifest.json").write_text(desired)
    reviews_before = sha(reviews) if reviews.exists() else None
    server_before = sha(lab_root / "voice-review/server.py")
    staged = Path(tempfile.mkdtemp(prefix=".voice-import-", dir=lab_root))
    published = False
    expected_hashes = {case[variant]["filename"]: case[variant]["sha256"] for case in manifest["cases"] for variant in variants}
    try:
        for source, filename in copies:
            shutil.copyfile(source, staged / filename)
            require(sha(source) == sha(staged / filename) == expected_hashes[filename], "Source changed since manifest preparation")
        (staged / "manifest.json").write_text(desired)
        # The automatically scanned samples tree sees the group only after all files exist.
        require(index.read_bytes() == current, "Index changed concurrently; retry after review")
        staged.rename(destination)
        published = True
        replacement = current.replace(b"<main>", b"<main>\n" + section.encode(), 1)
        temporary = index.with_name(index.name + "." + bundle + ".tmp")
        require(not temporary.exists(), "Index temporary path already exists")
        temporary.write_bytes(replacement)
        require(index.read_bytes() == current, "Index changed concurrently before publication")
        os.replace(temporary, index)
    except Exception:
        if published and index.read_bytes() == current:
            shutil.rmtree(destination)
        raise
    finally:
        if staged.exists():
            shutil.rmtree(staged)
    require((sha(reviews) if reviews.exists() else None) == reviews_before, "Review file changed during import; inspect concurrent user activity")
    require(sha(lab_root / "voice-review/server.py") == server_before, "Server file changed during import")
    receipt = {
        "status": "imported", "bundle_id": bundle, "samples": len(copies),
        "source_report_sha256": manifest["source_report_sha256"],
        "index_before_sha256": hashlib.sha256(current).hexdigest(), "index_after_sha256": sha(index),
        "reviews_sha256_unchanged": reviews_before, "server_sha256_unchanged": server_before,
        "comparison_path": "/#" + bundle, "review_path": "/?character=" + bundle + "#summary",
        "audio_processing": "byte-for-byte copy; no cropping, gain normalization or resampling",
        "saved_voice_default_changed": False, "gpu_work": False,
    }
    (output / "receipt.json").write_text(json.dumps(receipt, ensure_ascii=False, indent=2) + "\n")
    return receipt

def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--lab-root", required=True, type=Path)
    parser.add_argument("--report", required=True, type=Path)
    parser.add_argument("--bundle-id", default="lami-qwen-gru-pc-20261116")
    parser.add_argument("--expected-cases", type=int, default=8)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--expected-checkpoint-sha256", required=True)
    args = parser.parse_args()
    require(re.fullmatch(r"[a-z0-9][a-z0-9-]+", args.bundle_id) is not None, "Unsafe bundle ID")
    manifest, copies = prepare(args.report, args.bundle_id, args.expected_cases)
    require(manifest["checkpoint_sha256"] == args.expected_checkpoint_sha256, "Unexpected candidate checkpoint")
    require(sha(args.report) == manifest["source_report_sha256"], "Source report changed during preparation")
    result = apply(args.lab_root, args.output, manifest, copies, section_for(manifest))
    print(json.dumps(result, ensure_ascii=False, indent=2))

if __name__ == "__main__":
    main()
