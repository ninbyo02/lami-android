#!/usr/bin/env python3
"""Prepare bounded real-frame replay inputs from explicitly supplied captures."""
import argparse,hashlib,json
from pathlib import Path
import numpy as np
p=argparse.ArgumentParser(description=__doc__)
p.add_argument('--captures',type=Path,nargs='+',required=True)
p.add_argument('--bundle',type=Path,required=True,help='Pinned voice-text-bundle.json and head files')
p.add_argument('--output',type=Path,required=True)
a=p.parse_args();a.output.mkdir(parents=True,exist_ok=False)
def sha(path):
 with path.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
config=json.loads((a.bundle/'voice-text-bundle.json').read_text())
rows=[];packed=[];expected=[];manifests=[]
for directory in a.captures:
 m=json.loads((directory/'manifest.json').read_text());records=m['records']
 if len(records)%16:raise ValueError('Capture does not contain complete16-position frames')
 groups=[records[i:i+16] for i in range(0,len(records),16)]
 if not groups:raise ValueError('Empty capture')
 chosen=sorted(set([0,len(groups)//2,len(groups)-1]))
 manifests.append({'subset':directory.name,'manifest_sha256':sha(directory/'manifest.json'),'selected_frame_indices':chosen,'total_frames':len(groups)})
 for index in chosen:
  group=groups[index]
  if [x['position'] for x in group]!=list(range(16)):raise ValueError('Invalid frame position order')
  frame=[]
  for item in group:
   file=directory/item['file']
   if file.resolve().parent!=directory.resolve():raise ValueError('Unexpected capture path')
   if sha(file)!=item['sha256']:raise ValueError('Capture hash mismatch')
   with np.load(file,allow_pickle=False) as f:
    hidden=f['embeddings'].reshape(1024)
    if not np.isfinite(hidden).all():raise ValueError('Nonfinite input')
    packed.append(np.concatenate([hidden,np.asarray(config['rope_cos'][item['position']],np.float32),np.asarray(config['rope_sin'][item['position']],np.float32)]))
    expected.append(f['executorch_hidden'].reshape(1024))
   row={k:item.get(k) for k in ['file','case','frame','position','selected_head','sampling_draw','selected_code','sha256']}
   row['subset']=directory.name;row['head_sha256']=m['sha256'].get('cp.head.'+str(item['selected_head'])+'.f32')
   if item['selected_head'] is not None and sha(a.bundle/('cp.head.'+str(item['selected_head'])+'.f32'))!=row['head_sha256']:raise ValueError('Head hash mismatch')
   frame.append(row)
  rows.append(frame)
np.asarray(packed,dtype='<f4').tofile(a.output/'inputs.f32')
np.asarray(expected,dtype='<f4').tofile(a.output/'expected-hidden.f32')
report={'scope':'Real captured embeddings with recurrent candidate KV; teacher-forced embedding replay, not closed-loop speech generation','frames':len(rows),'steps':len(packed),'inputs_sha256':sha(a.output/'inputs.f32'),'expected_hidden_sha256':sha(a.output/'expected-hidden.f32'),'manifests':manifests,'rows':rows}
(a.output/'manifest.json').write_text(json.dumps(report,indent=2)+'\n')
print(json.dumps({k:v for k,v in report.items() if k!='rows'}))
