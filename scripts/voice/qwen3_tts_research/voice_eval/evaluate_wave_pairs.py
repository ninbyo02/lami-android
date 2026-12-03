#!/usr/bin/env python3
"""Portable CPU-only ECAPA/F0/local-ASR diagnostics of complete paired utterances.

Input JSON: {"records":[{"id":..., "variant":..., "text":..., "audio":...,
"sha256":..., "reference":{"path":..., "sha256":...}, "split":"dev|test"}]}.
No speech generation, GPU operation, default changes or automatic voice grading.
"""
import argparse,hashlib,importlib.metadata,json,math,os,re,sys,time,unicodedata
from pathlib import Path
if not __debug__:
 raise RuntimeError("Run without -O: input, hash and reserved-test validation must remain enabled")
import numpy as np
from scipy.signal import resample_poly
import soundfile as sf

def sha(path):return hashlib.sha256(Path(path).read_bytes()).hexdigest()
def write(path,data):
 tmp=path.with_suffix(path.suffix+'.tmp');tmp.write_text(json.dumps(data,ensure_ascii=False,indent=2)+'\n');tmp.replace(path)
def normalized(s):return ''.join(c for c in unicodedata.normalize('NFKC',s).lower() if not c.isspace() and not unicodedata.category(c).startswith(('P','Z')))
def edits(a,b):
 previous=list(range(len(b)+1))
 for i,x in enumerate(a,1):
  row=[i]
  for j,y in enumerate(b,1):row.append(min(row[-1]+1,previous[j]+1,previous[j-1]+(x!=y)))
  previous=row
 return previous[-1]
def cosine(a,b):
 a=np.asarray(a);b=np.asarray(b);norm=float(np.linalg.norm(a)*np.linalg.norm(b))
 assert norm>0 and np.isfinite(a).all() and np.isfinite(b).all()
 return float(np.clip(np.dot(a,b)/norm,-1,1))
