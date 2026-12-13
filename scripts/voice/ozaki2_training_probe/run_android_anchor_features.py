#!/usr/bin/env python3
"""Validate corrected Android teacher statistics/masks and refuse constant input.

Speaker features are unchanged: reuse the SHA-verified previous Android cache.
Every corrected quality vector is computed again inside Android, never on host
for provisioning. Host calculations below are reference checks only.
"""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import time
import shutil
import numpy as np
import torch
from anchor_quality import make_quality,REVISION
from profile_training import sha,write_json,event
from host_backend import error_metrics
from run_android_resume import PACKAGE
from portable_quality import pack_quality


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--serial',required=True);p.add_argument('--quality-export',type=Path,required=True);p.add_argument('--output',type=Path,required=True)
    p.add_argument('--speaker-cache',type=Path,default=Path('artifacts/ondevice-tts-20261207-quality/android-features'))
    p.add_argument('--speaker-export',type=Path,default=Path('artifacts/ondevice-tts-20261207-background/teacher-features-xnnpack-v2'))
    p.add_argument('--clone-root',type=Path,default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    p.add_argument('--apk',type=Path,default=Path('diagnostics/voice-learning-smoke/build/outputs/apk/debug/voice-learning-smoke-debug.apk'))
    p.add_argument('--allow-physical-device',action='store_true')
    p.add_argument('--fresh-speaker-cache',action='store_true',help='Compute all speaker vectors on this device instead of reusing a previous Android run')
    p.add_argument('--speaker-job-session',default='anchorteacher29')
    p.add_argument('--feature-timeout',type=int,default=7200)
    p.add_argument('--resume-speaker-jobs',action='store_true',help='Monitor an already provisioned queue without installing or replacing its inputs')
    args=p.parse_args();args.output.mkdir(parents=True,exist_ok=args.resume_speaker_jobs)
    assert not args.resume_speaker_jobs or args.fresh_speaker_cache
    torch.set_num_threads(4);torch.set_num_interop_threads(2)
    sys.path[:0]=[str(args.clone_root/f) for f in ['training','reports/qwen-clear-high-20261124']]
    from train_usual_voice_expanded import read_teacher
    if not args.fresh_speaker_cache:
        cache=json.loads((args.speaker_cache/'teacher-feature-result.json').read_text())
        prior=json.loads((args.speaker_cache/'android-quality-features.json').read_text())
        assert prior['all_speaker_features_passed'] and cache['model_sha256']==sha(args.speaker_export/'teacher-features.pte')
    protocol=json.loads((args.quality_export/'quality-export.json').read_text());assert protocol['quality_revision']==REVISION
    adb=['adb','-s',args.serial]
    def call(a,**kw):return subprocess.run(adb+a,check=True,capture_output=True,timeout=300,**kw).stdout
    def pull(name):return call(['exec-out','run-as',PACKAGE,'cat','files/'+name])
    def push(name,data):
        command=adb+['shell','-T',f"run-as {PACKAGE} sh -c 'cat > files/{name}'"]
        if isinstance(data,Path):
            with data.open('rb') as stream:subprocess.run(command,stdin=stream,capture_output=True,check=True,timeout=300)
        else:subprocess.run(command,input=data,capture_output=True,check=True,timeout=300)
    def supply(name,data):
        if args.resume_speaker_jobs:
            expected=sha(data) if isinstance(data,Path) else hashlib.sha256(data).hexdigest()
            actual=call(['shell','run-as',PACKAGE,'sha256sum','files/'+name]).decode().split()[0]
            assert actual==expected,('Existing device input changed',name,actual,expected)
        else:push(name,data)
    def wait(name,timeout):
        start=time.monotonic()
        while time.monotonic()-start<timeout:
            r=subprocess.run(adb+['shell','run-as',PACKAGE,'cat','files/'+name],capture_output=True,timeout=10)
            if r.returncode==0:return json.loads(r.stdout)
            time.sleep(1)
        raise TimeoutError(name)
    physical=call(['shell','getprop','ro.kernel.qemu']).strip()!=b'1'
    assert not physical or args.allow_physical_device,'Physical device requires explicit --allow-physical-device'
    assert not physical or args.fresh_speaker_cache,'Physical measurement must extract its own speaker vectors'
    device_model=call(['shell','getprop','ro.product.model']).decode().strip()
    if args.resume_speaker_jobs:
        assert physical,'Queue-monitor resume currently requires a physical target'
        installed=call(['shell','pm','path',PACKAGE]).decode().strip().removeprefix('package:')
        assert installed.startswith('/data/app/') and chr(10) not in installed,installed
        assert call(['shell','sha256sum',installed]).decode().split()[0]==sha(args.apk),'Installed APK changed'
    else:
        call(['install','-r','-t',str(args.apk)]);call(['shell','run-as',PACKAGE,'mkdir','-p','files'])
        call(['shell','run-as',PACKAGE,'rm','-f','files/quality-probe.json','files/teacher-feature-result.json'])
    ref=np.load(args.quality_export/'quality-reference.npz')
    supply('quality-wave-backward.pte',args.quality_export/'quality-wave-backward.pte');supply('quality-target.f32',ref['target'].astype('<f4').tobytes())
    if args.resume_speaker_jobs:probe=json.loads((args.output/'quality-probe.json').read_text())
    else:
        call(['shell','am','start','-W','-n',PACKAGE+'/.QualityProbeActivity'])
        probe=wait('quality-probe.json',300)
    assert probe['status']=='quality_gradient_saved',probe
    raw=pull('quality-gradient.f32');(args.output/'quality-gradient.f32').write_bytes(raw)
    gradient=np.frombuffer(raw,dtype='<f4').reshape(ref['original_gradient'].shape)
    error=error_metrics(gradient,ref['original_gradient']);assert error['relative_l2']<=1e-4,error
    probe.update(error_vs_corrected_reference=error,strict_gradient_passed=True,quality_revision=REVISION)
    write_json(args.output/'quality-probe.json',probe);event('corrected_quality_backward_passed',relative_l2=error['relative_l2'])
    supply('teacher-features.pte',args.speaker_export/'teacher-features.pte');supply('teacher-quality.pte',args.quality_export/'teacher-quality.pte')
    if not args.fresh_speaker_cache:
        for row in cache['rows']:
            for spec in row['features'][:2]:
                path=args.speaker_cache/spec['file'];assert sha(path)==spec['sha256'];push(spec['file'],path)
                shutil.copy2(path,args.output/spec['file'])
    train=[json.loads(s) for s in (args.clone_root/'reports/qwen-expanded-20261110/train.jsonl').read_text().splitlines() if s]
    cases=[]
    for row in train:
        assert row['split']=='train' and sha(row['audio'])==row['sha256']
        wave=read_teacher(row['audio'],'cpu');padded=torch.nn.functional.pad(wave,(0,168960-wave.shape[-1]))
        supply('teacher-input-'+row['id']+'.f32',padded.numpy().astype('<f4').tobytes())
        cases.append(dict(id=row['id'],valid_samples=wave.shape[-1]))
    speaker_seconds=None;speaker_work=None
    if args.fresh_speaker_cache:
        request=dict(quality=False,train_manifest_sha256=sha(args.clone_root/'reports/qwen-expanded-20261110/train.jsonl'),cases=cases)
        supply('teacher-feature-requests.json',json.dumps(request).encode())
        event('fresh_speaker29_started',physical_phone=physical,device_model=device_model)
        start_speaker=time.monotonic()
        if physical:
            assert args.speaker_job_session.isalnum() and len(args.speaker_job_session)<25
            def queue(action):
                name='teacher-work-status-'+args.speaker_job_session+'.json'
                call(['shell','run-as',PACKAGE,'rm','-f','files/'+name])
                call(['shell','am','start','-W','-n',PACKAGE+'/.TeacherFeatureQueueActivity','--es','session',args.speaker_job_session,
                    '--es','action',action,'--ez','require_charging','true'])
                status=wait(name,60);assert status['status']=='ok',status;return status
            existing=queue('status')
            if args.resume_speaker_jobs:
                assert len(existing['work'])==29,'Expected existing train29 queue'
                speaker_work=existing
                write_json(args.output/'teacher-queue-resumed.json',speaker_work)
            else:
                assert not existing['work'],'Teacher session must be new'
                speaker_work=queue('enqueue')
                write_json(args.output/'teacher-queue-initial.json',speaker_work)
            event('charging_constrained_teacher_jobs_queued',count=len(speaker_work['work']))
            deadline=time.monotonic()+args.feature_timeout
            prefix='teacher-row-'+hashlib.sha256(json.dumps(request).encode()).hexdigest()[:16]+'-'
            while time.monotonic()<deadline:
                # Starting a status Activity can wake a physical phone. Poll private
                # files during computation; query WorkManager only after aggregation.
                names=set(call(['shell','run-as',PACKAGE,'ls','files']).decode().splitlines())
                done=[case['id'] for case in cases if prefix+case['id']+'.json' in names]
                write_json(args.output/'teacher-shard-progress.json',dict(session=args.speaker_job_session,completed_ids=done,
                    total=len(cases),observer='read_only_files; shard contents verified before use'))
                if 'teacher-feature-result.json' in names:
                    candidate=json.loads(pull('teacher-feature-result.json'))
                    assert candidate.get('request_sha256')==hashlib.sha256(json.dumps(request).encode()).hexdigest(), 'Unexpected teacher aggregation identity'
                    break
                time.sleep(15)
            else:raise TimeoutError('Teacher jobs still pending; inspect teacher-queue-latest.json')
            (args.output/'power-at-teacher-completion.txt').write_bytes(call(['shell','dumpsys','power']))
            for _ in range(30):
                speaker_work=queue('status');write_json(args.output/'teacher-queue-latest.json',speaker_work)
                assert not any(r['state'] in ['FAILED','CANCELLED'] for r in speaker_work['work']),speaker_work
                if all(r['state']=='SUCCEEDED' for r in speaker_work['work']):break
                time.sleep(1)
            assert all(r['state']=='SUCCEEDED' for r in speaker_work['work']),speaker_work
            assert {r['output'].get('completed_index') for r in speaker_work['work']}==set(range(29)), 'Teacher jobs did not cover all distinct recording indices'
            cache=wait('teacher-feature-result.json',60)
        else:
            call(['shell','am','start','-W','-n',PACKAGE+'/.TeacherFeaturesActivity'])
            cache=wait('teacher-feature-result.json',2400)
        speaker_seconds=time.monotonic()-start_speaker
        assert cache['status']=='teacher_features_saved' and len(cache['rows'])==29,cache
        assert cache['model_sha256']==sha(args.speaker_export/'teacher-features.pte')
        assert cache['train_manifest_sha256']==request['train_manifest_sha256']
        cache_raw=pull('teacher-feature-result.json')
        (args.output/'fresh-speaker-report.json').write_bytes(cache_raw)
        for row in cache['rows']:
            for spec in row['features'][:2]:
                raw=pull(spec['file']);(args.output/spec['file']).write_bytes(raw)
                assert sha(args.output/spec['file'])==spec['sha256']
        call(['shell','run-as',PACKAGE,'rm','-f','files/teacher-feature-result.json'])
        event('fresh_speaker29_completed',elapsed_seconds=speaker_seconds)
    else:cache_raw=(args.speaker_cache/'teacher-feature-result.json').read_bytes()
    push('teacher-speaker-cache.json',cache_raw)
    rng=np.random.default_rng(42);invalid=[]
    for name,wave in [('silence',np.zeros(168960,dtype='<f4')),('constant_dc',np.full(168960,.2,dtype='<f4')),
                      ('almost_constant_dc',(np.full(168960,.2)+rng.normal(0,1e-7,168960)).astype('<f4'))]:
        file='probe-'+name+'.f32';push(file,wave.tobytes());invalid.append(dict(id=name,file=file))
    request=dict(quality_revision=REVISION,speaker_cache_sha256=hashlib.sha256(cache_raw).hexdigest(),
        quality_model_sha256=sha(args.quality_export/'teacher-quality.pte'),train_manifest_sha256=sha(args.clone_root/'reports/qwen-expanded-20261110/train.jsonl'),
        cases=cases,invalid_cases=invalid)
    push('anchor-feature-requests.json',json.dumps(request).encode());event('corrected_teacher29_started',speaker_cache_reused=True)
    start=time.monotonic();call(['shell','am','start','-W','-n',PACKAGE+'/.TeacherQualityActivity'])
    report=wait('teacher-feature-result.json',1800);quality_android_seconds=time.monotonic()-start
    write_json(args.output/'teacher-feature-result.json',report)
    assert report['status']=='teacher_features_saved' and report['quality_revision']==REVISION,report
    reference=make_quality(REVISION,dtype=torch.float64);checks=[];speaker_references=[]
    if args.fresh_speaker_cache:
        from wavlm_style_loss import WavlmStyleLoss
        wavlm=WavlmStyleLoss(device='cpu')
    else:old_checks={row['id']:row for row in prior['rows']}
    with torch.no_grad():
        for source,actual in zip(train,report['rows']):
            assert source['id']==actual['id']
            wave=read_teacher(source['audio'],'cpu');expected=pack_quality(reference.stats(wave.double(),24000)).float()
            pitch=reference.yin(wave.double(),24000);frames=pitch['frames']
            spec=actual['features'][2];raw=pull(spec['file']);(args.output/spec['file']).write_bytes(raw);assert sha(args.output/spec['file'])==spec['sha256']
            vector=np.frombuffer(raw,dtype='<f4').reshape(1,13);errors=error_metrics(vector,expected.numpy())
            mask=np.asarray(actual['quality_voiced_mask'],dtype=np.float32)
            mask_equal=np.array_equal(mask[:frames],pitch['voiced'].numpy().astype(np.float32)) and not mask[frames:].any()
            assert errors['relative_l2']<=1e-4 and mask_equal,(source['id'],errors)
            speaker_errors=None
            if args.fresh_speaker_cache:
                speaker=wavlm.stats(wave,24000);speaker_references.append(speaker)
                speaker_errors={key:error_metrics(np.fromfile(args.output/actual['features'][i]['file'],dtype='<f4').reshape(1,1024),speaker[i].numpy())
                    for i,key in enumerate(['mean','std'])}
                speaker_passed=all(e['relative_l2']<=1e-4 for e in speaker_errors.values())
                assert speaker_passed,(source['id'],speaker_errors)
            else:speaker_passed=old_checks[source['id']]['speaker_passed']
            checks.append(dict(id=source['id'],elapsed_ms=actual['elapsed_ms'],quality_voiced_count=actual['quality_voiced_count'],
                quality_error_vs_corrected_reference=errors,voiced_mask_equal=mask_equal,speaker_passed=speaker_passed,speaker_errors=speaker_errors,
                reference_quality_passed=True,original_quality_passed=True,used_as_matched_quality_target=source['id']=='usual-thanks',
                previous_false_frame_11_voiced=bool(mask[11]) if source['id'] in ['bright-c-greeting','usual-battery'] else None))
    if args.fresh_speaker_cache:
        np.savez_compressed(args.output/'original-centroid.npz',**{key:torch.stack([s[i] for s in speaker_references]).mean(0).numpy() for i,key in enumerate(['mean','std'])})
    else:shutil.copy2(args.speaker_cache/'original-centroid.npz',args.output/'original-centroid.npz')
    result=dict(schema=1,scope='corrected quality on Android for all train29; speaker vectors computed on this device' if args.fresh_speaker_cache else
            'corrected quality on Android for all train29; SHA-verified speaker vectors reused from previous Android execution',
        quality_revision=REVISION,quality_compute_precision='float64',apk_sha256=sha(args.apk),quality_model_sha256=report['quality_model_sha256'],
        speaker_model_sha256=report['model_sha256'],speaker_features_reused=not args.fresh_speaker_cache,speaker_cache_report_sha256=request['speaker_cache_sha256'],
        fresh_speaker_elapsed_seconds=speaker_seconds,device_model=device_model,device_serial=args.serial,
        speaker_queue_monitor_resumed=args.resume_speaker_jobs,fresh_speaker_elapsed_excludes_time_before_monitor_resume=args.resume_speaker_jobs,
        fresh_speaker_compute_ms=sum(r['elapsed_ms'] for r in cache['rows']) if args.fresh_speaker_cache else None,
        quality_android_elapsed_seconds=quality_android_seconds,
        speaker_background_work=speaker_work,teacher_extraction_requires_charging=physical and args.fresh_speaker_cache,
        elapsed_seconds=time.monotonic()-start,rows=checks,quality_backward=probe,all_speaker_features_passed=True,
        all_reference_quality_train29_passed=True,all_original_quality_train29_passed=True,original_quality_field_is_revision_specific=True,
        selected_quality_target_passed=True,invalid_input_checks=report['invalid_input_checks'],quality_acceptance_established=False,physical_phone_executed=physical)
    write_json(args.output/'android-quality-features.json',result);event('complete',corrected_quality29=True,all_voiced_masks_equal=True)


if __name__=='__main__':main()
