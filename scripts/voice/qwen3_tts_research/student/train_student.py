import argparse,json,time,copy,hashlib,random,unicodedata
from pathlib import Path
import numpy as np,torch
from torch import nn
import torch.nn.functional as F
from student_model import TailMLP,SmallResidualGRU,TailGRU
p=argparse.ArgumentParser();p.add_argument('--keep',type=int,default=4);p.add_argument('--epochs',type=int,default=160);p.add_argument('--width',type=int,default=256);p.add_argument('--kind',choices=['tail','gru','tailgru'],default='tail');p.add_argument('--device',default='cuda');p.add_argument('--output',default='student-tail4');p.add_argument('--evaluate-test',action='store_true');p.add_argument('--extra-train-root',type=Path);p.add_argument('--initial-checkpoint',type=Path);p.add_argument('--learning-rate',type=float,default=8e-4);p.add_argument('--patience',type=int,default=35);p.add_argument('--data-root',type=Path,required=True);a=p.parse_args()
r=a.data_root.resolve();out=r/a.output;out.mkdir(exist_ok=False);torch.set_num_threads(4)
torch.manual_seed(20261116);np.random.seed(20261116);random.seed(20261116)
manifest=json.loads((r/'corpus.json').read_text());sets={}
def norm(text):return ''.join(c for c in unicodedata.normalize('NFKC',text) if not c.isspace() and unicodedata.category(c)[0]!='P')
protected={norm(v['text']) for v in manifest['records'] if v['split']!='train'}|{norm(v) for v in ['こんにちは。ラミィがお手伝いします。','うん、わかったよ。少し待っていてね。','今日はいい天気だね。一緒にお散歩しよう。']}
extra_summary=None
for split in (['train','dev','test'] if a.evaluate_test else ['train','dev']):
 rows=[v for v in manifest['records'] if v['split']==split]
 locations=[(v,r/'teacher') for v in rows]
 if split=='train' and a.extra_train_root:
  extra_manifest=json.loads((a.extra_train_root/'corpus.json').read_text());extra=[{**v,'seed':None} for v in extra_manifest['records'] if v['split']=='train']
  assert not any(norm(v['text']) in protected for v in extra),'Extra corpus overlaps protected utterances'
  locations += [(v,a.extra_train_root/'teacher') for v in extra]
  extra_summary={'root':str(a.extra_train_root),'utterances':len(extra),'manifest_sha256':hashlib.sha256((a.extra_train_root/'corpus.json').read_bytes()).hexdigest(),'label_scope':'Originalapproved reference GT codecs, not samples from currentteacher; original445train split only'}
 loaded=[torch.load(directory/(v['id']+'.pt'),weights_only=False,map_location='cpu') for v,directory in locations]
 for (row,directory),d in zip(locations,loaded):
  assert all(d['metadata'][k]==row[k] for k in ['id','split','text','seed'])
  receipt=json.loads((directory/(row['id']+'.json')).read_text())
  assert receipt['trace_sha256']==hashlib.sha256((directory/(row['id']+'.pt')).read_bytes()).hexdigest()
  n=len(d['inputs']);assert d['inputs'].shape==(n,16,1024) and d['hidden'].shape==(n,15,1024) and d['logits'].shape==(n,15,2048) and d['residual_codes'].shape==(n,15)
  assert all(torch.isfinite(d[k]).all() for k in ['inputs','hidden','logits'])
 inp=torch.cat([d['inputs'] for d in loaded]);hid=torch.cat([d['hidden'] for d in loaded]);logs=torch.cat([d['logits'] for d in loaded]);codes=torch.cat([d['residual_codes'] for d in loaded])
 if a.kind=='tail':
  x=(inp[:,0],hid[:,a.keep-2],inp[:,a.keep]);target=logs[:,a.keep-1:];labels=codes[:,a.keep-1:]
 elif a.kind=='tailgru':x=(inp,hid);target=logs[:,a.keep-1:];labels=codes[:,a.keep-1:]
 else:x=(inp,);target=logs;labels=codes
 sets[split]={'x':tuple(v.to(a.device) for v in x),'target':target.to(a.device),'labels':labels.to(a.device),'utterance_ids':[d['metadata']['id'] for d in loaded],'frames':len(inp)}
model=(TailMLP(a.keep,a.width) if a.kind=='tail' else TailGRU(a.keep,a.width) if a.kind=='tailgru' else SmallResidualGRU(a.width)).to(a.device)
initial_provenance=None
if a.initial_checkpoint:
 initial=torch.load(a.initial_checkpoint,weights_only=False,map_location='cpu')
 assert initial['config']['kind']==a.kind and initial['config']['keep']==a.keep and initial['config']['width']==a.width
 model.load_state_dict(initial['model'],strict=True)
 initial_provenance={'path':str(a.initial_checkpoint),'sha256':hashlib.sha256(a.initial_checkpoint.read_bytes()).hexdigest(),'report':initial['report']}
