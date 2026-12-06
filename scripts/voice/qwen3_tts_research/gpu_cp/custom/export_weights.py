import argparse,hashlib,json,struct
from pathlib import Path
import numpy as np
import torch
from safetensors import safe_open
p=argparse.ArgumentParser();p.add_argument('--checkpoint',type=Path,required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args()
torch.set_num_threads(2)
with a.checkpoint.open('rb') as f:sha=hashlib.file_digest(f,'sha256').hexdigest()
assert sha=='c569a8502034a7aa1c4524f83bd9f0923378a3347e325bccc87ec43f2a4744b9'
rows=[]
with safe_open(a.checkpoint,framework='pt',device='cpu') as reader,a.output.open('xb') as out:
 out.write(b'LCPCL001')
 def get(name):return reader.get_tensor('talker.code_predictor.model.'+name).float().contiguous()
 def block(name,t,bf16):
  if bf16:
   b=t.to(torch.bfloat16);assert torch.equal(t.view(torch.int32),b.float().view(torch.int32))
   data=b.view(torch.int16).numpy().view(np.uint16).astype('<u2',copy=False).tobytes()
  else:data=t.numpy().astype('<f4',copy=False).tobytes()
  offset=out.tell()+8;out.write(struct.pack('<Q',len(data)));out.write(data)
  rows.append({'name':name,'shape':list(t.shape),'storage':'bf16' if bf16 else 'fp32','offset':offset,'bytes':len(data),'sha256':hashlib.sha256(data).hexdigest()})
 for i in range(5):
  q='layers.'+str(i)+'.'
  block(q+'input_norm',get(q+'input_layernorm.weight'),False)
  block(q+'qkv',torch.cat([get(q+'self_attn.'+x+'_proj.weight') for x in ['q','k','v']]),True)
  for x in ['q','k']:block(q+x+'_norm',get(q+'self_attn.'+x+'_norm.weight'),False)
  block(q+'out',get(q+'self_attn.o_proj.weight'),True)
  block(q+'ffn_norm',get(q+'post_attention_layernorm.weight'),False)
  block(q+'gate_up',torch.stack([get(q+'mlp.gate_proj.weight'),get(q+'mlp.up_proj.weight')],dim=1),True)
  block(q+'down',get(q+'mlp.down_proj.weight'),True)
 block('norm',get('norm.weight'),False)
with a.output.open('rb') as f:outsha=hashlib.file_digest(f,'sha256').hexdigest()
report={'checkpoint':str(a.checkpoint),'checkpoint_sha256':sha,'output':str(a.output),'bytes':a.output.stat().st_size,'sha256':outsha,'weights_losslessly_represented':True,'blocks':rows}
a.output.with_suffix('.json').write_text(json.dumps(report,indent=2)+'\n');print(json.dumps({k:v for k,v in report.items() if k!='blocks'}))
