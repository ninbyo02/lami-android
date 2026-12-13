#!/usr/bin/env python3
"""Three complete quality updates, independent Adam and rejected native commits."""
import argparse
import hashlib
import json
from pathlib import Path
import struct
import subprocess
import time
import numpy as np
from profile_training import sha,write_json,event
from run_android_resume import PACKAGE,decode
from host_backend import error_metrics


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--serial',required=True);p.add_argument('--export-dir',type=Path,required=True);p.add_argument('--features',type=Path,required=True)
    p.add_argument('--guards',type=Path,required=True);p.add_argument('--output',type=Path,required=True);p.add_argument('--session',default='fullq3')
    p.add_argument('--apk',type=Path,default=Path('diagnostics/voice-learning-smoke/build/outputs/apk/debug/voice-learning-smoke-debug.apk'))
    p.add_argument('--wait-for-features',action='store_true')
    p.add_argument('--feature-timeout',type=int,default=1800)
    p.add_argument('--dataset-name',default='quality-curriculum.json')
    p.add_argument('--allow-physical-device',action='store_true')
    p.add_argument('--wait-for-charging-seconds',type=int,default=0)
    args=p.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    assert args.session.isalnum() and len(args.session)<25
    adb=['adb','-s',args.serial];session=args.session;dataset=args.dataset_name
    import re
    assert re.fullmatch(r'[a-zA-Z0-9_-]{1,60}\.json',dataset)
    def call(a,**kw):return subprocess.run(adb+a,capture_output=True,check=True,timeout=300,**kw).stdout
    def pull(name):return call(['exec-out','run-as',PACKAGE,'cat','files/'+name])
    def query(name):
        r=subprocess.run(adb+['shell','run-as',PACKAGE,'cat','files/'+name],capture_output=True,timeout=10)
        return json.loads(r.stdout) if r.returncode==0 else None
    def push(name,data):
        command=adb+['shell','-T',f"run-as {PACKAGE} sh -c 'cat > files/{name}'"]
        if isinstance(data,Path):
            with data.open('rb') as stream:subprocess.run(command,stdin=stream,capture_output=True,check=True,timeout=300)
        else:subprocess.run(command,input=data,capture_output=True,check=True,timeout=300)
    def wait(name,timeout=120):
        began=time.monotonic()
        while time.monotonic()-began<timeout:
            value=query(name)
            if value:return value
            time.sleep(.75)
        raise TimeoutError(name)
    def control(action):
        name='work-status-'+session+'.json';call(['shell','run-as',PACKAGE,'rm','-f','files/'+name])
        call(['shell','am','start','-W','-n',PACKAGE+'/.BackgroundProbeActivity','--es','session',session,'--es','action',action,
              '--es','dataset',dataset,'--ei','updates','3'])
        result=wait(name);assert result['status']=='ok',result;return result
    def launch(id,name,steps,ds=dataset,mode='resume'):
        call(['shell','am','force-stop',PACKAGE])
        push('request-'+id+'.json',json.dumps(dict(mode=mode,checkpoint=name,steps=steps,target_step=3,learning_rate=5e-6,dataset=ds)).encode())
        call(['shell','am','start','-W','-n',PACKAGE+'/.ResumeProbeActivity','--es','run_id',id])
        return wait('report-'+id+'.json',timeout=180)
    physical=call(['shell','getprop','ro.kernel.qemu']).strip()!=b'1'
    assert not physical or args.allow_physical_device,'Physical device requires explicit --allow-physical-device'
    def battery():
        raw=call(['shell','dumpsys','battery']).decode()
        fields={line.split(':',1)[0].strip():line.split(':',1)[1].strip() for line in raw.splitlines() if ':' in line}
        charging=fields.get('status') in ['2','5'] and any(fields.get(k)=='true' for k in ['AC powered','USB powered','Wireless powered','Dock powered'])
        assert 'UPDATES STOPPED' not in raw,'Battery state is overridden; refuse physical measurement'
        return raw,fields,charging
    feature_path=args.features/'android-quality-features.json'
    if args.wait_for_features:
        event('waiting_for_train29_features');deadline=time.monotonic()+args.feature_timeout
        while time.monotonic()<deadline:
            try:
                feature_report=json.loads(feature_path.read_text());break
            except (FileNotFoundError,json.JSONDecodeError):time.sleep(1)
        else:raise TimeoutError('train29 features')
    else:feature_report=json.loads(feature_path.read_text())
    assert feature_report['all_speaker_features_passed'] and feature_report['selected_quality_target_passed']
    if physical:
        assert feature_report['physical_phone_executed'] and feature_report['device_serial']==args.serial
        assert not feature_report['speaker_features_reused'],'Physical run must use its own teacher features'
    assert feature_report['apk_sha256']==sha(args.apk)
    export_report=json.loads((args.export_dir/'full-quality-export.json').read_text())
    revision=export_report.get('quality_revision','legacy')
    assert feature_report.get('quality_revision','legacy')==revision
    if revision!='legacy':assert feature_report['all_reference_quality_train29_passed']
    model=args.export_dir/'speaker-update.pte';push('speaker-update.pte',model)
    call(['shell','run-as',PACKAGE,'rm','-f','files/dataset-prepare-result.json'])
    call(['shell','am','start','-W','-n',PACKAGE+'/.PrepareDatasetActivity','--es','dataset',dataset,'--ez','full_quality','true'])
    prepared=wait('dataset-prepare-result.json');assert prepared['status']=='dataset_prepared_on_android' and prepared['samples']==1,prepared
    raw_manifest=pull(dataset);manifest=json.loads(raw_manifest)
    assert manifest['kind']=='cached_full_quality_v1' and manifest['centroid_sample_count']==29
    assert len(manifest['centroid_source_ids'])==len(set(manifest['centroid_source_ids']))==29
    assert manifest['training_model_sha256']==sha(model)
    assert manifest.get('quality_revision','legacy')==revision
    dsdir=args.output/'dataset';dsdir.mkdir();(dsdir/'curriculum.json').write_bytes(raw_manifest)
    inputs=manifest['samples'][0]['inputs'];assert len(inputs)==5
    for spec in inputs:
        raw=pull(spec['file']);(dsdir/spec['file']).write_bytes(raw);assert sha(dsdir/spec['file'])==spec['sha256']
    original_centroid=np.load(args.features/'original-centroid.npz')
    centroid_errors={k:error_metrics(np.fromfile(dsdir/inputs[i]['file'],dtype='<f4').reshape(1,1024),original_centroid[k]) for k,i in [('mean',3),('std',4)]}
    assert all(e['relative_l2']<=1e-4 for e in centroid_errors.values()),centroid_errors
    result=dict(schema=1,scope='three Android full-objective updates for one matched train text; train29 centroid; float64 quality arithmetic',
        apk_sha256=sha(args.apk),model_sha256=sha(model),dataset_sha256=sha(dsdir/'curriculum.json'),centroid_errors=centroid_errors,
        quality_revision=revision,calibration_sha256=export_report.get('calibration_sha256'),
        physical_phone_executed=physical,device_serial=args.serial,device_model=call(['shell','getprop','ro.product.model']).decode().strip(),
        battery_state_simulated=not physical,production_voice_changed=False,accuracy_gate_waived=False)
    def save():write_json(args.output/'android-full-quality.json',result)
    event('full_dataset_ready',centroid_sources=29,matched_quality_targets=1)
    checkpoint='state-'+session+'.bin'
    assert query('request-'+session+'_step1.json') is None,'Session must be new'
    queued=False;finished=False
    try:
        if physical:
            deadline=time.monotonic()+args.wait_for_charging_seconds
            while True:
                raw,fields,charging=battery()
                if charging:break
                if time.monotonic()>=deadline:raise RuntimeError('Physical phone is not charging; no training queued')
                time.sleep(2)
            (args.output/'battery-before-training.txt').write_text(raw)
        else:
            call(['shell','dumpsys','battery','set','status','2']);call(['shell','dumpsys','battery','set','ac','1'])
            call(['shell','dumpsys','battery','set','level','99']);call(['shell','dumpsys','battery','set','level','100'])
        result['queued']=control('enqueue');queued=True
        call(['shell','input','keyevent','3']);call(['shell','input','keyevent','223'])
        seen=set();began=time.monotonic();hwm=0;last_sample=-10;last_status=0;last_step_progress=began
        while time.monotonic()-began<1500:
            query_state=subprocess.run(adb+['exec-out','run-as',PACKAGE,'cat','files/'+checkpoint],capture_output=True,timeout=10)
            value=query_state.stdout if query_state.returncode==0 else b''
            if physical and time.monotonic()-began-last_sample>=5:
                last_sample=time.monotonic()-began;raw,fields,charging=battery()
                thermal=call(['shell','dumpsys','thermalservice']).decode()
                with (args.output/'telemetry.jsonl').open('a') as stream:
                    stream.write(json.dumps(dict(elapsed_seconds=last_sample,battery=fields,charging=charging,thermalservice=thermal))+chr(10))
            if value[:4]==struct.pack('<I',0x32544d4c):
                step,_,_=decode(value)
                if step not in seen:
                    seen.add(step);last_step_progress=time.monotonic()
                    (args.output/f'step-{step:04d}.bin').write_bytes(value);event('full_quality_checkpoint',step=step)
                progress=query(f'progress-{session}_step{min(step+1,3)}.json')
                if progress and progress['phase']=='forward_backward':
                    proc=subprocess.run(adb+['shell','run-as',PACKAGE,'cat',f'/proc/{progress["pid"]}/status'],capture_output=True,timeout=10)
                    status=proc.stdout.decode()
                    memory=next((int(s.split()[1]) for s in status.splitlines() if s.startswith('VmHWM:')),0);hwm=max(hwm,memory)
                    if not (args.output/'power-during-training.txt').exists():(args.output/'power-during-training.txt').write_bytes(call(['shell','dumpsys','power']))
                if step==3:break
            # Normal observation is file-only so a status Activity cannot wake
            # the phone during a native update. Investigate after the worker limit.
            if time.monotonic()-last_step_progress>=480 and time.monotonic()-last_status>=30:
                last_status=time.monotonic();status=control('status')
                if any(r['state'] in ['FAILED','CANCELLED'] for r in status['work']):raise RuntimeError('Training work failed: '+json.dumps(status))
            time.sleep(1)
        else:raise TimeoutError('three full quality updates')
        final=value;assert seen=={0,1,2,3},seen
        result['queue_elapsed_seconds']=time.monotonic()-began;result['sampled_process_hwm_mib']=hwm/1024
        for _ in range(30):
            status=control('status')
            if len(status['work'])==3 and all(r['state']=='SUCCEEDED' for r in status['work']):break
            time.sleep(1)
        assert len(status['work'])==3 and all(r['state']=='SUCCEEDED' for r in status['work']),status
        result['final_work']=status
        finished=True
        names=call(['shell','run-as',PACKAGE,'ls','files']).decode().splitlines();updates=[];reports=[]
        for step in range(1,4):
            matches=[n for n in names if n.startswith(f'report-{session}_step{step}-') and n.endswith('.json')];assert len(matches)==1,matches
            raw=pull(matches[0]);(args.output/matches[0]).write_bytes(raw);report=json.loads(raw);reports.append(report)
            assert report['start_step']==step-1 and report['end_step']==step and report['input_kind']=='cached_full_quality_v1'
            update=report['updates'][0];q=update['quality_metrics'];assert q['voiced_count']>=3 and q['voiced_retention']>=.75
            updates.append(update)
            (args.output/f'gradient-{step}.f32').write_bytes(pull(f'{session}_step{step}-gradient-{step}.f32'))
        result['updates']=updates;result['update_reports']=reports
        import torch
        torch.set_num_threads(4);torch.set_num_interop_threads(2)
        ref=np.load(args.export_dir/'reference.npz');parameter=torch.tensor(ref['ttl']).requires_grad_();optimizer=torch.optim.Adam([parameter],lr=5e-6)
        errors=[]
        for step in range(1,4):
            parameter.grad=torch.tensor(np.fromfile(args.output/f'gradient-{step}.f32',dtype='<f4').reshape(1,50,256).copy())
            torch.nn.utils.clip_grad_norm_([parameter],5.);optimizer.step()
            with torch.no_grad():parameter.div_(parameter.norm(dim=-1,keepdim=True).clamp_min(1e-8))
            arrays=decode((args.output/f'step-{step:04d}.bin').read_bytes())[2];opt=optimizer.state[parameter]
            error={k:error_metrics(arrays[i],x) for i,(k,x) in enumerate([('ttl',parameter.detach().numpy()),('m',opt['exp_avg'].numpy()),('v',opt['exp_avg_sq'].numpy())])}
            assert error['ttl']['rms']<=1e-6 and error['m']['relative_l2']<=1e-5 and error['v']['relative_l2']<=1e-5,error
            errors.append(dict(step=step,errors=error))
        result['independent_adam_checks']=errors;save()
        no_op=launch('full_idempotent',session,1);assert no_op['already_committed'] and no_op['updates']==[] and pull(checkpoint)==final
        result['idempotent_retry']=no_op
        damaged=np.fromfile(dsdir/inputs[2]['file'],dtype='<f4');damaged[0]=np.nan;bad=damaged.astype('<f4').tobytes()
        push('invalid-quality.f32',bad);changed=json.loads(raw_manifest);spec=changed['samples'][0]['inputs'][2]
        spec.update(file='invalid-quality.f32',sha256=hashlib.sha256(bad).hexdigest());push('invalid-quality.json',json.dumps(changed).encode())
        invalid=launch('full_invalid_quality',session,0,'invalid-quality.json','verify')
        assert invalid['status']=='failed' and 'dataset feature value' in invalid['error'] and pull(checkpoint)==final,invalid
        result['nonfinite_target_rejected']=invalid;save()
        guards=json.loads((args.guards/'guards.json').read_text());rejections=[]
        try:
            for guard in guards['rows']:
                assert guard['finite_nonzero_gradient']
                call(['shell','am','force-stop',PACKAGE]);push('speaker-update.pte',args.guards/guard['file'])
                changed=json.loads(raw_manifest);changed['training_model_sha256']=guard['sha256'];name='guard-'+guard['id']+'.json'
                push(name,json.dumps(changed).encode());id='guard_'+guard['id']
                rejected=launch(id,id,1,name,'reset');assert rejected['status']=='failed' and 'lost voiced quality coverage' in rejected['error'],rejected
                state=pull('state-'+id+'.bin');step,_,arrays=decode(state)
                assert step==0 and np.array_equal(arrays[0],ref['ttl']) and not arrays[1:].any()
                (args.output/(id+'-state.bin')).write_bytes(state)
                rejections.append(dict(id=guard['id'],report=rejected,finite_native_gradient=True,checkpoint_remained_initial=True))
        finally:
            call(['shell','am','force-stop',PACKAGE]);push('speaker-update.pte',model)
        assert pull(checkpoint)==final
        result.update(status='three_full_quality_updates_and_guards_passed',invalid_native_output_checks=rejections,
            final_checkpoint_sha256=hashlib.sha256(final).hexdigest(),quality_acceptance_established=False)
        save();event('complete',status=result['status'])
    except Exception as error:
        result.update(status='failed',error=str(error))
        save()
        raise
    finally:
        if queued and not finished:control('cancel')
        if not physical:call(['shell','dumpsys','battery','reset'])
        else:
            (args.output/'battery-after-training.txt').write_bytes(call(['shell','dumpsys','battery']))
            (args.output/'thermal-after-training.txt').write_bytes(call(['shell','dumpsys','thermalservice']))
        call(['shell','input','keyevent','224'])


if __name__=='__main__':main()
