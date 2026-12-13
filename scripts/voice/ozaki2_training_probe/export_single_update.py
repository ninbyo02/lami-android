#!/usr/bin/env python3
"""Export a real single-utterance speaker-style update to ExecuTorch training.

Functional port stage: original float synthesis + original frozen WavLM paired
speaker loss and style anchor. Pitch/spectral/TE retention are NOT silently
included; they require a separate portable implementation. Only TTL is mutable.
"""
import argparse
import hashlib
import json
from pathlib import Path
import resource
import sys
import time
import traceback

import numpy as np
import torch

from profile_training import sha,write_json,event
from host_backend import error_metrics


class SpeakerUpdate(torch.nn.Module):
    def __init__(self,model,wv,initial,prompt):
        super().__init__();self.model=model;self.wv=wv
        self.ttl=torch.nn.Parameter(initial.detach().clone())
        self.register_buffer('initial_ttl',initial.detach().clone())
        for name,value in [('ids',prompt.ids),('mask',prompt.mask),('latent',prompt.latent),('latent_mask',prompt.latent_mask)]:
            self.register_buffer(name,value.detach())
        self.audio_samples=int(prompt.predicted_seconds*model.sample_rate)

    def forward(self,teacher_audio):
        audio=self.model.waveform_forward(self.ids,self.mask,self.ttl,self.latent,self.latent_mask,steps=5).reshape(1,-1)
        audio=audio[...,:self.audio_samples]
        generated=self.wv.stats(audio,44100)
        with torch.no_grad():target=self.wv.stats(teacher_audio,24000)
        speaker=self.wv.distance(generated,target)
        anchor=.02*torch.nn.functional.mse_loss(self.ttl,self.initial_ttl)/(.001**2)
        return speaker+anchor,speaker.detach()


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--clone-root',type=Path,default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    parser.add_argument('--executorch-python',type=Path,default=Path('artifacts/ondevice-tts-20261207/executorch-python'))
    parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    started=time.perf_counter();torch.set_num_threads(4);torch.set_num_interop_threads(2);torch.manual_seed(42)
    sys.path.insert(0,str(args.executorch_python.resolve()))
    sys.path[:0]=[str(args.clone_root/'model-port'),str(args.clone_root/'training')]
    from frozen_supertonic3 import FrozenSupertonic3,load_style_json,project_style_rows_
    from wavlm_style_loss import WavlmStyleLoss
    from train_usual_voice_expanded import read_teacher,state_hash
    from executorch.exir import to_edge,ExecutorchBackendConfig
    from torch.export.experimental import _export_forward_backward
    from executorch.extension.training.pybindings._training_module import _load_for_executorch_for_training
    from static_export_adapters import freeze_converter_metadata
    from portable_frozen_backward import rewrite_frozen_convolution_backward
    from portable_padding import rewrite_negative_constant_padding
    rows=[json.loads(s) for s in (args.clone_root/'reports/qwen-expanded-20261110/train.jsonl').read_text().splitlines() if s]
    sample=min(rows,key=lambda r:r['duration_sec'])
    assert sample['split']=='train' and sha(sample['audio'])==sample['sha256']
    teacher=read_teacher(sample['audio'],'cpu')
    model=FrozenSupertonic3(device='cpu',conversion='community');wv=WavlmStyleLoss(device='cpu')
    initial,dp=load_style_json(args.clone_root/'runs/usual-qwen-expanded-001/step-0100.json','cpu')
    prompt=model.prepare_prompt(sample['text'],dp,lang='ja',seed=42,speed=1.)
    module=SpeakerUpdate(model,wv,initial,prompt).eval()
    assert [name for name,p in module.named_parameters() if p.requires_grad]==['ttl']
    protocol={'scope':'real single-utterance speaker-loss functional export, not the full quality objective',
        'sample_id':sample['id'],'teacher_sha256':sample['sha256'],'teacher_shape':list(teacher.shape),
        'mutable_parameters':12800,'frozen_models':['Supertonic duration/text/vector/vocoder','WavLM'],
        'loss':'paired frozen WavLM mean/std + .02*MSE(TTL, initial)/.001^2',
        'excluded_loss_terms':['pitch','spectral','text-encoder retention','train29 speaker centroid'],
        'phone_executed':False,'deployed_voice_changed':False,
        'static_adapter_gradient_relative_l2_max':1e-5,'cpp_vs_joint_gradient_relative_l2_max':1e-4,
        'strict_cpp_vs_original_eager_gradient_relative_l2_max':1e-4,
        'export_drift_policy':'record original eager parity separately; functional runtime test does not establish full-quality equivalence'}
    write_json(args.output/'protocol.json',protocol)
    result={'schema':1,'protocol':protocol,'torch':torch.__version__,'stages':[]}
    def stage(name,function):
        event('stage_started',stage=name);begin=time.perf_counter()
        try:
            value=function();result['stages'].append({'stage':name,'status':'passed','seconds':time.perf_counter()-begin})
            write_json(args.output/'export-result.json',result);event('stage_complete',stage=name)
            return value
        except Exception as error:
            result['stages'].append({'stage':name,'status':'failed','seconds':time.perf_counter()-begin,
                'exception_type':type(error).__name__,'detail':str(error)[:12000]})
            result.update(status='incomplete',elapsed_sec=time.perf_counter()-started,
                process_peak_rss_mib=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss/1024)
            write_json(args.output/'export-result.json',result)
            (args.output/'failure-traceback.txt').write_text(traceback.format_exc())
            raise
    frozen_before={'tts':state_hash(model),'wavlm':state_hash(wv)}
    def eager():
        module.zero_grad(set_to_none=True);loss,speaker=module(teacher);loss.backward()
        return loss.detach(),module.ttl.grad.detach().clone()
    reference_loss,reference_gradient=stage('eager_real_audio_gradient',eager)
    result['reference']={'loss':float(reference_loss),'gradient_norm':float(reference_gradient.norm())}
    np.savez_compressed(args.output/'reference.npz',teacher_audio=teacher.numpy(),ttl=initial.numpy(),
                        gradient=reference_gradient.numpy(),dp=dp.numpy())
    result['static_metadata']=stage('freeze_single_shape_converter_metadata',lambda:freeze_converter_metadata(module,(teacher,)))
    adapted_loss,adapted_gradient=stage('check_static_metadata_equivalence',eager)
    result['adapter_gradient_error']=error_metrics(adapted_gradient.numpy(),reference_gradient.numpy())
    assert torch.equal(reference_loss,adapted_loss) and result['adapter_gradient_error']['relative_l2']<=protocol['static_adapter_gradient_relative_l2_max']
    frozen_before={'tts':state_hash(model),'wavlm':state_hash(wv)}
    exported=stage('torch_export_forward',lambda:torch.export.export(module,(teacher,),strict=False))
    joint=stage('capture_joint_forward_backward',lambda:_export_forward_backward(exported))
    def joint_gradient():
        # The experimental training export retains the forward-only output
        # pytree. Execute its flat graph so the added gradient outputs remain
        # available rather than unflattening against that original pytree.
        with torch.no_grad():values=joint.graph_module(*joint._graph_module_flat_inputs((teacher,),{}))
        specs=joint.graph_signature.output_specs
        index=next(i for i,s in enumerate(specs) if s.kind.name=='GRADIENT_TO_PARAMETER' and s.target=='ttl')
        return values[index].detach().clone()
    original_joint_gradient=stage('check_original_joint_gradient',joint_gradient)
    result['original_joint_gradient_error']=error_metrics(original_joint_gradient.numpy(),reference_gradient.numpy())
    result['convolution_input_backward_rewrites']=stage('rewrite_frozen_input_backward',lambda:rewrite_frozen_convolution_backward(joint))
    result['negative_padding_rewrites']=stage('rewrite_negative_constant_padding',lambda:rewrite_negative_constant_padding(joint))
    rewritten_gradient=stage('evaluate_rewritten_joint_gradient',joint_gradient)
    result['rewritten_joint_gradient_error']=error_metrics(rewritten_gradient.numpy(),reference_gradient.numpy())
    result['rewrite_only_gradient_error']=error_metrics(rewritten_gradient.numpy(),original_joint_gradient.numpy())
    write_json(args.output/'export-result.json',result)
    def check_rewrite():
        assert result['rewrite_only_gradient_error']['relative_l2']<=1e-5,result['rewrite_only_gradient_error']
    stage('check_rewrite_against_original_joint',check_rewrite)
    np.savez_compressed(args.output/'reference.npz',teacher_audio=teacher.numpy(),ttl=initial.numpy(),
                        gradient=reference_gradient.numpy(),export_gradient=rewritten_gradient.numpy(),dp=dp.numpy())
    result['joint_ops']=dict(__import__('collections').Counter(str(n.target) for n in joint.graph.nodes if n.op=='call_function'))
    write_json(args.output/'export-result.json',result)
    stage('save_joint_debug_artifact',lambda:torch.export.save(joint,args.output/'joint.pt2'))
    edge=stage('lower_to_edge',lambda:to_edge(joint))
    program=stage('memory_plan_and_lower',lambda:edge.to_executorch(config=ExecutorchBackendConfig()))
    path=args.output/'speaker-update.pte'
    def save():
        with path.open('wb') as f:program.write_to_file(f)
    stage('serialize_pte',save)
    runtime=stage('load_cpp_training_runtime',lambda:_load_for_executorch_for_training(str(path)))
    outputs=stage('execute_cpp_forward_backward',lambda:runtime.forward_backward('forward',(teacher,)))
    named=runtime.named_parameters();gradients=runtime.named_gradients()
    assert list(named)==['ttl'] and list(gradients)==['ttl'],(list(named),list(gradients))
    error=error_metrics(gradients['ttl'].numpy(),reference_gradient.numpy())
    cpp_vs_joint=error_metrics(gradients['ttl'].numpy(),rewritten_gradient.numpy())
    result['cpp_vs_joint_gradient_error']=cpp_vs_joint
    result['strict_eager_gradient_parity_passed']=error['relative_l2']<=1e-4 and error['cosine']>=.999999
    def check_runtime():
        assert cpp_vs_joint['relative_l2']<=1e-4 and cpp_vs_joint['cosine']>=.999999,cpp_vs_joint
    stage('check_cpp_against_exported_joint',check_runtime)
    optimizer=torch.optim.Adam(list(named.values()),lr=5e-5)
    for name,p in named.items():p.grad=gradients[name].detach().clone()
    torch.nn.utils.clip_grad_norm_(list(named.values()),5.);optimizer.step();project_style_rows_(named['ttl'])
    assert not torch.equal(named['ttl'],initial) and torch.isfinite(named['ttl']).all()
    np.save(args.output/'updated-ttl.npy',named['ttl'].detach().numpy())
    eager_parameter=initial.detach().clone().requires_grad_();eager_parameter.grad=reference_gradient.clone()
    eager_optimizer=torch.optim.Adam([eager_parameter],lr=5e-5)
    torch.nn.utils.clip_grad_norm_([eager_parameter],5.);eager_optimizer.step();project_style_rows_(eager_parameter)
    result['one_update_error_vs_original_eager']=error_metrics(named['ttl'].detach().numpy(),eager_parameter.detach().numpy())
    result.update(status='host_cpp_one_update_passed',cpp_loss=float(outputs[0]),gradient_error=error,
        pte_sha256=sha(path),pte_bytes=path.stat().st_size,elapsed_sec=time.perf_counter()-started,
        process_peak_rss_mib=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss/1024,
        frozen_weights_unchanged=frozen_before=={'tts':state_hash(model),'wavlm':state_hash(wv)})
    write_json(args.output/'export-result.json',result);event('complete',status=result['status'])


if __name__=='__main__':main()
