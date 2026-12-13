#!/usr/bin/env python3
"""Export the fixed train text with speaker/centroid, pitch, spectrum, TE and anchor.

Quality arithmetic is float64; TTS/WavLM/TTL stay float32. Original float32
and mixed-precision controls are both retained. No accuracy gate is waived.
"""
import argparse
import json
from pathlib import Path
import sys
import time
import traceback
import numpy as np
import torch
from full_quality_update import FullQualityUpdate
from portable_quality import pack_quality, unpack_quality
from profile_training import sha, write_json, event
from host_backend import error_metrics
from anchor_quality import make_quality


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--clone-root',type=Path,default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    parser.add_argument('--executorch-python',type=Path,default=Path('artifacts/ondevice-tts-20261207/executorch-python'))
    parser.add_argument('--output',type=Path,required=True)
    parser.add_argument('--quality-revision',choices=['legacy','anchor_ac_v1'],default='legacy')
    parser.add_argument('--calibration',type=Path)
    args=parser.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    torch.set_num_threads(4);torch.set_num_interop_threads(2);torch.manual_seed(42)
    sys.path[:0]=[str(args.executorch_python.resolve())]+[str(args.clone_root/f) for f in ['model-port','training','reports/qwen-clear-high-20261124']]
    from frozen_supertonic3 import FrozenSupertonic3,load_style_json
    from wavlm_style_loss import WavlmStyleLoss
    from voice_target_loss import VoiceTargetLoss
    from train_usual_voice_expanded import state_hash,read_teacher,normalized_te_drift
    from static_export_adapters import freeze_converter_metadata
    from portable_frozen_backward import rewrite_frozen_convolution_backward
    from portable_padding import rewrite_negative_constant_padding
    from torch.export.experimental import _export_forward_backward
    from executorch.exir import to_edge,ExecutorchBackendConfig
    from executorch.extension.training.pybindings._training_module import _load_for_executorch_for_training
    model=FrozenSupertonic3(device='cpu',conversion='community');wv=WavlmStyleLoss(device='cpu')
    q32=make_quality(args.quality_revision,dtype=torch.float32);q64=make_quality(args.quality_revision,dtype=torch.float64)
    initial,dp=load_style_json(args.clone_root/'runs/usual-qwen-expanded-001/step-0100.json','cpu')
    rows=[json.loads(s) for s in (args.clone_root/'reports/qwen-expanded-20261110/train.jsonl').read_text().splitlines() if s]
    assert len(rows)==29 and all(r['split']=='train' for r in rows)
    calibration_path=args.calibration or args.clone_root/'runs/qwen-clear-high-20261124/clear-high/calibration.json'
    calibration=json.loads(calibration_path.read_text())
    if args.quality_revision!='legacy':assert calibration.get('quality_revision')==args.quality_revision
    reference={}
    with torch.no_grad():
        for row in rows:
            assert sha(row['audio'])==row['sha256']
            reference[row['id']]=wv.stats(read_teacher(row['audio'],'cpu'),24000)
        centroid=tuple(torch.stack([reference[r['id']][i] for r in rows]).mean(0) for i in range(2))
        row=next(r for r in rows if r['id']=='usual-thanks');teacher=read_teacher(row['audio'],'cpu')
        target32=q32.stats(teacher,24000);target64=q64.stats(teacher.double(),24000)
    prompt=model.prepare_prompt(row['text'],dp,lang='ja',seed=42,speed=1.)
    module=FullQualityUpdate(model,wv,initial,prompt,q64,calibration).eval()
    target=(*reference[row['id']],pack_quality(target64).float(),*centroid)
    result=dict(schema=1,scope='one matched train text; all quality terms; train29 speaker centroid; mixed precision prototype',
        generated_text=row['text'],sample_id=row['id'],quality_compute_precision='float64',tts_wavlm_ttl_precision='float32',
        calibration=calibration,train_manifest_sha256=sha(args.clone_root/'reports/qwen-expanded-20261110/train.jsonl'),
        quality_revision=args.quality_revision,calibration_sha256=sha(calibration_path),
        input_shapes=[list(v.shape) for v in target],strict_gradient_relative_l2_limit=1e-4,
        quality_metric_fields=['speaker','pitch','spectral','te_retention','anchor','voiced_fraction','voiced_count','voiced_retention','waveform_peak'],
        stages=[],controls=[])
    def stage(name,fn):
        event('stage_started',stage=name);begin=time.monotonic()
        try:value=fn()
        except Exception as error:
            result['stages'].append(dict(stage=name,status='failed',error=str(error)));write_json(args.output/'full-quality-export.json',result)
            (args.output/'failure.txt').write_text(traceback.format_exc());raise
        result['stages'].append(dict(stage=name,status='passed',seconds=time.monotonic()-begin));write_json(args.output/'full-quality-export.json',result);return value
    def reference_loss(ttl,quality,expected):
        audio=model.waveform_forward(prompt.ids,prompt.mask,ttl,prompt.latent,prompt.latent_mask,steps=5).reshape(1,-1)[...,:module.audio_samples]
        stats=wv.stats(audio,44100)
        speaker=.5*wv.distance(stats,reference[row['id']])+.5*wv.distance(stats,centroid)
        qs=quality.stats(audio.to(quality.window.dtype),44100)
        pitch=quality.pitch_distance(qs,expected);spectral=quality.spectral_distance(qs,expected)
        te=normalized_te_drift(model.text_encoder(prompt.ids,ttl,prompt.mask),module.te_baseline,prompt.mask)
        anchor=.02*torch.nn.functional.mse_loss(ttl,initial)/(.001**2)
        loss=speaker+calibration['pitch_weight']*pitch+calibration['spectral_weight']*spectral+calibration['TE_weight']*te+anchor
        metrics=torch.stack([speaker,pitch,spectral,te,anchor,qs['voiced_fraction']]).detach().double().numpy()
        return loss,metrics
    for name,value in [('initial',initial),('perturbed',initial+torch.randn_like(initial)*2e-5)]:
        gradients={};losses={};metrics={}
        label32='original_float32' if args.quality_revision=='legacy' else 'corrected_float32'
        for label,q,expected in [(label32,q32,target32),('original_float64_quality',q64,unpack_quality(target[2]))]:
            ttl=value.clone().requires_grad_();loss,m=reference_loss(ttl,q,expected);loss.backward()
            gradients[label]=ttl.grad.detach().numpy().copy();losses[label]=float(loss.detach());metrics[label]=m.tolist()
        with torch.no_grad():module.ttl.copy_(value)
        module.zero_grad(set_to_none=True);loss,m=module(*target);loss.backward();gradient=module.ttl.grad.detach().numpy().copy()
        error=error_metrics(gradient,gradients['original_float64_quality'])
        assert error['relative_l2']<=1e-4,error
        result['controls'].append(dict(state=name,portable_loss=float(loss.detach()),reference_losses=losses,reference_metrics=metrics,
            portable_vs_float64_gradient=error,portable_vs_reference_float32_gradient=error_metrics(gradient,gradients[label32]),
            portable_metrics=m.tolist()))
        if args.quality_revision=='legacy':result['controls'][-1]['portable_vs_original_float32_gradient']=result['controls'][-1]['portable_vs_reference_float32_gradient']
    with torch.no_grad():module.ttl.copy_(initial)
    module.zero_grad(set_to_none=True);loss,metrics=module(*target);loss.backward();gradient=module.ttl.grad.detach().clone()
    stage('fixed_shape_adapters',lambda:freeze_converter_metadata(module,target))
    module.zero_grad(set_to_none=True);adapted_loss,_=module(*target);adapted_loss.backward()
    result['adapter_error']=error_metrics(module.ttl.grad.detach().numpy(),gradient.numpy());assert result['adapter_error']['relative_l2']<=1e-5
    frozen=dict(tts=state_hash(model),wavlm=state_hash(wv),quality=state_hash(module.quality))
    forward=stage('torch_export',lambda:torch.export.export(module,target,strict=False))
    joint=stage('joint_graph',lambda:_export_forward_backward(forward))
    result['convolution_rewrites']=stage('portable_dx',lambda:rewrite_frozen_convolution_backward(joint))
    result['padding_rewrites']=stage('portable_padding',lambda:rewrite_negative_constant_padding(joint))
    stage('save_joint',lambda:torch.export.save(joint,args.output/'joint.pt2'))
    program=stage('edge_memory_plan',lambda:to_edge(joint).to_executorch(config=ExecutorchBackendConfig()))
    path=args.output/'speaker-update.pte'
    with path.open('wb') as stream:program.write_to_file(stream)
    np.savez_compressed(args.output/'reference.npz',ttl=initial.numpy(),dp=dp.numpy(),gradient=gradient.numpy(),
        mean=target[0].numpy(),std=target[1].numpy(),quality=target[2].numpy(),centroid_mean=target[3].numpy(),centroid_std=target[4].numpy())
    result.update(status='serialized',model_sha256=sha(path),model_bytes=path.stat().st_size,initial_metrics=metrics.tolist())
    write_json(args.output/'full-quality-export.json',result);event('serialized',model_bytes=path.stat().st_size)
    runtime=_load_for_executorch_for_training(str(path))
    outputs=stage('cpp_full_forward_backward',lambda:runtime.forward_backward('forward',target))
    actual=runtime.named_gradients()['ttl'].numpy().copy();np.save(args.output/'cpp-gradient.npy',actual)
    errors=error_metrics(actual,gradient.numpy())
    result.update(status='full_quality_graph_executed',cpp_gradient_error=errors,cpp_loss=float(outputs[0]),cpp_metrics=outputs[1].tolist(),
        strict_gradient_gate_passed=errors['relative_l2']<=1e-4 and errors['cosine']>=.999999,
        frozen_weights_unchanged=frozen==dict(tts=state_hash(model),wavlm=state_hash(wv),quality=state_hash(module.quality)))
    assert result['frozen_weights_unchanged']
    write_json(args.output/'full-quality-export.json',result);event('complete',strict_gradient_pass=result['strict_gradient_gate_passed'])


if __name__=='__main__':main()
