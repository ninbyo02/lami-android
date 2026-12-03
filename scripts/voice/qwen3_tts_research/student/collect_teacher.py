import argparse,json,time,hashlib,os,sys
from pathlib import Path
os.environ.setdefault('HF_HUB_OFFLINE','1')
os.environ.setdefault('TRANSFORMERS_OFFLINE','1')
import numpy as np,torch,soundfile as sf
from qwen_tts import Qwen3TTSModel
p=argparse.ArgumentParser();p.add_argument('--limit',type=int,default=0);p.add_argument('--eval-first',action='store_true');p.add_argument('--data-root',type=Path,required=True);p.add_argument('--teacher-model',type=Path,required=True);a=p.parse_args()
r=a.data_root.resolve(); data=json.loads((r/'corpus.json').read_text())['records']
if a.eval_first: data=sorted(data,key=lambda row: {'dev':0,'test':1,'train':2}[row['split']])
ck=a.teacher_model.resolve()
out=r/'teacher';out.mkdir(exist_ok=True)
torch.set_num_threads(4)
started=time.monotonic();q=Qwen3TTSModel.from_pretrained(str(ck),device_map='cuda:0',dtype=torch.float32,attn_implementation='eager')
cp=q.model.talker.code_predictor
original=cp.generate
frames=[];step=[]
def hook(module,args,kwargs,output):
 step.append((output.logits[0,-1].detach().float().cpu(),output.hidden_states[-1][0,-1].detach().float().cpu()))
handle=cp.register_forward_hook(hook,with_kwargs=True)
def capture(*args,**kwargs):
 initial=kwargs['inputs_embeds'].detach().float().cpu()[0]
 step.clear();kwargs['output_hidden_states']=True
 output=original(*args,**kwargs)
 codes=output.sequences[0].detach().cpu()
 assert len(step)==15 and codes.shape==(15,), (len(step),codes.shape)
 inputs=[initial[0],initial[1]]
 for i in range(14):inputs.append(cp.get_input_embeddings()[i](codes[i:i+1].to(cp.device))[0].detach().float().cpu())
 frames.append({'inputs':torch.stack(inputs),'hidden':torch.stack([h for l,h in step]),'logits':torch.stack([l for l,h in step]),'residual_codes':codes})
 return output
cp.generate=capture
print(json.dumps({'loaded_seconds':time.monotonic()-started,'torch':torch.__version__,'gpu':torch.cuda.get_device_name(0),'free_vram':torch.cuda.mem_get_info()}),flush=True)
done=0
for row in data:
 dest=out/(row['id']+'.pt')
 if dest.exists():
  previous=torch.load(dest,weights_only=False,map_location='cpu')
  assert all(previous['metadata'][k]==row[k] for k in ['id','text','split','seed'])
  receipt=json.loads(dest.with_suffix('.json').read_text());assert hashlib.sha256(dest.read_bytes()).hexdigest()==receipt['trace_sha256']
  continue
 frames.clear();torch.manual_seed(row['seed']);t=time.monotonic()
 wavs,sr=q.generate_custom_voice(text=row['text'],language='Japanese',speaker='lami_cute',non_streaming_mode=True,max_new_tokens=128,do_sample=True,top_k=50,top_p=1.0,temperature=.9,repetition_penalty=1.05,subtalker_dosample=True,subtalker_top_k=50,subtalker_top_p=1.0,subtalker_temperature=.9)
 assert 2<len(frames)<128, ('generation length',len(frames))
 trace={key:torch.stack([f[key] for f in frames]) for key in frames[0]}
 assert all(torch.isfinite(v).all() for k,v in trace.items() if v.is_floating_point())
 trace['metadata']={**row,'checkpoint':str(ck),'teacher_kind':'LAMI0.6B float32 PyTorch; not quantized Android Talker','sample_rate':sr,'generation_seconds':time.monotonic()-t,'torch':torch.__version__,'trace_scope':'CP full16 input embeddings,15 hidden/logits and sampled residualcodes per generated frame'}
 temporary=dest.with_suffix('.partial.pt');torch.save(trace,temporary);temporary.replace(dest)
 sf.write(out/(row['id']+'.wav'),wavs[0],sr,subtype='PCM_16')
 report={**trace['metadata'],'frames':len(frames),'audio_seconds':len(wavs[0])/sr,'trace_sha256':hashlib.sha256(dest.read_bytes()).hexdigest()}
 (out/(row['id']+'.json')).write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n')
 print(json.dumps({k:v for k,v in report.items() if k!='text'},ensure_ascii=False),flush=True)
 done+=1
 if a.limit and done>=a.limit:break
handle.remove()
print(json.dumps({'completed_now':done,'elapsed_seconds':time.monotonic()-started}),flush=True)
