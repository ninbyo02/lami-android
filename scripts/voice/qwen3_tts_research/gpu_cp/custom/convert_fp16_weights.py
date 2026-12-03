import argparse,struct,json,hashlib
from pathlib import Path
import numpy as np
p=argparse.ArgumentParser(description='Audit optional FP16 storage conversion; FP32 arithmetic remains in the GPU kernel')
p.add_argument('--source',type=Path,required=True);p.add_argument('--manifest',type=Path,required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args()
m=json.loads(a.manifest.read_text());rows=[]
with a.source.open('rb') as f:source_sha=hashlib.file_digest(f,'sha256').hexdigest()
assert source_sha==m['sha256']
with a.source.open('rb') as src,a.output.open('xb') as dst:
 assert src.read(8)==b'LCPCL001';dst.write(b'LCPCF016')
 for block in m['blocks']:
  n=struct.unpack('<Q',src.read(8))[0];assert n==block['bytes'];data=src.read(n);assert len(data)==n
  assert hashlib.sha256(data).hexdigest()==block['sha256'];dst.write(struct.pack('<Q',n))
  if block['storage']=='bf16':
   f=(np.frombuffer(data,dtype='<u2').astype(np.uint32)<<16).view(np.float32);h=f.astype('<f2');rest=h.astype(np.float32)
   assert np.isfinite(rest).all()
   rows.append({'name':block['name'],'weights':int(f.size),'changed':int(np.count_nonzero(f!=rest)),'nonzero_to_zero':int(np.count_nonzero((f!=0)&(rest==0))),'max_abs':float(abs(f-rest).max())})
   data=h.tobytes()
  dst.write(data)
 assert not src.read(1)
report={'source_bf16_sha256':source_sha,'scope':'FP16 weight storage only, FP32 runtime arithmetic; not lossless for all tiny BF16 values','blocks':rows,'changed_total':sum(x['changed'] for x in rows),'zeroed_total':sum(x['nonzero_to_zero'] for x in rows)}
with a.output.open('rb') as f:report['sha256']=hashlib.file_digest(f,'sha256').hexdigest()
a.output.with_suffix('.audit.json').write_text(json.dumps(report,indent=2)+'\n');print(json.dumps({k:v for k,v in report.items() if k!='blocks'}))
