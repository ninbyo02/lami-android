#!/usr/bin/env python3
"""Paired persistent-Adam trajectories with all four input-backward calls.

Train29 supplies updates/centroid; validation6 is evaluation only. Original
models, splits, checkpoints, and deployed voices remain untouched. The candidate
is the pinned Adreno arithmetic replayed on CPU, not physical acceleration.
"""
import argparse
from collections import Counter
import contextlib
import hashlib
import json
from pathlib import Path
import resource
import sys
import time

import numpy as np
import torch

from compare_training import DEFAULT_MODULE, fixture_exact_checks
from host_backend import DEFAULT_OZAKI, HostCandidate, build_host_library, candidate_conv_forward, error_metrics, export_device_requests
from profile_training import event, load_problem, sha, write_json


GATES = {"same_state_gradient_relative_l2_max": 1e-5, "same_state_gradient_cosine_min": .999999,
         "local_input_gradient_relative_l2_max": 1e-5, "final_style_rms_difference_max": 1e-5,
         "validation_total_loss_ratio_max": 1.02, "validation_speaker_loss_ratio_max": 1.02,
         "validation_pitch_loss_ratio_max": 1.05, "validation_spectral_loss_ratio_max": 1.05,
         "voiced_fraction_retention_min": .75, "style_initial_delta_rms_max": .005}


def prepare_full_problem(clone):
    model,wv,quality,initial,representatives,_,provenance=load_problem(clone)
    from frozen_supertonic3 import load_style_json
    from train_usual_voice_expanded import read_teacher,normalized_te_drift
    dataset=clone/'reports/qwen-expanded-20261110'
    rows={split:[json.loads(s) for s in (dataset/(split+'.jsonl')).read_text().splitlines() if s]
          for split in ['train','validation']}
    assert len(rows['train'])==29 and len(rows['validation'])==6
    _,dp=load_style_json(clone/'runs/usual-qwen-expanded-001/step-0100.json','cpu')
    calibration=json.loads((clone/'runs/qwen-clear-high-20261124/clear-high/calibration.json').read_text())
    prepared={'train':[],'validation':[]};references={};targets={}
    with torch.no_grad():
        for split,items in rows.items():
            for row in items:
                teacher=read_teacher(row['audio'],'cpu')
                references[row['id']]=tuple(x.detach() for x in wv.stats(teacher,24000))
                targets[row['id']]={k:v.detach() for k,v in quality.stats(teacher,24000).items()}
                prompt=model.prepare_prompt(row['text'],dp,lang='ja',seed=42,speed=1.)
                te_base=model.text_encoder(prompt.ids,initial,prompt.mask).detach()
                audio=model.waveform_forward(prompt.ids,prompt.mask,initial,prompt.latent,prompt.latent_mask,steps=5).reshape(1,-1)
                audio=audio[...,:min(audio.shape[-1],int(prompt.predicted_seconds*model.sample_rate))]
                coverage=float(quality.stats(audio,44100)['voiced_fraction'])
                prepared[split].append({'row':row,'prompt':prompt,'te_baseline':te_base,'initial_voiced_fraction':coverage})
            event('split_prepared',split=split,items=len(items))
        centroid=tuple(torch.stack([references[row['id']][k] for row in rows['train']]).mean(0) for k in range(2))

    def objective(sample,ttl):
        p=sample['prompt'];key=sample['row']['id']
        audio=model.waveform_forward(p.ids,p.mask,ttl,p.latent,p.latent_mask,steps=5).reshape(1,-1)
        audio=audio[...,:min(audio.shape[-1],int(p.predicted_seconds*model.sample_rate))]
        stats=wv.stats(audio,44100);paired=wv.distance(stats,references[key])
        speaker=.5*paired+.5*wv.distance(stats,centroid) if sample['row']['split']=='train' else paired
        q=quality.stats(audio,44100);target=targets[key]
        pitch=quality.pitch_distance(q,target);spectral=quality.spectral_distance(q,target)
        te=normalized_te_drift(model.text_encoder(p.ids,ttl,p.mask),sample['te_baseline'],p.mask)
        anchor=.02*torch.nn.functional.mse_loss(ttl,initial)/(.001**2)
        loss=speaker+calibration['pitch_weight']*pitch+calibration['spectral_weight']*spectral+calibration['TE_weight']*te+anchor
        retention=float(q['voiced_fraction'].detach())/max(sample['initial_voiced_fraction'],1e-12)
        if not torch.isfinite(loss) or retention<GATES['voiced_fraction_retention_min']:
            raise ValueError('Nonfinite objective or lost voiced coverage: '+key)
        metrics={'total':float(loss.detach()),'speaker':float(speaker.detach()),'pitch':float(pitch.detach()),
                 'spectral':float(spectral.detach()),'retention':float(te.detach()),'anchor':float(anchor.detach()),
                 'voiced_fraction':float(q['voiced_fraction'].detach()),'voiced_retention':retention,
                 'waveform_peak':float(audio.detach().abs().max())}
        return loss,metrics
    provenance=dict(provenance)
    provenance.update(objective='Original clear-high train29/validation6 objectives; persistent Adam updates',
                      held_out_audio_features_computed=True,validation_access='six-item evaluation only; never used for updates or centroid',
                      validation_manifest_sha256=sha(dataset/'validation.jsonl'))
    return model,wv,quality,initial,dp,prepared,objective,provenance,[r['row']['id'] for r in representatives]


