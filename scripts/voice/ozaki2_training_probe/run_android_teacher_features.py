#!/usr/bin/env python3
"""Execute the same frozen feature graph on three different recording lengths."""
import argparse
import json
from pathlib import Path
import subprocess
import time
import numpy as np
from profile_training import write_json,sha,event
from host_backend import error_metrics
from run_android_resume import PACKAGE


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial',required=True);parser.add_argument('--export-dir',type=Path,required=True)
    parser.add_argument('--output',type=Path,required=True)
    parser.add_argument('--apk',type=Path,default=Path('diagnostics/voice-learning-smoke/build/outputs/apk/debug/voice-learning-smoke-debug.apk'))
    args=parser.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    adb=['adb','-s',args.serial]
    def call(a,**kw):return subprocess.run(adb+a,check=True,capture_output=True,timeout=300,**kw).stdout
    assert call(['shell','getprop','ro.kernel.qemu']).strip()==b'1'
    protocol=json.loads((args.export_dir/'teacher-features.json').read_text());model=args.export_dir/'teacher-features.pte'
    call(['install','-r','-t',str(args.apk)]);call(['shell','run-as',PACKAGE,'mkdir','-p','files'])
    call(['shell','run-as',PACKAGE,'rm','-f','files/teacher-feature-result.json'])
    def push(name,data):
        command=adb+['shell','-T',f"run-as {PACKAGE} sh -c 'cat > files/{name}'"]
        if isinstance(data,Path):
            with data.open('rb') as stream:subprocess.run(command,stdin=stream,check=True,capture_output=True,timeout=300)
        else:subprocess.run(command,input=data,check=True,capture_output=True,timeout=300)
    push('teacher-features.pte',model)
    for row in protocol['cases']:
        fixture=np.load(args.export_dir/row['fixture']);push('teacher-input-'+row['id']+'.f32',fixture['audio'].astype('<f4').tobytes())
    push('teacher-feature-requests.json',json.dumps({'cases':protocol['cases']}).encode())
    event('teacher_features_started',cases=len(protocol['cases']))
    call(['shell','am','start','-W','-n',PACKAGE+'/.TeacherFeaturesActivity'])
    missing=0
    for _ in range(900):
        p=subprocess.run(adb+['shell','run-as',PACKAGE,'cat','files/teacher-feature-result.json'],capture_output=True,timeout=10)
        if p.returncode==0:result=json.loads(p.stdout);break
        alive=subprocess.run(adb+['shell','pidof',PACKAGE],capture_output=True,timeout=10)
        missing=missing+1 if alive.returncode else 0
        if missing>=3:
            result={'status':'process_exited_before_report'}
            (args.output/'crash-logcat.txt').write_bytes(call(['logcat','-d','-b','crash']))
            break
        time.sleep(1)
    else:raise TimeoutError('Teacher extraction did not complete')
    if result['status']=='teacher_features_saved':
        assert result['model_sha256']==sha(model)
        for row in result['rows']:
            fixture=np.load(args.export_dir/next(r['fixture'] for r in protocol['cases'] if r['id']==row['id']))
            errors={}
            for key in ['mean','std']:
                name='teacher-'+row['id']+'-'+key+'.f32';raw=call(['exec-out','run-as',PACKAGE,'cat','files/'+name])
                (args.output/name).write_bytes(raw);value=np.frombuffer(raw,dtype='<f4').reshape(1,1024)
                errors[key]=error_metrics(value,fixture[key])
            row['errors_vs_original_unpadded_torch']=errors;row['passed']=all(e['relative_l2']<=1e-4 for e in errors.values())
        result['all_feature_checks_passed']=all(row['passed'] for row in result['rows'])
    result.update(scope='frozen teacher features on Android; not multi-utterance TTS training or voice-quality validation',
        apk_sha256=sha(args.apk),model_file_sha256=sha(model),relative_l2_limit=1e-4)
    write_json(args.output/'android-teacher-features.json',result);event('complete',status=result['status'],passed=result.get('all_feature_checks_passed',False))
    return 0 if result.get('all_feature_checks_passed',False) else 1


if __name__=='__main__':raise SystemExit(main())
