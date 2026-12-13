#!/usr/bin/env python3
"""Test one backward PReLU mask counterfactual with all forward calculations fixed."""
import argparse
import json
from pathlib import Path
import numpy as np
import torch
from profile_training import write_json,sha
from host_backend import error_metrics


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--joint',type=Path,required=True)
    parser.add_argument('--trace',type=Path,required=True)
    parser.add_argument('--android',type=Path,required=True)
    parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    torch.set_num_threads(4);torch.set_num_interop_threads(2)
    ref=np.load(args.trace/'torch-trace.npz');actual=np.load(args.android/'android-trace.npz')
    x=ref['convolution_503'];a=actual['convolution_503'];mask=x>0;android_mask=a>0
    flips=mask!=android_mask;indices=np.argwhere(flips)
    rows=[{'index':index.tolist(),'torch_activation':float(x[tuple(index)]),'android_activation':float(a[tuple(index)])} for index in indices]
    dy=ref['convolution_backward_9'];slope=ref['view_1038']
    conditional=np.where(android_mask,dy,dy*slope)
    reference=np.load(args.trace/'reference.npz');teacher=torch.from_numpy(reference['teacher_audio'].copy())
    program=torch.export.load(args.joint);values={}
    class MaskControl(torch.fx.Interpreter):
        def run_node(self,node):
            value=super().run_node(node)
            if node.name=='gt_8':
                assert value.shape==android_mask.shape
                value=torch.from_numpy(android_mask.copy())
            return value
    with torch.no_grad():outputs=MaskControl(program.graph_module).run(*program._graph_module_flat_inputs((teacher,),{}))
    grad_index=next(i for i,s in enumerate(program.graph_signature.output_specs) if s.kind.name=='GRADIENT_TO_PARAMETER' and s.target=='ttl')
    predicted=outputs[grad_index].numpy().copy();original=reference['export_gradient']
    android_gradient=np.fromfile(args.android/'android-gradient.f32',dtype='<f4').reshape(original.shape)
    full_difference=(android_gradient-original).astype(np.float64).reshape(-1)
    mask_difference=(predicted-original).astype(np.float64).reshape(-1)
    residual=(android_gradient-predicted).astype(np.float64).reshape(-1)
    report={'scope':'counterfactual replaces only the backward gt_8 Boolean mask; all forward tensors and other arithmetic stay Torch',
        'source_joint_sha256':sha(args.joint),'activation_values':int(x.size),'sign_flips':int(flips.sum()),'flipped_values':rows,
        'activation_error':error_metrics(a,x),'gradient_before_gate_error':error_metrics(actual['convolution_backward_9'],dy),
        'gradient_after_gate_error':error_metrics(actual['where_83'],ref['where_83']),
        'mask_only_prediction_of_after_gate_error':error_metrics(actual['where_83'],conditional),
        'mask_only_gradient_error_vs_original_joint':error_metrics(predicted,original),
        'android_gradient_error_vs_original_joint':error_metrics(android_gradient,original),
        'android_gradient_error_after_mask_control':error_metrics(android_gradient,predicted),
        'residual_difference_norm_fraction':float(np.linalg.norm(residual)/np.linalg.norm(full_difference)),
        'difference_direction_cosine':float(np.dot(full_difference,mask_difference)/(np.linalg.norm(full_difference)*np.linalg.norm(mask_difference))),
        'forward_loss_unchanged':float(outputs[0]),'quality_gate_waived':False}
    np.save(args.output/'mask-control-gradient.npy',predicted)
    write_json(args.output/'gate-sensitivity.json',report);print(json.dumps(report))


if __name__=='__main__':main()
