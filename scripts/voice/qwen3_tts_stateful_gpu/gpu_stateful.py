"""Isolated FP32 stateful codec graph with static GPU-compatible state movement.

Eight new frames per invocation. The final call may right-pad codes to eight;
only its real-prefix PCM is used, then the utterance must reset. No old PCM is
recomputed, no attention history is shortened and all16 codebooks are retained.
"""
import torch as T
from torch.nn import functional as F
from functional import Decoder

FRAMES=8
HISTORY=71
CAPACITY=128

class GpuStatefulDecoder(Decoder):
 def forward(self,codes,keys,values,hist,tails,cosine,sine,attention_mask):
  hout={};tout={};n=FRAMES;quant=[]
  for kind,number,offset in [('first',1,0),('rest',15,1)]:
   q=T.zeros((),device=codes.device)
   for j in range(number):q=q+F.embedding(codes[:,offset+j,:],getattr(self,f'table_{kind}_{j}')).transpose(1,2)
   quant.append(F.conv1d(q,self.w(f'quantizer.rvq_{kind}.output_proj.weight')))
  x=self.cv(quant[0]+quant[1],'pre_conv',hist,hout).transpose(1,2)
  x=self.linear(x,'pre_transformer.input_proj');K=[];V=[]
  for i in range(8):
   name=f'pre_transformer.layers.{i}';h=self.rms(x,name+'.input_layernorm')
   q=self.linear(h,name+'.self_attn.q_proj').reshape(1,n,16,64).transpose(1,2)
   kk=self.linear(h,name+'.self_attn.k_proj').reshape(1,n,16,64).transpose(1,2)
   vv=self.linear(h,name+'.self_attn.v_proj').reshape(1,n,16,64).transpose(1,2)
   def rotate(z):return T.cat([-z[...,32:],z[...,:32]],-1)
   q=q*cosine+rotate(q)*sine;kk=kk*cosine+rotate(kk)*sine
   # The leading71 slots hold the original72-frame window's past keys.
   # Static slices/concat avoid scatter, dynamic indexing and rank5 state.
   nk=T.cat([keys[i:i+1],kk],2);nv=T.cat([values[i:i+1],vv],2)
   K.append(nk[:,:,-HISTORY:,:]);V.append(nv[:,:,-HISTORY:,:])
   score=(q@nk.transpose(2,3))*.125+attention_mask
   att=T.softmax(score,dim=-1,dtype=T.float32)@nv
   att=att.transpose(1,2).contiguous().reshape(1,n,1024)
   x=x+self.w(name+'.self_attn_layer_scale.scale')*self.linear(att,name+'.self_attn.o_proj')
   h=self.rms(x,name+'.post_attention_layernorm')
   h=F.silu(self.linear(h,name+'.mlp.gate_proj'))*self.linear(h,name+'.mlp.up_proj')
   x=x+self.w(name+'.mlp_layer_scale.scale')*self.linear(h,name+'.mlp.down_proj')
  x=self.linear(self.rms(x,'pre_transformer.norm'),'pre_transformer.output_proj').transpose(1,2)
  for i in range(2):
   x=self.trans(x,f'upsample.{i}.0',tails,tout,2);name=f'upsample.{i}.1';res=x
   z=self.cv(x,name+'.dwconv',hist,hout,groups=1024).transpose(1,2)
   z=F.layer_norm(z,(1024,),self.w(name+'.norm.weight'),self.w(name+'.norm.bias'),1e-6)
   z=self.linear(F.gelu(self.linear(z,name+'.pwconv1')),name+'.pwconv2')
   x=res+(z*self.w(name+'.gamma')).transpose(1,2)
  x=self.cv(x,'decoder.0',hist,hout)
  for i,stride in enumerate([8,5,4,3]):
   name=f'decoder.{i+1}.block';x=self.trans(self.snake(x,name+'.0'),name+'.1',tails,tout,stride)
   for j,dilation in enumerate([1,3,9]):
    b=f'{name}.{j+2}';res=x;z=self.cv(self.snake(x,b+'.act1'),b+'.conv1',hist,hout,dilation)
    x=res+self.cv(self.snake(z,b+'.act2'),b+'.conv2',hist,hout)
  x=self.cv(self.snake(x,'decoder.5'),'decoder.6',hist,hout).clamp(min=-1,max=1)
  return x,T.cat(K,0),T.cat(V,0),T.cat([hout[name]for name in self.hist_shapes]),T.cat([tout[name]for name in self.tail_shapes])

def initial():
 return (T.zeros(8,16,HISTORY,64),T.zeros(8,16,HISTORY,64),T.zeros(132352),T.zeros(9120))

def controls(model,position):
 if position%FRAMES or not 0<=position<=CAPACITY-FRAMES:raise ValueError('Expected aligned position0..120')
 query=T.arange(FRAMES)+position
 key=T.arange(HISTORY+FRAMES)+position-HISTORY
 valid=(key[None,:]>=0)&(key[None,:]<=query[:,None])&(key[None,:]>query[:,None]-72)
 mask=T.where(valid,0.,T.finfo(T.float32).min)[None,None,:,:]
 return (model.rope_cos[position:position+FRAMES][None,None,:,:],model.rope_sin[position:position+FRAMES][None,None,:,:],mask)
