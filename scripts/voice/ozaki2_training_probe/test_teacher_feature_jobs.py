#!/usr/bin/env python3
"""Emulator integration checks for charging, saved teacher shards and recovery.

Never changes physical battery state. Reuses the frozen export's independent
reference vectors, and checks a corrupt cache is recomputed rather than trusted.
"""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import time
import numpy as np
from profile_training import sha, write_json, event
from host_backend import error_metrics
from run_android_resume import PACKAGE


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--serial',required=True)
    p.add_argument('--export-dir',type=Path,default=Path('artifacts/ondevice-tts-20261207-background/teacher-features-xnnpack-v2'))
    p.add_argument('--apk',type=Path,default=Path('diagnostics/voice-learning-smoke/build/outputs/apk/debug/voice-learning-smoke-debug.apk'))
    p.add_argument('--output',type=Path,required=True)
    args=p.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    adb=['adb','-s',args.serial]
    def call(a):return subprocess.run(adb+a,check=True,capture_output=True,timeout=300).stdout
    assert call(['shell','getprop','ro.kernel.qemu']).strip()==b'1','Battery overrides are emulator-only'
    def push(name,data):
        command=adb+['shell','-T',f"run-as {PACKAGE} sh -c 'cat > files/{name}'"]
        if isinstance(data,Path):
            with data.open('rb') as f:subprocess.run(command,stdin=f,check=True,capture_output=True,timeout=300)
        else:subprocess.run(command,input=data,check=True,capture_output=True,timeout=300)
    def pull(name):return call(['exec-out','run-as',PACKAGE,'cat','files/'+name])
    def query(name):
        r=subprocess.run(adb+['shell','run-as',PACKAGE,'cat','files/'+name],capture_output=True,timeout=15)
        return json.loads(r.stdout) if r.returncode==0 and r.stdout.strip() else None
    def queue(session,action):
        name='teacher-work-status-'+session+'.json'
        call(['shell','run-as',PACKAGE,'rm','-f','files/'+name])
        call(['shell','am','start','-W','-n',PACKAGE+'/.TeacherFeatureQueueActivity','--es','session',session,'--es','action',action])
        until=time.monotonic()+60
        while time.monotonic()<until:
            value=query(name)
            if value:
                assert value['status']=='ok',value
                return value
            time.sleep(.5)
        raise TimeoutError(name)
    def wait(session,state='SUCCEEDED'):
        until=time.monotonic()+600
        while time.monotonic()<until:
            value=queue(session,'status')
            if len(value['work'])==2:
                if state=='SUCCEEDED' and all(r['state']==state for r in value['work']):return value
                if state=='FAILED' and all(r['state'] in ['FAILED','CANCELLED'] for r in value['work']) and any(r['state']=='FAILED' for r in value['work']):return value
            assert not any(r['state'] in ['FAILED','CANCELLED'] for r in value['work']),value
            time.sleep(2)
        raise TimeoutError(session)
    call(['install','-r','-t',str(args.apk)]);call(['shell','run-as',PACKAGE,'mkdir','-p','files'])
    push('teacher-features.pte',args.export_dir/'teacher-features.pte')
    ids=['usual-thanks','expanded-train-15'];references={id:np.load(args.export_dir/(id+'.npz')) for id in ids}
    for id in ids:push('teacher-input-'+id+'.f32',references[id]['audio'].astype('<f4').tobytes())
    request=json.dumps(dict(quality=False,train_manifest_sha256='integration-fixture',cases=[dict(id=id,valid_samples=int(references[id]['valid'][0])) for id in ids])).encode()
    push('teacher-feature-requests.json',request)
    digest=hashlib.sha256(request).hexdigest();shards={id:'teacher-row-'+digest[:16]+'-'+id+'.json' for id in ids}
    shard=shards[ids[0]];ref=references[ids[0]]
    call(['shell','run-as',PACKAGE,'rm','-f',*['files/'+name for name in shards.values()],'files/teacher-feature-result.json'])
    result=dict(schema=1,scope='Emulator integration checks of per-recording WorkManager teacher extraction; no physical results',
        physical_phone_executed=False,apk_sha256=sha(args.apk),model_sha256=sha(args.export_dir/'teacher-features.pte'))
    sessions=['teachertwofirst','teachertwocached','teachertwocorrupt','teachertwochanged']
    def charged(value):
        call(['shell','dumpsys','battery','set','status','2' if value else '3'])
        call(['shell','dumpsys','battery','set','ac','1' if value else '0'])
        call(['shell','dumpsys','battery','set','usb','0'])
        call(['shell','dumpsys','battery','set','level','99']);call(['shell','dumpsys','battery','set','level','100'])
    try:
        charged(False);initial=queue(sessions[0],'enqueue');time.sleep(3)
        pending=queue(sessions[0],'status')
        assert sorted(r['state'] for r in pending['work'])==['BLOCKED','ENQUEUED'] and all(query(s) is None for s in shards.values()),pending
        result['charging_gate']=dict(pending=pending,no_shard_written=True)
        charged(True);result['first']=wait(sessions[0]);raw=pull(shard);row=json.loads(raw)
        assert {r['output']['completed_index'] for r in result['first']['work']}=={0,1},result['first']
        aggregate=query('teacher-feature-result.json');assert [r['id'] for r in aggregate['rows']]==ids,aggregate
        all_errors={}
        for actual in aggregate['rows']:
            errors={key:error_metrics(np.frombuffer(pull(actual['features'][i]['file']),dtype='<f4').reshape(1,1024),references[actual['id']][key])
                for i,key in enumerate(['mean','std'])}
            assert all(e['relative_l2']<=1e-4 for e in errors.values()),errors
            all_errors[actual['id']]=errors
        result.update(all_reference_errors=all_errors,all_distinct_recording_indices_completed=True,aggregate_ids_in_order=ids)
        errors={key:error_metrics(np.frombuffer(pull(row['features'][i]['file']),dtype='<f4').reshape(1,1024),ref[key])
            for i,key in enumerate(['mean','std'])}
        assert all(e['relative_l2']<=1e-4 for e in errors.values()),errors
        result['reference_errors']=errors;result['first_row']=row
        event('teacher_job_reference_passed',errors=errors)
        saved_shards={name:pull(name) for name in shards.values()}
        call(['shell','am','force-stop',PACKAGE]);queue(sessions[1],'enqueue');result['cached']=wait(sessions[1])
        assert pull(shard)==raw,'Verified cached shard changed after process restart'
        assert all(pull(name)==data for name,data in saved_shards.items()),'Another cached shard changed after restart'
        result['restart_reused_shard_byte_exact']=True
        file=row['features'][0]['file'];damaged=bytearray(pull(file));damaged[0]^=1;push(file,bytes(damaged))
        assert hashlib.sha256(pull(file)).hexdigest()!=row['features'][0]['sha256']
        call(['shell','am','force-stop',PACKAGE]);queue(sessions[2],'enqueue');result['corrupt']=wait(sessions[2])
        repaired=query(shard);assert repaired['pid']!=row['pid']
        for i,key in enumerate(['mean','std']):
            spec=repaired['features'][i];data=pull(spec['file'])
            assert hashlib.sha256(data).hexdigest()==spec['sha256']
            assert error_metrics(np.frombuffer(data,dtype='<f4').reshape(1,1024),ref[key])['relative_l2']<=1e-4
        result['corrupt_cache_recomputed']=True
        preserved=pull(shard);charged(False);queue(sessions[3],'enqueue');push('teacher-feature-requests.json',request+b' ')
        charged(True);result['changed_request']=wait(sessions[3],'FAILED')
        assert any('teacher request changed' in r['output'].get('error','') for r in result['changed_request']['work'])
        assert pull(shard)==preserved
        result['changed_request_rejected_without_cache_change']=True
        result['status']='teacher_feature_job_checks_passed'
        write_json(args.output/'teacher-worker-smoke.json',result);event('complete',status=result['status'])
    finally:
        try:
            for session in sessions:queue(session,'cancel')
            push('teacher-feature-requests.json',request)
        finally:call(['shell','dumpsys','battery','reset'])


if __name__=='__main__':main()
