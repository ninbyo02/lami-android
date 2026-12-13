#!/usr/bin/env python3
"""Export a fixed-prompt joint graph accepting runtime teacher mean/std inputs."""
import argparse
import json
from pathlib import Path
import sys
import time
import traceback
import numpy as np
import torch
from assess_multi_audio import CachedSpeakerUpdate
from host_backend import error_metrics
from profile_training import write_json,sha,event


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--clone-root',type=Path,default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    parser.add_argument('--executorch-python',type=Path,default=Path('artifacts/ondevice-tts-20261207/executorch-python'))
    parser.add_argument('--example-cache',type=Path,default=Path('artifacts/ondevice-tts-20261207-background/android-teacher-features-xnnpack'))
    parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    torch.set_num_threads(4);torch.set_num_interop_threads(2);torch.manual_seed(42)
    sys.path[:0]=[str(args.executorch_python.resolve()),str(args.clone_root/'model-port'),str(args.clone_root/'training')]
    from frozen_supertonic3 import FrozenSupertonic3,load_style_json
    from wavlm_style_loss import WavlmStyleLoss
    from train_usual_voice_expanded import state_hash
    from static_export_adapters import freeze_converter_metadata
    from portable_frozen_backward import rewrite_frozen_convolution_backward
    from portable_padding import rewrite_negative_constant_padding
    from torch.export.experimental import _export_forward_backward
    from executorch.exir import to_edge,ExecutorchBackendConfig
    from executorch.extension.training.pybindings._training_module import _load_for_executorch_for_training
    target=tuple(torch.from_numpy(np.fromfile(args.example_cache/('teacher-usual-thanks-'+k+'.f32'),dtype='<f4').copy().reshape(1,1024)) for k in ['mean','std'])
    model=FrozenSupertonic3(device='cpu',conversion='community');wv=WavlmStyleLoss(device='cpu')
    initial,dp=load_style_json(args.clone_root/'runs/usual-qwen-expanded-001/step-0100.json','cpu')
    prompt=model.prepare_prompt('「ありがとう」',dp,lang='ja',seed=42,speed=1.)
    module=CachedSpeakerUpdate(model,wv,initial,prompt).eval()
    report={'schema':1,'scope':'fixed generated text, runtime cached teacher inputs; speaker loss + anchor only',
        'generated_text':'「ありがとう」','input_shapes':[[1,1024],[1,1024]],'mutable_parameter':'ttl',
        'excluded_losses':['pitch','spectral','text retention','global teacher centroid'],
        'strict_gradient_relative_l2_limit':1e-4,'stages':[]}
    def stage(name,fn):
        event('stage_started',stage=name);begin=time.monotonic()
        try:value=fn()
        except Exception as error:
            report['stages'].append({'stage':name,'status':'failed','error':str(error)})
            write_json(args.output/'cached-export.json',report);(args.output/'failure.txt').write_text(traceback.format_exc());raise
        report['stages'].append({'stage':name,'status':'passed','seconds':time.monotonic()-begin})
        write_json(args.output/'cached-export.json',report);return value
    def eager():
        module.zero_grad(set_to_none=True);loss,_=module(*target);loss.backward()
        return loss.detach(),module.ttl.grad.detach().clone()
    loss,gradient=stage('original_eager_gradient',eager)
    stage('fixed_shape_adapters',lambda:freeze_converter_metadata(module,target))
    adapted_loss,adapted_gradient=stage('adapted_gradient',eager)
    report['adapter_error']=error_metrics(adapted_gradient.numpy(),gradient.numpy())
    assert torch.equal(loss,adapted_loss) and report['adapter_error']['relative_l2']<=1e-5
    frozen={'tts':state_hash(model),'wavlm':state_hash(wv)}
    forward=stage('torch_export',lambda:torch.export.export(module,target,strict=False))
    joint=stage('joint_graph',lambda:_export_forward_backward(forward))
    def joint_grad():
        with torch.no_grad():out=joint.graph_module(*joint._graph_module_flat_inputs(target,{}))
        index=next(i for i,s in enumerate(joint.graph_signature.output_specs) if s.kind.name=='GRADIENT_TO_PARAMETER' and s.target=='ttl')
        return out[index].clone()
    original_joint=stage('original_joint_gradient',joint_grad)
    report['convolution_rewrites']=stage('portable_dx',lambda:rewrite_frozen_convolution_backward(joint))
    report['padding_rewrites']=stage('portable_padding',lambda:rewrite_negative_constant_padding(joint))
    adapted_joint=stage('portable_joint_gradient',joint_grad)
    report['rewrite_error']=error_metrics(adapted_joint.numpy(),original_joint.numpy());assert report['rewrite_error']['relative_l2']<=1e-5
    stage('save_joint',lambda:torch.export.save(joint,args.output/'joint.pt2'))
    program=stage('edge_and_memory_plan',lambda:to_edge(joint).to_executorch(config=ExecutorchBackendConfig()))
    path=args.output/'speaker-update.pte'
    with path.open('wb') as stream:program.write_to_file(stream)
    np.savez_compressed(args.output/'reference.npz',ttl=initial.numpy(),dp=dp.numpy(),gradient=gradient.numpy(),export_gradient=adapted_joint.numpy(),mean=target[0].numpy(),std=target[1].numpy())
    report.update(status='serialized',model_sha256=sha(path),model_bytes=path.stat().st_size)
    write_json(args.output/'cached-export.json',report);event('serialized',model_bytes=path.stat().st_size)
    runtime=_load_for_executorch_for_training(str(path))
    outputs=stage('cpp_forward_backward',lambda:runtime.forward_backward('forward',target))
    actual=runtime.named_gradients()['ttl'].numpy().copy();np.save(args.output/'cpp-gradient.npy',actual)
    errors=error_metrics(actual,gradient.numpy());report['cpp_error_vs_eager']=errors
    report.update(status='cached_training_graph_executed',cpp_loss=float(outputs[0]),
        strict_gradient_gate_passed=errors['relative_l2']<=1e-4 and errors['cosine']>=.999999,
        frozen_weights_unchanged=frozen=={'tts':state_hash(model),'wavlm':state_hash(wv)})
    assert report['frozen_weights_unchanged']
    write_json(args.output/'cached-export.json',report);event('complete',strict_gradient_gate=report['strict_gradient_gate_passed'])


if __name__=='__main__':main()
