// EXPERIMENT: OpenCL native mad accuracy, original BF16 weights, FP32 arithmetic.
// Original BF16 weights, FP32 arithmetic, GPU-resident independent causal KV.
#ifndef BATCH
#define BATCH 1
#endif
#ifndef LANES
#define LANES 32
#endif
#define ROWS (128/LANES)
inline float4 bf16x4(__global const ushort* p) {return as_float4(convert_uint4(vload4(0,p)) << 16);}
__kernel void rms(__global const float* x,__global const float* w,__global float* y) {
  int t=get_local_id(0),b=get_group_id(0);x+=b*1024;y+=b*1024;
  __local float sums[256];float v=0.0f;
  for(int d=t;d<1024;d+=256)v+=x[d]*x[d];sums[t]=v;barrier(CLK_LOCAL_MEM_FENCE);
  for(int s=128;s;s>>=1){if(t<s)sums[t]+=sums[t+s];barrier(CLK_LOCAL_MEM_FENCE);}
  float scale=1.0f/sqrt(sums[0]/1024.0f+1.0e-6f);
  for(int d=t;d<1024;d+=256)y[d]=(x[d]*scale)*w[d];
}
__kernel void gemv(__global const float* x,__global const ushort* w,__global float* y,
                   int k,int n,__global const float* residual,int add) {
  int t=get_local_id(0),lane=t%LANES,row=get_group_id(0)*ROWS+t/LANES;
  __local float sums[BATCH*128];float4 accum[BATCH];
  for(int b=0;b<BATCH;++b)accum[b]=(float4)(0);
  if(row<n)for(int c=lane*4;c<k;c+=LANES*4){float4 weights=bf16x4(w+row*k+c);
   for(int b=0;b<BATCH;++b)accum[b]=mad(vload4(0,x+b*k+c),weights,accum[b]);}
  for(int b=0;b<BATCH;++b)sums[b*128+t]=(accum[b].x+accum[b].y)+(accum[b].z+accum[b].w);
  barrier(CLK_LOCAL_MEM_FENCE);
  for(int s=LANES/2;s;s>>=1){if(lane<s)for(int b=0;b<BATCH;++b)sums[b*128+t]+=sums[b*128+t+s];barrier(CLK_LOCAL_MEM_FENCE);}
  if(lane==0 && row<n)for(int b=0;b<BATCH;++b)y[b*n+row]=sums[b*128+t]+(add?residual[b*n+row]:0.0f);
}
__kernel void gate_up(__global const float* x,__global const ushort* w,__global float* y) {
  int t=get_local_id(0),lane=t%LANES,row=get_group_id(0)*ROWS+t/LANES;
  __local float gs[BATCH*128],us[BATCH*128];float4 g[BATCH],u[BATCH];
  for(int b=0;b<BATCH;++b){g[b]=(float4)(0);u[b]=(float4)(0);}
  for(int c=lane*4;c<1024;c+=LANES*4){float4 wg=bf16x4(w+row*2048+c),wu=bf16x4(w+row*2048+1024+c);
   for(int b=0;b<BATCH;++b){float4 v=vload4(0,x+b*1024+c);g[b]=mad(v,wg,g[b]);u[b]=mad(v,wu,u[b]);}}
  for(int b=0;b<BATCH;++b){gs[b*128+t]=(g[b].x+g[b].y)+(g[b].z+g[b].w);us[b*128+t]=(u[b].x+u[b].y)+(u[b].z+u[b].w);}
  barrier(CLK_LOCAL_MEM_FENCE);
  for(int s=LANES/2;s;s>>=1){if(lane<s)for(int b=0;b<BATCH;++b){gs[b*128+t]+=gs[b*128+t+s];us[b*128+t]+=us[b*128+t+s];}barrier(CLK_LOCAL_MEM_FENCE);}
  if(lane==0)for(int b=0;b<BATCH;++b)y[b*3072+row]=(gs[b*128+t]/(1.0f+exp(-gs[b*128+t])))*us[b*128+t];
}
__kernel void attend(__global const float* qkv,__global const float* qnorm,__global const float* knorm,
 __global const float* rotary,__global float* keys,__global float* vals,__global float* out,int layer,int pos) {
  int t=get_local_id(0),h=get_group_id(0)%16,b=get_group_id(0)/16,kh=h/2;
  int base=((b*5+layer)*8+kh)*16*128;qkv+=b*4096;rotary+=b*256;out+=b*2048;
  __local float qs[128],ks[128],q[128],k[128],scores[16],prob[16];
  float q0=qkv[h*128+t],k0=qkv[2048+kh*128+t];qs[t]=q0*q0;ks[t]=k0*k0;barrier(CLK_LOCAL_MEM_FENCE);
  for(int s=64;s;s>>=1){if(t<s){qs[t]+=qs[t+s];ks[t]+=ks[t+s];}barrier(CLK_LOCAL_MEM_FENCE);}
  float qscale=1.0f/sqrt(qs[0]/128.0f+1.0e-6f),kscale=1.0f/sqrt(ks[0]/128.0f+1.0e-6f);
  int other=t<64?t+64:t-64;float sign=t<64?-1.0f:1.0f;
  q[t]=(q0*qscale*qnorm[t])*rotary[t]+(sign*qkv[h*128+other]*qscale*qnorm[other])*rotary[128+t];
  k[t]=(k0*kscale*knorm[t])*rotary[t]+(sign*qkv[2048+kh*128+other]*kscale*knorm[other])*rotary[128+t];
  if((h%2)==0){keys[base+pos*128+t]=k[t];vals[base+pos*128+t]=qkv[3072+kh*128+t];}
  barrier(CLK_LOCAL_MEM_FENCE);
  if(t<=pos){float dot=0.0f;for(int d=0;d<128;++d)dot+=q[d]*(t==pos?k[d]:keys[base+t*128+d]);scores[t]=dot*0.08838834764831845f;}
  barrier(CLK_LOCAL_MEM_FENCE);
  if(t==0){float peak=scores[0];for(int p=1;p<=pos;++p)peak=fmax(peak,scores[p]);float sum=0.0f;
   for(int p=0;p<=pos;++p){prob[p]=exp(scores[p]-peak);sum+=prob[p];}for(int p=0;p<=pos;++p)prob[p]/=sum;}
  barrier(CLK_LOCAL_MEM_FENCE);
  float value=0.0f;for(int p=0;p<=pos;++p)value+=prob[p]*(p==pos?qkv[3072+kh*128+t]:vals[base+p*128+t]);
  out[h*128+t]=value;
}