@contextlib.contextmanager
def patch_backward(module,backend):
    original=module.forward;count=[0]
    def replacement(x):
        count[0]+=1
        # On call one the latent is independent of TTL. Calls 2..5 carry dX.
        return original(x) if count[0]==1 else candidate_conv_forward(module,x,backend)
    if backend is not None:module.forward=replacement
    try:yield
    finally:
        if backend is not None:module.forward=original


def gradient(sample,ttl,objective,module,backend=None):
    value=ttl.detach().clone().requires_grad_()
    with patch_backward(module,backend):
        loss,metrics=objective(sample,value);loss.backward()
    assert torch.isfinite(value.grad).all()
    return value.grad.detach().clone(),metrics


def evaluate(samples,ttl,objective):
    rows=[]
    with torch.no_grad():
        for sample in samples:
            _,metrics=objective(sample,ttl)
            rows.append({'id':sample['row']['id'],**metrics})
    return {'rows':rows,'mean':{key:float(np.mean([r[key] for r in rows])) for key in rows[0] if key!='id'}}


def update(sample,ttl,optimizer,objective,module,backend=None):
    from frozen_supertonic3 import project_style_rows_
    optimizer.zero_grad(set_to_none=True)
    start=time.perf_counter()
    with patch_backward(module,backend):
        loss,metrics=objective(sample,ttl);loss.backward()
    if not torch.isfinite(ttl.grad).all():raise ValueError('Nonfinite TTL gradient')
    norm=float(ttl.grad.norm());torch.nn.utils.clip_grad_norm_([ttl],5.);optimizer.step();project_style_rows_(ttl)
    return {**metrics,'gradient_norm_before_clip':norm,'host_step_ms':(time.perf_counter()-start)*1000}


