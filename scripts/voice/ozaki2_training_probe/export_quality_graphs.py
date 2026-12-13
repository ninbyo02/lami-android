#!/usr/bin/env python3
"""Export and execute isolated quality backward and padded teacher inference."""
import argparse
import json
from pathlib import Path
import sys
import time
import traceback
import numpy as np
import torch
from portable_quality import PortableQuality, QualityWaveGradient, TeacherQualityDiagnostics
from anchor_quality import make_quality
from profile_training import sha, write_json, event
from host_backend import error_metrics


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--clone-root',type=Path,default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    parser.add_argument('--executorch-python',type=Path,default=Path('artifacts/ondevice-tts-20261207/executorch-python'))
    parser.add_argument('--assessment',type=Path,required=True)
    parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    torch.set_num_threads(4);torch.set_num_interop_threads(2)
    sys.path[:0]=[str(args.executorch_python.resolve()),str(args.clone_root/'reports/qwen-clear-high-20261124')]
    from voice_target_loss import VoiceTargetLoss
    from torch.export.experimental import _export_forward_backward
    from executorch.exir import to_edge,ExecutorchBackendConfig
    from executorch.extension.training.pybindings._training_module import _load_for_executorch_for_training
    from executorch.extension.pybindings.portable_lib import _load_for_executorch
    from portable_frozen_backward import rewrite_frozen_convolution_backward
    from portable_padding import rewrite_negative_constant_padding
    fixture=np.load(args.assessment/'generated-fixture.npz')
    wave=torch.tensor(fixture['waveform']).float();target=torch.tensor(fixture['target']).float()
    precision=str(fixture['compute_precision']) if 'compute_precision' in fixture else 'float32'
    revision=str(fixture['quality_revision']) if 'quality_revision' in fixture else 'legacy'
    original=make_quality(revision,dtype=getattr(torch,precision))
    calibration=json.loads((args.clone_root/'runs/qwen-clear-high-20261124/clear-high/calibration.json').read_text())
    module=QualityWaveGradient(PortableQuality(original,44100,wave.shape[-1]),wave,(calibration['pitch_weight'],calibration['spectral_weight'])).eval()
    result=dict(schema=1,scope='quality-only native backward and padded teacher inference; no TTS update',quality_compute_precision=precision,quality_revision=revision,stages=[])
    def stage(name,fn):
        event('stage_started',stage=name);began=time.monotonic()
        try:value=fn()
        except Exception as error:
            result['stages'].append(dict(stage=name,status='failed',error=str(error)))
            write_json(args.output/'quality-export.json',result);(args.output/'failure.txt').write_text(traceback.format_exc());raise
        result['stages'].append(dict(stage=name,status='passed',seconds=time.monotonic()-began));write_json(args.output/'quality-export.json',result)
        return value
    module.zero_grad(set_to_none=True);loss,_=module(target);loss.backward();eager=module.waveform.grad.detach().numpy().copy()
    result['eager_vs_original']=error_metrics(eager,fixture['gradient'])
    forward=stage('export_quality_forward',lambda:torch.export.export(module,(target,),strict=False))
    joint=stage('export_quality_joint',lambda:_export_forward_backward(forward))
    result['convolution_rewrites']=rewrite_frozen_convolution_backward(joint)
    result['padding_rewrites']=rewrite_negative_constant_padding(joint)
    stage('save_quality_joint',lambda:torch.export.save(joint,args.output/'quality-joint.pt2'))
    program=stage('lower_quality_backward',lambda:to_edge(joint).to_executorch(config=ExecutorchBackendConfig()))
    path=args.output/'quality-wave-backward.pte'
    with path.open('wb') as stream:program.write_to_file(stream)
    runtime=stage('load_quality_backward',lambda:_load_for_executorch_for_training(str(path)))
    actual=stage('cpp_quality_backward',lambda:runtime.forward_backward('forward',(target,)))
    gradient=runtime.named_gradients()['waveform'].numpy().copy()
    np.savez_compressed(args.output/'quality-reference.npz',waveform=fixture['waveform'],target=fixture['target'],
                        original_gradient=fixture['gradient'],portable_gradient=eager,cpp_gradient=gradient)
    result.update(cpp_loss=float(actual[0]),cpp_metrics=actual[1].tolist(),cpp_vs_original=error_metrics(gradient,fixture['gradient']),
                  cpp_vs_portable=error_metrics(gradient,eager),backward_model_sha256=sha(path),backward_model_bytes=path.stat().st_size)
    quality=PortableQuality(original,24000,168960).eval()
    if revision!='legacy':quality=TeacherQualityDiagnostics(quality).eval()
    example=(torch.zeros(1,168960),torch.tensor([34560],dtype=torch.int64))
    teacher=stage('export_padded_quality',lambda:torch.export.export(quality,example,strict=False))
    program=stage('lower_padded_quality',lambda:to_edge(teacher).to_executorch(config=ExecutorchBackendConfig()))
    path=args.output/'teacher-quality.pte'
    with path.open('wb') as stream:program.write_to_file(stream)
    native=stage('load_padded_quality',lambda:_load_for_executorch(str(path)))
    silent=stage('cpp_silence_detection',lambda:native.forward(example))
    result.update(status='quality_graphs_executed',quality_model_sha256=sha(path),quality_model_bytes=path.stat().st_size,
                  silence_voiced_count=float(silent[1]),silence_must_be_rejected=bool(float(silent[1])<3),
                  strict_quality_gradient_passed=result['cpp_vs_original']['relative_l2']<=1e-4)
    if revision!='legacy':
        invalid=[]
        generator=torch.Generator().manual_seed(42)
        for name,wave in [('silence',torch.zeros(1,168960)),('constant_dc',torch.full((1,168960),.2)),
                          ('almost_constant_dc',torch.full((1,168960),.2)+torch.randn(1,168960,generator=generator)*1e-7)]:
            value=native.forward((wave,torch.tensor([168960],dtype=torch.int64)))
            row=dict(id=name,voiced_count=float(value[1]),frame_11_voiced=bool(value[2][11]),soft_voiced_fraction=float(value[0][0,2]))
            assert row['voiced_count']<3 and not row['frame_11_voiced']
            invalid.append(row)
        result['invalid_input_checks']=invalid
        result['teacher_output_fields']=['quality13','voiced_count','voiced_mask','anchor_usable_mask']
    write_json(args.output/'quality-export.json',result);event('complete',gradient_pass=result['strict_quality_gradient_passed'])


if __name__=='__main__':main()
