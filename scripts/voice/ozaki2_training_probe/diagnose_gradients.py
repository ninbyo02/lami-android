#!/usr/bin/env python3
"""Separate forward-rounding sensitivity from backward integration errors."""
import argparse
from pathlib import Path
import numpy as np
import torch

from compare_training import DEFAULT_MODULE, step
from host_backend import DEFAULT_OZAKI, HostCandidate, build_host_library, candidate_conv_forward, error_metrics
from profile_training import event, load_problem, write_json


def component_gradients(sample, initial, objective, module=None, backend=None):
    original = module.forward if module is not None else None
    calls = [0]
    def replacement(x):
        calls[0] += 1
        return candidate_conv_forward(module,x,backend) if calls[0]==2 else original(x)
    if module is not None:
        module.forward=replacement
    try:
        ttl=initial.clone().requires_grad_()
        _,_,components=objective(sample,ttl,return_components=True)
        return {name:{'value':float(value.detach()),
                      'gradient':torch.autograd.grad(value,ttl,retain_graph=True)[0].detach().numpy().copy()}
                for name,value in components.items()}
    finally:
        if module is not None:
            module.forward=original


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--clone-root',type=Path,default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    parser.add_argument('--ozaki-root',type=Path,default=DEFAULT_OZAKI)
    parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    torch.set_num_threads(4);torch.set_num_interop_threads(2);torch.manual_seed(42);np.random.seed(42)
    library,manifest=build_host_library(args.ozaki_root,args.output/'native')
    model,wv,quality,initial,samples,objective,provenance=load_problem(args.clone_root)
    module=dict(model.named_modules())[DEFAULT_MODULE]
    result={'schema':1,'build':manifest,'provenance':provenance,'changed_forward_invocations':1,
            'first_changed_forward_invocation':2,'samples':[]}
    modes=[('control_custom_function','torch_conv','torch_conv'),
           ('forward_replay_only','replay','torch_conv'),
           ('backward_replay_only','torch_conv','replay'),
           ('torch_fp32_matmul','torch_matmul','torch_matmul')]
    for sample in samples:
        event('diagnosis_sample',sample=sample['row']['id'])
        baseline=step(sample,initial,objective)
        reports=[]
        for name,forward,backward in modes:
            backend=HostCandidate(library);backend.forward_mode=forward;backend.backward_mode=backward
            candidate=step(sample,initial,objective,backend,module,1)
            reports.append({'mode':name,'forward':forward,'backward':backward,
                            'gradient_error':error_metrics(candidate['gradient'],baseline['gradient']),
                            'audio_error':error_metrics(candidate['audio'],baseline['audio']),
                            'update_error':error_metrics(candidate['updated_ttl'],baseline['updated_ttl'])})
            event('mode_complete',sample=sample['row']['id'],mode=name,relative_l2=reports[-1]['gradient_error']['relative_l2'])
        item={'id':sample['row']['id'],'modes':reports}
        if sample is samples[0]:
            baseline_components=component_gradients(sample,initial,objective)
            breakdown=[]
            for name,forward in [('control_custom_function','torch_conv'),('forward_replay_only','replay'),
                                 ('torch_fp32_matmul','torch_matmul')]:
                backend=HostCandidate(library);backend.forward_mode=forward;backend.backward_mode='torch_conv'
                components=component_gradients(sample,initial,objective,module,backend)
                breakdown.append({'mode':name,'components':{
                    key:{'reference_value':baseline_components[key]['value'],'candidate_value':value['value'],
                         'reference_gradient_norm':float(np.linalg.norm(baseline_components[key]['gradient'])),
                         **error_metrics(value['gradient'],baseline_components[key]['gradient'])}
                    for key,value in components.items()}})
            item['short_sample_component_breakdown']=breakdown
        result['samples'].append(item)
        write_json(args.output/'diagnosis.json',result)
    event('complete',output=str(args.output/'diagnosis.json'))


if __name__=='__main__':
    main()
