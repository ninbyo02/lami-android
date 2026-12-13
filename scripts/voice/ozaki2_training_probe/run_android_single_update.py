#!/usr/bin/env python3
"""Provision and run the isolated offline one-update diagnostic, default emulator-only."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import time

import numpy as np

from profile_training import write_json,sha,event

PACKAGE='io.github.ninbyo02.lami.voicelearningprobe'


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial',required=True)
    parser.add_argument('--allow-physical-device',action='store_true')
    parser.add_argument('--apk',type=Path,default=Path('diagnostics/voice-learning-smoke/build/outputs/apk/debug/voice-learning-smoke-debug.apk'))
    parser.add_argument('--export-dir',type=Path,required=True)
    parser.add_argument('--learning-rate',type=float,default=5e-5)
    parser.add_argument('--dump-trace',action='store_true')
    parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    if not 0<args.learning_rate<=1e-3:parser.error('Learning rate must be finite and in (0, .001]')
    adb=['adb','-s',args.serial]
    def call(arguments,**kwargs):return subprocess.run([*adb,*arguments],capture_output=True,check=True,timeout=300,**kwargs).stdout
    if call(['shell','getprop','ro.kernel.qemu']).strip()!=b'1' and not args.allow_physical_device:
        parser.error('Physical device execution requires --allow-physical-device')
    model=args.export_dir/'speaker-update.pte'
    reference=np.load(args.export_dir/'reference.npz')
    for name,key in [('teacher.f32','teacher_audio'),('reference-gradient.f32','gradient')]:
        (args.output/name).write_bytes(reference[key].astype('<f4').tobytes())
    event('install_isolated_diagnostic',package=PACKAGE)
    call(['install','-r','-t',str(args.apk)])
    call(['shell','run-as',PACKAGE,'mkdir','-p','files'])
    call(['shell','am','force-stop',PACKAGE])
    call(['shell','run-as',PACKAGE,'rm','-f','files/result.json'])
    for name,path in [('speaker-update.pte',model),('teacher.f32',args.output/'teacher.f32'),('reference-gradient.f32',args.output/'reference-gradient.f32')]:
        event('provision_private_fixture',file=name,bytes=path.stat().st_size)
        with path.open('rb') as stream:
            subprocess.run([*adb,'shell','-T',f"run-as {PACKAGE} sh -c 'cat > files/{name}'"],stdin=stream,
                           capture_output=True,check=True,timeout=300)
    started=time.monotonic()
    event('android_update_started',serial=args.serial)
    launch=['shell','am','start','-W','-n',PACKAGE+'/.ProbeActivity','--ef','learning_rate',str(args.learning_rate)]
    if args.dump_trace:launch+=['--ez','dump_trace','true']
    call(launch)
    pid=call(['shell','pidof',PACKAGE]).strip().decode();result=None;missing_process_polls=0
    while time.monotonic()-started<600:
        query=subprocess.run([*adb,'shell','run-as',PACKAGE,'cat','files/result.json'],capture_output=True,timeout=10)
        if query.returncode==0:
            result=json.loads(query.stdout);break
        running=subprocess.run([*adb,'shell','pidof',PACKAGE],capture_output=True,timeout=10)
        missing_process_polls=missing_process_polls+1 if running.returncode else 0
        if missing_process_polls>=3:
            result={'status':'process_exited_before_report','elapsed_sec':time.monotonic()-started,'pid':pid}
            break
        time.sleep(1)
    if result is None:raise TimeoutError('Android one-update diagnostic did not finish within 600s')
    result.update(serial=args.serial,apk_sha256=sha(args.apk),model_file_sha256=sha(model))
    (args.output/'logcat.txt').write_bytes(call(['logcat','-d','--pid='+pid]))
    (args.output/'crash-logcat.txt').write_bytes(call(['logcat','-d','-b','crash']))
    if result['status']=='one_audio_one_update_saved':
        assert result['model_sha256']==sha(model)
        for name in ['android-gradient.f32','updated-ttl.f32','checkpoint.bin']:
            (args.output/name).write_bytes(call(['exec-out','run-as',PACKAGE,'cat','files/'+name]))
        saved=(args.output/'checkpoint.bin').read_bytes();body=saved[:-32]
        assert hashlib.sha256(body).digest()==saved[-32:]
        assert np.frombuffer(body[:8],dtype='<u4').tolist()==[0x31544d4c,12800]
        assert int(np.frombuffer(body[8:16],dtype='<u8')[0])==1
        restored=np.frombuffer(body[16:16+12800*4],dtype='<f4')
        updated=np.frombuffer((args.output/'updated-ttl.f32').read_bytes(),dtype='<f4')
        assert restored.tobytes()==updated.tobytes() and np.isfinite(updated).all()
        # Independent optimizer check using the Android-computed gradient.
        import torch
        initial=torch.tensor(reference['ttl']).requires_grad_()
        initial.grad=torch.tensor(np.frombuffer((args.output/'android-gradient.f32').read_bytes(),dtype='<f4').copy()).reshape_as(initial)
        optimizer=torch.optim.Adam([initial],lr=args.learning_rate)
        torch.nn.utils.clip_grad_norm_([initial],5.);optimizer.step()
        with torch.no_grad():initial.div_(initial.norm(dim=-1,keepdim=True).clamp_min(1e-8))
        difference=updated-initial.detach().numpy().reshape(-1)
        result['android_adam_update_rms_vs_torch_same_gradient']=float(np.sqrt(np.mean(difference.astype(float)**2)))
        result['android_adam_update_matches']=result['android_adam_update_rms_vs_torch_same_gradient']<=1e-6
        result['checkpoint_independently_verified']=True
        from host_backend import error_metrics
        actual_gradient=np.frombuffer((args.output/'android-gradient.f32').read_bytes(),dtype='<f4').reshape(reference['gradient'].shape)
        result['gradient_error_vs_original_eager']=error_metrics(actual_gradient,reference['gradient'])
        result['gradient_error_vs_exported_joint']=error_metrics(actual_gradient,reference['export_gradient'])
        parity=result['gradient_error_vs_exported_joint']
        result['functional_checks_passed']=result['android_adam_update_matches'] and parity['relative_l2']<=1e-4 and parity['cosine']>=.999999
        if args.dump_trace:
            manifest=json.loads((args.export_dir/'trace-manifest.json').read_text());traces={}
            for row in manifest['selected']:
                raw=call(['exec-out','run-as',PACKAGE,'cat','files/trace-'+str(row['output_index'])+'.f32'])
                traces[row['name']]=np.frombuffer(raw,dtype='<f4').reshape(row['shape']).copy()
            np.savez_compressed(args.output/'android-trace.npz',**traces)
    write_json(args.output/'android-result.json',result)
    event('complete',status=result['status'],output=str(args.output/'android-result.json'))
    return 0 if result.get('functional_checks_passed',False) else 1


if __name__=='__main__':raise SystemExit(main())
