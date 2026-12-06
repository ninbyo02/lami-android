import argparse,json,hashlib
from pathlib import Path
import torch,numpy as np
from safetensors import safe_open
p=argparse.ArgumentParser();p.add_argument('--data-root',type=Path,required=True);p.add_argument('--teacher-weights',type=Path,required=True);a=p.parse_args()
r=a.data_root.resolve()
ck=a.teacher_weights.resolve()
with safe_open(ck,framework='pt') as f: table=f.get_tensor('talker.model.codec_embedding.weight').float()[:2048].numpy()
lookup={row.tobytes():i for i,row in enumerate(table)}
assert len(lookup)==2048
records=[]
for path in sorted((r/'teacher').glob('*.pt')):
 d=torch.load(path,map_location='cpu',weights_only=False)
 semantic=np.array([lookup[row.numpy().tobytes()] for row in d['inputs'][:,1]],dtype=np.int64)
 codes=np.concatenate((semantic[:,None],d['residual_codes'].numpy()),axis=1)
 assert codes.shape[1]==16 and codes.min()>=0 and codes.max()<2048
 dest=path.with_suffix('.codes.npy');np.save(dest,codes,allow_pickle=False)
 records.append({'id':path.stem,'split':d['metadata']['split'],'frames':len(codes),'sha256':hashlib.sha256(dest.read_bytes()).hexdigest()})
(r/'code-manifest.json').write_text(json.dumps({'method':'Exact byte-identity lookup of each generated semantic embedding in originalteacher table; residualcodes directly recorded','records':records},indent=2)+'\n')
print(json.dumps({'files':len(records),'frames':sum(v['frames'] for v in records)}))
