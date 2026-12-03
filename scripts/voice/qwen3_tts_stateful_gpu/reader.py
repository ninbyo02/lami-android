"""Read selected safetensors ranges without mapping the full checkpoint."""
import json,struct,math
from pathlib import Path
import torch as T
class Slice:
 def __init__(self,reader,key):self.r=reader;self.key=key
 def __getitem__(self,s):
  assert isinstance(s,slice) and s.step is None
  return self.r.tensor(self.key,s.start,s.stop)
class Reader:
 def __init__(self,path):
  self.f=Path(path).open('rb');n=struct.unpack('<Q',self.f.read(8))[0];self.header=json.loads(self.f.read(n));self.base=n+8
 def keys(self):return [k for k in self.header if k!='__metadata__']
 def get_slice(self,k):return Slice(self,k)
 def get_tensor(self,k):return self.tensor(k)
 def tensor(self,k,start=None,stop=None):
  m=self.header[k];shape=m['shape'];dtype={'BF16':T.bfloat16,'F32':T.float32}[m['dtype']];width=2 if m['dtype']=='BF16' else 4;a,b=m['data_offsets']
  if start is not None:
   assert 0<=start<stop<=shape[0];row=math.prod(shape[1:])*width;b=a+stop*row;a+=start*row;shape=[stop-start]+shape[1:]
  self.f.seek(self.base+a);data=bytearray(self.f.read(b-a));assert len(data)==b-a;return T.frombuffer(data,dtype=dtype).reshape(shape)
