#!/usr/bin/env python3
"""Import a completed original/current/hybrid-prefix development comparison."""
from __future__ import annotations
import argparse
import hashlib
import html
import json
import math
import wave
from pathlib import Path
from urllib.parse import quote
import numpy as np
from import_cp_comparison import apply, require, sha, wave_info

VARIANTS = [
    ("original",16,"元のLAMI"),
    ("current_k2",2,"これまでの高速化候補"),
    ("balanced_k4",4,"元の処理を一部残す候補"),
    ("quality_k8",8,"元の処理を多めに残す候補"),
]

def prepare(report_path,baseline_path,checkpoint):
    source=report_path.read_bytes()
    report=json.loads(source)
    require(report.get("schema")==1 and report.get("passed") is True,"Comparison has not completed successfully")
    baseline=json.loads(baseline_path.read_text())
    require(baseline["checkpoint_sha256"]==checkpoint,"Unexpected prior student checkpoint")
    baseline_cases={row["id"]:row for row in baseline["cases"]}
    cases=report["cases"]
    require(len(cases)==3 and {c["id"] for c in cases}=={"dev-000","dev-001","dev-002"},"Expected three development utterances")
    manifest={"schema":1,"bundle_id":"lami-qwen-prefix-pc-20261117",
        "audio_variants":[v[0] for v in VARIANTS],
        "source_report_sha256":sha(report_path),"baseline_report_sha256":sha(baseline_path),
        "checkpoint_sha256":checkpoint,"scope":report["scope"],
        "subjective_voice_quality":"pending user listening",
        "speed_scope":"Warm solo PC streaming only; not concurrent LLM, Android, browser playback, or acoustic latency",
        "source_code_sha256":report["source_sha256"],"cases":[]}
    copies=[]
    for number,case in enumerate(cases,1):
        old=baseline_cases[case["id"]]
        require(case["split"]==old["split"]=="dev" and case["text"]==old["text"] and case["seed"]==old["seed"],"Comparison text, seed or split differs")
        require(set(case["variants"])=={v[0] for v in VARIANTS},"Missing or unexpected variant")
        entry={k:case[k] for k in ["id","text","seed","split"]}
        original_codes=np.load(case["variants"]["original"]["codes"],allow_pickle=False)
        for name,keep,label in VARIANTS:
            row=case["variants"][name]
            require(row["keep_original_codebooks"]==keep and row["eos_reached"] is True and row["pcm_before_eos"] is True,"Incomplete or mismatched variant")
            path=Path(row["wav"])
            require(sha(path)==row["wav_sha256"],"Saved WAV hash differs")
            info=wave_info(path,row)
            require(info["sample_rate"]==row["sample_rate"] and abs(info["audio_seconds"]-row["audio_seconds"])<1e-9,"Audio duration/rate differs")
            codes_path=Path(row["codes"])
            codes=np.load(codes_path,allow_pickle=False)
            require(codes.ndim==2 and codes.shape[1]==16 and len(codes)*1920==info["samples"],"Incomplete code/sample shape")
            require(np.issubdtype(codes.dtype,np.integer) and np.all((codes>=0)&(codes<2048)),"Invalid acoustic codes")
            code_payload_sha=hashlib.sha256(codes.tobytes()).hexdigest()
            require(np.array_equal(codes[0,:keep],original_codes[0,:keep]),"First-frame original prefix differs")
            if name in ["original","current_k2"]:
                role="teacher" if name=="original" else "student"
                require(np.array_equal(codes,np.load(old[role]["codes"],allow_pickle=False)),"Original/current endpoint differs from earlier comparison")
            with wave.open(str(path),"rb") as reader:
                pcm=np.frombuffer(reader.readframes(reader.getnframes()),dtype="<i2")
            require(np.all(np.abs(pcm.astype(np.int32))<32767),"Clipped PCM16 output")
            repeats=row["repeats"]
            require(len(repeats)==2 and {x["repeat"] for x in repeats}=={1,2},"Need two complete repeats")
            for repeat in repeats:
                require(repeat["eos_reached"] is True and repeat["pcm_before_eos"] is True and repeat["samples"]==info["samples"],"Incomplete repeated synthesis")
                require(repeat["codes_equal_first_repeat"] is True and repeat["codes_sha256"]==code_payload_sha,"Repeated code hash differs")
                require(repeat["codec_frames"]==len(codes) and repeat["full_decode_pcm16_max_units"]<=1,"Repeated waveform completeness/parity differs")
                require(all(math.isfinite(repeat[k]) for k in ["peak","rms","rtf","first_pcm_ms","elapsed_ms"]),"Nonfinite recorded synthesis")
                require(0<=repeat["peak"]<1 and repeat["rtf"]>0,"Invalid or clipped synthesis")
                require(math.isclose(repeat["rtf"],repeat["elapsed_ms"]/1000/info["audio_seconds"],rel_tol=1e-8),"Reported throughput differs")
            filename=f"{number:02d}-{case['id']}-{name}-{row['wav_sha256'][:10]}.wav"
            entry[name]=dict(info,filename=filename,sha256=row["wav_sha256"],bytes=path.stat().st_size,
                label=label,keep_original_codebooks=keep,codes_file_sha256=sha(codes_path),
                codes_payload_sha256=code_payload_sha,first_frame_original_prefix_equal=True,
                repeats=repeats,clipped_samples=0)
            copies.append((path,filename))
        manifest["cases"].append(entry)
    require(report_path.read_bytes()==source,"Source report changed while validating")
    return manifest,copies,source

