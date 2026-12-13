#!/usr/bin/env python3
"""Replace one measured 1x1 convolution in the real TTL training graph.

Replay the current Adreno candidate arithmetic on CPU, attach the mathematical
input backward, and compare the resulting audio, full TTL gradient, and one
diagnostic Adam update. No trained/deployed voice is saved or installed.
"""
import argparse
from collections import Counter
import json
from pathlib import Path
import resource
import time

import numpy as np
import torch

from host_backend import (DEFAULT_OZAKI, HostCandidate, build_host_library,
                          candidate_conv_forward, error_metrics, export_device_requests)
from profile_training import event, load_problem, write_json


DEFAULT_MODULE = "vector_estimator.vector_estimator/vector_field/main_blocks/0/convnext/0/pwconv1/Conv"
GATES = {"local_output_relative_l2": 1e-5, "local_input_gradient_relative_l2": 1e-5,
         "audio_relative_l2": 1e-4, "ttl_gradient_relative_l2": 1e-3,
         "ttl_gradient_cosine_min": .99999, "projected_adam_update_rms": 1e-6}


def step(sample, initial, objective, backend=None, module=None, max_invocations=1, start_invocation=2):
    ttl = initial.detach().clone().requires_grad_()
    invocation = [0]
    changed = [0]
    original_forward = module.forward if module is not None else None
    def replacement(x):
        invocation[0] += 1
        if invocation[0] >= start_invocation and (max_invocations == 0 or changed[0] < max_invocations):
            changed[0] += 1
            return candidate_conv_forward(module, x, backend)
        return original_forward(x)
    if module is not None:
        module.forward = replacement
    started = time.perf_counter()
    try:
        loss, audio = objective(sample, ttl)
        forwarded = time.perf_counter()
        loss.backward()
        ended = time.perf_counter()
        assert torch.isfinite(ttl.grad).all()
        gradient = ttl.grad.detach().clone()
        # Reproduce the trainer's first local Adam update + row projection.
        optimizer = torch.optim.Adam([ttl], lr=5e-5)
        torch.nn.utils.clip_grad_norm_([ttl], 5.)
        optimizer.step()
        from frozen_supertonic3 import project_style_rows_
        project_style_rows_(ttl)
        return {"loss": float(loss.detach()), "audio": audio.detach().numpy().copy(),
                "gradient": gradient.numpy().copy(), "updated_ttl": ttl.detach().numpy().copy(),
                "timing": {"forward_ms": (forwarded-started)*1000, "backward_ms": (ended-forwarded)*1000,
                           "total_ms": (ended-started)*1000},
                "selected_module_invocations": invocation[0], "changed_invocations": changed[0]}
    finally:
        if module is not None:
            module.forward = original_forward


