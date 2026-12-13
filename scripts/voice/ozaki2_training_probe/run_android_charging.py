#!/usr/bin/env python3
"""Test the learner's charging gate on an existing emulator fixture/checkpoint.

This tests the compute/commit boundary, not automatic background scheduling.
The emulator battery overrides are restored even if verification fails.
"""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import time
import numpy as np
from profile_training import sha,write_json,event
from run_android_resume import decode,PACKAGE
from host_backend import error_metrics


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial',required=True);parser.add_argument('--checkpoint',type=Path,required=True)
    parser.add_argument('--output',type=Path,required=True)
    parser.add_argument('--apk',type=Path,default=Path('diagnostics/voice-learning-smoke/build/outputs/apk/debug/voice-learning-smoke-debug.apk'))
    args=parser.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    adb=['adb','-s',args.serial]
    def call(a,**kw):return subprocess.run(adb+a,check=True,capture_output=True,timeout=300,**kw).stdout
    def pull(name):return call(['exec-out','run-as',PACKAGE,'cat','files/'+name])
    def push(name,data):call(['shell','-T',f"run-as {PACKAGE} sh -c 'cat > files/{name}'"],input=data)
    assert call(['shell','getprop','ro.kernel.qemu']).strip()==b'1'
    call(['install','-r','-t',str(args.apk)]);baseline=args.checkpoint.read_bytes();start,_,arrays=decode(baseline)
    push('state-charging.bin',baseline)
    result={'scope':'charging checks at native-call boundaries; not WorkManager scheduling',
            'start_step':start,'apk_sha256':sha(args.apk),'runs':{}}
    def save():write_json(args.output/'charging-result.json',result)
    def plugged(value):
        if value:
            call(['shell','dumpsys','battery','set','ac','1']);call(['shell','dumpsys','battery','set','status','2'])
        else:
            call(['shell','dumpsys','battery','unplug']);call(['shell','dumpsys','battery','set','status','3'])
    def launch(id):
        call(['shell','am','force-stop',PACKAGE]);request={'mode':'resume','checkpoint':'charging','steps':1,
            'target_step':start+1,'learning_rate':5e-6,'require_charging':True}
        push('request-'+id+'.json',json.dumps(request).encode())
        call(['shell','am','start','-W','-n',PACKAGE+'/.ResumeProbeActivity','--es','run_id',id]);event('charging_run_started',id=id)
    def wait(id,phase=None):
        begin=time.monotonic()
        while time.monotonic()-begin<600:
            name=('progress-' if phase else 'report-')+id+'.json'
            p=subprocess.run(adb+['shell','run-as',PACKAGE,'cat','files/'+name],capture_output=True,timeout=10)
            if p.returncode==0:
                row=json.loads(p.stdout)
                if not phase or row.get('phase')==phase:return row
            time.sleep(1)
        raise TimeoutError(id)
    try:
        (args.output/'battery-before.txt').write_bytes(call(['shell','dumpsys','battery']))
        plugged(False);launch('not_charging');off=wait('not_charging')
        assert off['status']=='waiting_for_charging' and off['start_step']==off['end_step']==start and not off['updates'],off
        assert pull('state-charging.bin')==baseline;result['runs']['not_charging']=off;save()
        plugged(True);launch('unplug_during_native');wait('unplug_during_native','forward_backward')
        plugged(False);unplugged=time.monotonic();halted=wait('unplug_during_native')
        assert halted['status']=='waiting_for_charging' and halted['end_step']==start and not halted['updates'],halted
        assert pull('state-charging.bin')==baseline
        result['runs']['unplug_during_native']=halted;result['unplug_to_return_seconds']=time.monotonic()-unplugged
        result['unplug_preserved_checkpoint_byte_exact']=True;save()
        plugged(True);launch('charging_resumed');resumed=wait('charging_resumed')
        assert resumed['status']=='updates_saved' and resumed['start_step']==start and resumed['end_step']==start+1,resumed
        raw=pull('state-charging.bin');(args.output/'charged-state.bin').write_bytes(raw)
        step,fingerprint,updated=decode(raw);assert step==start+1
        gradient=np.frombuffer(pull('charging_resumed-gradient-'+str(step)+'.f32'),dtype='<f4').copy().reshape(1,50,256)
        np.save(args.output/'charged-gradient.npy',gradient)
        import torch
        parameter=torch.tensor(arrays[0]).requires_grad_();optimizer=torch.optim.Adam([parameter],lr=5e-6)
        optimizer.state[parameter]={'step':torch.tensor(float(start)),'exp_avg':torch.tensor(arrays[1]),'exp_avg_sq':torch.tensor(arrays[2])}
        parameter.grad=torch.tensor(gradient);torch.nn.utils.clip_grad_norm_([parameter],5.);optimizer.step()
        with torch.no_grad():parameter.div_(parameter.norm(dim=-1,keepdim=True).clamp_min(1e-8))
        state=optimizer.state[parameter]
        errors={'ttl':error_metrics(updated[0],parameter.detach().numpy()),'m':error_metrics(updated[1],state['exp_avg'].numpy()),'v':error_metrics(updated[2],state['exp_avg_sq'].numpy())}
        assert errors['ttl']['rms']<=1e-6 and errors['m']['relative_l2']<=1e-5 and errors['v']['relative_l2']<=1e-5,errors
        result.update(status='charging_boundary_checks_passed',independent_adam_errors=errors,
            final_checkpoint_sha256=hashlib.sha256(raw).hexdigest(),automatic_scheduler_implemented=False)
        result['runs']['charging_resumed']=resumed;save();event('complete',status=result['status'])
    finally:
        call(['shell','dumpsys','battery','reset'])


if __name__=='__main__':main()
