#!/usr/bin/env python3
"""Check saved full-objective joint algebra separately from native arithmetic."""
import argparse
from pathlib import Path
import numpy as np
import torch
from profile_training import sha,write_json
from host_backend import error_metrics


def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--export-dir',type=Path,required=True);p.add_argument('--output',type=Path,required=True)
    args=p.parse_args();torch.set_num_threads(4);torch.set_num_interop_threads(2)
    ref=np.load(args.export_dir/'reference.npz')
    inputs=tuple(torch.tensor(ref[k]) for k in ['mean','std','quality','centroid_mean','centroid_std'])
    joint=torch.export.load(args.export_dir/'joint.pt2')
    with torch.no_grad():values=joint.graph_module(*joint._graph_module_flat_inputs(inputs,{}))
    index=next(i for i,spec in enumerate(joint.graph_signature.output_specs) if spec.kind.name=='GRADIENT_TO_PARAMETER' and spec.target=='ttl')
    actual=values[index].numpy().copy();errors=error_metrics(actual,ref['gradient'])
    result=dict(schema=1,scope='saved rewritten full-objective joint executed in original Torch; isolates export/rewrite from native runtime',
        joint_sha256=sha(args.export_dir/'joint.pt2'),error_vs_portable_eager=errors,relative_l2_limit=1e-5,passed=errors['relative_l2']<=1e-5)
    np.save(args.output.with_suffix('.npy'),actual);write_json(args.output,result);assert result['passed'],result


if __name__=='__main__':main()
