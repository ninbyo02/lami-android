#!/usr/bin/env python3
"""Compare vendored fixed128 FP32 equations with the bounded-ring decoder; no GPU."""
from pathlib import Path
import argparse,json,time
import numpy as np
from common import HERE,CHECKPOINT_SHA,digest,fresh_directory,load_fixtures,pcm16,compare_pcm16,difference,write_audio,save_report

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--checkpoint',type=Path,required=True)
    p.add_argument('--output-dir',type=Path,required=True)
    p.add_argument('--fixtures',type=Path,default=HERE/'fixtures/manifest.json')
    p.add_argument('--threads',type=int,default=4)
    p.add_argument('--case',action='append',default=[],help='Optional fixture subset; omitted means all5')
    a=p.parse_args()
    if not 1<=a.threads<=4:p.error('Use1..4 threads')
    fixtures=load_fixtures(a.fixtures)
    if set(a.case)-{f['id']for f in fixtures}:p.error('Unknown fixture selector')
    fixtures=[f for f in fixtures if not a.case or f['id']in a.case]
    directory=fresh_directory(a.output_dir)
    report={'scope':__doc__,'passed':False,'checkpoint_sha256':CHECKPOINT_SHA,'fixture_manifest_sha256':digest(a.fixtures),
            'threads':a.threads,'selected_fixture_ids':[f['id']for f in fixtures],'cases':[]}
    started=time.monotonic()
    try:
        import torch as T
        from gpu_stateful import GpuStatefulDecoder,initial,controls
        from functional import Decoder,initial as original_initial
        T.set_num_threads(a.threads);T.set_num_interop_threads(1)
        ring=GpuStatefulDecoder(a.checkpoint).eval();original=Decoder(a.checkpoint).eval()
        with T.inference_mode():
            for fixture in fixtures:
                codes=fixture['codes'];rs=initial();os=original_initial();actual=[];expected=[];first=None
                for pos in range(0,len(codes),8):
                    n=min(8,len(codes)-pos);block=T.from_numpy(np.ascontiguousarray(codes[pos:pos+n].T))[None]
                    padded=T.nn.functional.pad(block,(0,8-n)).to(T.int32)
                    y,*rs=ring(padded,*rs,*controls(ring,pos));z,*os=original(block,*os)
                    if not all(T.isfinite(value).all()for value in [y,*rs,z,*os]):raise ValueError('Nonfinite waveform/state')
                    if first is None:first=(padded.clone(),y.clone())
                    actual.append(y.reshape(-1)[:n*1920].numpy().copy());expected.append(z.reshape(-1).numpy().copy())
                audio=np.concatenate(actual);reference=np.concatenate(expected)
                if len(audio)!=len(codes)*1920 or np.max(np.abs(audio))>1:raise ValueError('Invalid PCM length/range')
                repeated=ring(first[0],*initial(),*controls(ring,0))[0]
                reset_exact=bool(T.equal(first[1],repeated))
                comparison=difference(audio,reference);golden=compare_pcm16(pcm16(audio),fixture['golden'])
                write_audio(directory,fixture['id'],audio)
                np.save(directory/(fixture['id']+'.original.f32.npy'),reference,allow_pickle=False)
                row={'id':fixture['id'],'frames':len(codes),'samples':len(audio),'golden_scope':fixture['golden_scope'],
                     'versus_original_functional':comparison,'versus_fixture_golden':golden,'fresh_reset_exact':reset_exact,
                     'pcm_npy_sha256':digest(directory/(fixture['id']+'.f32.npy')),
                     'passed':comparison['max_abs_pcm16']<=1 and golden['max_abs_pcm16']<=1 and reset_exact}
                report['cases'].append(row);save_report(directory,report);print(json.dumps(row),flush=True)
        report.update(passed=all(row['passed']for row in report['cases']),seconds=time.monotonic()-started,
                      source_sha256={name:digest(HERE/name)for name in ['functional.py','reader.py','gpu_stateful.py','state_shapes.json']})
        if not report['passed']:raise AssertionError('Original functional/ring/fixture PCM16 maximum1 gate failed')
    except BaseException as error:
        report['error']=f'{type(error).__name__}: {error}'
        raise
    finally:save_report(directory,report)
    print(json.dumps({'passed':True,'report':str(directory/'report.json')}),flush=True)
if __name__=='__main__':main()