def clear_accounting(backend):
    backend.calls.clear();backend.numeric_checks.clear()


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--clone-root',type=Path,default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    parser.add_argument('--ozaki-root',type=Path,default=DEFAULT_OZAKI)
    parser.add_argument('--steps',type=int,default=50)
    parser.add_argument('--max-seconds',type=float,default=1800)
    parser.add_argument('--output',required=True,type=Path)
    args=parser.parse_args()
    if not 25<=args.steps<=150:parser.error('steps must be in [25,150]')
    args.output.mkdir(parents=True,exist_ok=False);started=time.perf_counter()
    torch.set_num_threads(4);torch.set_num_interop_threads(2);torch.manual_seed(42);np.random.seed(42)
    protocol={'scope':'host CPU replay; all four dX calls of one 1x1 convolution; no deployed artifacts updated',
              'steps':args.steps,'gates':GATES,'module':DEFAULT_MODULE,'forward':'unchanged Conv1d',
              'conditions':['baseline_conv_backward','ozaki_cpu_replay_backward','torch_fp32_matmul_backward'],
              'optimizer':'persistent Adam, lr=5e-5, clip=5, unit row projection',
              'validation_used_for_updates':False,'test_split_used':False}
    write_json(args.output/'protocol.json',protocol)
    sources=args.output/'sources';sources.mkdir()
    for path in Path(__file__).resolve().parent.glob('*.py'):(sources/path.name).write_bytes(path.read_bytes())
    library,manifest=build_host_library(args.ozaki_root,args.output/'native')
    model,wv,quality,initial,dp,splits,objective,provenance,representative_ids=prepare_full_problem(args.clone_root)
    from train_usual_voice_expanded import state_hash,training_schedule
    from style_pack import encode_style
    before={k:state_hash(v) for k,v in [('tts',model),('wavlm',wv),('quality',quality)]}
    module=dict(model.named_modules())[DEFAULT_MODULE]
    names=protocol['conditions'];states={};backends={names[0]:None}
    for name in names:
        ttl=torch.nn.Parameter(initial.clone());states[name]=(ttl,torch.optim.Adam([ttl],lr=5e-5))
        if name!=names[0]:
            backend=HostCandidate(library);backend.forward_mode='torch_conv'
            backend.backward_mode='replay' if name==names[1] else 'torch_matmul';backends[name]=backend
    initial_evaluation=evaluate(splits['validation'],initial,objective)
    result={'schema':1,'protocol':protocol,'build':manifest,'provenance':provenance,
            'initial_validation':initial_evaluation,'steps':[],'same_state_audits':[],'evaluations':{},
            'physical_device_measured':False}
    order=training_schedule(29,args.steps,42);protocol['train_order']=[splits['train'][i]['row']['id'] for i in order]
    write_json(args.output/'protocol.json',protocol)
    representatives=[s for key in representative_ids for s in splits['train'] if s['row']['id']==key]
    checkpoints={0,10,25,args.steps}

    def check_deadline():
        if time.perf_counter()-started>args.max_seconds:raise TimeoutError('Bounded longitudinal host time limit')

    def checkpoint(step_index):
        check_deadline();event('audit_started',step=step_index)
        for sample in representatives:
            baseline,_=gradient(sample,states[names[0]][0],objective,module)
            for name in names[1:]:
                backend=backends[name];clear_accounting(backend)
                actual,_=gradient(sample,states[names[0]][0],objective,module,backend)
                error=error_metrics(actual.numpy(),baseline.numpy())
                dx=[r for r in backend.numeric_checks if r['phase']=='input_gradient']
                count_valid=len(dx)==4 if name==names[1] else True
                local_valid=all(r['relative_l2']<=GATES['local_input_gradient_relative_l2_max'] for r in dx)
                passed=(count_valid and local_valid and error['relative_l2']<=GATES['same_state_gradient_relative_l2_max']
                        and error['cosine']>=GATES['same_state_gradient_cosine_min'])
                result['same_state_audits'].append({'step':step_index,'id':sample['row']['id'],'condition':name,
                    'error':error,'actual_replayed_backward_calls':len(dx),'local_checks':dx,'passed':passed})
        evaluation={name:evaluate(splits['validation'],ttl,objective) for name,(ttl,_) in states.items()}
        result['evaluations'][str(step_index)]=evaluation
        for name,(ttl,optimizer) in states.items():
            directory=args.output/name;directory.mkdir(exist_ok=True)
            torch.save({'step':step_index,'ttl':ttl.detach(),'optimizer':optimizer.state_dict()},directory/f'step-{step_index:04d}.pt')
            (directory/f'step-{step_index:04d}.json').write_bytes(encode_style(ttl.detach().numpy().astype(np.float32),
                dp.detach().numpy().astype(np.float32),{'kind':'isolated numerical training experiment','step':step_index,
                'condition':name,'not_deployed':True,'voice_quality':'unreviewed'}))
        write_json(args.output/'longitudinal.json',result)
        event('audit_complete',step=step_index,audits_passed=all(x['passed'] for x in result['same_state_audits']))

    checkpoint(0)
    for index,row_index in enumerate(order,1):
        check_deadline();sample=splits['train'][row_index];items={}
        for name in names:
            backend=backends[name]
            if backend is not None:clear_accounting(backend)
            ttl,optimizer=states[name]
            items[name]=update(sample,ttl,optimizer,objective,module,backend)
            delta=float((ttl.detach()-initial).square().mean().sqrt())
            if delta>GATES['style_initial_delta_rms_max']:raise ValueError('Style drift cap exceeded')
            items[name]['initial_style_delta_rms']=delta
            if backend is not None:
                items[name]['native_tiles']=len(backend.calls)
                items[name]['plane_counts']=dict(Counter(f"{c['planes_a']}x{c['planes_b']}" for c in backend.calls))
        item={'step':index,'train_id':sample['row']['id'],'conditions':items,
              'candidate_style_difference':error_metrics(states[names[1]][0].detach().numpy(),states[names[0]][0].detach().numpy()),
              'control_style_difference':error_metrics(states[names[2]][0].detach().numpy(),states[names[0]][0].detach().numpy())}
        result['steps'].append(item)
        with (args.output/'steps.jsonl').open('a') as f:f.write(json.dumps(item,allow_nan=False)+'\n')
        if index%5==0:event('training_progress',step=index,total=args.steps,
            style_rms=item['candidate_style_difference']['rms'],elapsed_sec=time.perf_counter()-started)
        if index in checkpoints:checkpoint(index)

    backend=backends[names[1]];fixtures=export_device_requests(backend,args.output/'device-requests')
    exact=fixture_exact_checks(backend,args.ozaki_root,fixtures,args.output/'device-requests')
    after={k:state_hash(v) for k,v in [('tts',model),('wavlm',wv),('quality',quality)]}
    assert before==after
    baseline=result['evaluations'][str(args.steps)][names[0]]['mean']
    candidate=result['evaluations'][str(args.steps)][names[1]]['mean']
    ratios={key:candidate[key]/max(baseline[key],1e-12) for key in ['total','speaker','pitch','spectral']}
    final_error=result['steps'][-1]['candidate_style_difference']
    gates={'all_same_state_audits':all(x['passed'] for x in result['same_state_audits']),
           'final_style_difference':final_error['rms']<=GATES['final_style_rms_difference_max'],
           'validation_total':ratios['total']<=GATES['validation_total_loss_ratio_max'],
           'validation_speaker':ratios['speaker']<=GATES['validation_speaker_loss_ratio_max'],
           'validation_pitch':ratios['pitch']<=GATES['validation_pitch_loss_ratio_max'],
           'validation_spectral':ratios['spectral']<=GATES['validation_spectral_loss_ratio_max']}
    result.update(status='complete',frozen_state_hashes_before=before,frozen_state_hashes_after=after,
        final_validation_ratios=ratios,final_gates=gates,all_numeric_gates_passed=all(gates.values()),
        exact_host_fixture_checks=exact,device_fixtures=fixtures,elapsed_sec=time.perf_counter()-started,
        process_peak_rss_mib=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss/1024,
        source_sha256={p.name:sha(p) for p in sources.glob('*.py')})
    write_json(args.output/'longitudinal.json',result)
    event('complete',all_numeric_gates_passed=result['all_numeric_gates_passed'],output=str(args.output/'longitudinal.json'))


if __name__=='__main__':
    main()
