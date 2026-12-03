#!/usr/bin/env python3
"""Measure and save an opt-in original-prefix Voice Lab comparison on PC."""
import argparse, dataclasses, hashlib, json, time
from pathlib import Path
import numpy as np
import soundfile as sf
from prefix_streaming_tts import PcTtsConfig, PrefixStreamingTts
def sha(p): return hashlib.sha256(Path(p).read_bytes()).hexdigest()
def main():
    ap=argparse.ArgumentParser(description=__doc__)
    for option in ("config","corpus","reference-report","output"):
        ap.add_argument("--"+option,type=Path,required=True)
    args=ap.parse_args()
    args.output.mkdir(parents=True,exist_ok=False)
    config=PcTtsConfig(**json.loads(args.config.read_text()))
    cases=[r for r in json.loads(args.corpus.read_text())["records"] if r["id"] in ("dev-000","dev-001","dev-002")]
    assert len(cases)==3 and all(r["split"]=="dev" for r in cases)
    refs={r["id"]:r for r in json.loads(args.reference_report.read_text())["cases"]}
    variants=[("original",16),("current_k2",2),("balanced_k4",4),("quality_k8",8)]
    result=dict(schema=1,passed=False,scope="PC warm solo streaming; subjective voice quality pending. No Android or concurrent LLM measurements.",cases=[dict(**r,variants={}) for r in cases],warmup=[],source_sha256={p.name:sha(p) for p in [Path(__file__),Path(__file__).with_name("prefix_streaming_tts.py"),Path(__file__).parent.parent/"pc_stream/pc_streaming_tts.py"]})
    def save(): (args.output/"report.json").write_text(json.dumps(result,ensure_ascii=False,indent=2)+"\n")
    save()
    try:
        with PrefixStreamingTts(config) as tts:
            result["load_ms"]=tts.load_ms
            for name,keep in variants:
                tts.config=dataclasses.replace(config,seed=42,mode="student")
                warm=tts.generate("こんにちは。",lambda pcm: None,teacher_codebooks=keep)
                result["warmup"].append(dict(variant=name,elapsed_ms=warm["elapsed_ms"],first_pcm_ms=(warm["first_pcm_ns"]-warm["started_ns"])/1e6))
                for case in result["cases"]:
                    tts.config=dataclasses.replace(config,seed=case["seed"],mode="student")
                    out=args.output/case["id"]/name;out.mkdir(parents=True)
                    repeated=[];first_codes=None
                    for repeat in range(2):
                        chunks=[];events=[];callbacks=[]
                        def receive(pcm):
                            callbacks.append(time.monotonic_ns());chunks.append(pcm.copy())
                        r=tts.generate(case["text"],receive,teacher_codebooks=keep,on_event=events.append)
                        pcm=np.concatenate(chunks);codes=np.array(r["codes"],dtype=np.int64)
                        assert r["eos_reached"] and r["pcm_before_eos"] and r["codebooks"]==16
                        assert len(pcm)==r["pcm_samples"]==len(codes)*1920
                        assert np.isfinite(pcm).all() and np.abs(pcm).max()<1
                        reference=tts.decode_full(codes)
                        units=np.abs(np.round(pcm*32768).astype(np.int64)-np.round(reference*32768).astype(np.int64))
                        assert int(units.max())<=1
                        endpoint=None
                        if keep in (2,16):
                            key="student" if keep==2 else "teacher"
                            endpoint=bool(np.array_equal(codes,np.load(refs[case["id"]][key]["codes"])))
                            assert endpoint, (case["id"],name,"endpoint mismatch")
                        if first_codes is None:
                            first_codes=codes.copy()
                            np.save(out/"codes.npy",codes,allow_pickle=False)
                            sf.write(out/"stream.wav",pcm,24000,subtype="PCM_16")
                        else:
                            assert np.array_equal(codes,first_codes)
                        run=dict(repeat=repeat+1,rtf=r["elapsed_ms"]/(1000*r["duration_seconds"]),
                            first_pcm_ms=(callbacks[0]-r["started_ns"])/1e6,elapsed_ms=r["elapsed_ms"],
                            duration_seconds=r["duration_seconds"],codec_frames=r["codec_frames"],
                            cp_host_ms=r["cp_host_ms"],cp_gpu_ms=r["cp_gpu_ms"],samples=len(pcm),
                            eos_reached=r["eos_reached"],pcm_before_eos=r["pcm_before_eos"],
                            full_decode_pcm16_max_units=int(units.max()),previous_endpoint_codes_equal=endpoint,
                            codes_equal_first_repeat=True,codes_sha256=hashlib.sha256(codes.tobytes()).hexdigest(),
                            peak=float(np.abs(pcm).max()),rms=float(np.sqrt(np.mean(pcm**2))))
                        (out/f"run-{repeat+1}.json").write_text(json.dumps(dict(summary=run,generation=r,events=events,callbacks=callbacks),ensure_ascii=False,indent=2)+"\n")
                        repeated.append(run)
                        print(json.dumps(dict(case=case["id"],variant=name,**run),ensure_ascii=False),flush=True)
                    case["variants"][name]=dict(keep_original_codebooks=keep,wav=str((out/"stream.wav").resolve()),
                        wav_sha256=sha(out/"stream.wav"),codes=str((out/"codes.npy").resolve()),
                        samples=repeated[0]["samples"],sample_rate=24000,audio_seconds=repeated[0]["duration_seconds"],
                        eos_reached=True,pcm_before_eos=True,rtf=repeated[0]["rtf"],first_pcm_ms=repeated[0]["first_pcm_ms"],repeats=repeated)
                    save()
            for case in result["cases"]:
                teacher=np.load(case["variants"]["original"]["codes"])
                for name,keep in variants:
                    codes=np.load(case["variants"][name]["codes"])
                    same=bool(np.array_equal(teacher[0,:keep],codes[0,:keep]))
                    assert same,(case["id"],name,"first-frame original prefix mismatch")
                    case["variants"][name]["first_frame_original_prefix_equal"]=same
            result["passed"]=True
    except BaseException as e:
        result["error"]=dict(type=type(e).__name__,message=str(e));raise
    finally: save()
if __name__=="__main__": main()
