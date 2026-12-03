import argparse,json,time,os
from pathlib import Path
os.environ.setdefault('HF_HUB_OFFLINE','1');os.environ.setdefault('TRANSFORMERS_OFFLINE','1')
import torch,numpy as np,soundfile as sf
from qwen_tts import Qwen3TTSModel
p=argparse.ArgumentParser();p.add_argument('--baseline-report',type=Path,required=True);p.add_argument('--teacher-model',type=Path,required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args()
out=a.output;out.mkdir(exist_ok=False)
torch.set_num_threads(4)
q=Qwen3TTSModel.from_pretrained(str(a.teacher_model),device_map='cuda:0',dtype=torch.float32,attn_implementation='eager')
original=q.model.talker.generate;terminal={}
def hook(*args,**kwargs):
 result=original(*args,**kwargs);last=int(result.sequences[0,-1])
 terminal.clear();terminal.update(last_token=last,eos_reached=last==2150,sequence_tokens=int(result.sequences.shape[1]),max_new_tokens=128)
 return result
q.model.talker.generate=hook
baseline=json.loads(a.baseline_report.read_text());cases=[]
for row in baseline['cases'][:2]:
 torch.manual_seed(row['seed']+1);started=time.perf_counter()
 wavs,sr=q.generate_custom_voice(text=row['text'],speaker='lami_cute',language='Japanese',non_streaming_mode=True,max_new_tokens=128,do_sample=True,top_k=50,top_p=1.,temperature=.9,repetition_penalty=1.05,subtalker_dosample=True,subtalker_top_k=50,subtalker_top_p=1.,subtalker_temperature=.9)
 wav=np.asarray(wavs[0]);path=out/(row['id']+'-seed-plus1.wav');sf.write(path,wav,sr,subtype='PCM_16')
 result={'wav':str(path),'sample_rate':sr,'samples':len(wav),'audio_seconds':len(wav)/sr,'generation_seconds':time.perf_counter()-started,'seed':row['seed']+1,**terminal}
 cases.append({'id':row['id'],'text':row['text'],'seed':row['seed'],'split':'dev','teacher':row['teacher'],'student':result})
 report={'kind':'same_model_seed_variation_control','scope':'Original unchanged LAMI 0.6B FP32 teacher with seed+1 versus original seed; descriptive natural variation on two dev utterances, not a quality pass threshold','cases':cases}
 (out/'report.json').write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n');print(json.dumps({'id':row['id'],**result}),flush=True)
