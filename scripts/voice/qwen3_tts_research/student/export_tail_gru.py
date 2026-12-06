import argparse,json,time,hashlib,statistics,copy
from pathlib import Path
import torch,numpy as np
from torch import nn
from student_model import TailGRU
from executorch.exir import to_edge_transform_and_lower,EdgeCompileConfig
from executorch.backends.xnnpack.partition.xnnpack_partitioner import XnnpackPartitioner
from executorch.runtime import Runtime
class Init(nn.Module):
 def __init__(self,m):super().__init__();self.initial=m.initial
 def forward(self,main_hidden,teacher_hidden,last_embedding):return self.initial(torch.cat((main_hidden,teacher_hidden,last_embedding),-1))
class Step(nn.Module):
 def __init__(self,m,index):
  super().__init__();self.embed_project=m.embed_project;self.cell=m.cell;self.head=m.heads[index]
  self.register_buffer('book',m.book.weight[index:index+1].detach().clone())
 def forward(self,state,previous_embedding):
  inp=torch.cat((self.embed_project(previous_embedding),self.book),-1)
  # Explicit PyTorch GRU gate equation avoids a runtime-only GRU operator.
  gates_x=nn.functional.linear(inp,self.cell.weight_ih,self.cell.bias_ih)
  gates_h=nn.functional.linear(state,self.cell.weight_hh,self.cell.bias_hh)
  xr,xz,xn=gates_x.chunk(3,-1);hr,hz,hn=gates_h.chunk(3,-1)
  reset=torch.sigmoid(xr+hr);update=torch.sigmoid(xz+hz)
  new=torch.tanh(xn+reset*hn);state=new+update*(state-new)
  return self.head(state),state
p=argparse.ArgumentParser();p.add_argument('--checkpoint',type=Path,required=True);p.add_argument('--output',type=Path,required=True);p.add_argument('--data-root',type=Path,required=True);a=p.parse_args()
a.output.mkdir(exist_ok=False);torch.set_num_threads(4);torch.set_num_interop_threads(1)
r=a.data_root.resolve();ck=torch.load(a.checkpoint,map_location='cpu',weights_only=False);cfg=ck['config'];assert cfg['kind']=='tailgru'
m=TailGRU(cfg['keep'],cfg['width']).eval();m.load_state_dict(ck['model']);m.requires_grad_(False)
d=torch.load(r/'teacher/dev-000.pt',map_location='cpu',weights_only=False)
n=min(16,len(d['inputs']));keep=cfg['keep'];width=cfg['width'];tail=16-keep
init_inputs=(d['inputs'][:n,0],d['hidden'][:n,keep-2],d['inputs'][:n,keep])
previous=d['inputs'][:n,keep:];init=Init(m);steps=[Step(m,j) for j in range(tail)]
programs=[];methods=[];artifacts=[]
modules=[('init',init,tuple(v[:1].contiguous() for v in init_inputs))]
modules += [('step-'+str(j),s,(torch.zeros(1,width),previous[:1,j].contiguous())) for j,s in enumerate(steps)]
for name,module,inputs in modules:
 module.eval().requires_grad_(False);e=torch.export.export(module,inputs,strict=False)
 edge=to_edge_transform_and_lower(e,partitioner=[XnnpackPartitioner()],compile_config=EdgeCompileConfig(_check_ir_validity=False))
 pte=a.output/(name+'.pte')
 with pte.open('xb') as f:edge.to_executorch().write_to_file(f)
 program=Runtime.get().load_program(pte);programs.append(program);methods.append(program.load_method('forward'))
 artifacts.append({'name':name,'file':pte.name,'bytes':pte.stat().st_size,'sha256':hashlib.sha256(pte.read_bytes()).hexdigest()})
 print(json.dumps({'exported':name,'bytes':pte.stat().st_size}),flush=True)
inputs_np=[];reference_logits=[];reference_states=[];max_logit=0.0;max_state=0.0;all_argmax=True
for i in range(n):
 inp=tuple(v[i:i+1].contiguous() for v in init_inputs);state=m.init_state(*inp);actual_state=methods[0].execute(inp)[0]
 states=[state.detach().numpy()];logits=[]
 max_state=max(max_state,float((state-actual_state).abs().max()))
 for j in range(tail):
  embedding=previous[i:i+1,j].contiguous();expected,state=m.step(state,embedding,j)
  got,actual_state=methods[j+1].execute((actual_state.clone(),embedding))
  max_logit=max(max_logit,float((expected-got).abs().max()));max_state=max(max_state,float((state-actual_state).abs().max()));all_argmax &= torch.equal(expected.argmax(-1),got.argmax(-1))
  states.append(state.detach().numpy());logits.append(expected.detach().numpy())
 inputs_np.append(torch.cat(inp,-1).numpy());reference_logits.append(np.stack(logits));reference_states.append(np.stack(states))
assert max_logit<1e-4 and max_state<1e-4,(max_logit,max_state)
np.stack(inputs_np).astype('<f4').tofile(a.output/'fixture-inputs.f32')
previous.contiguous().numpy().astype('<f4').tofile(a.output/'fixture-embeddings.f32')
np.stack(reference_logits).astype('<f4').tofile(a.output/'fixture-reference-logits.f32')
np.stack(reference_states).astype('<f4').tofile(a.output/'fixture-reference-states.f32')
timings=[]
for iteration in range(120):
 t=time.perf_counter();state=methods[0].execute(tuple(v[:1].contiguous() for v in init_inputs))[0].clone()
 for j in range(tail):output=methods[j+1].execute((state,previous[:1,j].contiguous()));state=output[1].clone()
 if iteration>=20:timings.append((time.perf_counter()-t)*1000)
report={'schema':1,'kind':'experimental hybrid conditional TailGRU','keep_original_codebooks':keep,'width':width,'tail_steps':tail,'parameters':sum(p.numel() for p in m.parameters()),'checkpoint_sha256':hashlib.sha256(a.checkpoint.read_bytes()).hexdigest(),'init_inputs':[[1,1024]]*3,'init_output':[1,width],'step_inputs':[[1,width],[1,1024]],'step_outputs_in_order':[[1,2048],[1,width]],'artifacts':artifacts,'total_pte_bytes':sum(p['bytes'] for p in artifacts),'fixture_rows':n,'fixture_shapes':{'fixture-inputs.f32':[n,3,1024],'fixture-embeddings.f32':[n,tail,1024],'fixture-reference-logits.f32':[n,tail,2048],'fixture-reference-states.f32':[n,tail+1,width]},'max_abs_logit_error':max_logit,'max_abs_state_error':max_state,'all_argmax_equal':bool(all_argmax),'cpu_host_complete_frame_ms':{'median':statistics.median(timings),'p95':sorted(timings)[94]},'scope':'Sequential student-state feedback with teacher previous-code embeddings; numerical parity only, not free-running audio quality or phone performance','torch':torch.__version__}
(a.output/'manifest.json').write_text(json.dumps(report,indent=2)+'\n');print(json.dumps(report),flush=True)
