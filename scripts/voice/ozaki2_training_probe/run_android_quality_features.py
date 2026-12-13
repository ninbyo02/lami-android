#!/usr/bin/env python3
"""Run actual quality backward, then cache train29 speaker/quality features.

Only usual-thanks will supply the matched text's quality target. All 29 speaker
features supply the original centroid. Nonselected quality mismatches remain
visible and do not become a claim of arbitrary-recording equivalence.
"""
import argparse
import json
from pathlib import Path
import subprocess
import sys
import time
import numpy as np
import torch
from profile_training import sha,write_json,event
from host_backend import error_metrics
from run_android_resume import PACKAGE
from portable_quality import PortableQuality,pack_quality


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial',required=True)
    parser.add_argument('--quality-export',type=Path,required=True)
    parser.add_argument('--speaker-export',type=Path,default=Path('artifacts/ondevice-tts-20261207-background/teacher-features-xnnpack-v2'))
    parser.add_argument('--clone-root',type=Path,default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    parser.add_argument('--apk',type=Path,default=Path('diagnostics/voice-learning-smoke/build/outputs/apk/debug/voice-learning-smoke-debug.apk'))
    parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    torch.set_num_threads(4);torch.set_num_interop_threads(2)
    sys.path[:0]=[str(args.clone_root/f) for f in ['training','reports/qwen-clear-high-20261124']]
    from train_usual_voice_expanded import read_teacher
    from wavlm_style_loss import WavlmStyleLoss
    from voice_target_loss import VoiceTargetLoss
    adb=['adb','-s',args.serial]
    def call(argv,**kw):return subprocess.run(adb+argv,capture_output=True,check=True,timeout=300,**kw).stdout
    def pull(name):return call(['exec-out','run-as',PACKAGE,'cat','files/'+name])
    def query(name):
        p=subprocess.run(adb+['shell','run-as',PACKAGE,'cat','files/'+name],capture_output=True,timeout=10)
        return json.loads(p.stdout) if p.returncode==0 else None
    def push(name,data):
        command=adb+['shell','-T',f"run-as {PACKAGE} sh -c 'cat > files/{name}'"]
        if isinstance(data,Path):
            with data.open('rb') as stream:subprocess.run(command,stdin=stream,check=True,capture_output=True,timeout=300)
        else:subprocess.run(command,input=data,check=True,capture_output=True,timeout=300)
    def wait(name,timeout):
        began=time.monotonic()
        while time.monotonic()-began<timeout:
            report=query(name)
            if report:return report
            time.sleep(1)
        raise TimeoutError(name)
    assert call(['shell','getprop','ro.kernel.qemu']).strip()==b'1'
    call(['install','-r','-t',str(args.apk)]);call(['shell','run-as',PACKAGE,'mkdir','-p','files'])
    for name in ['quality-probe.json','teacher-feature-result.json']:
        call(['shell','run-as',PACKAGE,'rm','-f','files/'+name])
    reference=np.load(args.quality_export/'quality-reference.npz')
    push('quality-wave-backward.pte',args.quality_export/'quality-wave-backward.pte')
    push('quality-target.f32',reference['target'].astype('<f4').tobytes())
    call(['shell','am','start','-W','-n',PACKAGE+'/.QualityProbeActivity'])
    probe=wait('quality-probe.json',300);write_json(args.output/'quality-probe.json',probe)
    assert probe['status']=='quality_gradient_saved',probe
    raw=pull('quality-gradient.f32');(args.output/'quality-gradient.f32').write_bytes(raw)
    gradient=np.frombuffer(raw,dtype='<f4').reshape(reference['original_gradient'].shape)
    probe['error_vs_original_float64_quality']=error_metrics(gradient,reference['original_gradient'])
    probe['error_vs_host_cpp']=error_metrics(gradient,reference['cpp_gradient'])
    probe['strict_gradient_passed']=probe['error_vs_original_float64_quality']['relative_l2']<=1e-4
    write_json(args.output/'quality-probe.json',probe);assert probe['strict_gradient_passed'],probe
    event('android_quality_backward_passed',relative_l2=probe['error_vs_original_float64_quality']['relative_l2'])
    rows=[json.loads(s) for s in (args.clone_root/'reports/qwen-expanded-20261110/train.jsonl').read_text().splitlines() if s]
    assert len(rows)==29 and all(row['split']=='train' for row in rows)
    maximum=168960;cases=[]
    push('teacher-features.pte',args.speaker_export/'teacher-features.pte')
    push('teacher-quality.pte',args.quality_export/'teacher-quality.pte')
    for row in rows:
        assert sha(row['audio'])==row['sha256']
        wave=read_teacher(row['audio'],'cpu');assert 6000<=wave.shape[-1]<=maximum
        padded=torch.nn.functional.pad(wave,(0,maximum-wave.shape[-1]))
        push('teacher-input-'+row['id']+'.f32',padded.numpy().astype('<f4').tobytes())
        cases.append(dict(id=row['id'],valid_samples=wave.shape[-1],teacher_sha256=row['sha256']))
    request=dict(quality=True,train_manifest_sha256=sha(args.clone_root/'reports/qwen-expanded-20261110/train.jsonl'),cases=cases)
    push('teacher-feature-requests.json',json.dumps(request).encode())
    event('train29_features_started',cases=29)
    began=time.monotonic();call(['shell','am','start','-W','-n',PACKAGE+'/.TeacherFeaturesActivity'])
    report=wait('teacher-feature-result.json',1800)
    write_json(args.output/'teacher-feature-result.json',report);assert report['status']=='teacher_features_saved',report
    assert report['model_sha256']==sha(args.speaker_export/'teacher-features.pte')
    assert report['quality_model_sha256']==sha(args.quality_export/'teacher-quality.pte')
    q=VoiceTargetLoss('cpu').double();wv=WavlmStyleLoss(device='cpu')
    port=PortableQuality(q,24000,maximum).eval();references={};checks=[]
    with torch.no_grad():
        for row,actual in zip(rows,report['rows']):
            assert actual['id']==row['id']
            wave=read_teacher(row['audio'],'cpu')
            ref=wv.stats(wave,24000);references[row['id']]=ref
            original=pack_quality(q.stats(wave.double(),24000)).float().numpy()
            padded=torch.nn.functional.pad(wave,(0,maximum-wave.shape[-1]))
            portable,count=port(padded,torch.tensor([wave.shape[-1]]))
            values=[]
            for spec in actual['features']:
                data=pull(spec['file']);(args.output/spec['file']).write_bytes(data)
                assert sha(args.output/spec['file'])==spec['sha256']
                values.append(np.frombuffer(data,dtype='<f4').reshape(spec['shape']))
            errors=dict(mean=error_metrics(values[0],ref[0].numpy()),std=error_metrics(values[1],ref[1].numpy()),
                        quality_vs_original_float64=error_metrics(values[2],original),quality_vs_portable_host=error_metrics(values[2],portable.numpy()))
            checks.append(dict(id=row['id'],elapsed_ms=actual['elapsed_ms'],quality_voiced_count=actual['quality_voiced_count'],errors=errors,
                speaker_passed=all(errors[key]['relative_l2']<=1e-4 for key in ['mean','std']),
                original_quality_passed=errors['quality_vs_original_float64']['relative_l2']<=1e-4,
                used_as_matched_quality_target=row['id']=='usual-thanks'))
        centroid=tuple(torch.stack([references[row['id']][i] for row in rows]).mean(0).numpy() for i in range(2))
        np.savez_compressed(args.output/'original-centroid.npz',mean=centroid[0],std=centroid[1])
    result=dict(schema=1,scope='Android audio quality gradient plus train29 frozen features; only usual-thanks quality target is used for the fixed-text update',
        apk_sha256=sha(args.apk),speaker_model_sha256=report['model_sha256'],quality_model_sha256=report['quality_model_sha256'],
        elapsed_seconds=time.monotonic()-began,quality_compute_precision='float64',quality_backward=probe,rows=checks,
        all_speaker_features_passed=all(r['speaker_passed'] for r in checks),all_original_quality_train29_passed=all(r['original_quality_passed'] for r in checks),
        selected_quality_target_passed=all(r['original_quality_passed'] for r in checks if r['used_as_matched_quality_target']),
        physical_phone_executed=False,quality_acceptance_established=False)
    write_json(args.output/'android-quality-features.json',result)
    assert result['all_speaker_features_passed'] and result['selected_quality_target_passed'],result
    event('complete',speaker29=result['all_speaker_features_passed'],selected_quality=result['selected_quality_target_passed'],all_quality29=result['all_original_quality_train29_passed'])


if __name__=='__main__':main()