def section_for(manifest):
    group=manifest["bundle_id"]
    parts=[f"<!-- BEGIN {group} -->",f'<section class="card voice-preview" id="{group}" style="scroll-margin-top:240px">',
        '<h2 style="font-size:18px;margin-top:0">LAMI — 元の声を残す割合の比較（2026-11-17）</h2>',
        '<p>同じ3文を、元のLAMI・これまでの高速化候補・元の処理を多く残した2候補で聴き比べられます。声の可愛らしさや自然さを、ご自身の耳でご確認ください。</p>',
        '<p>追加の2候補は未評価の試作です。速度の値はPC単独・モデル常駐後の生成測定です。以下は保存した音声の試聴です。</p>',
        '<p>「元の処理を多めに残す候補」は生成が音声の長さに追いつかないため、声質確認用です。</p>',
        f'<p><a href="/?character={group}#summary">12音声の評価・メモを開く</a></p>']
    for number,case in enumerate(manifest["cases"],1):
        opened=" open" if number==1 else ""
        parts += [f'<details{opened} style="margin-top:16px">',f'<summary style="cursor:pointer;font-weight:700">{number}. {html.escape(case["text"])}</summary>',
            '<div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(230px,1fr));gap:12px;margin-top:12px">']
        for name,keep,label in VARIANTS:
            row=case[name];identifier=f"{group}-{case['id']}-{name}"
            url="/audio/"+quote(group+"/"+row["filename"],safe="/")
            elapsed=[x["elapsed_ms"]/1000 for x in row["repeats"]]
            parts.append(f'<div><div id="{identifier}">{label}</div><div class="meta" style="white-space:normal">音声 {row["audio_seconds"]:.2f}秒 · PC生成 {min(elapsed):.2f}〜{max(elapsed):.2f}秒</div><audio controls preload="none" aria-labelledby="{identifier}" data-src="{url}"></audio></div>')
        parts.append("</div></details>")
    parts += ["</section>",f"<!-- END {group} -->",""]
    return "\n".join(parts)

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--report",type=Path,required=True)
    parser.add_argument("--baseline-report",type=Path,required=True)
    parser.add_argument("--expected-checkpoint-sha256",required=True)
    parser.add_argument("--lab-root",type=Path,required=True)
    parser.add_argument("--output",type=Path,required=True)
    args=parser.parse_args()
    manifest,copies,source=prepare(args.report,args.baseline_report,args.expected_checkpoint_sha256)
    result=apply(args.lab_root,args.output,manifest,copies,section_for(manifest))
    if result["status"]=="imported":(args.output/"report.snapshot.json").write_bytes(source)
    print(json.dumps(result,ensure_ascii=False,indent=2))

if __name__=="__main__":
    main()
