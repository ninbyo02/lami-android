import argparse,json,time,hashlib,statistics,sys
from pathlib import Path
import torch,numpy as np
from student_model import TailMLP
from executorch.exir import to_edge_transform_and_lower, EdgeCompileConfig
from executorch.backends.xnnpack.partition.xnnpack_partitioner import XnnpackPartitioner
from executorch.runtime import Runtime
p=argparse.ArgumentParser();p.add_argument('--checkpoint',type=Path,required=True);p.add_argument('--output',type=Path,required=True);p.add_argument('--data-root',type=Path,required=True);a=p.parse_args()
a.output.mkdir(exist_ok=False);torch.set_num_threads(4);torch.set_num_interop_threads(1)
r=a.data_root.resolve();state=torch.load(a.checkpoint,map_location='cpu',weights_only=False);cfg=state['config'];assert cfg['kind']=='tail'
m=TailMLP(cfg['keep'],cfg['width']).eval();m.load_state_dict(state['model']);m.requires_grad_(False)
d=torch.load(r/'teacher/dev-000.pt',map_location='cpu',weights_only=False)
all_inputs=(d['inputs'][:,0],d['hidden'][:,cfg['keep']-2],d['inputs'][:,cfg['keep']])
inputs=tuple(v[:1].contiguous() for v in all_inputs)
e=torch.export.export(m,inputs,strict=False)
lowered=to_edge_transform_and_lower(e,partitioner=[XnnpackPartitioner()],compile_config=EdgeCompileConfig(_check_ir_validity=False))
program=lowered.to_executorch();pte=a.output/'student-tail.pte'
with pte.open('xb') as f:program.write_to_file(f)
runtime_program=Runtime.get().load_program(pte);runner=runtime_program.load_method('forward')
diffs=[];packed_inputs=[];packed_outputs=[];argmax_equal=[]
for index in range(min(16,len(d['inputs']))):
 ins=tuple(v[index:index+1].contiguous() for v in all_inputs)
 expected=m(*ins).detach();actual=runner.execute(ins)[0]
 assert actual.shape==(1,16-cfg['keep'],2048) and torch.isfinite(actual).all()
 diffs.append(float((actual-expected).abs().max()));argmax_equal.append(bool(torch.equal(actual.argmax(-1),expected.argmax(-1))))
 packed_inputs.append(torch.cat(ins,dim=-1).numpy());packed_outputs.append(expected.numpy())
assert max(diffs)<1e-4,max(diffs)
np.stack(packed_inputs).astype('<f4').tofile(a.output/'fixture-inputs.f32');np.stack(packed_outputs).astype('<f4').tofile(a.output/'fixture-reference.f32')
for _ in range(20): runner.execute(inputs)
lat=[]
for _ in range(100):
 t=time.perf_counter();runner.execute(inputs);lat.append((time.perf_counter()-t)*1000)
for i,v in enumerate(inputs):v.numpy().astype('<f4').tofile(a.output/('input-'+str(i)+'.f32'))
m(*inputs).detach().numpy().astype('<f4').tofile(a.output/'reference-output.f32')
report={'schema':1,'kind':'experimental hybrid tail student','keep_original_codebooks':cfg['keep'],'input_order':['mainHidden','teacherHiddenPredictingLastKeptCode','embeddingOfLastKeptCode'],'input_shapes':[[1,1024]]*3,'output_shape':[1,16-cfg['keep'],2048],'output_semantics':'Raw logits for codebooks keep..15; same topK50/temp0.9 sampler inbookorder; caller retains all16feedback embeddings','parameters':sum(v.numel() for v in m.parameters()),'checkpoint':str(a.checkpoint),'checkpoint_sha256':hashlib.sha256(a.checkpoint.read_bytes()).hexdigest(),'pte':str(pte),'pte_sha256':hashlib.sha256(pte.read_bytes()).hexdigest(),'pte_bytes':pte.stat().st_size,'torch':torch.__version__,'corpus_sha256':hashlib.sha256((r/'corpus.json').read_bytes()).hexdigest(),'max_abs_logit_error':max(diffs),'parity_frames':len(diffs),'all_argmax_equal':all(argmax_equal),'fixture_inputs':str(a.output/'fixture-inputs.f32'),'fixture_reference':str(a.output/'fixture-reference.f32'),'fixture_layout':'16 rows; eachrow3072fp32 (threeinputs in order); referenceeachrow tail_books*2048fp32','cpu_host_benchmark_ms':{'median':statistics.median(lat),'minimum':min(lat),'p95':sorted(lat)[94]},'scope':'XNNPACK desktop CPU export/parity; no Android speed or perceptual quality claim','training_report':state['report']}
(a.output/'manifest.json').write_text(json.dumps(report,indent=2)+'\n');print(json.dumps(report),flush=True)
