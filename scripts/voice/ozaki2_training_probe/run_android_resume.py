#!/usr/bin/env python3
"""Compare continuous updates against a process restart and a discarded update.

Uses the isolated package on an emulator. Existing LAMI/voice files are unused.
All numeric-accuracy questions remain independent of checkpoint correctness.
"""
import argparse
import hashlib
import json
from pathlib import Path
import struct
import subprocess
import time
import numpy as np
from profile_training import sha,write_json,event
from host_backend import error_metrics

PACKAGE='io.github.ninbyo02.lami.voicelearningprobe'
COUNT=12800


def decode(raw):
    assert len(raw)==56+COUNT*12+32
    assert hashlib.sha256(raw[:-32]).digest()==raw[-32:]
    magic,version,count,reserved,step=struct.unpack('<IIIIQ',raw[:24])
    assert (magic,version,count,reserved)==(0x32544d4c,2,COUNT,0)
    arrays=np.frombuffer(raw[56:-32],dtype='<f4').reshape(3,1,50,256).copy()
    assert np.isfinite(arrays).all() and (arrays[2]>=0).all()
    return step,raw[24:56],arrays


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial',required=True)
    parser.add_argument('--export-dir',type=Path,required=True)
    parser.add_argument('--apk',type=Path,default=Path('diagnostics/voice-learning-smoke/build/outputs/apk/debug/voice-learning-smoke-debug.apk'))
    parser.add_argument('--learning-rate',type=float,default=5e-6)
    parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    adb=['adb','-s',args.serial]
    def call(argv,**kwargs):return subprocess.run([*adb,*argv],capture_output=True,check=True,timeout=300,**kwargs).stdout
    assert call(['shell','getprop','ro.kernel.qemu']).strip()==b'1','Emulator only'
    def push(name,data):
        command=[*adb,'shell','-T',f"run-as {PACKAGE} sh -c 'cat > files/{name}'"]
        if isinstance(data,Path):
            with data.open('rb') as stream:subprocess.run(command,stdin=stream,check=True,capture_output=True,timeout=300)
        else:subprocess.run(command,input=data,check=True,capture_output=True,timeout=300)
    def pull(name):return call(['exec-out','run-as',PACKAGE,'cat','files/'+name])
    call(['install','-r','-t',str(args.apk)]);call(['shell','am','force-stop',PACKAGE]);call(['shell','run-as',PACKAGE,'mkdir','-p','files'])
    reference=np.load(args.export_dir/'reference.npz');teacher=reference['teacher_audio'].astype('<f4').tobytes()
    push('speaker-update.pte',args.export_dir/'speaker-update.pte');push('teacher.f32',teacher)
    result={'schema':1,'scope':'emulator-only fixed-fixture checkpoint/restart correctness, not gradient accuracy or voice quality',
            'model_sha256':sha(args.export_dir/'speaker-update.pte'),'teacher_sha256':hashlib.sha256(teacher).hexdigest(),
            'apk_sha256':sha(args.apk),'learning_rate':args.learning_rate,'runs':{}}
    def save():write_json(args.output/'resume-result.json',result)
    def launch(id,mode,name,steps,delay=0):
        call(['shell','am','force-stop',PACKAGE])
        call(['shell','run-as',PACKAGE,'rm','-f','files/report-'+id+'.json','files/progress-'+id+'.json'])
        request={'mode':mode,'checkpoint':name,'steps':steps,'learning_rate':args.learning_rate,'pause_before_commit_ms':delay}
        write_json(args.output/('request-'+id+'.json'),request)
        push('request-'+id+'.json',json.dumps(request).encode())
        call(['shell','am','start','-W','-n',PACKAGE+'/.ResumeProbeActivity','--es','run_id',id])
        event('run_started',id=id,mode=mode,steps=steps)
    def wait(id,phase=None):
        started=time.monotonic();missing=0
        while time.monotonic()-started<900:
            filename=('progress-' if phase else 'report-')+id+'.json'
            query=subprocess.run([*adb,'shell','run-as',PACKAGE,'cat','files/'+filename],capture_output=True,timeout=10)
            if query.returncode==0:
                report=json.loads(query.stdout)
                if phase is None or report.get('phase')==phase:return report
            alive=subprocess.run([*adb,'shell','pidof',PACKAGE],capture_output=True,timeout=10)
            missing=missing+1 if alive.returncode else 0
            if missing>=3:raise RuntimeError('Android process ended without '+filename)
            time.sleep(1)
        raise TimeoutError(id)
    def collect(id,name):
        report=wait(id);result['runs'][id]=report;save();assert report['status']=='updates_saved',report
        raw=pull('state-'+name+'.bin');(args.output/(id+'-state.bin')).write_bytes(raw)
        for step in range(report['start_step']+1,report['end_step']+1):
            (args.output/(id+'-gradient-'+str(step)+'.f32')).write_bytes(pull(id+'-gradient-'+str(step)+'.f32'))
        event('run_complete',id=id,start=report['start_step'],end=report['end_step']);return raw
    launch('preflight','reset','preflight',0);initial_state=collect('preflight','preflight')
    initial_step,_,initial_arrays=decode(initial_state)
    assert initial_step==0 and np.array_equal(initial_arrays[0],reference['ttl']) and not initial_arrays[1:].any()
    launch('continuous','reset','continuous',2);continuous=collect('continuous','continuous')
    launch('first','reset','split',1);first=collect('first','split')
    # Recompute a real second gradient, then kill before the atomic commit.
    launch('interrupted','resume','split',1,300000);progress=wait('interrupted','ready_to_commit')
    before=pull('state-split.bin');assert before==first
    call(['shell','am','force-stop',PACKAGE]);after=pull('state-split.bin');assert after==first
    result['interrupted_update']={'progress':progress,'old_checkpoint_preserved_byte_exact':True};save()
    launch('resumed','resume','split',1);resumed=collect('resumed','split')
    assert continuous==resumed,'Restarted TTL/m/v/step differ from continuous updates'
    assert result['runs']['first']['pid']!=result['runs']['resumed']['pid']
    assert result['runs']['resumed']['restored_before_forward'] and result['runs']['resumed']['start_step']==1
    step,fingerprint,arrays=decode(resumed);assert step==2
    identity=bytes.fromhex(result['model_sha256'])+hashlib.sha256(teacher).digest()+hashlib.sha256(reference['ttl'].astype('<f4').tobytes()).digest()
    identity+=struct.pack('<5dQ',args.learning_rate,.9,.999,1e-8,5,42)
    assert fingerprint==hashlib.sha256(identity).digest()
    import torch
    parameter=torch.tensor(reference['ttl']).requires_grad_();optimizer=torch.optim.Adam([parameter],lr=args.learning_rate)
    for index in [1,2]:
        gradient=np.fromfile(args.output/('continuous-gradient-'+str(index)+'.f32'),dtype='<f4').reshape(parameter.shape)
        parameter.grad=torch.tensor(gradient);torch.nn.utils.clip_grad_norm_([parameter],5.);optimizer.step()
        with torch.no_grad():parameter.div_(parameter.norm(dim=-1,keepdim=True).clamp_min(1e-8))
    state=optimizer.state[parameter]
    errors={'ttl':error_metrics(arrays[0],parameter.detach().numpy()),
            'm':error_metrics(arrays[1],state['exp_avg'].numpy()),'v':error_metrics(arrays[2],state['exp_avg_sq'].numpy())}
    assert errors['ttl']['rms']<=1e-6 and errors['m']['relative_l2']<=1e-5 and errors['v']['relative_l2']<=1e-5,errors
    result['continuous_equals_restart_byte_exact']=True;result['independent_adam_errors']=errors
    # Reject corrupt contents and an internally consistent but mismatched identity.
    negatives=[]
    for id,change in [('corrupt',0),('identity',24)]:
        data=bytearray(resumed);data[change]^=1
        if id=='identity':data[-32:]=hashlib.sha256(data[:-32]).digest()
        push('state-'+id+'.bin',bytes(data));launch(id,'verify',id,0);report=wait(id)
        assert report['status']=='failed' and 'checkpoint' in report.get('error',''),report
        assert pull('state-'+id+'.bin')==bytes(data),'Invalid state was modified'
        negatives.append({'test':id,'report':report,'file_unchanged':True})
    launch('verify','verify','split',0);verified=wait('verify');assert verified['status']=='checkpoint_verified' and verified['end_step']==2
    assert pull('state-split.bin')==resumed
    result.update(status='restart_and_interruption_checks_passed',negative_checks=negatives,verified=verified,
                  final_checkpoint_sha256=hashlib.sha256(resumed).hexdigest(),physical_phone_executed=False)
    save();event('complete',status=result['status'])


if __name__=='__main__':main()
