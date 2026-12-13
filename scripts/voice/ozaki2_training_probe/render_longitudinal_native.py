#!/usr/bin/env python3
"""Render initial/final diagnostic styles with the actual sherpa INT8 runtime.

Run with lami-supertonic-voice/runtime/.venv/bin/python. Only new isolated model
directories and WAVs under --output are written. Nothing is installed or played.
"""
import argparse
import hashlib
import json
from pathlib import Path
import sys
import wave

import numpy as np


def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--clone-root',type=Path,default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    parser.add_argument('--training-run',type=Path,required=True)
    parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args()
    result=json.loads((args.training_run/'longitudinal.json').read_text())
    if result.get('status')!='complete':parser.error('The persistent training comparison has not completed')
    steps=result['protocol']['steps']
    sys.path[:0]=[str(args.clone_root/'export'),str(args.clone_root.parent/'runtime')]
    from style_pack import export,load_style,extract
    from supertonic_runtime import REQUIRED_FILES,verify_bundle,create_engine,generation_config,file_hash
    source=args.clone_root.parent/'runtime/models/sherpa-supertonic3-int8'
    base=verify_bundle(source);base_pack=(source/'voice.bin').read_bytes()
    _,base_dp=extract(base_pack,0)
    cases=[json.loads(s) for s in (args.clone_root/'reports/qwen-expanded-20261110/validation.jsonl').read_text().splitlines() if s]
    assert len(cases)==6 and all(r['split']=='validation' for r in cases)
    args.output.mkdir(parents=True,exist_ok=False)
    variants=[('initial',args.training_run/'baseline_conv_backward/step-0000.json')]
    variants.extend((name,args.training_run/name/f'step-{steps:04d}.json') for name in result['protocol']['conditions'])
    rows=[];bundles={}
    for variant,style in variants:
        directory=args.output/variant;model=directory/'model';model.mkdir(parents=True)
        ttl,dp=load_style(style);assert dp.tobytes()==base_dp.tobytes()
        for name in REQUIRED_FILES:
            if name!='voice.bin':(model/name).symlink_to((source/name).resolve())
        patch=export(style,source/'voice.bin',model/'voice.bin',0)
        files=sorted([{'name':name,'bytes':(model/name).stat().st_size,'sha256':file_hash(model/name)} for name in REQUIRED_FILES],key=lambda r:r['name'])
        bundle={'files':files,'bundle_sha256':hashlib.sha256(json.dumps(files,sort_keys=True,separators=(',',':')).encode()).hexdigest(),
                'bundle_hash_scope':base['bundle_hash_scope'],'source_style_sha256':sha(style),
                'source_base_bundle_sha256':base['bundle_sha256'],'kind':'isolated numerical comparison; voice quality unreviewed'}
        (model/'manifest.json').write_text(json.dumps(bundle,indent=2)+'\n');verify_bundle(model)
        bundles[variant]={**bundle,'patch':patch}
        engine=create_engine(model,threads=2)
        config=generation_config(sid=0,steps=5,seed=42,speed=1.,lang='ja',silence_duration=0)
        for case in cases:
            assert case['id'].replace('-','').isalnum()
            audio=engine.generate(case['text'],config);samples=np.asarray(audio.samples,dtype=np.float32)
            assert audio.sample_rate==44100 and samples.ndim==1 and samples.size and np.isfinite(samples).all()
            wav=directory/(case['id']+'.wav');array=directory/(case['id']+'.npy')
            np.save(array,samples)
            with wave.open(str(wav),'wb') as f:
                f.setnchannels(1);f.setsampwidth(2);f.setframerate(44100)
                f.writeframes((np.clip(samples,-1,1)*32767).round().astype('<i2').tobytes())
            row={'variant':variant,'id':case['id'],'text':case['text'],'audio':str(wav.resolve()),'sha256':sha(wav),
                 'float_audio':str(array.resolve()),'float_sha256':sha(array),'sample_rate':44100,'samples':len(samples),
                 'seconds':len(samples)/44100,'peak':float(np.max(np.abs(samples))),
                 'clipped_fraction':float(np.mean(np.abs(samples)>1.)),
                 'reference_audio':case['audio'],'reference_sha256':case['sha256'],'style_sha256':sha(style),
                 'model_bundle_sha256':bundle['bundle_sha256'],'split':'validation','physical_device':False}
            rows.append(row);print(json.dumps({'variant':variant,'id':case['id'],'seconds':row['seconds']}),flush=True)
        patch['runtime_synthesis_verified']=True
        (model/'voice.bin.json').write_text(json.dumps(patch,indent=2)+'\n')
        del engine
    assert sha(source/'voice.bin')==hashlib.sha256(base_pack).hexdigest()
    manifest={'schema':1,'scope':'actual native sherpa INT8 CPU synthesis; no playback or device execution',
              'training_result_sha256':sha(args.training_run/'longitudinal.json'),'rows':rows,'bundles':bundles,
              'source_stock_voice_unchanged':True,'settings':{'sid':0,'steps':5,'seed':42,'speed':1.,'language':'ja','threads':2}}
    (args.output/'native.json').write_text(json.dumps(manifest,ensure_ascii=False,indent=2)+'\n')


if __name__=='__main__':
    main()
