#!/usr/bin/env python3
"""Build the FP32 variable-length Light5 experiment (VE64x128 / vocoder64).

Run torch in the frozen-model-port environment, use export_supertonic_light5_gpu
litert in the converter environment, then package here. No training or playback.
"""
import argparse
import json
from pathlib import Path
import shutil
import sys

from probe_supertonic_light5_gpu import VECTOR_INPUTS, VECTOR_SHA256, VOCODER_SHA256, load_module, parity, require, sha256, write_json
from prepare_supertonic_light5_gpu_probe import LITERT_ARM64, checksum_list


def prepare(args):
    import numpy as np
    import onnxruntime as ort
    import torch
    from prepare_supertonic_npu import fix_onnx
    from supertonic_gpu_static import specialize
    torch.set_num_threads(2)
    source = args.model_port / "models"
    require(sha256(source / "vector_estimator.onnx") == VECTOR_SHA256, "FP32 vector differs")
    require(sha256(source / "vocoder.onnx") == VOCODER_SHA256, "FP32 vocoder differs")
    fixed = args.output / "vector-edge-t64-l128.onnx"
    fix_onnx(source / "vector_estimator.onnx", fixed, 64, 128)
    options = ort.SessionOptions(); options.intra_op_num_threads = 2; options.inter_op_num_threads = 1
    def session(path):
        return ort.InferenceSession(str(path), sess_options=options, providers=["CPUExecutionProvider"])
    original, edge, vocoder = session(source / "vector_estimator.onnx"), session(fixed), session(source / "vocoder.onnx")
    checks = []
    fixture_data = None
    for case in ("opening", "greeting", "appliance"):
        with np.load(args.fixtures / f"{case}-inputs.npz", allow_pickle=False) as data:
            values = {name: data[name].copy() for name in VECTOR_INPUTS}
            length, tokens = values["noisy_latent"].shape[-1], values["text_emb"].shape[-1]
            def pad(inputs):
                result = dict(inputs)
                for name, size in (("noisy_latent",128),("latent_mask",128),("text_emb",64),("text_mask",64)):
                    value = inputs[name]; widths = [(0,0)] * value.ndim; widths[-1] = (0,size-value.shape[-1])
                    result[name] = np.pad(value, widths)
                return result
            for steps in (5,6,7):
                dynamic = dict(values, total_step=np.array([steps],np.float32))
                padded = pad(dynamic)
                base, candidate = dynamic["noisy_latent"], padded["noisy_latent"]
                outputs = []
                for step in range(steps):
                    current = np.array([step],np.float32)
                    base = original.run(None, dict(dynamic,noisy_latent=base,current_step=current))[0]
                    candidate = edge.run(None,dict(padded,noisy_latent=candidate,current_step=current))[0]
                    comparison = parity(candidate[...,:length],base)
                    require(comparison["passed"], f"Padded vector changed {case}/{steps}/{step}: {comparison}")
                    checks.append(dict(case=case,steps=steps,step=step,**comparison));outputs.append(candidate.copy())
                if case == "appliance" and steps == 5:
                    fixture_data = dict(padded,vector_steps=np.stack(outputs))
                    # The causal decoder's valid prefix is independent of its zero tail.
                    latent = base[...,:64].copy()
                    fixture_data.update(vocoder_input=latent,pcm_fp32=vocoder.run(None,{"latent":latent})[0].reshape(-1))
                # Check actual causal windows, including a short final tail.
                full = vocoder.run(None,{"latent":base})[0].reshape(-1)
                pieces = []
                for first in range(0,length,40):
                    start=max(0,first-24);last=min(length,first+40);window=base[...,start:last]
                    padded_window=np.pad(window,((0,0),(0,0),(0,64-window.shape[-1])))
                    pcm=vocoder.run(None,{"latent":padded_window})[0].reshape(-1)
                    pieces.append(pcm[(first-start)*3072:(last-start)*3072])
                comparison=parity(np.concatenate(pieces),full)
                require(comparison["passed"], f"Causal windows changed {case}/{steps}: {comparison}")
                checks.append(dict(case=case,steps=steps,stage="vocoder_windows",**comparison))
    fixture = args.output / "runtime-inputs.npz"
    np.savez(fixture,**fixture_data)
    loader=load_module("light5_gpu_bundle_loader",args.model_port / "frozen_supertonic3.py")
    class Vector(torch.nn.Module):
        def __init__(self,network): super().__init__();self.network=network
        def forward(self,noisy_latent,text_emb,style_ttl,latent_mask,text_mask,current_step,total_step):
            return self.network(noisy_latent,text_emb,style_ttl,latent_mask,text_mask,current_step,total_step)
    class Vocoder(torch.nn.Module):
        def __init__(self,network): super().__init__();self.network=network
        def forward(self,latent): return self.network(latent)
    report={"status":"running","shape_policy":"VE text<=64 latent<=128; causal vocoder windows<=64 with 24-frame left context",
            "torch_version":torch.__version__,"training_performed":False,"programs":[],"variable_length_checks":checks,
            "static_controls_sha256":sha256(Path(__file__).with_name("supertonic_gpu_static.py"))}
    with np.load(fixture,allow_pickle=False) as data,torch.no_grad():
        for stage,kind,path in (("vector_estimator",Vector,fixed),("vocoder",Vocoder,source/"vocoder.onnx")):
            names=VECTOR_INPUTS if stage=="vector_estimator" else ("latent",)
            values=tuple(torch.from_numpy(data[name].copy()) for name in names) if stage=="vector_estimator" else (torch.from_numpy(data["vocoder_input"].copy()),)
            expected=data["vector_steps"][0] if stage=="vector_estimator" else data["pcm_fp32"].reshape(1,-1)
            graph=loader.load_frozen_graph(path,"cpu");network,counts=specialize(graph,values);model=kind(network).eval()
            comparison=parity(model(*values).numpy(),expected);require(comparison["passed"],"Torch conversion differs")
            program=torch.export.export(model,values,strict=False)
            require(parity(program.module()(*values).numpy(),expected)["passed"],"Export differs")
            target=args.output/f"runtime-{stage}.pt2";torch.export.save(program,target)
            report["programs"].append({"case":"runtime","stage":stage,"program":target.name,"program_sha256":sha256(target),
                "fixture":str(fixture.resolve()),"fixture_sha256":sha256(fixture),"input_names":list(names),
                "input_shapes":[list(value.shape) for value in values],"specialization":counts,"parity":comparison})
    report["status"]="passed";write_json(args.output/"export.json",report)
    print("Variable-length vector and causal vocoder checks passed",flush=True)


