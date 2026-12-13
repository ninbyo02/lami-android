#!/usr/bin/env python3
"""Train-only robust calibration, then predeclared matched-text ablation.

Three conditions share one train29 epoch, initial style, shuffled order and lr.
Validation6 is opened only after calibration and all training have completed.
All conditions are scored using one corrected objective and its fixed weights.
"""
import argparse
import json
from pathlib import Path
import sys
import time
import shutil
import numpy as np
import torch
from anchor_quality import make_quality,REVISION
from profile_training import sha,write_json,event
from host_backend import error_metrics


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--clone-root',type=Path,default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    p.add_argument('--output',type=Path,required=True)
    args=p.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    torch.set_num_threads(4);torch.set_num_interop_threads(2);torch.manual_seed(42)
    sys.path[:0]=[str(args.clone_root/f) for f in ['model-port','training','reports/qwen-clear-high-20261124','export']]
    from frozen_supertonic3 import FrozenSupertonic3,load_style_json,project_style_rows_
    from wavlm_style_loss import WavlmStyleLoss
    from train_usual_voice_expanded import read_teacher,normalized_te_drift,state_hash,training_schedule
    from style_pack import encode_style
    train=[json.loads(s) for s in (args.clone_root/'reports/qwen-expanded-20261110/train.jsonl').read_text().splitlines() if s]
    assert len(train)==29 and all(r['split']=='train' for r in train)
    old_path=args.clone_root/'runs/qwen-clear-high-20261124/clear-high/calibration.json';old=json.loads(old_path.read_text())
    order=training_schedule(29,29,42)
    protocol=dict(schema=1,quality_revision=REVISION,quality_precision='float64',calibration_ids=[r['id'] for r in train],
        calibration_aggregation='median of per-utterance speaker/component gradient norm ratios',
        pitch_gradient_ratio=.5,spectral_gradient_ratio=.2,TE_gradient_ratio=.25,pitch_spectral_weight_cap=100.,TE_weight_cap=10000.,
        TE_dry_probe_lr=5e-5,TE_dry_probe='one independent clipped Adam speaker+anchor step from initial per train utterance; discard probes',
        learning_rate=5e-6,steps=29,seed=42,train_order=[train[i]['id'] for i in order],
        conditions=['legacy_old_weights','anchor_old_weights','anchor_recalibrated'],
        validation_access='after calibration and every training condition; evaluation only; no selection/tuning',
        train_manifest_sha256=sha(args.clone_root/'reports/qwen-expanded-20261110/train.jsonl'),old_calibration_sha256=sha(old_path),
        prototype_phone_artifact='anchor_recalibrated objective, fixed matched usual-thanks text; chosen before validation',test_split_accessed=False)
    write_json(args.output/'protocol.json',protocol)
    model=FrozenSupertonic3(device='cpu',conversion='community');wv=WavlmStyleLoss(device='cpu')
    qualities={name:make_quality(name,dtype=torch.float64) for name in ['legacy',REVISION]}
    initial,dp=load_style_json(args.clone_root/'runs/usual-qwen-expanded-001/step-0100.json','cpu')
    shutil.copy2(args.clone_root/'runs/usual-qwen-expanded-001/step-0100.json',args.output/'initial.json')
    frozen=dict(tts=state_hash(model),wavlm=state_hash(wv))
    prepared=[];speaker_targets={};quality_targets={name:{} for name in qualities}
    def synth(sample,ttl):
        prompt=sample['prompt']
        return model.waveform_forward(prompt.ids,prompt.mask,ttl,prompt.latent,prompt.latent_mask,steps=5).reshape(1,-1)[...,:int(prompt.predicted_seconds*44100)]
    def prepare(row):
        assert sha(row['audio'])==row['sha256']
        prompt=model.prepare_prompt(row['text'],dp,lang='ja',seed=42,speed=1.)
        sample=dict(row=row,prompt=prompt)
        with torch.no_grad():
            sample['te']=model.text_encoder(prompt.ids,initial,prompt.mask).detach()
            audio=synth(sample,initial);teacher=read_teacher(row['audio'],'cpu')
            speaker_targets[row['id']]=wv.stats(teacher,24000)
            sample['initial_vf']={}
            for name,q in qualities.items():
                quality_targets[name][row['id']]={k:v.detach() for k,v in q.stats(teacher.double(),24000).items()}
                sample['initial_vf'][name]=float(q.stats(audio.double(),44100)['voiced_fraction'])
        return sample
    for row in train:prepared.append(prepare(row))
    centroid=tuple(torch.stack([speaker_targets[r['id']][i] for r in train]).mean(0) for i in range(2))
    def components(sample,ttl,revision,paired_only=False):
        audio=synth(sample,ttl);stats=wv.stats(audio,44100);q=qualities[revision]
        paired=wv.distance(stats,speaker_targets[sample['row']['id']])
        speaker=paired if paired_only else .5*paired+.5*wv.distance(stats,centroid)
        qs=q.stats(audio.double(),44100);target=quality_targets[revision][sample['row']['id']]
        retention=float(qs['voiced_fraction'].detach())/sample['initial_vf'][revision]
        if retention<.75:raise ValueError('Lost initial voiced coverage: '+sample['row']['id'])
        prompt=sample['prompt'];te=normalized_te_drift(model.text_encoder(prompt.ids,ttl,prompt.mask),sample['te'],prompt.mask)
        return dict(speaker=speaker,pitch=q.pitch_distance(qs,target),spectral=q.spectral_distance(qs,target),te_retention=te,
            anchor=.02*torch.nn.functional.mse_loss(ttl,initial)/(.001**2)),dict(voiced_fraction=float(qs['voiced_fraction'].detach()),voiced_retention=retention)
    def total(parts,weights):
        return parts['speaker']+weights['pitch_weight']*parts['pitch']+weights['spectral_weight']*parts['spectral']+weights['TE_weight']*parts['te_retention']+parts['anchor']
    rows=[];began=time.monotonic()
    for index,sample in enumerate(prepared):
        ttl=initial.clone().requires_grad_();parts,_=components(sample,ttl,REVISION)
        norms={}
        for key in ['speaker','pitch','spectral']:
            gradient=torch.autograd.grad(parts[key],ttl,retain_graph=key!='spectral')[0]
            assert torch.isfinite(gradient).all();norms[key]=float(gradient.norm())
        assert min(norms.values())>1e-8,norms
        dry=torch.nn.Parameter(initial.clone());optimizer=torch.optim.Adam([dry],lr=5e-5)
        loss,_=components(sample,dry,REVISION);(loss['speaker']+loss['anchor']).backward()
        torch.nn.utils.clip_grad_norm_([dry],5.);optimizer.step();project_style_rows_(dry)
        after,_=components(sample,dry,REVISION)
        gw=torch.autograd.grad(after['speaker'],dry,retain_graph=True)[0]
        gt=torch.autograd.grad(after['te_retention'],dry)[0]
        assert torch.isfinite(gw).all() and torch.isfinite(gt).all() and gt.norm()>1e-12
        row=dict(id=sample['row']['id'],gradient_norms=norms,dry_speaker_gradient=float(gw.norm()),dry_TE_gradient=float(gt.norm()),
            dry_style_delta_rms=float((dry.detach()-initial).square().mean().sqrt()))
        rows.append(row);write_json(args.output/'calibration-samples.json',dict(protocol=protocol,rows=rows))
        event('calibration_sample',index=index+1,total=29,id=row['id'])
    weights=dict(pitch_weight=min(100.,.5*float(np.median([r['gradient_norms']['speaker']/r['gradient_norms']['pitch'] for r in rows]))),
        spectral_weight=min(100.,.2*float(np.median([r['gradient_norms']['speaker']/r['gradient_norms']['spectral'] for r in rows]))),
        TE_weight=min(10000.,.25*float(np.median([r['dry_speaker_gradient']/r['dry_TE_gradient'] for r in rows]))))
    assert all(np.isfinite(v) and v>0 for v in weights.values())
    calibration=dict(**weights,quality_revision=REVISION,calibration_train_count=29,aggregation=protocol['calibration_aggregation'],
        target_gradient_ratios=dict(pitch=.5,spectral=.2,TE=.25),train_manifest_sha256=protocol['train_manifest_sha256'],
        TE_dry_probe_lr=5e-5,old_weights={k:old[k] for k in weights},validation_used=False)
    for key,target in [('pitch',.5),('spectral',.2)]:
        ratios=[weights[key+'_weight']*r['gradient_norms'][key]/r['gradient_norms']['speaker'] for r in rows]
        calibration[key+'_effective_ratios']=dict(median=float(np.median(ratios)),p10=float(np.percentile(ratios,10)),p90=float(np.percentile(ratios,90)))
    te_ratios=[weights['TE_weight']*r['dry_TE_gradient']/r['dry_speaker_gradient'] for r in rows]
    calibration['TE_effective_ratios']=dict(median=float(np.median(te_ratios)),p10=float(np.percentile(te_ratios,10)),p90=float(np.percentile(te_ratios,90)))
    write_json(args.output/'calibration.json',calibration);event('calibration_complete',**weights)
    states={};training=[]
    for condition in protocol['conditions']:
        ttl=torch.nn.Parameter(initial.clone());optimizer=torch.optim.Adam([ttl],lr=5e-6)
        revision='legacy' if condition=='legacy_old_weights' else REVISION
        selected=weights if condition=='anchor_recalibrated' else old
        status='complete';completed=0;condition_rows=[]
        for step,index in enumerate(order,1):
            try:
                optimizer.zero_grad(set_to_none=True);parts,quality=components(prepared[index],ttl,revision)
                loss=total(parts,selected);loss.backward();assert torch.isfinite(ttl.grad).all()
                norm=float(torch.nn.utils.clip_grad_norm_([ttl],5.));optimizer.step();project_style_rows_(ttl)
                delta=float((ttl.detach()-initial).square().mean().sqrt());assert delta<=.005
                item=dict(step=step,id=train[index]['id'],total=float(loss.detach()),gradient_norm=norm,style_delta_rms=delta,
                          components={k:float(v.detach()) for k,v in parts.items()},**quality)
                condition_rows.append(item);completed=step
            except (ValueError,AssertionError) as error:
                status='aborted';condition_rows.append(dict(step=step,id=train[index]['id'],error=str(error)));break
            if step%5==0:event('ablation_progress',condition=condition,step=step,total=29)
        states[condition]=ttl.detach().clone();directory=args.output/condition;directory.mkdir()
        (directory/f'step-{completed:04d}.json').write_bytes(encode_style(ttl.detach().numpy(),dp.numpy(),dict(kind='train-only predeclared ablation',condition=condition,steps=completed,not_deployed=True)))
        shutil.copy2(directory/f'step-{completed:04d}.json',args.output/(condition+'.json'))
        training.append(dict(condition=condition,status=status,completed_updates=completed,steps=condition_rows))
        write_json(args.output/'ablation-training.json',dict(protocol=protocol,conditions=training))
    # No validation audio/features were read above this line.
    validation=[json.loads(s) for s in (args.clone_root/'reports/qwen-expanded-20261110/validation.jsonl').read_text().splitlines() if s]
    assert len(validation)==6 and all(row['split']=='validation' for row in validation)
    validation_samples=[prepare(row) for row in validation]
    evaluation={}
    with torch.no_grad():
        for condition,ttl in [('initial',initial),*states.items()]:
            scores=[]
            for sample in validation_samples:
                parts,quality=components(sample,ttl,REVISION,paired_only=True)
                scores.append(dict(id=sample['row']['id'],total=float(total(parts,weights)),**{k:float(v) for k,v in parts.items()},**quality))
            evaluation[condition]=dict(rows=scores,mean={key:float(np.mean([row[key] for row in scores])) for key in scores[0] if key!='id'})
            event('ablation_evaluated',condition=condition,total=evaluation[condition]['mean']['total'])
    ratios={name:{key:data['mean'][key]/max(evaluation['initial']['mean'][key],1e-12) for key in ['total','speaker','pitch','spectral']}
            for name,data in evaluation.items() if name!='initial'}
    result=dict(schema=1,status='calibration_and_ablation_complete',protocol=protocol,calibration=calibration,conditions=training,
        common_evaluation_revision=REVISION,common_evaluation_weights=weights,validation=evaluation,validation_ratios_to_initial=ratios,
        frozen_weights_unchanged=frozen==dict(tts=state_hash(model),wavlm=state_hash(wv)),elapsed_seconds=time.monotonic()-began,
        validation_used_for_calibration=False,validation_used_for_training=False,quality_acceptance_established=False,production_voice_changed=False)
    assert result['frozen_weights_unchanged'];write_json(args.output/'ablation.json',result)
    event('complete',ratios=ratios)


if __name__=='__main__':main()
