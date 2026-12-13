#!/usr/bin/env python3
"""Make finite-gradient native probes whose voiced metrics must block commits."""
import argparse
from pathlib import Path
import sys
import numpy as np
import torch
from profile_training import sha,write_json


class GuardProbe(torch.nn.Module):
    def __init__(self,initial,count,retention):
        super().__init__();self.ttl=torch.nn.Parameter(initial.clone())
        self.register_buffer('metrics',torch.tensor([1.,0.,0.,0.,0.,.1,count,retention,.2]))
    def forward(self,a,b,q,c,d):
        return self.ttl.square().mean()+(a.sum()+b.sum()+q.sum()+c.sum()+d.sum())*0,self.metrics


def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--reference',type=Path,required=True);p.add_argument('--output',type=Path,required=True)
    args=p.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    sys.path.insert(0,str(Path('artifacts/ondevice-tts-20261207/executorch-python').resolve()))
    from torch.export.experimental import _export_forward_backward
    from executorch.exir import to_edge
    from executorch.extension.training.pybindings._training_module import _load_for_executorch_for_training
    ref=np.load(args.reference);initial=torch.tensor(ref['ttl']);inputs=tuple(torch.tensor(ref[k]) for k in ['mean','std','quality','centroid_mean','centroid_std'])
    rows=[]
    for name,count,retention in [('no_voiced',0.,0.),('low_retention',3.,.5)]:
        module=GuardProbe(initial,count,retention).eval();exported=_export_forward_backward(torch.export.export(module,inputs,strict=False))
        program=to_edge(exported).to_executorch();path=args.output/(name+'.pte')
        with path.open('wb') as stream:program.write_to_file(stream)
        runtime=_load_for_executorch_for_training(str(path));values=runtime.forward_backward('forward',inputs)
        gradient=runtime.named_gradients()['ttl'];assert torch.isfinite(gradient).all() and gradient.norm()>0
        rows.append(dict(id=name,file=path.name,sha256=sha(path),loss=float(values[0]),metrics=values[1].tolist(),gradient_norm=float(gradient.norm()),finite_nonzero_gradient=True))
    write_json(args.output/'guards.json',dict(schema=1,scope='actual native outputs with finite nonzero TTL gradient and invalid voiced metrics',rows=rows))


if __name__=='__main__':main()
