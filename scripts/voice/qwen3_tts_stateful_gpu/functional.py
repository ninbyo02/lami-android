"""Functional state I/O, original Qwen codec equations (Apache-2.0 upstream).
No training, token sampling, librosa, Transformers, safetensors package or GPU.
"""
from pathlib import Path
import json,math
import torch as T
from torch import nn
from torch.nn import functional as F
from reader import Reader
from common import verify_checkpoint
SHAPES=Path(__file__).resolve().with_name('state_shapes.json')
class Decoder(nn.Module):
 def __init__(self, checkpoint):
  super().__init__();meta=json.loads(SHAPES.read_text());self.hist_shapes=meta['conv_shapes'];self.tail_shapes=meta['transpose_shapes'];self.hist_map={};self.tail_map={}
  for shapes,target in [(self.hist_shapes,self.hist_map),(self.tail_shapes,self.tail_map)]:
   off=0
   for name,shape in shapes.items():n=math.prod(shape);target[name]=(off,n,shape);off+=n
  r=Reader(verify_checkpoint(checkpoint));self.names={}
  for key in r.keys():
   if key.startswith('decoder.'):
    name=key.removeprefix('decoder.');safe=name.replace('.','__');self.register_buffer(safe,r.get_tensor(key));self.names[name]=safe
  r.f.close()
  # Immutable, original F32 division, cached once. No learned-weight change.
  for kind,n in [('first',1),('rest',15)]:
   for j in range(n):
    p=f'quantizer.rvq_{kind}.vq.layers.{j}._codebook.';self.register_buffer(f'table_{kind}_{j}',self.w(p+'embedding_sum')/self.w(p+'cluster_usage').clamp(min=1e-5)[:,None])
  inv=1/(10000**(T.arange(0,64,2,dtype=T.float32)/64));freq=T.arange(128,dtype=T.float32)[:,None]*inv[None,:];emb=T.cat([freq,freq],-1);self.register_buffer('rope_cos',emb.cos());self.register_buffer('rope_sin',emb.sin());self.register_buffer('key_positions',T.arange(128,dtype=T.long))
 def w(self,name):return getattr(self,self.names[name])
 def linear(self,x,name):return F.linear(x,self.w(name+'.weight'),self.w(name+'.bias')if name+'.bias'in self.names else None)
 def rms(self,x,name):return self.w(name+'.weight')*(x*T.rsqrt(x.pow(2).mean(-1,keepdim=True)+1e-5))
 def snake(self,x,name):return x+(1/(self.w(name+'.beta').exp()[None,:,None]+1e-9))*T.sin(x*self.w(name+'.alpha').exp()[None,:,None]).pow(2)
 def cv(self,x,name,hist,outs,dilation=1,groups=1):
  off,n,shape=self.hist_map[name];h=hist[off:off+n].reshape(shape);joined=T.cat([h,x],-1);length=shape[-1];outs[name]=joined[...,-length:].reshape(-1)if length else hist[:0]
  return F.conv1d(joined,self.w(name+'.conv.weight'),self.w(name+'.conv.bias'),dilation=dilation,groups=groups).contiguous()
 def trans(self,x,name,tails,outs,stride):
  off,n,shape=self.tail_map[name];y=F.conv_transpose1d(x,self.w(name+'.conv.weight'),None,stride=stride);over=shape[-1];length=x.shape[-1]*stride
  if over:y=T.cat([y[...,:over]+tails[off:off+n].reshape(shape),y[...,over:]],-1)
  outs[name]=y[...,length:].reshape(-1);return (y[...,:length]+self.w(name+'.conv.bias')[None,:,None]).contiguous()
 def forward(self,codes,k,v,hist,tails,position):
  hout={};tout={};n=codes.shape[-1];p=position+T.arange(n,device=codes.device);quant=[]
  for kind,number,offset in [('first',1,0),('rest',15,1)]:
   q=T.zeros((),dtype=T.float32,device=codes.device)
   for j in range(number):q=q+F.embedding(codes[:,offset+j,:],getattr(self,f'table_{kind}_{j}')).transpose(1,2)
   quant.append(F.conv1d(q,self.w(f'quantizer.rvq_{kind}.output_proj.weight')))
  x=self.cv(quant[0]+quant[1],'pre_conv',hist,hout).transpose(1,2);x=self.linear(x,'pre_transformer.input_proj');K=[];V=[];cos=F.embedding(p,self.rope_cos)[None,None,:,:];sin=F.embedding(p,self.rope_sin)[None,None,:,:];valid=(self.key_positions[None,:]<=p[:,None])&(self.key_positions[None,:]>p[:,None]-72);mask=T.where(valid,0.,T.finfo(T.float32).min)[None,None,:,:]
  for i in range(8):
   name=f'pre_transformer.layers.{i}';h=self.rms(x,name+'.input_layernorm');q=self.linear(h,name+'.self_attn.q_proj').reshape(1,n,16,64).transpose(1,2);kk=self.linear(h,name+'.self_attn.k_proj').reshape(1,n,16,64).transpose(1,2);vv=self.linear(h,name+'.self_attn.v_proj').reshape(1,n,16,64).transpose(1,2)
   def rotate(z):return T.cat([-z[...,32:],z[...,:32]],-1)
   q=q*cos+rotate(q)*sin;kk=kk*cos+rotate(kk)*sin;nk=T.index_copy(k[i],2,p,kk);nv=T.index_copy(v[i],2,p,vv);K.append(nk);V.append(nv);score=(q@nk.transpose(2,3))*.125+mask;att=T.softmax(score,dim=-1,dtype=T.float32)@nv;att=att.transpose(1,2).contiguous().reshape(1,n,1024);x=x+self.w(name+'.self_attn_layer_scale.scale')*self.linear(att,name+'.self_attn.o_proj');h=self.rms(x,name+'.post_attention_layernorm');h=F.silu(self.linear(h,name+'.mlp.gate_proj'))*self.linear(h,name+'.mlp.up_proj');x=x+self.w(name+'.mlp_layer_scale.scale')*self.linear(h,name+'.mlp.down_proj')
  x=self.linear(self.rms(x,'pre_transformer.norm'),'pre_transformer.output_proj').transpose(1,2)
  for i in range(2):
   x=self.trans(x,f'upsample.{i}.0',tails,tout,2);name=f'upsample.{i}.1';res=x;z=self.cv(x,name+'.dwconv',hist,hout,groups=1024).transpose(1,2);z=F.layer_norm(z,(1024,),self.w(name+'.norm.weight'),self.w(name+'.norm.bias'),1e-6);z=self.linear(F.gelu(self.linear(z,name+'.pwconv1')),name+'.pwconv2');x=res+(z*self.w(name+'.gamma')).transpose(1,2)
  x=self.cv(x,'decoder.0',hist,hout)
  for i,stride in enumerate([8,5,4,3]):
   name=f'decoder.{i+1}.block';x=self.trans(self.snake(x,name+'.0'),name+'.1',tails,tout,stride)
   for j,dilation in enumerate([1,3,9]):
    b=f'{name}.{j+2}';res=x;z=self.cv(self.snake(x,b+'.act1'),b+'.conv1',hist,hout,dilation);x=res+self.cv(self.snake(z,b+'.act2'),b+'.conv2',hist,hout)
  x=self.cv(self.snake(x,'decoder.5'),'decoder.6',hist,hout).clamp(min=-1,max=1)
  return x,T.stack(K),T.stack(V),T.cat([hout[name]for name in self.hist_shapes]),T.cat([tout[name]for name in self.tail_shapes]),position+n

def initial():return T.zeros(8,1,16,128,64),T.zeros(8,1,16,128,64),T.zeros(132352),T.zeros(9120),T.tensor([0],dtype=T.int64)
