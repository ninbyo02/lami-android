#!/usr/bin/env python3
"""Promote original float coefficients/noise to float64 as a sensitivity control."""
import argparse
import json
from pathlib import Path
import sys
import time
import numpy as np
import torch
from export_single_update import SpeakerUpdate
from profile_training import write_json,sha
from host_backend import error_metrics


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--clone-root',type=Path,default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    parser.add_argument('--export-dir',type=Path,required=True)
    parser.add_argument('--cpp-gradient',type=Path,required=True)
    parser.add_argument('--android-gradient',type=Path,required=True)
    parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    torch.set_num_threads(4);torch.set_num_interop_threads(2);torch.manual_seed(42)
    sys.path[:0]=[str(args.clone_root/'model-port'),str(args.clone_root/'training')]
    from frozen_supertonic3 import FrozenSupertonic3,Prompt
    from wavlm_style_loss import WavlmStyleLoss
    ref=np.load(args.export_dir/'reference.npz');initial=torch.from_numpy(ref['ttl'].copy())
    dp=torch.from_numpy(ref['dp'].copy());teacher=torch.from_numpy(ref['teacher_audio'].copy())
    model=FrozenSupertonic3(device='cpu',conversion='community');wv=WavlmStyleLoss(device='cpu')
    prompt=model.prepare_prompt('「ありがとう」',dp,lang='ja',seed=42,speed=1.)
    promoted=Prompt(prompt.ids,prompt.mask.double(),prompt.latent.double(),prompt.latent_mask.double(),prompt.predicted_seconds,prompt.text,prompt.lang)
    module=SpeakerUpdate(model.double(),wv.double(),initial.double(),promoted).eval()
    started=time.monotonic();loss,_=module(teacher.double());loss.backward();gradient=module.ttl.grad.detach().numpy().copy()
    np.save(args.output/'float64-gradient.npy',gradient)
    comparisons={'eager_fp32':ref['gradient'],'joint_fp32':ref['export_gradient'],
        'cpp_portable_fp32':np.load(args.cpp_gradient),
        'android_fp32':np.fromfile(args.android_gradient,dtype='<f4').reshape(1,50,256)}
    report={'scope':'higher arithmetic precision control with the same float32 coefficients/noise promoted; not an accuracy certificate',
        'reference_sha256':sha(args.export_dir/'reference.npz'),'loss':float(loss.detach()),'seconds':time.monotonic()-started,
        'comparisons_vs_float64':{key:error_metrics(value,gradient) for key,value in comparisons.items()}}
    write_json(args.output/'float64-control.json',report);print(json.dumps(report))


if __name__=='__main__':main()
