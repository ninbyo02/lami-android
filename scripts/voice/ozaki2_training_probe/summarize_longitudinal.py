#!/usr/bin/env python3
"""Collect persistent-training, independent native synthesis, and ASR evidence."""
import argparse
import hashlib
import json
import math
from pathlib import Path


def sha(path):return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--training-run',type=Path,required=True)
    parser.add_argument('--native',type=Path,required=True)
    parser.add_argument('--native-analysis',type=Path,required=True)
    parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args()
    training_file=args.training_run/'longitudinal.json'
    run=json.loads(training_file.read_text());native=json.loads(args.native.read_text());analysis=json.loads(args.native_analysis.read_text())
    assert run['status']=='complete' and len(run['steps'])==run['protocol']['steps']
    assert native['training_result_sha256']==sha(training_file)
    assert analysis['native_manifest_sha256']==sha(args.native)
    assert run['frozen_state_hashes_before']==run['frozen_state_hashes_after']
    assert len(native['rows'])==24 and len(analysis['rows'])==24
    last=str(run['protocol']['steps']);names=run['protocol']['conditions']
    native_summary={}
    for name in ['initial',*names]:
        rows=[r for r in analysis['rows'] if r['variant']==name]
        refs=[r for r in analysis['rows'] if r['variant']=='baseline_conv_backward']
        assert len(rows)==6
        pairs=[(r,next(b for b in refs if b['id']==r['id'])) for r in rows]
        native_summary[name]={
            'asr_matches_final_baseline':sum(r['normalized_asr_matches_baseline'] for r in rows),
            'any_clipping_cases':sum(r['native_metrics']['clipped_fraction']>0 for r in rows),
            'max_wave_relative_l2_from_baseline':max(r['audio_difference_from_final_baseline']['relative_l2'] for r in rows),
            'mean_absolute_pitch_difference_from_baseline_semitones':sum(abs(12*math.log2(r['praat']['median_f0_hz']/b['praat']['median_f0_hz'])) for r,b in pairs)/6,
            'mean_absolute_pitch_error_from_teacher_semitones':sum(abs(12*math.log2(r['praat']['median_f0_hz']/r['teacher_praat']['median_f0_hz'])) for r in rows)/6,
            'mean_harmonicity_db':sum(r['praat']['median_harmonicity_db'] for r in rows)/6}
    summary={'schema':1,'date':'2026-12-07','physical_device_measured':False,'perceptual_quality_reviewed':False,
        'scope':run['protocol']['scope'],'protocol':run['protocol'],'provenance':run['provenance'],
        'build':run['build'],'completed_updates_per_condition':len(run['steps']),
        'same_state_audits':run['same_state_audits'],
        'all_same_state_audits_passed':all(x['passed'] for x in run['same_state_audits']),
        'maximum_same_state_ozaki_gradient_relative_l2':max(x['error']['relative_l2'] for x in run['same_state_audits'] if x['condition']==names[1]),
        'final_candidate_style_difference':run['steps'][-1]['candidate_style_difference'],
        'final_fp32_control_style_difference':run['steps'][-1]['control_style_difference'],
        'initial_validation':run['initial_validation']['mean'],
        'final_validation':{name:run['evaluations'][last][name]['mean'] for name in names},
        'final_validation_ratios':run['final_validation_ratios'],'final_gates':run['final_gates'],
        'all_numeric_gates_passed':run['all_numeric_gates_passed'],'native_summary':native_summary,
        'frozen_weights_unchanged':True,'original_runtime_voice_unchanged':native['source_stock_voice_unchanged'],
        'elapsed_sec':run['elapsed_sec'],'host_process_peak_rss_mib':run['process_peak_rss_mib'],
        'evidence':{str(p):sha(p) for p in [training_file,args.native,args.native_analysis]},
        'training_source_sha256':run['source_sha256'],
        'native_source_sha256':{name:sha(Path(__file__).with_name(name)) for name in ['render_longitudinal_native.py','analyze_longitudinal_native.py']}}
    args.output.parent.mkdir(parents=True,exist_ok=True)
    args.output.write_text(json.dumps(summary,ensure_ascii=False,indent=2,allow_nan=False)+'\n')
    print(json.dumps({k:summary[k] for k in ['all_same_state_audits_passed','all_numeric_gates_passed','final_validation_ratios','native_summary']},ensure_ascii=False))


if __name__=='__main__':
    main()
