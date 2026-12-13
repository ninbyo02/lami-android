#!/usr/bin/env python3
"""Expose coarse activation/adjoint checkpoints of the preserved real joint graph."""
import argparse
from collections import defaultdict
import json
from pathlib import Path
import sys
import time
import numpy as np
import torch
from torch.export.graph_signature import OutputKind,OutputSpec,TensorArgument
from profile_training import sha,write_json,event
from host_backend import error_metrics


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--export-dir',type=Path,required=True)
    parser.add_argument('--executorch-python',type=Path,default=Path('artifacts/ondevice-tts-20261207/executorch-python'))
    parser.add_argument('--output',type=Path,required=True)
    parser.add_argument('--extra-node',action='append',default=[])
    parser.add_argument('--skip-cpp',action='store_true')
    args=parser.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    torch.set_num_threads(4);torch.set_num_interop_threads(2)
    sys.path.insert(0,str(args.executorch_python.resolve()))
    from executorch.exir import to_edge,ExecutorchBackendConfig
    from executorch.extension.training.pybindings._training_module import _load_for_executorch_for_training
    event('load_joint');p=torch.export.load(args.export_dir/'joint.pt2')
    reference=np.load(args.export_dir/'reference.npz');teacher=torch.from_numpy(reference['teacher_audio'].copy())
    nodes=list(p.graph.nodes);by_name={n.name:n for n in nodes};positions={n.name:i for i,n in enumerate(nodes)}
    parameter_names={s.arg.name:s.target for s in p.graph_signature.input_specs if s.kind.name in ['PARAMETER','BUFFER']}
    loss_node=next(s.arg.name for s in p.graph_signature.output_specs if s.kind==OutputKind.LOSS_OUTPUT)
    loss_index=positions[loss_node]
    def weight_root(node,depth=0):
        if not isinstance(node,torch.fx.Node) or depth>5:return None
        if node.name in parameter_names:return parameter_names[node.name]
        if any(s in str(node.target) for s in ['permute','view','transpose','clone','detach','alias']):
            return weight_root(node.args[0],depth+1)
        return None
    groups=defaultdict(list);descriptions={}
    for n in nodes:
        val=n.meta.get('val')
        if n.op!='call_function' or not isinstance(val,torch.Tensor) or val.dtype!=torch.float32:continue
        index=positions[n.name];phase='forward' if index<=loss_index else 'backward';root=None
        if str(n.target) in ['aten.convolution.default','aten.mm.default','aten.addmm.default']:
            roots=[weight_root(a) for a in n.args];root=next((r for r in roots if r and ('weight' in r or 'initializers' in r)),None)
            if root:
                component='wv' if root.startswith('wv.') else '.'.join(root.split('.')[:2])
                groups[(phase,component)].append(n)
        descriptions[n.name]={'name':n.name,'operation':str(n.target),'shape':list(val.shape),'weight':root,'phase':phase,'graph_index':index}
    chosen=set()
    for key,group in groups.items():
        for index in np.linspace(0,len(group)-1,min(14,len(group))).round().astype(int):chosen.add(group[index].name)
    # Inspect the pooled mean/std loss boundary and the accumulation of TTL dX.
    for n in nodes:
        val=n.meta.get('val');i=positions[n.name]
        if n.name not in descriptions:continue
        if loss_index-35<=i<=loss_index+65 and val.numel()>=256 and val.numel()<=100000:chosen.add(n.name)
        if i>loss_index and tuple(val.shape)==(1,50,256) and str(n.target)=='aten.add.Tensor':chosen.add(n.name)
    for name in args.extra_node:
        if name not in descriptions:raise ValueError('Missing float tensor '+name)
        chosen.add(name)
    selected=[n for n in nodes if n.name in chosen]
    manifest={'scope':'diagnostic tensor outputs of the unchanged joint calculation; not a quality pass',
        'source_joint_sha256':sha(args.export_dir/'joint.pt2'),'loss_graph_index':loss_index,
        'selected':[{'output_index':i+2,**descriptions[n.name]} for i,n in enumerate(selected)]}
    write_json(args.output/'trace-manifest.json',manifest)
    values={}
    class Capture(torch.fx.Interpreter):
        def run_node(self,node):
            result=super().run_node(node)
            if node.name in chosen:values[node.name]=result.detach().cpu().numpy().copy()
            return result
    event('reference_trace',tensors=len(selected))
    with torch.no_grad():original=Capture(p.graph_module).run(*p._graph_module_flat_inputs((teacher,),{}))
    np.savez_compressed(args.output/'torch-trace.npz',**values)
    output=next(n for n in nodes if n.op=='output');original_outputs=list(output.args[0])
    output.args=(tuple(original_outputs[:2]+selected+original_outputs[2:]),)
    specs=p.graph_signature.output_specs
    specs[2:2]=[OutputSpec(OutputKind.USER_OUTPUT,TensorArgument(n.name),None) for n in selected]
    p.graph.lint();p.graph_module.recompile();p.validate()
    event('lower_trace');program=to_edge(p).to_executorch(config=ExecutorchBackendConfig())
    path=args.output/'speaker-update.pte'
    with path.open('wb') as stream:program.write_to_file(stream)
    np.savez_compressed(args.output/'reference.npz',**{k:reference[k] for k in reference.files})
    event('serialized',model_sha256=sha(path))
    if args.skip_cpp:return
    event('execute_cpp_trace');runtime=_load_for_executorch_for_training(str(path));started=time.monotonic()
    actual=runtime.forward_backward('forward',(teacher,))
    cpp={n.name:actual[i+2].numpy().copy() for i,n in enumerate(selected)}
    np.savez_compressed(args.output/'cpp-trace.npz',**cpp)
    gradients=runtime.named_gradients()['ttl'].numpy().copy();np.save(args.output/'cpp-gradient.npy',gradients)
    rows=[{**r,'error':error_metrics(cpp[r['name']],values[r['name']])} for r in manifest['selected']]
    write_json(args.output/'cpp-trace-report.json',{'seconds':time.monotonic()-started,'rows':rows,
        'gradient_error_vs_exported_joint':error_metrics(gradients,reference['export_gradient']),
        'gradient_error_vs_original_eager':error_metrics(gradients,reference['gradient']),
        'model_sha256':sha(path),'model_bytes':path.stat().st_size})
    event('complete',tensors=len(selected))


if __name__=='__main__':main()