def package(args):
    export=json.loads((args.exports/"export.json").read_text());require(export["status"]=="passed","Conversion failed")
    entries=[]
    def copy(source,name):
        target=args.output/name;target.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(source,target)
        entries.append({"file":name,"sha256":sha256(target),"bytes":target.stat().st_size})
    for row in export["models"]:
        source=args.exports/row["model"];require(sha256(source)==row["model_sha256"],"Converted model differs")
        copy(source,f"{row['stage']}.tflite")
    require(len(export["models"])==2,"Expected exactly two models")
    for name,digest in (("vector_estimator",VECTOR_SHA256),("vocoder",VOCODER_SHA256)):
        source=args.model_port/"models"/f"{name}.onnx";require(sha256(source)==digest,"CPU FP32 source differs");copy(source,f"{name}.fp32.onnx")
    for name,digest in LITERT_ARM64.items():
        require(sha256(args.runtime/name)==digest,"Pinned LiteRT runtime differs");copy(args.runtime/name,f"runtime/{name}")
    write_json(args.output/"manifest.json",{"schema":1,"kind":"supertonic3-light5-gpu-fp32","soc":"SM8750","device":"NX733J",
        "maxTextTokens":64,"maxLatentFrames":128,"vocoderFrames":64,"leftContext":24,"sampleRate":44100,"samplesPerFrame":3072,
        "steps":[5,6,7],"precision":"fp32","files":entries})
    checksum_list(args.output);print(args.output)


def deploy(args):
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
    from provision_tts_comparison_models import Adb, Bundle, asset_at, canonical_hash, provision
    manifest = json.loads((args.bundle / "manifest.json").read_text())
    require(manifest.get("kind") == "supertonic3-light5-gpu-fp32" and manifest.get("precision") == "fp32",
            "Expected a Light5 FP32 GPU bundle")
    names = {"vector_estimator.tflite", "vocoder.tflite", "vector_estimator.fp32.onnx",
             "vocoder.fp32.onnx", *(f"runtime/{name}" for name in LITERT_ARM64)}
    entries = manifest["files"]
    require(len(entries) == len(names) and {row["file"] for row in entries} == names, "Unexpected bundle files")
    assets = [asset_at(args.bundle, row["file"], row["sha256"], row["bytes"]) for row in entries]
    assets += [asset_at(args.bundle, "manifest.json"), asset_at(args.bundle, "SHA256SUMS")]
    bundle = Bundle("light5-gpu-fp32", args.bundle.resolve(),
                    "files/local_models/tts_acceleration/supertonic3/light5-gpu-fp32", tuple(assets), canonical_hash(assets))
    if not args.dry_run:
        adb = Adb(args.serial, "io.github.ninbyo02.lami")
        adb.prefix[0] = args.adb
        require(adb.run("get-state") == "device", "ADB target is not ready")
        require(adb.run("shell", "getprop", "ro.product.model") == "NX733J" and
                adb.run("shell", "getprop", "ro.soc.model") == "SM8750", "NX733J / SM8750 is required")
        adb.app_run("pwd")
        adb.run("shell", "am", "force-stop", adb.package)
        provision(adb, bundle)
    write_json(args.output / "deployment.json", {"dry_run": args.dry_run, "serial": args.serial, **bundle.summary()})
    print(json.dumps(bundle.summary(), indent=2))


def main():
    p=argparse.ArgumentParser(description=__doc__);subs=p.add_subparsers(dest="command",required=True)
    for name in ("torch","package"):
        s=subs.add_parser(name);s.add_argument("--model-port",type=Path,required=True);s.add_argument("--output",type=Path,required=True)
        if name=="torch":s.add_argument("--fixtures",type=Path,required=True)
        else:s.add_argument("--exports",type=Path,required=True);s.add_argument("--runtime",type=Path,required=True)
    s=subs.add_parser("deploy");s.add_argument("--bundle",type=Path,required=True);s.add_argument("--serial",required=True)
    s.add_argument("--adb",default="adb");s.add_argument("--dry-run",action="store_true");s.add_argument("--output",type=Path,required=True)
    a=p.parse_args();require(not a.output.exists(),"Use a new output directory");a.output.mkdir(parents=True)
    {"torch":prepare,"package":package,"deploy":deploy}[a.command](a)
if __name__=="__main__":main()
