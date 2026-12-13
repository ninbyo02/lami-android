#!/usr/bin/env python3
"""Exercise real WorkManager charging/background/process-recovery behavior on an emulator."""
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
    parser.add_argument('--serial',required=True);parser.add_argument('--export-dir',type=Path,required=True)
    parser.add_argument('--output',type=Path,required=True)
    parser.add_argument('--session')
    parser.add_argument('--apk',type=Path,default=Path('diagnostics/voice-learning-smoke/build/outputs/apk/debug/voice-learning-smoke-debug.apk'))
    args=parser.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    if args.session is None:args.session='night'+str(int(time.time()))
    assert args.session.isalnum() and len(args.session)<24
    adb=['adb','-s',args.serial];session=args.session
    def call(a,**kw):return subprocess.run(adb+a,check=True,capture_output=True,timeout=300,**kw).stdout
    def pull(name):return call(['exec-out','run-as',PACKAGE,'cat','files/'+name])
    def query(name):
        p=subprocess.run(adb+['shell','run-as',PACKAGE,'cat','files/'+name],capture_output=True,timeout=10)
        return json.loads(p.stdout) if p.returncode==0 else None
    def push(name,data):
        command=adb+['shell','-T',f"run-as {PACKAGE} sh -c 'cat > files/{name}'"]
        if isinstance(data,Path):
            with data.open('rb') as stream:subprocess.run(command,stdin=stream,check=True,capture_output=True,timeout=300)
        else:subprocess.run(command,input=data,check=True,capture_output=True,timeout=300)
    assert call(['shell','getprop','ro.kernel.qemu']).strip()==b'1'
    reference=np.load(args.export_dir/'reference.npz');call(['install','-r','-t',str(args.apk)])
    call(['shell','run-as',PACKAGE,'mkdir','-p','files'])
    push('speaker-update.pte',args.export_dir/'speaker-update.pte');push('teacher.f32',reference['teacher_audio'].astype('<f4').tobytes())
    result={'schema':1,'scope':'real short WorkManager jobs and killable compute service, API35 emulator',
        'apk_sha256':sha(args.apk),'model_sha256':sha(args.export_dir/'speaker-update.pte'),'events':[]}
    def save():write_json(args.output/'background-result.json',result)
    def plugged(value):
        if value:
            # Set emulated charging status before connecting power.
            call(['shell','dumpsys','battery','set','status','2']);call(['shell','dumpsys','battery','set','ac','1'])
            # A frozen emulator battery otherwise supplies no subsequent level
            # update to BatteryStats' stable-charging decision after plug-in.
            call(['shell','dumpsys','battery','set','level','99']);call(['shell','dumpsys','battery','set','level','100'])
        else:
            call(['shell','dumpsys','battery','unplug']);call(['shell','dumpsys','battery','set','status','3'])
    def control(action):
        name='work-status-'+session+'.json';call(['shell','run-as',PACKAGE,'rm','-f','files/'+name])
        call(['shell','am','start','-W','-n',PACKAGE+'/.BackgroundProbeActivity','--es','session',session,
              '--es','action',action,'--ei','updates','2','--ez','fault_after_commit_once','true'])
        for _ in range(40):
            status=query(name)
            if status is not None:assert status['status']=='ok',status;return status
            time.sleep(1)
        raise TimeoutError('scheduler '+action)
    def asleep():
        call(['shell','input','keyevent','3']);call(['shell','input','keyevent','223'])
    def wait_progress(id,old_pid=None,timeout=180):
        began=time.monotonic()
        while time.monotonic()-began<timeout:
            row=query('progress-'+id+'.json')
            if row and row['phase']=='forward_backward' and row['pid']!=old_pid:return row
            time.sleep(.5)
        raise TimeoutError('Native pass did not start: '+id)
    def process_exists(pid):
        data=call(['shell','ps','-A','-o','PID']).decode().split();return str(pid) in data
    def wait_dead(pid):
        began=time.monotonic()
        while time.monotonic()-began<8:
            if not process_exists(pid):return time.monotonic()-began
            time.sleep(.1)
        raise AssertionError('Compute child did not stop promptly')
    checkpoint='state-'+session+'.bin';first=session+'_step1';second=session+'_step2'
    try:
        (args.output/'battery-before.txt').write_bytes(call(['shell','dumpsys','battery']))
        call(['shell','dumpsys','battery','set','level','100']);plugged(False)
        queued=control('enqueue');asleep();time.sleep(12)
        off=control('status');assert all(r['state'] in ['ENQUEUED','BLOCKED'] for r in off['work']),off
        assert query('progress-'+first+'.json') is None
        result['waiting_unplugged']=off;save();asleep();plugged(True)
        started=wait_progress(first);zero=pull(checkpoint);assert decode(zero)[0]==0
        (args.output/'state-zero.bin').write_bytes(zero)
        (args.output/'power-during-native.txt').write_bytes(call(['shell','dumpsys','power']))
        plugged(False);delay=wait_dead(started['pid']);assert pull(checkpoint)==zero
        result['unplug_stop_seconds']=delay;result['unplug_preserved_state_byte_exact']=True;save()
        event('unplug_stop_verified',seconds=delay)
        time.sleep(5);assert decode(pull(checkpoint))[0]==0
        plugged(True)
        # First update commits then the diagnostic service deliberately exits before replying.
        # WorkManager retries that target without recomputing it and starts target 2.
        running=wait_progress(second,timeout=360);one=pull(checkpoint);assert decode(one)[0]==1
        assert pull('fault-once-'+first+'.done')==b'\x01'
        files=call(['shell','run-as',PACKAGE,'ls','files']).decode().splitlines()
        workers=[name for name in files if name.startswith('worker-'+second+'-')]
        worker=query(workers[-1]);worker_pid=worker['worker_pid'];assert worker_pid!=running['pid']
        event('killing_worker_process',pid=worker_pid,child=running['pid'])
        call(['shell','run-as',PACKAGE,'kill','-9',str(worker_pid)])
        orphan_delay=wait_dead(running['pid']);assert pull(checkpoint)==one
        result['worker_death_child_stop_seconds']=orphan_delay;result['worker_death_preserved_state_byte_exact']=True;save()
        # Prefer observing JobScheduler's recovery without opening the app.
        try:
            recovered=wait_progress(second,old_pid=running['pid'],timeout=90);trigger='system'
        except TimeoutError:
            control('status');asleep();recovered=wait_progress(second,old_pid=running['pid']);trigger='application_initialization'
        result['worker_process_recovery_trigger']=trigger;result['recovered_compute_pid']=recovered['pid'];save()
        began=time.monotonic()
        while time.monotonic()-began<240:
            raw=pull(checkpoint)
            if decode(raw)[0]==2:break
            time.sleep(1)
        else:raise TimeoutError('Background updates did not finish')
        (args.output/'state-final.bin').write_bytes(raw)
        for _ in range(20):
            final=control('status')
            if all(row['state']=='SUCCEEDED' for row in final['work']):break
            time.sleep(1)
        assert all(row['state']=='SUCCEEDED' for row in final['work']),final
        step,_,arrays=decode(raw);assert step==2
        import torch
        parameter=torch.tensor(reference['ttl']).requires_grad_();optimizer=torch.optim.Adam([parameter],lr=5e-6)
        for index,id in [(1,first),(2,second)]:
            gradient=np.frombuffer(pull(id+'-gradient-'+str(index)+'.f32'),dtype='<f4').copy().reshape(1,50,256)
            np.save(args.output/('gradient-'+str(index)+'.npy'),gradient)
            parameter.grad=torch.tensor(gradient);torch.nn.utils.clip_grad_norm_([parameter],5.);optimizer.step()
            with torch.no_grad():parameter.div_(parameter.norm(dim=-1,keepdim=True).clamp_min(1e-8))
        state=optimizer.state[parameter]
        errors={'ttl':error_metrics(arrays[0],parameter.detach().numpy()),'m':error_metrics(arrays[1],state['exp_avg'].numpy()),'v':error_metrics(arrays[2],state['exp_avg_sq'].numpy())}
        assert errors['ttl']['rms']<=1e-6 and errors['m']['relative_l2']<=1e-5 and errors['v']['relative_l2']<=1e-5,errors
        names=call(['shell','run-as',PACKAGE,'ls','files']).decode().splitlines();reports={}
        for name in names:
            if name.endswith('.json') and any(name.startswith(prefix+session) for prefix in ['service-','worker-','history-','report-','work-status-']):
                content=pull(name);(args.output/name).write_bytes(content);reports[name]=json.loads(content)
        first_success=[r for n,r in reports.items() if n.startswith('report-'+first+'-') and r.get('already_committed')]
        assert first_success,'Committed target was not retried idempotently'
        first_passes=[n for n in reports if n.startswith('history-'+first+'-') and n.endswith('-forward_backward.json')]
        assert len(first_passes)==2,first_passes # one interrupted, one committed, no third recomputation
        result.update(status='background_charging_and_recovery_passed',final_work=final,independent_adam_errors=errors,
            committed_retry_skipped_compute=True,first_target_native_passes=len(first_passes),
            final_checkpoint_sha256=hashlib.sha256(raw).hexdigest(),physical_phone_executed=False,
            accuracy_gate_waived=False)
        save();event('complete',status=result['status'])
    finally:
        call(['shell','dumpsys','battery','reset']);call(['shell','input','keyevent','224'])


if __name__=='__main__':main()