def fixture_exact_checks(backend, ozaki, entries, directory):
    import sys
    sys.path.insert(0, str(ozaki / 'scripts'))
    from r9700_exact_check import verify_candidate
    checks = []
    for entry in entries:
        label = entry['label']
        a,b = backend.fixtures[label]
        candidate = backend.tile(a,b)
        request = json.loads((directory / entry['file']).read_text())
        started = time.perf_counter()
        certificate = verify_candidate(*request['shape'],request['a_bits'],request['b_bits'],
            candidate.astype('<f8').ravel().view('<u8').tolist(),request['tolerance_bits'])
        checks.append({'label':label,'scope':'exact-rational host replay check; no device execution',
                       'host_verification_sec':time.perf_counter()-started,**certificate})
    return checks


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--clone-root',type=Path,default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    parser.add_argument('--ozaki-root',type=Path,default=DEFAULT_OZAKI)
    parser.add_argument('--output',required=True,type=Path)
    parser.add_argument('--module',default=DEFAULT_MODULE)
    parser.add_argument('--max-invocations',type=int,default=1,
                        help='number of forward calls changed per utterance; 0 changes all calls')
    parser.add_argument('--start-invocation',type=int,default=2,
                        help='skip denoising call 1: that layer input has no TTL-dependent gradient')
    parser.add_argument('--forward-mode',choices=['replay','torch_conv'],default='replay')
    parser.add_argument('--backward-mode',choices=['replay','torch_conv'],default='replay')
    args=parser.parse_args()
    if args.max_invocations<0 or args.start_invocation<1:
        parser.error('max-invocations must be nonnegative and start-invocation must be positive')
    args.output.mkdir(parents=True,exist_ok=False)
    torch.set_num_threads(4);torch.set_num_interop_threads(2);torch.manual_seed(42);np.random.seed(42)
    # Save acceptance criteria before loading/running the candidate.
    protocol={'scope':'host CPU algebra replay; actual Adreno/NPU speed unmeasured',
              'selected_module':args.module,'max_changed_forward_invocations_per_utterance':args.max_invocations,
              'first_changed_forward_invocation':args.start_invocation,
              'forward_mode':args.forward_mode,'backward_mode':args.backward_mode,
              'gates':GATES,'device_available':False,'optimizer':'diagnostic first Adam update; lr=5e-5, clip=5, unit row projection',
              'frozen_parameters_updated':False,'voice_installed':False}
    write_json(args.output/'protocol.json',protocol)
    library,manifest=build_host_library(args.ozaki_root,args.output/'native')
    model,wv,quality,initial,samples,objective,provenance=load_problem(args.clone_root)
    selected=dict(model.named_modules())[args.module]
    assert isinstance(selected,torch.nn.Conv1d) and selected.kernel_size==(1,)
    from train_usual_voice_expanded import state_hash
    before={name:state_hash(module) for name,module in [('tts',model),('wavlm',wv),('quality',quality)]}
    result={'schema':1,'protocol':protocol,'build':manifest,'provenance':provenance,
            'host_long_double_mantissa_bits':HostCandidate(library).lib.probe_long_double_digits(),
            'android_long_double_mantissa_bits':113,'selected_weight_shape':list(selected.weight.shape),'samples':[]}
    event('comparison_started',module=args.module,weight_shape=list(selected.weight.shape))
    for sample in samples:
        name=sample['row']['id'];event('baseline_warmup',sample=name)
        step(sample,initial,objective)
        reference=step(sample,initial,objective)
        backend=HostCandidate(library)
        backend.forward_mode=args.forward_mode;backend.backward_mode=args.backward_mode
        event('candidate_started',sample=name)
        candidate=step(sample,initial,objective,backend,selected,args.max_invocations,args.start_invocation)
        event('candidate_finished',sample=name,host_replay_ms=candidate['timing']['total_ms'])
        after_reference=step(sample,initial,objective)
        same_baseline=error_metrics(after_reference['gradient'],reference['gradient'])
        gradient=error_metrics(candidate['gradient'],reference['gradient'])
        audio=error_metrics(candidate['audio'],reference['audio'])
        update=error_metrics(candidate['updated_ttl'],reference['updated_ttl'])
        directory=args.output/name
        fixtures=export_device_requests(backend,directory/'device-requests')
        # Record the full replay's accounting before the independent fixture reruns.
        calls=list(backend.calls)
        exact_checks=fixture_exact_checks(backend,args.ozaki_root,fixtures,directory/'device-requests')
        forward_checks=[x for x in backend.numeric_checks if x['phase']=='forward']
        backward_checks=[x for x in backend.numeric_checks if x['phase']=='input_gradient']
        gates={'local_output':bool(forward_checks) and all(x['relative_l2']<=GATES['local_output_relative_l2']
                                  for x in forward_checks),
               'local_input_gradient':bool(backward_checks) and all(x['relative_l2']<=GATES['local_input_gradient_relative_l2']
                                  for x in backward_checks),
               'audio':audio['relative_l2']<=GATES['audio_relative_l2'],
               'ttl_gradient':gradient['relative_l2']<=GATES['ttl_gradient_relative_l2'] and
                              gradient['cosine']>=GATES['ttl_gradient_cosine_min'],
               'projected_adam_update':update['rms']<=GATES['projected_adam_update_rms'],
               'reference_repeat_identical':same_baseline['max_absolute']==0}
        np.savez_compressed(directory/'comparison.npz',reference_gradient=reference['gradient'],
                            candidate_gradient=candidate['gradient'],reference_audio=reference['audio'],
                            candidate_audio=candidate['audio'],reference_updated_ttl=reference['updated_ttl'],
                            candidate_updated_ttl=candidate['updated_ttl'])
        item={'id':name,'reference_loss':reference['loss'],'candidate_loss':candidate['loss'],
              'gradient_error':gradient,'audio_error':audio,'projected_update_error':update,
              'reference_repeat_gradient_error':same_baseline,'local_checks':backend.numeric_checks,
              'changed_forward_invocations':candidate['changed_invocations'],
              'total_selected_forward_invocations':candidate['selected_module_invocations'],
              'candidate_host_replay_timing':candidate['timing'],
              'reference_timing_before':reference['timing'],'reference_timing_after':after_reference['timing'],
              'native_tile_calls':len(calls),'plane_counts':dict(Counter(f"{c['planes_a']}x{c['planes_b']}" for c in calls)),
              'host_split_ms':sum(c['host_split_ms'] for c in calls),
              'host_integer_coefficients_ms':sum(c['host_coefficients_ms'] for c in calls),
              'host_reconstruct_ms':sum(c['host_reconstruct_ms'] for c in calls),
              'device_fixtures':fixtures,'exact_host_fixture_checks':exact_checks,'gates':gates,
              'host_numeric_gates_passed':all(gates.values())}
        write_json(directory/'tile-accounting.json',calls)
        result['samples'].append(item)
        write_json(args.output/'comparison.json',result)
        event('sample_complete',sample=name,gates=gates,gradient_relative_l2=gradient['relative_l2'])
    after={name:state_hash(module) for name,module in [('tts',model),('wavlm',wv),('quality',quality)]}
    assert before==after
    result.update(frozen_state_hashes_before=before,frozen_state_hashes_after=after,
                  process_peak_rss_mib=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss/1024,
                  all_host_numeric_gates_passed=all(x['host_numeric_gates_passed'] for x in result['samples']))
    write_json(args.output/'comparison.json',result)
    event('complete',all_host_numeric_gates_passed=result['all_host_numeric_gates_passed'],output=str(args.output/'comparison.json'))


if __name__=='__main__':
    main()
