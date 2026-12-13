#!/usr/bin/env python3
"""Locate full-objective drift before/after joint capture and portable rewrites."""
import argparse
import json
from pathlib import Path
import sys
import numpy as np
import torch
from profile_training import write_json,event
from host_backend import error_metrics
from full_quality_update import FullQualityUpdate


def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--export-dir',type=Path,required=True);p.add_argument('--output',type=Path,required=True)
    args=p.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    root=Path('/home/sato/project/lami-supertonic-voice/clone')
    sys.path[:0]=[str(root/f) for f in ['model-port','training','reports/qwen-clear-high-20261124']]
    torch.set_num_threads(4);torch.set_num_interop_threads(2)
    from frozen_supertonic3 import FrozenSupertonic3,load_style_json
    from wavlm_style_loss import WavlmStyleLoss
    from voice_target_loss import VoiceTargetLoss
    from static_export_adapters import freeze_converter_metadata
    from portable_frozen_backward import rewrite_frozen_convolution_backward
    from portable_padding import rewrite_negative_constant_padding
    from torch.export.experimental import _export_forward_backward
    model=FrozenSupertonic3(device='cpu',conversion='community');wv=WavlmStyleLoss(device='cpu');q=VoiceTargetLoss('cpu').double()
    initial,dp=load_style_json(root/'runs/usual-qwen-expanded-001/step-0100.json','cpu')
    prompt=model.prepare_prompt('「ありがとう」',dp,lang='ja',seed=42,speed=1.)
    calibration=json.loads((root/'runs/qwen-clear-high-20261124/clear-high/calibration.json').read_text())
    module=FullQualityUpdate(model,wv,initial,prompt,q,calibration).eval()
    ref=np.load(args.export_dir/'reference.npz');inputs=tuple(torch.tensor(ref[k]) for k in ['mean','std','quality','centroid_mean','centroid_std'])
    result=dict(schema=1,scope='same full objective and input; isolate eager, metadata adapters, original joint and rewrite',stages={})
    def eager():
        module.zero_grad(set_to_none=True);loss,metrics=module(*inputs);loss.backward()
        return module.ttl.grad.detach().numpy().copy(),float(loss.detach()),metrics.detach().tolist()
    baseline,loss,metrics=eager();result['stages']['eager']=dict(loss=loss,metrics=metrics)
    freeze_converter_metadata(module,inputs);adapted,loss,metrics=eager()
    result['stages']['adapted']=dict(loss=loss,metrics=metrics,error=error_metrics(adapted,baseline))
    event('capture_original_joint');joint=_export_forward_backward(torch.export.export(module,inputs,strict=False))
    def evaluate(name):
        with torch.no_grad():out=joint.graph_module(*joint._graph_module_flat_inputs(inputs,{}))
        index=next(i for i,s in enumerate(joint.graph_signature.output_specs) if s.kind.name=='GRADIENT_TO_PARAMETER' and s.target=='ttl')
        gradient=out[index].numpy().copy();np.save(args.output/(name+'.npy'),gradient)
        tensors=[dict(kind=s.kind.name,target=str(s.target),value=v.tolist() if v.numel()<=9 else None) for s,v in zip(joint.graph_signature.output_specs,out)]
        result['stages'][name]=dict(error_vs_eager=error_metrics(gradient,baseline),error_vs_adapted=error_metrics(gradient,adapted),outputs=tensors)
        write_json(args.output/'full-export-diagnosis.json',result);return gradient
    original=evaluate('original_joint');rewrite_frozen_convolution_backward(joint);convolution=evaluate('convolution_rewrite')
    rewrite_negative_constant_padding(joint);final=evaluate('padding_rewrite')
    result['rewrite_only_error']=error_metrics(final,original)
    result['joint_capture_error']=error_metrics(original,adapted)
    result['saved_joint_reproduction_error']=error_metrics(final,np.load(args.export_dir.parent/'joint-check.npy'))
    write_json(args.output/'full-export-diagnosis.json',result);event('complete',capture=result['joint_capture_error']['relative_l2'],rewrite=result['rewrite_only_error']['relative_l2'])


if __name__=='__main__':main()