def load16(path):
 y,sr=sf.read(path,dtype='float32');assert y.ndim==1 and len(y)>0 and np.isfinite(y).all()
 divisor=math.gcd(sr,16000);audio=resample_poly(y,16000//divisor,sr//divisor).astype(np.float32) if sr!=16000 else y
 return y,int(sr),audio
def pitch(y,sr,audio):
 import librosa
 f0,voiced,prob=librosa.pyin(audio,sr=16000,fmin=65,fmax=1000,frame_length=1024,hop_length=160)
 values=f0[np.asarray(voiced)&np.isfinite(f0)&(f0>0)]
 return {'duration_seconds':len(y)/sr,'sample_rate':sr,'samples':len(y),'peak':float(np.max(np.abs(y))),
  'clipped_fraction':float(np.mean(np.abs(y)>=.9995)),'voiced_fraction':float(np.mean(voiced)),
  'median_F0_hz':float(np.median(values)) if len(values)>=5 else None,
  'F0_semitone_quantiles':np.percentile(12*np.log2(values),np.arange(10,100,10)).tolist() if len(values)>=5 else None}
def verify_model(directory,manifest):
 files=manifest['files']
 for row in files:
  name=Path(row['name']);assert not name.is_absolute() and '..' not in name.parts
  assert sha(directory/name)==row['sha256'],'Model changed: '+str(name)
 return hashlib.sha256(json.dumps(files,sort_keys=True).encode()).hexdigest()
def main():
 p=argparse.ArgumentParser(description=__doc__);p.add_argument('--pairs',type=Path,required=True);p.add_argument('--output',type=Path,required=True)
 p.add_argument('--assets',type=Path,required=True,help='Pinned evaluation asset directory containing models/ecapa and asr-model-manifest.json')
 p.add_argument('--asr-model-dir',type=Path,help='Override original ASR manifestdirectory while retaining its files/hash checks')
 p.add_argument('--cache',type=Path,required=True);p.add_argument('--threads',type=int,default=2)
 p.add_argument('--allow-test',action='store_true',help='Only set after architecture selection on dev is complete')
 a=p.parse_args();assert a.threads>0;a.output.mkdir(parents=True,exist_ok=False)
 for path in (a.assets/'deps',a.assets/'asr_deps'):
  if path.is_dir():sys.path.insert(0,str(path))
 extra=os.environ.get('LAMI_EVAL_READONLY_OVERLAY')
 if extra:sys.path.append(extra)
 (a.output/'evaluator.source.py').write_text(Path(__file__).read_text())
 source=json.loads(a.pairs.read_text());rows=source['records'];assert rows
 assert all(isinstance(x.get(k),str) and x[k] and '/' not in x[k] for x in rows for k in ['id','variant']),'IDs and variants must be nonempty strings without slash'
 assert all(x['variant']!='reference' for x in rows),'reference is reserved for teacher keys'
 assert len({(x['id'],x['variant']) for x in rows})==len(rows)
 splits={x['split'] for x in rows};assert splits<={'dev','test'}
 assert a.allow_test or 'test' not in splits,'Test data remains reserved'
 variants=sorted({x['variant'] for x in rows});ids={x['id'] for x in rows}
 assert all({x['id'] for x in rows if x['variant']==v}==ids for v in variants),'Incomplete variant pairs'
 cases={};texts={}
 for row in rows:
  assert sha(row['audio'])==row['sha256'] and sha(row['reference']['path'])==row['reference']['sha256'],'Waveform hash differs'
  assert row['id'] not in texts or texts[row['id']]==row['text'],'Mixed text for oneid'
  texts[row['id']]=row['text']
  cases[row['id']+'/'+row['variant']]={'path':row['audio'],'sha256':row['sha256']}
  ref={'path':row['reference']['path'],'sha256':row['reference']['sha256']}
  assert row['id']+'/reference' not in cases or cases[row['id']+'/reference']==ref,'Mixed teacher references'
  cases[row['id']+'/reference']=ref
 import torch
 from speechbrain.inference.classifiers import EncoderClassifier
 torch.set_num_threads(a.threads)
 ecapa=a.assets/'models/ecapa';em=json.loads((ecapa/'manifest.json').read_text());eid=verify_model(ecapa,em)
 am=json.loads((a.assets/'asr-model-manifest.json').read_text());adir=a.asr_model_dir or Path(am['directory']);aid=verify_model(adir,am)
 config={'ecapa_assets':eid,'whisper_assets':aid,'torch':torch.__version__,'f0':'librosa.pyin16k_fmin65_fmax1000_frame1024_hop160',
  'asr':{'language':'ja','beam_size':1,'condition_on_previous_text':False,'vad_filter':False},
  'device':'cpu','threads':a.threads,'compute_type':'int8',
  'packages':{name:importlib.metadata.version(name) for name in ['librosa','speechbrain','faster-whisper','ctranslate2']}}
 cacheid=hashlib.sha256(json.dumps(config,sort_keys=True).encode()).hexdigest();cache=a.cache/cacheid;cache.mkdir(parents=True,exist_ok=True)
 encoder=EncoderClassifier.from_hparams(source=str(ecapa),savedir=str(a.output/'ecapa-loader'),overrides={'pretrained_path':str(ecapa)},run_opts={'device':'cpu'})
 records={}
 for key,case in cases.items():
  stored=cache/(case['sha256']+'.acoustic.json')
  if stored.exists(): record=json.loads(stored.read_text())
  else:
   y,sr,audio=load16(case['path'])
   with torch.inference_mode():embedding=encoder.encode_batch(torch.from_numpy(audio).unsqueeze(0),normalize=False).cpu().numpy().reshape(-1)
   assert embedding.shape==(192,) and np.isfinite(embedding).all()
   record={'source_sha256':case['sha256'],'embedding':embedding.tolist(),'acoustics':pitch(y,sr,audio)};write(stored,record)
  assert record['source_sha256']==case['sha256'];records[key]=record
  print(json.dumps({'stage':'acoustic','case':key}),flush=True)
 del encoder
 from faster_whisper import WhisperModel
 recognizer=WhisperModel(str(adir),device='cpu',compute_type='int8',cpu_threads=a.threads,num_workers=1,local_files_only=True)
 for key,case in cases.items():
  stored=cache/(case['sha256']+'.asr.json')
  if stored.exists():transcript=json.loads(stored.read_text())
  else:
   segments,info=recognizer.transcribe(case['path'],**config['asr'])
   transcript={'source_sha256':case['sha256'],'text':''.join(x.text for x in segments)};write(stored,transcript)
  assert transcript['source_sha256']==case['sha256'];records[key]['asr']=transcript['text']
  print(json.dumps({'stage':'ASR','case':key,'text':transcript['text']},ensure_ascii=False),flush=True)
 results=[]
 for row in rows:
  c=records[row['id']+'/'+row['variant']];r=records[row['id']+'/reference'];ca=c['acoustics'];ra=r['acoustics']
  f0=None if ca['median_F0_hz'] is None or ra['median_F0_hz'] is None else abs(12*math.log2(ca['median_F0_hz']/ra['median_F0_hz']))
  fq=None if ca['F0_semitone_quantiles'] is None or ra['F0_semitone_quantiles'] is None else float(np.mean(np.abs(np.array(ca['F0_semitone_quantiles'])-ra['F0_semitone_quantiles'])))
  expected=normalized(row['text']);actual=normalized(c['asr']);reference=normalized(r['asr'])
  flags=[]
  synthesis=row.get('source_scope',{})
  if synthesis.get('student',{}).get('eos_reached') is False:flags.append('synthesis_EOS_not_reached')
  if reference and len(actual)/len(reference)<.5:flags.append('ASR_much_shorter_than_teacher')
  if reference and len(actual)/len(reference)>1.8:flags.append('ASR_much_longer_than_teacher')
  if re.search(r'(.{2,12})\1\1',actual) and not re.search(r'(.{2,12})\1\1',reference):flags.append('new_ASR_repetition')
  results.append({'id':row['id'],'split':row['split'],'variant':row['variant'],'text':row['text'],
   'paired_ECAPA_cosine':cosine(c['embedding'],r['embedding']),'abs_median_F0_error_semitones':f0,
   'F0_distribution_error_semitones':fq,'duration_ratio':ca['duration_seconds']/ra['duration_seconds'],
   'source_synthesis':synthesis,'candidate_acoustics':ca,'reference_acoustics':ra,'candidate_ASR':c['asr'],'reference_ASR':r['asr'],
   'ASR_vs_text_character_distance':edits(expected,actual)/max(1,len(expected)),
   'teacher_ASR_vs_text_character_distance':edits(expected,reference)/max(1,len(expected)),
   'ASR_vs_teacher_hypothesis_distance':edits(reference,actual)/max(1,len(reference)),'review_flags':flags})
 summary={}
 for v in variants:
  selected=[x for x in results if x['variant']==v]
  summary[v]={'cases':len(selected)}
  for key in ['paired_ECAPA_cosine','abs_median_F0_error_semitones','F0_distribution_error_semitones','duration_ratio','ASR_vs_text_character_distance','ASR_vs_teacher_hypothesis_distance']:
   available=[x[key] for x in selected if x[key] is not None]
   summary[v]['mean_'+key]=float(np.mean(available)) if available else None
  summary[v]['review_flags']={x['id']:x['review_flags'] for x in selected if x['review_flags']}
 output={'summary':summary,'results':results,'configuration':config,'input_manifest_sha256':sha(a.pairs),
  'input_scope':source.get('scope'),'voice_quality_claim':False,'human_listening':'not_performed',
  'limits':['ECAPA/F0/ASR are diagnosticproxies, not identity/cuteness certification.',
    'ASR hypotheses are not groundtruth; pairedteacher usesidenticalrecognizer.',
    'Wholewaves arecompared without shifting/trimming/duration matching; onlyanalysisresampling16k.',
    'Teacher andcandidate synthesis backend/termination evidence belongs toinputmanifest.']}
 write(a.output/'report.json',output);print(json.dumps(summary),flush=True)
if __name__=='__main__':main()
