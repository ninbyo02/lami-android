#!/usr/bin/env python3
"""Audit an actual saved Android update on its own train utterance.

Optional learning-rate probes use that same train input and its fixed gradient;
they do not fit to validation audio or establish voice quality/generalization.
"""
import argparse
import hashlib
import json
from pathlib import Path
import sys
import numpy as np
import torch
from export_single_update import SpeakerUpdate
from host_backend import error_metrics
from profile_training import sha,write_json


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--clone-root',type=Path,default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    parser.add_argument('--export-dir',type=Path,required=True)
    parser.add_argument('--android-dir',type=Path,required=True)
    parser.add_argument('--probe-learning-rates',action='store_true')
    parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    torch.set_num_threads(4);torch.set_num_interop_threads(2);torch.manual_seed(42)
    sys.path[:0]=[str(args.clone_root/'model-port'),str(args.clone_root/'training')]
    from frozen_supertonic3 import FrozenSupertonic3,project_style_rows_
    from wavlm_style_loss import WavlmStyleLoss
    reference=np.load(args.export_dir/'reference.npz')
    device=json.loads((args.android_dir/'android-result.json').read_text())
    initial=torch.from_numpy(reference['ttl'].copy());dp=torch.from_numpy(reference['dp'].copy())
    teacher=torch.from_numpy(reference['teacher_audio'].copy())
    actual=torch.from_numpy(np.fromfile(args.android_dir/'updated-ttl.f32',dtype='<f4').copy()).reshape_as(initial)
    gradient=torch.from_numpy(np.fromfile(args.android_dir/'android-gradient.f32',dtype='<f4').copy()).reshape_as(initial)
    learning_rate=device.get('learning_rate',5e-5)
    model=FrozenSupertonic3(device='cpu',conversion='community');wv=WavlmStyleLoss(device='cpu')
    prompt=model.prepare_prompt('「ありがとう」',dp,lang='ja',seed=42,speed=1.)
    module=SpeakerUpdate(model,wv,initial,prompt).eval()
    loss,speaker=module(teacher);loss.backward();repeat=module.ttl.grad.detach().numpy().copy()
    def update(grad,lr):
        parameter=initial.clone().requires_grad_();parameter.grad=grad.clone()
        optimizer=torch.optim.Adam([parameter],lr=lr);torch.nn.utils.clip_grad_norm_([parameter],5.)
        optimizer.step();project_style_rows_(parameter)
        return parameter.detach(),optimizer.state[parameter]
    expected,_=update(torch.from_numpy(reference['gradient'].copy()),learning_rate)
    recomputed,state=update(gradient,learning_rate)
    rows=[]
    with torch.no_grad():
        for name,ttl in [('initial',initial),('original_eager_first_update',expected),('android_first_update',actual)]:
            module.ttl.copy_(ttl);total,speaker=module(teacher)
            rows.append({'variant':name,'total':float(total),'speaker':float(speaker),'anchor':float(total-speaker),
                         'ttl_sha256':hashlib.sha256(ttl.numpy().tobytes()).hexdigest()})
    checkpoint=(args.android_dir/'checkpoint.bin').read_bytes()
    assert hashlib.sha256(checkpoint[:-32]).digest()==checkpoint[-32:]
    moments=np.frombuffer(checkpoint[16:-32],dtype='<f4').reshape(3,*initial.shape)
    assert np.array_equal(moments[0],actual.numpy())
    m_error=error_metrics(moments[1],state['exp_avg'].numpy());v_error=error_metrics(moments[2],state['exp_avg_sq'].numpy())
    assert m_error['relative_l2']<1e-5 and v_error['relative_l2']<1e-5,(m_error,v_error)
    report={'scope':'read-only host audit on the same train sample; not validation or listening',
        'sample_id':'usual-thanks','learning_rate':learning_rate,'rows':rows,
        'repeat_eager_gradient_error':error_metrics(repeat,reference['gradient']),
        'android_update_error_vs_original_eager_update':error_metrics(actual.numpy(),expected.numpy()),
        'checkpoint_moment_errors':{'first':m_error,'second':v_error},
        'original_objective_improved':rows[2]['total']<rows[0]['total'],'deployed_voice_changed':False}
    if args.probe_learning_rates:
        probes=[]
        with torch.no_grad():
            for lr in [5e-5,1e-5,5e-6,1e-6]:
                # Re-enable parameter autograd for construction of optimizer state.
                with torch.enable_grad():ttl,_=update(gradient,lr)
                module.ttl.copy_(ttl);value,speaker=module(teacher)
                probes.append({'learning_rate':lr,'total':float(value),'speaker':float(speaker),
                               'improved_on_same_train_utterance':float(value)<rows[0]['total']})
        report['train_only_learning_rate_probes']=probes
    style=json.loads((args.clone_root/'runs/usual-qwen-expanded-001/step-0100.json').read_text())
    style['style_ttl']['data']=actual.reshape(-1).tolist();write_json(args.output/'android-step-0001.json',style)
    report['android_style_sha256']=sha(args.output/'android-step-0001.json')
    write_json(args.output/'update-audit.json',report);print(json.dumps(report))


if __name__=='__main__':main()
