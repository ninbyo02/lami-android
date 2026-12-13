#!/usr/bin/env python3
"""Replay captured real forward/dX tiles through the existing SM8750 verifier.

Only standalone numeric runners under /data/local/tmp are used. This does not
install/start/stop LAMI, play audio, or change a voice. Timing is a cold runner
over ADB, not the latency of a resident training backend.
"""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import sys


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--ozaki-root',type=Path,default=Path('/home/sato/project/ozaki-accuracy-worktrees/sm8750-verified-20261114'))
    parser.add_argument('--fixtures',type=Path,required=True,help='comparison-gradient-path directory')
    parser.add_argument('--build-dir',type=Path,required=True)
    parser.add_argument('--device',required=True,help='already connected ADB serial; no automatic connections')
    parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args()
    requests=sorted(args.fixtures.glob('*/device-requests/*.json'))
    if not requests:
        parser.error('No captured forward/dX fixtures')
    devices=subprocess.run(['adb','devices'],capture_output=True,text=True,check=True).stdout.splitlines()
    if f'{args.device}\tdevice' not in devices:
        parser.exit(2,'The requested ADB device is not connected; no runner was started.\n')
    args.output.mkdir(parents=True,exist_ok=False)
    result={'schema':1,'scope':'physical SM8750 GPU; cold ADB runner; host exact verification',
            'resident_training_performance_measured':False,'fixtures':[]}
    failed=False
    for request in requests:
        command=[sys.executable,str(args.ozaki_root/'scripts/run_sm8750_verified_gemm.py'),
                 '--device',args.device,'--backend','gpu','--build-dir',str(args.build_dir),'--input',str(request)]
        run=subprocess.run(command,capture_output=True,text=True,timeout=180,check=False)
        name=request.parent.parent.name+'-'+request.stem
        (args.output/(name+'.stdout.json')).write_text(run.stdout)
        (args.output/(name+'.stderr.txt')).write_text(run.stderr)
        try:
            record=json.loads(run.stdout)
        except ValueError:
            record={'status':'runner_failed','detail':run.stderr[-1000:]}
        failed |= run.returncode!=0 or record.get('status')!='verified'
        item={'fixture':str(request),'fixture_file_sha256':hashlib.sha256(request.read_bytes()).hexdigest(),
              **{key:value for key,value in record.items() if key!='values_bits'}}
        result['fixtures'].append(item)
        (args.output/'summary.json').write_text(json.dumps(result,indent=2,allow_nan=False)+'\n')
        print(json.dumps({'fixture':name,'status':record.get('status')}),flush=True)
    result['all_verified']=not failed
    (args.output/'summary.json').write_text(json.dumps(result,indent=2,allow_nan=False)+'\n')
    return int(failed)


if __name__=='__main__':
    raise SystemExit(main())
