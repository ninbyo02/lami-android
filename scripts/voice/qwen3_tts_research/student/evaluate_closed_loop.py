import argparse,json,time,hashlib,statistics,os
from pathlib import Path
os.environ.setdefault('HF_HUB_OFFLINE','1');os.environ.setdefault('TRANSFORMERS_OFFLINE','1')
import torch,numpy as np,soundfile as sf
from qwen_tts import Qwen3TTSModel
from student_model import TailMLP,TailGRU
p=argparse.ArgumentParser();p.add_argument('--checkpoint',type=Path,required=True);p.add_argument('--output',type=Path,required=True);p.add_argument('--split',choices=['dev','test'],default='dev');p.add_argument('--limit',type=int,default=4);p.add_argument('--start-index',type=int,default=0);p.add_argument('--data-root',type=Path,required=True);p.add_argument('--teacher-model',type=Path,required=True);a=p.parse_args();assert a.start_index>=0 and a.limit>0
r=a.data_root.resolve();a.output.mkdir(exist_ok=False);torch.set_num_threads(4)
state=torch.load(a.checkpoint,map_location='cpu',weights_only=False);cfg=state['config'];keep=cfg['keep']
student=(TailGRU(keep,cfg['width']) if cfg['kind']=='tailgru' else TailMLP(keep,cfg['width'])).eval().to('cuda');student.load_state_dict(state['model']);student.requires_grad_(False)
q=Qwen3TTSModel.from_pretrained(str(a.teacher_model),device_map='cuda:0',dtype=torch.float32,attn_implementation='eager')
cp=q.model.talker.code_predictor;original_cp=cp.generate;original_talker=q.model.talker.generate
route='teacher';cp_times=[];records=[];termination={}
def talker_capture(*args,**kwargs):
 result=original_talker(*args,**kwargs)
 seq=result.sequences[0].detach().cpu()
 termination.clear();termination.update(last_token=int(seq[-1]),eos_reached=int(seq[-1])==2150,sequence_tokens=len(seq),max_new_tokens=kwargs.get('max_new_tokens'))
 codes=torch.stack([h[-1] for h in result.hidden_states if h[-1] is not None],dim=1)[0].detach().cpu()
 termination['codes']=codes
 return result
q.model.talker.generate=talker_capture
def prefix_or_teacher(*args,**kwargs):
 torch.cuda.synchronize();t=time.perf_counter()
 if route=='teacher':out=original_cp(*args,**kwargs)
 else:
  initial=kwargs['inputs_embeds'];kwargs['max_new_tokens']=keep-1;kwargs['output_hidden_states']=True
  out=original_cp(*args,**kwargs)
  assert out.sequences.shape==(1,keep-1)
  cp_hidden=out.hidden_states[-1][-1][:,-1,:]
  last_embedding=cp.get_input_embeddings()[keep-2](out.sequences[:,-1])
  tails=[]
  if cfg['kind']=='tailgru': state=student.init_state(initial[:,0],cp_hidden,last_embedding)
  else: logits=student(initial[:,0],cp_hidden,last_embedding)[0]
  for book in range(16-keep):
   if cfg['kind']=='tailgru':
    prediction,state=student.step(state,last_embedding,book);book_logits=prediction[0]
   else: book_logits=logits[book]
   scaled=book_logits/.9;threshold=scaled.topk(50).values[-1]
   probs=scaled.masked_fill(scaled<threshold,float('-inf')).softmax(-1)
   sampled=torch.multinomial(probs.unsqueeze(0),num_samples=1)[0];tails.append(sampled)
   if cfg['kind']=='tailgru' and book<15-keep: last_embedding=cp.get_input_embeddings()[keep+book-1](sampled)
  out.sequences=torch.cat((out.sequences,torch.stack(tails).reshape(1,-1)),dim=1)
  assert out.sequences.shape==(1,15)
 torch.cuda.synchronize();cp_times.append((time.perf_counter()-t)*1000)
 return out
cp.generate=prefix_or_teacher
rows=[v for v in json.loads((r/'corpus.json').read_text())['records'] if v['split']==a.split][a.start_index:a.start_index+a.limit]
for row in rows:
 case={}
 for route in ['teacher','student']:
  cp_times.clear();torch.manual_seed(row['seed']);t=time.perf_counter()
  wavs,sr=q.generate_custom_voice(text=row['text'],speaker='lami_cute',language='Japanese',non_streaming_mode=True,max_new_tokens=128,do_sample=True,top_k=50,top_p=1.0,temperature=.9,repetition_penalty=1.05,subtalker_dosample=True,subtalker_top_k=50,subtalker_top_p=1.0,subtalker_temperature=.9)
  elapsed=time.perf_counter()-t;codes=termination.pop('codes').numpy();wave=np.asarray(wavs[0])
  assert codes.ndim==2 and codes.shape[1]==16 and np.isfinite(wave).all()
  file=a.output/(row['id']+'-'+route+'.wav');sf.write(file,wave,sr,subtype='PCM_16');np.save(file.with_suffix('.codes.npy'),codes,allow_pickle=False)
  report={'wav':str(file),'codes':str(file.with_suffix('.codes.npy')),'frames':len(codes),'samples':len(wave),'sample_rate':sr,'audio_seconds':len(wave)/sr,'generation_seconds':elapsed,'generation_rtf':elapsed/(len(wave)/sr),'cp_call_count':len(cp_times),'cp_total_ms':sum(cp_times),'cp_median_ms':statistics.median(cp_times),'cp_median_ms_excluding_first':statistics.median(cp_times[1:]),'peak':float(np.max(np.abs(wave))),'rms':float(np.sqrt(np.mean(wave**2))),'clip_samples':int(np.sum(np.abs(wave)>=1.0)),**termination}
  case[route]=report;print(json.dumps({'id':row['id'],'route':route,**report}),flush=True)
 teacher=np.load(case['teacher']['codes']);candidate=np.load(case['student']['codes'])
 assert np.array_equal(teacher[0,:keep],candidate[0,:keep]),'First-frame exact keptprefix differed; sampler/context bug'
 records.append({'id':row['id'],'text':row['text'],'seed':row['seed'],'split':a.split,'first_frame_kept_prefix_equal':True,'teacher':case['teacher'],'student':case['student']})
 report={'schema':1,'kind':cfg['kind'],'keep_original_codebooks':keep,'checkpoint':str(a.checkpoint),'checkpoint_sha256':hashlib.sha256(a.checkpoint.read_bytes()).hexdigest(),'scope':'Full closed-loop Talker feedback; same original FP32 PyTorch LAMI teacher and shared Torch RNG/top50/temp0.9. CPU/Android speed not measured. EOS directly observed. No human listening or voice-quality pass implied.','sampling_call_shape':'Each book uses 1x2048 torch.multinomial, includingstudenttails; exactly15book draws/frame retained','cases':records}
 (a.output/'report.json').write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n')