opt=torch.optim.AdamW(model.parameters(),lr=a.learning_rate,weight_decay=1e-3)
def loss(logits,target,labels):
 scaled=target/.9; cutoff=scaled.topk(50,dim=-1).values[...,-1:]; teacher=scaled.masked_fill(scaled<cutoff,float('-inf')).softmax(-1)
 kl=F.kl_div((logits/.9).log_softmax(-1),teacher,reduction='none').sum(-1).mean()
 ce=F.cross_entropy(logits.flatten(0,1),labels.flatten())
 return kl+0.15*ce,kl,ce
@torch.no_grad()
def evaluate(split):
 ds=sets[split];totals=np.zeros(5);book_agree=None
 for i in range(0,ds['frames'],64):
  sl=slice(i,i+64);x=[v[sl] for v in ds['x']];t=ds['target'][sl];labels=ds['labels'][sl]
  logits=model(*x);_,kl,ce=loss(logits,t,labels);agree=(logits.argmax(-1)==t.argmax(-1)).float()
  sampleagree=(logits.argmax(-1)==labels).float().mean()
  raw_kl=F.kl_div(logits.log_softmax(-1),t.softmax(-1),reduction='none').sum(-1).mean()
  n=len(t);totals+=np.array([kl.item(),ce.item(),agree.mean().item(),sampleagree.item(),raw_kl.item()])*n
  value=agree.sum(0).cpu().numpy();book_agree=value if book_agree is None else book_agree+value
 return {'frames':ds['frames'],'utterance_ids':ds['utterance_ids'],'sampling_kl':totals[0]/ds['frames'],'raw_logit_kl':totals[4]/ds['frames'],'code_label_nll':totals[1]/ds['frames'],'teacher_top1_agreement':totals[2]/ds['frames'],'code_label_top1_agreement':totals[3]/ds['frames'],'teacher_top1_by_book':(book_agree/ds['frames']).tolist()}
start=time.monotonic();history=[];best=float('inf');best_epoch=-1;state=None
if initial_provenance:
 model.eval();initial_dev=evaluate('dev');best=initial_dev['sampling_kl'];state={k:v.detach().cpu().clone() for k,v in model.state_dict().items()};history.append({'epoch':-1,'dev':initial_dev,'role':'unaltered initial checkpoint is eligible for selection'})
for epoch in range(a.epochs):
 model.train();ds=sets['train'];perm=torch.randperm(ds['frames'],device=a.device)
 for ids in perm.split(64):
  opt.zero_grad(set_to_none=True);logits=model(*[v[ids] for v in ds['x']]);total,_,_=loss(logits,ds['target'][ids],ds['labels'][ids]);total.backward();nn.utils.clip_grad_norm_(model.parameters(),1.0);opt.step()
 if epoch%5==0 or epoch==a.epochs-1:
  model.eval();report={'epoch':epoch,'elapsed_seconds':time.monotonic()-start,'train':evaluate('train'),'dev':evaluate('dev')}
  history.append(report);print(json.dumps(report),flush=True)
  if report['dev']['sampling_kl']<best:
   best=report['dev']['sampling_kl'];best_epoch=epoch;state={k:v.detach().cpu().clone() for k,v in model.state_dict().items()}
  if epoch-best_epoch>=a.patience:break
assert state is not None
model.load_state_dict(state);model.eval()
report={'schema':1,'initial_checkpoint':initial_provenance,'learning_rate':a.learning_rate,'extra_training_corpus':extra_summary,'kind':a.kind,'keep_original_codebooks':a.keep if a.kind in ['tail','tailgru'] else 0,'width':a.width,'parameters':sum(v.numel() for v in model.parameters()),'selected_on':'dev top50/temperature0.9 target KL only; test never used for model selection','best_epoch':best_epoch,'epochs_completed':epoch+1,'train':evaluate('train'),'dev':evaluate('dev'),'test':evaluate('test') if a.evaluate_test else {'evaluated':False,'reason':'Reserved until architecture/checkpoint selection on dev'},'elapsed_seconds':time.monotonic()-start,'history':history,'scope':'Teacher-forced/offline pilot; not perceptual proof or closed-loop quality. Fresh utterance-disjoint train/dev/test; original3goldens excluded.'}
torch.save({'model':state,'config':vars(a),'report':{k:v for k,v in report.items() if k!='history'}},out/'student.pt')
report['checkpoint_sha256']=hashlib.sha256((out/'student.pt').read_bytes()).hexdigest()
(out/'report.json').write_text(json.dumps(report,indent=2)+'\n')
print(json.dumps({k:v for k,v in report.items() if k!='history'}),flush=True)
