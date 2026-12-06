#!/usr/bin/env python3
"""Export the pinned original FP32 decoder to a new directory, then audit/fix GPU broadcasts."""
import os
os.environ.setdefault('TF_ENABLE_ONEDNN_OPTS','0')
os.environ.setdefault('OMP_NUM_THREADS','4')
os.environ.setdefault('TF_NUM_INTRAOP_THREADS','4')
os.environ.setdefault('TF_NUM_INTEROP_THREADS','1')
from pathlib import Path
import argparse,importlib.metadata,json,subprocess,sys,time
from common import HERE,CHECKPOINT_SHA,MODEL_SHA,COS_SHA,SIN_SHA,INPUT_SHAPES,OUTPUT_SHAPES,digest,fresh_directory

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--checkpoint',type=Path,required=True,help='Pinned speech_tokenizer/model.safetensors file')
    parser.add_argument('--output-dir',type=Path,required=True,help='Must not already exist')
    parser.add_argument('--threads',type=int,default=4)
    args=parser.parse_args()
    if not 1<=args.threads<=4:parser.error('Use1..4 export threads')
    directory=fresh_directory(args.output_dir);started=time.monotonic()
    report={'scope':'Static8 FP32 stateful export and graph audit; a new export still requires numerical/device validation','passed':False,'checkpoint_sha256':CHECKPOINT_SHA}
    try:
        import torch
        from gpu_stateful import GpuStatefulDecoder,initial,controls
        torch.set_num_threads(args.threads);torch.set_num_interop_threads(1)
        model=GpuStatefulDecoder(args.checkpoint).eval()
        for name,value in model.named_buffers():
            if value.is_floating_point() and value.dtype!=torch.float32:raise ValueError('Non-FP32 buffer: '+name)
        inputs=(torch.zeros(1,16,8,dtype=torch.int32),*initial(),*controls(model,0))
        if [list(value.shape)for value in inputs]!=INPUT_SHAPES:raise ValueError('Unexpected export ABI')
        for name,values,expected in [('rope-cos-f32le.bin',model.rope_cos,COS_SHA),('rope-sin-f32le.bin',model.rope_sin,SIN_SHA)]:
            path=directory/name;path.write_bytes(values.contiguous().numpy().tobytes())
            if digest(path)!=expected:raise ValueError('Original FP32 rotary table changed: '+name)
        raw=directory/'codec-stateful-fp32-t8-raw.tflite';corrected=directory/'codec-stateful-fp32-t8.tflite'
        import litert_torch
        with torch.no_grad():litert_torch.convert(model,inputs).export(str(raw))
        del model,inputs
        subprocess.run([sys.executable,str(HERE/'inspect_fix_broadcast.py'),str(raw),str(corrected),
            '--report',str(directory/'flatbuffer-audit.json'),'--source-sha256',digest(raw)],check=True)
        versions={name:importlib.metadata.version(name)for name in ['torch','litert-torch-nightly','litert-converter']}
        report.update(passed=True,seconds=time.monotonic()-started,versions=versions,
            raw_sha256=digest(raw),raw_bytes=raw.stat().st_size,model_sha256=digest(corrected),model_bytes=corrected.stat().st_size,
            original_deployed_model_sha256=MODEL_SHA,byte_identical_to_original_deployed_artifact=digest(corrected)==MODEL_SHA,
            source_sha256={p.name:digest(p)for p in HERE.glob('*.py')},input_shapes=INPUT_SHAPES,output_shapes=OUTPUT_SHAPES,
            rope_cos_sha256=COS_SHA,rope_sin_sha256=SIN_SHA,history_frames=71,attention_window=72,max_frames=128,
            padding_contract='Only final call may right-pad to8; return real-prefix PCM, then reset before reuse')
    except BaseException as error:
        report['error']=f'{type(error).__name__}: {error}'
        raise
    finally:
        (directory/'export.json').write_text(json.dumps(report,indent=2,allow_nan=False)+'\n')
    print(json.dumps(report),flush=True)
if __name__=='__main__':main()
