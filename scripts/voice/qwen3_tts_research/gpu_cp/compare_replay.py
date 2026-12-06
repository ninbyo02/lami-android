#!/usr/bin/env python3
"""Compare explicit full-frame outputs with hidden references and recorded sampler draws."""
import argparse,hashlib,json,math
from pathlib import Path
import numpy as np
def selected_code(weights,hidden,draw):
 logits=np.cumsum(weights*hidden.reshape(1,-1),axis=1,dtype=np.float32)[:,-1]
 ranked=sorted(range(logits.size),key=lambda token:(-float(logits[token]),token))[:50]
 peak=float(logits[ranked[0]])/0.9
 scores=[math.exp(float(logits[token])/0.9-peak) for token in ranked]
 target=draw*sum(scores);cumulative=0.0
 for token,score in zip(ranked,scores,strict=True):
  cumulative+=score
  if target<cumulative:return token
 return ranked[-1]
p=argparse.ArgumentParser(description=__doc__);p.add_argument('candidate',type=Path)
p.add_argument('--fixture-dir',type=Path,required=True);p.add_argument('--head-dir',type=Path,required=True)
p.add_argument('--kv',type=Path);p.add_argument('--report',type=Path,required=True);p.add_argument('--frames',type=int)
a=p.parse_args();m=json.loads((a.fixture_dir/'manifest.json').read_text())
actual=np.fromfile(a.candidate,dtype='<f4').reshape(-1,1024)
reference=a.fixture_dir/'expected-hidden.f32'
with reference.open('rb') as f:
 if hashlib.file_digest(f,'sha256').hexdigest()!=m['expected_hidden_sha256']:raise ValueError('Reference hash mismatch')
expected=np.fromfile(reference,dtype='<f4').reshape(-1,1024)
if a.frames:
 if not 0<a.frames<=m['frames']:raise ValueError('Invalid frame count')
 m['frames']=a.frames;m['steps']=a.frames*16;m['rows']=m['rows'][:a.frames];expected=expected[:a.frames*16]
if actual.shape!=expected.shape or not np.isfinite(actual).all():raise ValueError('Invalid candidate hidden')
diff=actual.astype(np.float64)-expected;rel=np.linalg.norm(diff,axis=1)/np.maximum(np.linalg.norm(expected.astype(np.float64),axis=1),1e-30)
heads={};comparisons=0;mismatches=[]
for i,item in enumerate([x for group in m['rows'] for x in group]):
 if item['selected_head'] is None:continue
 index=item['selected_head']
 if index not in heads:
  file=a.head_dir/('cp.head.'+str(index)+'.f32')
  with file.open('rb') as f:
   if hashlib.file_digest(f,'sha256').hexdigest()!=item['head_sha256']:raise ValueError('Head hash mismatch')
  heads[index]=np.memmap(file,dtype='<f4',mode='r',shape=(2048,1024))
 chosen=selected_code(heads[index],actual[i],item['sampling_draw'])
 reference_code=selected_code(heads[index],expected[i],item['sampling_draw'])
 if reference_code!=item['selected_code']:raise ValueError('Recorded reference sampler mismatch')
 comparisons+=1
 if chosen!=reference_code:mismatches.append({'index':i,'expected':reference_code,'candidate':chosen})
rows=[]
for frame in range(m['frames']):
 sl=slice(frame*16,(frame+1)*16);rows.append({'frame':frame,'max_abs_hidden':float(abs(diff[sl]).max()),'max_relative_l2':float(rel[sl].max())})
report={'scope':m['scope'],'candidate_file':a.candidate.name,'frames':m['frames'],'steps':m['steps'],'max_abs_hidden':float(abs(diff).max()),'max_relative_l2':float(rel.max()),'same_draw_code_comparisons':comparisons,'same_draw_code_mismatches':mismatches,'rows':rows}
if a.kv:
 kv=np.fromfile(a.kv,dtype='<f4').reshape(m['frames'],10,8,32,128)
 report['unused_cache_max_abs']=float(abs(kv[:,:,:,16:,:]).max());report['cache_finite']=bool(np.isfinite(kv).all())
report['preliminary_pass']=len(mismatches)==0 and report['max_relative_l2']<1e-3 and report.get('unused_cache_max_abs',0)==0 and report.get('cache_finite',True)
a.report.parent.mkdir(parents=True,exist_ok=True);a.report.write_text(json.dumps(report,indent=2)+'\n')
print(json.dumps({k:v for k,v in report.items() if k!='rows'}))
raise SystemExit(0 if report['preliminary_pass'] else 1)
