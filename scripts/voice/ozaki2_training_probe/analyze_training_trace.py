#!/usr/bin/env python3
"""Compare observed intermediate tensors; report amplification without claiming causality."""
import argparse
from collections import defaultdict
import json
from pathlib import Path
import numpy as np
from profile_training import write_json,sha
from host_backend import error_metrics


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--trace',type=Path,required=True);parser.add_argument('--android',type=Path,required=True)
    parser.add_argument('--original-android',type=Path,required=True);parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args();manifest=json.loads((args.trace/'trace-manifest.json').read_text())
    reference=np.load(args.trace/'torch-trace.npz');cpp=np.load(args.trace/'cpp-trace.npz');android=np.load(args.android/'android-trace.npz')
    rows=[];groups=defaultdict(list)
    for row in manifest['selected']:
        name=row['name'];root=row['weight'] or 'loss_or_ttl_accumulation'
        component='wv' if root.startswith('wv.') else '.'.join(root.split('.')[:2])
        errors={k:error_metrics(value[name],reference[name]) for k,value in [('cpp',cpp),('android',android)]}
        item={**row,'component':component,'error':errors};rows.append(item);groups[(row['phase'],component)].append(item)
    summary=[]
    for (phase,component),items in groups.items():
        summary.append({'phase':phase,'component':component,'observed_tensors':len(items),
            'maximum_relative_l2':{domain:max(r['error'][domain]['relative_l2'] for r in items) for domain in ['cpp','android']}})
    current=np.fromfile(args.android/'android-gradient.f32',dtype='<f4');old=np.fromfile(args.original_android/'android-gradient.f32',dtype='<f4')
    report={'schema':1,'scope':'166 coarse observations; accumulation pattern does not prove every local kernel correct',
        'manifest_sha256':sha(args.trace/'trace-manifest.json'),'rows':rows,'group_maxima':summary,
        'android_gradient_error_with_vs_without_trace_outputs':error_metrics(current,old),
        'first_observed_backwards_above_relative_1e_3':{domain:next((r for r in rows if r['phase']=='backward' and r['error'][domain]['relative_l2']>1e-3),None) for domain in ['cpp','android']}}
    write_json(args.output,report)
    print(json.dumps({'group_maxima':summary,'trace_gradient_error':report['android_gradient_error_with_vs_without_trace_outputs']}))


if __name__=='__main__':main()
