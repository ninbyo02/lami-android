#!/usr/bin/env python3
"""Export one masked teacher-feature graph for different recording lengths."""
import argparse
import json
from pathlib import Path
import sys
import types
import numpy as np
import torch
from profile_training import write_json,sha,event
from host_backend import error_metrics


class MaskedTeacherFeatures(torch.nn.Module):
    def __init__(self,wv):super().__init__();self.wv=wv
    def forward(self,audio,valid_samples):
        wave=self.wv.resamplers['24000'](audio)
        valid16=(valid_samples*2+2)//3
        mask=torch.arange(wave.shape[-1],device=wave.device)[None,:]<valid16[:,None]
        floating=mask.to(wave.dtype);length=valid16[:,None].to(wave.dtype)
        mean=(wave*floating).sum(dim=-1,keepdim=True)/length
        centered=(wave-mean)*floating
        normalized=centered/torch.sqrt(centered.square().sum(dim=-1,keepdim=True)/length+1e-7)
        hidden=self.wv.prefix(normalized,attention_mask=mask.long(),output_hidden_states=True).hidden_states[4]
        frames=self.wv.prefix._get_feat_extract_output_lengths(valid16)
        feature_mask=(torch.arange(hidden.shape[1],device=wave.device)[None,:]<frames[:,None]).unsqueeze(-1).to(hidden.dtype)
        feature_length=frames[:,None].to(hidden.dtype)
        pooled=(hidden*feature_mask).sum(dim=1)/feature_length
        spread=(((hidden-pooled[:,None,:]).square()*feature_mask).sum(dim=1)/feature_length).sqrt()
        return pooled,spread


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--clone-root',type=Path,default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    parser.add_argument('--executorch-python',type=Path,default=Path('artifacts/ondevice-tts-20261207/executorch-python'))
    parser.add_argument('--output',type=Path,required=True)
    parser.add_argument('--xnnpack',action='store_true')
    args=parser.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    torch.set_num_threads(4);torch.set_num_interop_threads(2)
    sys.path[:0]=[str(args.executorch_python.resolve()),str(args.clone_root/'training')]
    from wavlm_style_loss import WavlmStyleLoss
    from train_usual_voice_expanded import read_teacher
    from executorch.exir import to_edge,ExecutorchBackendConfig
    rows=sorted([json.loads(s) for s in (args.clone_root/'reports/qwen-expanded-20261110/train.jsonl').read_text().splitlines() if s],key=lambda r:r['duration_sec'])
    selected=[rows[0],rows[len(rows)//2],rows[-1]];wv=WavlmStyleLoss(device='cpu')
    fixtures=[];targets=[]
    with torch.no_grad():
        for row in selected:
            assert sha(row['audio'])==row['sha256'] and row['split']=='train'
            wave=read_teacher(row['audio'],'cpu');fixtures.append(wave);targets.append(wv.stats(wave,24000))
    maximum=max(w.shape[-1] for w in fixtures);module=MaskedTeacherFeatures(wv).eval()
    # Equivalent non-mutating feature-mask construction avoids dynamic index_put.
    def feature_mask(self,feature_vector_length,attention_mask,add_adapter=None):
        lengths=self._get_feat_extract_output_lengths(attention_mask.sum(-1),add_adapter=add_adapter)
        return torch.arange(feature_vector_length,device=attention_mask.device)[None,:]<lengths[:,None]
    wv.prefix._get_feature_vector_attention_mask=types.MethodType(feature_mask,wv.prefix)
    result={'scope':'frozen teacher feature extraction only; not TTS gradient or voice-quality validation',
            'input_shape':[1,maximum],'maximum_seconds':maximum/24000,'sample_rate':24000,'cases':[]}
    for row,wave,target in zip(selected,fixtures,targets):
        padded=torch.nn.functional.pad(wave,(0,maximum-wave.shape[-1]));valid=torch.tensor([wave.shape[-1]],dtype=torch.int64)
        with torch.no_grad():value=module(padded,valid)
        errors=[error_metrics(v.numpy(),t.numpy()) for v,t in zip(value,target)]
        assert all(e['relative_l2']<=1e-4 for e in errors),errors
        file=row['id']+'.npz';np.savez_compressed(args.output/file,audio=padded.numpy(),valid=valid.numpy(),mean=target[0].numpy(),std=target[1].numpy())
        result['cases'].append({'id':row['id'],'fixture':file,'valid_samples':wave.shape[-1],'teacher_sha256':row['sha256'],'eager_errors':errors})
    write_json(args.output/'teacher-features.json',result);event('export_teacher_features')
    example=(torch.nn.functional.pad(fixtures[0],(0,maximum-fixtures[0].shape[-1])),torch.tensor([fixtures[0].shape[-1]],dtype=torch.int64))
    exported=torch.export.export(module,example,strict=False)
    # Encoder masking writes zeros through a full boolean mask. Express it as
    # where, preserving values and avoiding a portable dynamic-index operation.
    rewrites=0
    for node in exported.graph.nodes:
        if node.op=='call_function' and node.target==torch.ops.aten.index_put.default:
            original,indices,values,*rest=node.args
            if len(indices)!=1 or indices[0].meta['val'].dtype!=torch.bool or (rest and rest[0]):raise ValueError('Unexpected indexed update')
            node.target=torch.ops.aten.where.self;node.args=(indices[0],values,original);rewrites+=1
    exported.graph.lint();exported.graph_module.recompile();exported.validate()
    result['boolean_mask_rewrites']=rewrites
    for row in result['cases']:
        fixture=np.load(args.output/row['fixture'])
        with torch.no_grad():value=exported.module()(torch.from_numpy(fixture['audio']),torch.from_numpy(fixture['valid']))
        errors=[error_metrics(v.numpy(),fixture[k]) for v,k in zip(value,['mean','std'])]
        assert all(e['relative_l2']<=1e-4 for e in errors),errors
        row['exported_errors']=errors
    write_json(args.output/'teacher-features.json',result)
    if args.xnnpack:
        from executorch.exir import to_edge_transform_and_lower
        from executorch.backends.xnnpack.partition.xnnpack_partitioner import XnnpackPartitioner
        edge=to_edge_transform_and_lower(exported,partitioner=[XnnpackPartitioner()])
    else:edge=to_edge(exported)
    program=edge.to_executorch(config=ExecutorchBackendConfig())
    path=args.output/'teacher-features.pte'
    with path.open('wb') as stream:program.write_to_file(stream)
    result.update(status='teacher_feature_graph_exported',pte_bytes=path.stat().st_size,pte_sha256=sha(path),android_executed=False,
                  backend='xnnpack' if args.xnnpack else 'portable')
    write_json(args.output/'teacher-features.json',result);event('complete',status=result['status'])


if __name__=='__main__':main()
