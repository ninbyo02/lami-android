#!/usr/bin/env python3
"""Collect the actual host evidence into a compact, reviewable JSON report."""
import argparse
import hashlib
import json
from pathlib import Path


def read(root, path):
    return json.loads((root/path).read_text())


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--artifacts',type=Path,required=True)
    parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args();root=args.artifacts
    profile=read(root,'profile-v2/profile.json')
    combined=read(root,'comparison-gradient-path/comparison.json')
    backward=read(root,'comparison-backward-only/comparison.json')
    diagnosis=read(root,'diagnosis-gradient-path/diagnosis.json')
    checks=read(root,'backend-checks-final/checks.json')
    assert len(profile['samples'])==len(combined['samples'])==len(backward['samples'])==3
    assert all(x['passed'] for x in checks['checks'])
    assert not combined['all_host_numeric_gates_passed'] and backward['all_host_numeric_gates_passed']
    assert backward['frozen_state_hashes_before']==backward['frozen_state_hashes_after']
    output={'schema':1,'date':'2026-12-07','conclusion':'host backward-only numerical integration passed; device performance pending',
            'device_measured':False,'long_term_learning_quality_measured':False,
            'scope':'one Conv1d(512,2048,1), second of five denoising calls, frozen model, train-only objectives',
            'ozaki_commit':backward['build']['ozaki_commit'],
            'ozaki_adreno_source_sha256':backward['build']['source_sha256'],
            'threads':profile['threads'],'torch':profile['torch'],'gates':backward['protocol']['gates'],
            'host_arithmetic_tests_passed':len(checks['checks']),
            'backward_all_numeric_gates_passed':backward['all_host_numeric_gates_passed'],
            'combined_all_numeric_gates_passed':combined['all_host_numeric_gates_passed'],
            'host_long_double_mantissa_bits':backward['host_long_double_mantissa_bits'],
            'android_long_double_mantissa_bits':113,
            'host_process_peak_rss_mib':{'profile':profile['process_peak_rss_mib'],
                                         'backward_comparison':backward['process_peak_rss_mib']},
            'frozen_state_hashes_before':backward['frozen_state_hashes_before'],
            'frozen_state_hashes_after':backward['frozen_state_hashes_after'],
            'training_provenance':backward['provenance'],'samples':[]}
    # The initial raw files' `validation_test_audio_used=false` means no held-out
    # feature/objective calculation; the original validator did hash six files.
    output['training_provenance'].pop('validation_test_audio_used',None)
    output['training_provenance'].update(held_out_audio_features_computed=False,test_split_accessed=False,
        validation_access='metadata and file hashes through the original dataset validator only')
    for p,c,b,d in zip(profile['samples'],combined['samples'],backward['samples'],diagnosis['samples']):
        assert p['id']==c['id']==b['id']==d['id']
        ops={x['name']:x['self_cpu_ms'] for x in p['operators']}
        total=p['aten_self_cpu_ms']
        output['samples'].append({'id':p['id'],'teacher_duration_sec':p['teacher_duration_sec'],
            'predicted_duration_sec':p['predicted_duration_sec'],'baseline_step_median_ms':p['median_total_ms'],
            'convolution_self_time_percent':100*(ops.get('aten::convolution_backward',0)+ops.get('aten::mkldnn_convolution',0))/total,
            'matrix_self_time_percent':100*sum(ops.get(k,0) for k in ['aten::mm','aten::addmm','aten::bmm'])/total,
            'combined_gradient_error':c['gradient_error'],'combined_update_error':c['projected_update_error'],
            'combined_gates':c['gates'],'backward_gradient_error':b['gradient_error'],
            'backward_update_error':b['projected_update_error'],'backward_audio_error':b['audio_error'],
            'backward_local_checks':b['local_checks'],'backward_gates':b['gates'],
            'backward_native_tiles':b['native_tile_calls'],'backward_plane_counts':b['plane_counts'],
            'combined_device_fixtures':c['device_fixtures'],'backward_device_fixtures':b['device_fixtures'],
            'combined_exact_host_fixture_checks':c['exact_host_fixture_checks'],
            'backward_exact_host_fixture_checks':b['exact_host_fixture_checks'],
            'controls':d['modes']})
    output['short_sample_component_breakdown']=diagnosis['samples'][0]['short_sample_component_breakdown']
    paths=['profile-v2/profile.json','comparison-gradient-path/comparison.json',
           'comparison-backward-only/comparison.json','diagnosis-gradient-path/diagnosis.json',
           'backend-checks-final/checks.json','android-gpu-build/build-manifest.json']
    output['evidence_files']={path:hashlib.sha256((root/path).read_bytes()).hexdigest() for path in paths}
    output['probe_sources']={p.name:hashlib.sha256(p.read_bytes()).hexdigest()
                             for p in sorted(Path(__file__).resolve().parent.glob('*.py'))}
    args.output.parent.mkdir(parents=True,exist_ok=True)
    args.output.write_text(json.dumps(output,ensure_ascii=False,indent=2,allow_nan=False)+'\n')
    print(str(args.output))


if __name__=='__main__':
    main()
