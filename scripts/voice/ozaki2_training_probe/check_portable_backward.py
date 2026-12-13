#!/usr/bin/env python3
"""Check the portable dX rewrite, including unequal channels and grouped strides."""
import argparse
from pathlib import Path
import torch
from torch.export.experimental import _export_forward_backward
from host_backend import error_metrics
from portable_frozen_backward import rewrite_frozen_convolution_backward
from portable_padding import rewrite_negative_constant_padding
from profile_training import write_json, sha


def main():
    parser=argparse.ArgumentParser(description=__doc__);parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args();torch.set_num_threads(2);torch.manual_seed(42)
    rows=[]
    for transposed in (False,True):
        for stride,groups,dilation in [(1,1,1),(2,1,1),(2,2,1),(2,2,2)]:
            class Example(torch.nn.Module):
                def __init__(self):
                    super().__init__();self.x=torch.nn.Parameter(torch.randn(2,4,13,dtype=torch.float64))
                    self.register_buffer('weight',torch.randn((4,6//groups,3) if transposed else (6,4//groups,3),dtype=torch.float64))
                def forward(self,zero):
                    y=torch.ops.aten.convolution.default(self.x,self.weight,None,[stride],[1],[dilation],transposed,[0],groups)
                    return (y.square().sum()+zero.sum()*0,)
            module=Example();zero=torch.zeros(1,dtype=torch.float64)
            expected=torch.autograd.grad(module(zero)[0],module.x)[0]
            exported=_export_forward_backward(torch.export.export(module,(zero,),strict=False))
            records=rewrite_frozen_convolution_backward(exported)
            actual=exported.graph_module(*exported._graph_module_flat_inputs((zero,),{}))[-1]
            error=error_metrics(actual.detach().numpy(),expected.numpy())
            passed=bool(torch.allclose(actual,expected,atol=1e-11,rtol=1e-11))
            rows.append({'transposed':transposed,'stride':stride,'groups':groups,'dilation':dilation,
                         'rewrites':len(records),'error':error,'passed':passed})
            assert passed,rows[-1]
    padding_rows=[]
    for pads in [(-2,-1),(2,-1),(-1,2),(-1,2,-1,-2)]:
        class Padding(torch.nn.Module):
            def forward(self,x):return torch.ops.aten.constant_pad_nd.default(x,pads,.25)
        x=torch.randn(2,3,11);exported=torch.export.export(Padding(),(x,),strict=False)
        expected=exported.module()(x).clone();changes=rewrite_negative_constant_padding(exported);actual=exported.module()(x)
        assert len(changes)==1 and torch.equal(actual,expected),(pads,changes)
        padding_rows.append({'pads':list(pads),'rewrites':len(changes),'byte_exact':True})
    result={'scope':'Torch float64 joint-graph algebra and crop checks; not portable C++ or Android performance',
            'source_sha256':sha(Path(__file__).with_name('portable_frozen_backward.py')),
            'padding_source_sha256':sha(Path(__file__).with_name('portable_padding.py')),
            'rows':rows,'padding_rows':padding_rows,'all_passed':all(r['passed'] for r in rows)}
    write_json(args.output,result)
    print({'checks':len(rows),'all_passed':result['all_passed']})


if __name__=='__main__':main()
