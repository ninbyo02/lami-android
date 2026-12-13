#!/usr/bin/env python3
"""Original-FFT controls, same-state gradients and validation6 after full updates."""
import argparse
import hashlib
import json
from pathlib import Path
import sys
import time
import struct
import numpy as np
import torch
from portable_quality import unpack_quality
from full_quality_update import FullQualityUpdate
from run_android_resume import decode
from profile_training import sha,write_json,event
from host_backend import error_metrics
from anchor_quality import make_quality


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--clone-root',type=Path,default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    p.add_argument('--android',type=Path,required=True);p.add_argument('--export-dir',type=Path,required=True);p.add_argument('--output',type=Path,required=True)
    p.add_argument('--wait-for-training',action='store_true')
    p.add_argument('--quality-revision',choices=['legacy','anchor_ac_v1'])
    args=p.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    if args.wait_for_training:
        event('waiting_for_android_updates');deadline=time.monotonic()+2400
        while time.monotonic()<deadline:
            if (args.android/'gradient-3.f32').exists() and (args.android/'android-full-quality.json').exists():break
            time.sleep(1)
        else:raise TimeoutError('three Android full-quality updates')
    torch.set_num_threads(4);torch.set_num_interop_threads(2);torch.manual_seed(42)
    sys.path[:0]=[str(args.clone_root/f) for f in ['model-port','training','reports/qwen-clear-high-20261124','export']]
    from frozen_supertonic3 import FrozenSupertonic3,load_style_json
    from wavlm_style_loss import WavlmStyleLoss
    from voice_target_loss import VoiceTargetLoss
    from train_usual_voice_expanded import read_teacher,normalized_te_drift,state_hash
    from style_pack import encode_style
    model=FrozenSupertonic3(device='cpu',conversion='community');wv=WavlmStyleLoss(device='cpu')
    export_report=json.loads((args.export_dir/'full-quality-export.json').read_text())
    android_report=json.loads((args.android/'android-full-quality.json').read_text())
    reference_ttl=np.load(args.export_dir/'reference.npz')['ttl'].astype('<f4')
    model_digest=sha(args.export_dir/'speaker-update.pte')
    manifest_digest=sha(args.android/'dataset/curriculum.json')
    identity=bytes.fromhex(model_digest)+bytes.fromhex(manifest_digest)+hashlib.sha256(reference_ttl.tobytes()).digest()
    identity+=struct.pack('<5dQ',5e-6,.9,.999,1e-8,5.,42)
    expected_fingerprint=hashlib.sha256(identity).digest();checkpoint_checks=[]
    assert android_report['model_sha256']==model_digest and android_report['dataset_sha256']==manifest_digest
    for expected_step in range(4):
        step,fingerprint,arrays=decode((args.android/f'step-{expected_step:04d}.bin').read_bytes())
        assert step==expected_step and fingerprint==expected_fingerprint,'Checkpoint model/input/optimizer identity mismatch'
        norm_error=float(np.max(np.abs(np.linalg.norm(arrays[0],axis=-1)-1.)))
        assert norm_error<1e-5 and (expected_step!=0 or (np.array_equal(arrays[0],reference_ttl) and not arrays[1:].any()))
        checkpoint_checks.append(dict(step=step,identity_passed=True,max_row_norm_error=norm_error))
    revision=args.quality_revision or export_report.get('quality_revision','legacy')
    assert revision==export_report.get('quality_revision','legacy')
    name32='original_float32' if revision=='legacy' else 'corrected_float32'
    qualities={name32:make_quality(revision,dtype=torch.float32),'float64_quality':make_quality(revision,dtype=torch.float64)}
    initial,dp=load_style_json(args.clone_root/'runs/usual-qwen-expanded-001/step-0100.json','cpu')
    calibration=export_report['calibration']
    manifest=json.loads((args.android/'dataset/curriculum.json').read_text())
    assert manifest.get('quality_revision','legacy')==revision
    targets=[]
    for spec in manifest['samples'][0]['inputs']:
        path=args.android/'dataset'/spec['file'];assert sha(path)==spec['sha256']
        targets.append(torch.tensor(np.fromfile(path,dtype='<f4').copy().reshape(spec['shape'])))
    rows=[json.loads(s) for s in (args.clone_root/'reports/qwen-expanded-20261110/train.jsonl').read_text().splitlines() if s]
    train_row=next(r for r in rows if r['id']=='usual-thanks')
    def prepare(row):
        prompt=model.prepare_prompt(row['text'],dp,lang='ja',seed=42,speed=1.)
        with torch.no_grad():
            te=model.text_encoder(prompt.ids,initial,prompt.mask).detach()
            audio=model.waveform_forward(prompt.ids,prompt.mask,initial,prompt.latent,prompt.latent_mask,steps=5).reshape(1,-1)[...,:int(prompt.predicted_seconds*44100)]
            vf={name:float(q.stats(audio.to(q.window.dtype),44100)['voiced_fraction']) for name,q in qualities.items()}
        return dict(row=row,prompt=prompt,te=te,initial_vf=vf)
    train=prepare(train_row)
    portable=FullQualityUpdate(model,wv,initial,train['prompt'],qualities['float64_quality'],calibration).eval()
    frozen=dict(tts=state_hash(model),wavlm=state_hash(wv))
    def objective(sample,ttl,name,target,centroid=None):
        quality=qualities[name];prompt=sample['prompt']
        audio=model.waveform_forward(prompt.ids,prompt.mask,ttl,prompt.latent,prompt.latent_mask,steps=5).reshape(1,-1)[...,:int(prompt.predicted_seconds*44100)]
        stats=wv.stats(audio,44100);speaker=wv.distance(stats,target[0])
        if centroid is not None:speaker=.5*speaker+.5*wv.distance(stats,centroid)
        q=quality.stats(audio.to(quality.window.dtype),44100);expected=target[1]
        pitch=quality.pitch_distance(q,expected);spectral=quality.spectral_distance(q,expected)
        te=normalized_te_drift(model.text_encoder(prompt.ids,ttl,prompt.mask),sample['te'],prompt.mask)
        anchor=.02*torch.nn.functional.mse_loss(ttl,initial)/(.001**2)
        loss=speaker+calibration['pitch_weight']*pitch+calibration['spectral_weight']*spectral+calibration['TE_weight']*te+anchor
        retention=float(q['voiced_fraction'].detach())/max(sample['initial_vf'][name],1e-12)
        metrics=dict(total=float(loss.detach()),speaker=float(speaker.detach()),pitch=float(pitch.detach()),spectral=float(spectral.detach()),
            te_retention=float(te.detach()),anchor=float(anchor.detach()),voiced_fraction=float(q['voiced_fraction'].detach()),
            voiced_retention=retention,waveform_peak=float(audio.detach().abs().max()))
        assert torch.isfinite(loss) and retention>=.75,metrics
        return loss,metrics
    train_target=((targets[0],targets[1]),unpack_quality(targets[2]));centroid=(targets[3],targets[4])
    source=np.load(args.export_dir/'reference.npz')
    with torch.no_grad():
        original32_quality=qualities[name32].stats(read_teacher(train_row['audio'],'cpu'),24000)
    original32_target=((torch.tensor(source['mean']),torch.tensor(source['std'])),original32_quality)
    original32_centroid=(torch.tensor(source['centroid_mean']),torch.tensor(source['centroid_std']))
    parameter=initial.clone().requires_grad_();optimizer=torch.optim.Adam([parameter],lr=5e-6)
    result=dict(schema=1,scope='one matched train text x3; same-revision FFT reference, portable control and float32/float64 validation6',
        dataset_sha256=sha(args.android/'dataset/curriculum.json'),quality_compute_precision='float64',tts_wavlm_ttl_precision='float32',
        quality_revision=revision,calibration_sha256=export_report.get('calibration_sha256'),accuracy_gate_waived=False,
        calibration=calibration,same_state_audits=[],host_updates=[],validation={},original_float32_gradient_gate_waived=False,
        validation_used_for_updates=False,test_split_used=False,physical_phone_executed=android_report.get('physical_phone_executed',False),
        device_model=android_report.get('device_model'),device_serial=android_report.get('device_serial'),production_voice_changed=False)
    result.update(checkpoint_identity_checks=checkpoint_checks,expected_checkpoint_fingerprint=expected_fingerprint.hex())
    def snapshot(step):
        state=optimizer.state.get(parameter,{})
        np.savez_compressed(args.output/f'host-step-{step:04d}.npz',ttl=parameter.detach().numpy(),
            m=state['exp_avg'].numpy() if state else np.zeros_like(initial.numpy()),v=state['exp_avg_sq'].numpy() if state else np.zeros_like(initial.numpy()))
    snapshot(0)
    for step in range(1,4):
        optimizer.zero_grad(set_to_none=True);loss,metrics=objective(train,parameter,'float64_quality',train_target,centroid)
        loss.backward();norm=torch.nn.utils.clip_grad_norm_([parameter],5.);optimizer.step()
        with torch.no_grad():parameter.div_(parameter.norm(dim=-1,keepdim=True).clamp_min(1e-8))
        snapshot(step);result['host_updates'].append(dict(step=step,metrics=metrics,gradient_norm=float(norm)))
        arrays=decode((args.android/f'step-{step-1:04d}.bin').read_bytes())[2]
        value=torch.tensor(arrays[0]).requires_grad_();loss,metrics=objective(train,value,'float64_quality',train_target,centroid);loss.backward()
        expected=value.grad.detach().numpy().copy();actual=np.fromfile(args.android/f'gradient-{step}.f32',dtype='<f4').reshape(expected.shape)
        errors=error_metrics(actual,expected)
        with torch.no_grad():portable.ttl.copy_(value.detach())
        portable.zero_grad(set_to_none=True);port_loss,port_metrics=portable(*targets);port_loss.backward()
        port_error=error_metrics(portable.ttl.grad.detach().numpy(),expected)
        float32_controls={}
        for label,target,center in [('same_cached_targets',train_target,centroid),('original_teacher_targets',original32_target,original32_centroid)]:
            value32=torch.tensor(arrays[0]).requires_grad_()
            loss32,metrics32=objective(train,value32,name32,target,center);loss32.backward()
            error32=error_metrics(actual,value32.grad.detach().numpy())
            float32_controls[label]=dict(error=error32,metrics=metrics32,passed=error32['relative_l2']<=1e-4 and error32['cosine']>=.999999)
        np.save(args.output/f'original-fp64-quality-at-android-gradient-{step}.npy',expected)
        result['same_state_audits'].append(dict(step=step,original_fft64_metrics=metrics,portable_metrics=port_metrics.tolist(),
            android_gradient_error=errors,portable_vs_original_fft64_gradient=port_error,
            **{('original_float32_controls' if revision=='legacy' else 'corrected_float32_controls'):float32_controls},
            mixed_precision_strict_passed=errors['relative_l2']<=1e-4 and errors['cosine']>=.999999,
            strict_gradient_passed=errors['relative_l2']<=1e-4 and errors['cosine']>=.999999 and all(r['passed'] for r in float32_controls.values()),
            portable_control_passed=port_error['relative_l2']<=1e-4))
        write_json(args.output/'full-quality-audit.json',result);event('full_quality_audit',step=step,relative_l2=errors['relative_l2'],portable_relative_l2=port_error['relative_l2'])
    final=decode((args.android/'step-0003.bin').read_bytes())[2]
    host=np.load(args.output/'host-step-0003.npz')
    result['final_trajectory_error']={k:error_metrics(final[i],host[k]) for i,k in enumerate(['ttl','m','v'])}
    styles=dict(initial=initial.numpy(),host3=host['ttl'],android3=final[0])
    for name,ttl in styles.items():
        (args.output/(name+'.json')).write_bytes(encode_style(ttl,dp.numpy(),dict(kind='isolated full quality comparison',condition=name,not_deployed=True,voice_quality='unreviewed')))
    validation=[json.loads(s) for s in (args.clone_root/'reports/qwen-expanded-20261110/validation.jsonl').read_text().splitlines() if s]
    assert len(validation)==6 and all(r['split']=='validation' for r in validation)
    prepared=[];evaluation_targets={name:{} for name in qualities}
    with torch.no_grad():
        for row in validation:
            assert sha(row['audio'])==row['sha256']
            sample=prepare(row);prepared.append(sample);wave=read_teacher(row['audio'],'cpu');speaker=wv.stats(wave,24000)
            for name,q in qualities.items():evaluation_targets[name][row['id']]=(speaker,q.stats(wave.to(q.window.dtype),24000))
        for precision in qualities:
            result['validation'][precision]={}
            for variant,ttl in styles.items():
                values=[]
                for sample in prepared:
                    _,metrics=objective(sample,torch.tensor(ttl),precision,evaluation_targets[precision][sample['row']['id']])
                    values.append(dict(id=sample['row']['id'],**metrics))
                mean={key:float(np.mean([r[key] for r in values])) for key in values[0] if key!='id'}
                result['validation'][precision][variant]=dict(rows=values,mean=mean)
                event('validation_evaluated',precision=precision,variant=variant,total=mean['total'])
    ratios={}
    for precision in qualities:
        baseline=result['validation'][precision]['host3']['mean'];candidate=result['validation'][precision]['android3']['mean']
        ratios[precision]={key:candidate[key]/max(baseline[key],1e-12) for key in ['total','speaker','pitch','spectral']}
    limits=dict(total=1.02,speaker=1.02,pitch=1.05,spectral=1.05)
    initial_ratios={name:{variant:{key:result['validation'][name][variant]['mean'][key]/max(result['validation'][name]['initial']['mean'][key],1e-12)
        for key in ['total','speaker','pitch','spectral']} for variant in ['host3','android3']} for name in qualities}
    result.update(status='full_quality_audited',validation_ratios_android_to_host=ratios,validation_ratio_limits=limits,
        all_validation_ratio_checks_passed=all(ratio<=limits[key] for group in ratios.values() for key,ratio in group.items()),
        all_strict_gradient_checks_passed=all(r['strict_gradient_passed'] for r in result['same_state_audits']),
        all_portable_controls_passed=all(r['portable_control_passed'] for r in result['same_state_audits']),
        validation_ratios_to_initial=initial_ratios,
        quality_acceptance_established=False,full_original_float32_equivalence_established=False,
        frozen_weights_unchanged=frozen==dict(tts=state_hash(model),wavlm=state_hash(wv)))
    assert result['frozen_weights_unchanged']
    write_json(args.output/'full-quality-audit.json',result)
    event('complete',strict_gradient=result['all_strict_gradient_checks_passed'],validation_ratios=result['all_validation_ratio_checks_passed'])


if __name__=='__main__':main()
