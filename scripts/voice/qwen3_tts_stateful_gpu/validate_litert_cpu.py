#!/usr/bin/env python3
"""Host LiteRT CPU parity against the eager ring and scoped fixture goldens; no Android timing claim."""
from pathlib import Path
import argparse,json,time
import numpy as np
from common import HERE,CHECKPOINT_SHA,COS_SHA,SIN_SHA,INPUT_SHAPES,OUTPUT_SHAPES,digest,fresh_directory,load_fixtures,pcm16,compare_pcm16,difference,write_audio,save_report,numpy_controls

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--model',type=Path,required=True)
    p.add_argument('--controls-dir',type=Path,required=True,help='Export directory containing the two pinned rotary tables')
    p.add_argument('--reference-dir',type=Path,required=True,help='Fresh successful check_ring output directory')
    p.add_argument('--output-dir',type=Path,required=True)
    p.add_argument('--fixtures',type=Path,default=HERE/'fixtures/manifest.json')
    p.add_argument('--threads',type=int,default=4)
    p.add_argument('--case',action='append',default=[])
    a=p.parse_args()
    if not 1<=a.threads<=4:p.error('Use1..4 threads')
    fixtures=load_fixtures(a.fixtures)
    if set(a.case)-{f['id']for f in fixtures}:p.error('Unknown fixture selector')
    fixtures=[f for f in fixtures if not a.case or f['id']in a.case]
    references=json.loads((a.reference_dir/'report.json').read_text())
    if not references['passed'] or references['checkpoint_sha256']!=CHECKPOINT_SHA:raise ValueError('Expected successful pinned-checkpoint eager reference')
    reference_rows={row['id']:row for row in references['cases']}
    cosine_path=a.controls_dir/'rope-cos-f32le.bin';sine_path=a.controls_dir/'rope-sin-f32le.bin'
    if digest(cosine_path)!=COS_SHA or digest(sine_path)!=SIN_SHA:raise ValueError('Rotary table SHA mismatch')
    cosine=np.fromfile(cosine_path,dtype='<f4').reshape(128,64);sine=np.fromfile(sine_path,dtype='<f4').reshape(128,64)
    directory=fresh_directory(a.output_dir)
    report={'scope':__doc__,'model_sha256':digest(a.model),'threads':a.threads,'passed':False,
            'fixture_manifest_sha256':digest(a.fixtures),'reference_report_sha256':digest(a.reference_dir/'report.json'),
            'selected_fixture_ids':[f['id']for f in fixtures],'cases':[]}
    try:
        from ai_edge_litert.interpreter import Interpreter
        started=time.monotonic();interpreter=Interpreter(model_path=str(a.model),num_threads=a.threads)
        interpreter.allocate_tensors();fn=interpreter.get_signature_runner('serving_default')
        ins=fn.get_input_details();outs=fn.get_output_details()
        if set(ins)!={f'args_{n}'for n in range(8)} or set(outs)!={f'output_{n}'for n in range(5)}:raise ValueError('Unexpected signature bindings')
        for n,shape in enumerate(INPUT_SHAPES):
            value=ins[f'args_{n}']
            if value['shape'].tolist()!=shape or value['dtype']!=(np.int32 if n==0 else np.float32):raise ValueError('Input ABI mismatch')
        for n,shape in enumerate(OUTPUT_SHAPES):
            value=outs[f'output_{n}']
            if value['shape'].tolist()!=shape or value['dtype']!=np.float32:raise ValueError('Output ABI mismatch')
        report['load_seconds']=time.monotonic()-started
        for fixture in fixtures:
            name=fixture['id'];codes=fixture['codes'];state=[np.zeros(shape,np.float32)for shape in INPUT_SHAPES[1:5]]
            parts=[];times=[];first_input=None;first_pcm=None
            for pos in range(0,len(codes),8):
                real=min(8,len(codes)-pos);block=np.zeros((1,16,8),np.int32);block[0,:,:real]=codes[pos:pos+real].T
                inputs=[block,*state,*numpy_controls(cosine,sine,pos)]
                started=time.monotonic();result=fn(**{f'args_{n}':value for n,value in enumerate(inputs)});times.append((time.monotonic()-started)*1000)
                for n,shape in enumerate(OUTPUT_SHAPES):
                    value=result[f'output_{n}']
                    if list(value.shape)!=shape or value.dtype!=np.float32 or not np.isfinite(value).all():raise ValueError('Nonfinite/invalid output state')
                if first_pcm is None:first_input=block.copy();first_pcm=result['output_0'].copy()
                parts.append(result['output_0'].reshape(-1)[:real*1920].copy());state=[result[f'output_{n}'].copy()for n in range(1,5)]
            actual=np.concatenate(parts)
            if len(actual)!=len(codes)*1920 or np.max(abs(actual))>1:raise ValueError('Invalid output count/range')
            ref_path=a.reference_dir/(name+'.f32.npy')
            if digest(ref_path)!=reference_rows[name]['pcm_npy_sha256']:raise ValueError('Eager PCM SHA mismatch')
            reference=np.load(ref_path,allow_pickle=False)
            inputs=[first_input,*[np.zeros(shape,np.float32)for shape in INPUT_SHAPES[1:5]],*numpy_controls(cosine,sine,0)]
            repeated=fn(**{f'args_{n}':value for n,value in enumerate(inputs)})['output_0']
            reset_exact=bool(np.array_equal(first_pcm,repeated))
            comparison=difference(actual,reference);golden=compare_pcm16(pcm16(actual),fixture['golden'])
            write_audio(directory,name,actual)
            row={'id':name,'frames':len(codes),'samples':len(actual),'golden_scope':fixture['golden_scope'],
                 'versus_eager_fp32_ring':comparison,'versus_fixture_golden':golden,'fresh_reset_exact':reset_exact,
                 'host_step_ms':times,'total_host_decode_ms':sum(times),'pcm_npy_sha256':digest(directory/(name+'.f32.npy')),
                 'passed':comparison['max_abs_pcm16']<=1 and golden['max_abs_pcm16']<=1 and reset_exact}
            report['cases'].append(row);save_report(directory,report);print(json.dumps(row),flush=True)
        report['passed']=all(row['passed']for row in report['cases'])
        if not report['passed']:raise AssertionError('LiteRT/eager/fixture PCM16 maximum1 gate failed')
    except BaseException as error:
        report['error']=f'{type(error).__name__}: {error}'
        raise
    finally:save_report(directory,report)
    print(json.dumps({'passed':True,'report':str(directory/'report.json')}),flush=True)
if __name__=='__main__':main()
