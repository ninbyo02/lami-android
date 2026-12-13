#!/usr/bin/env python3
"""Collect the CPU Android prototype and preserved pitch diagnosis evidence."""
import argparse
import json
from pathlib import Path
from profile_training import write_json,sha


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    for name in ['export','android','pitch','domain','longitudinal','kernel_checks','output']:
        parser.add_argument('--'+name.replace('_','-'),type=Path,required=True)
    parser.add_argument('--audit',type=Path)
    parser.add_argument('--baseline-android',type=Path)
    parser.add_argument('--baseline-audit',type=Path)
    args=parser.parse_args()
    paths={'export':args.export/'export-result.json','android':args.android/'android-result.json',
           'pitch':args.pitch,'domain':args.domain,'longitudinal':args.longitudinal,'kernel_checks':args.kernel_checks}
    data={k:json.loads(p.read_text()) for k,p in paths.items()}
    for name in ['audit','baseline_android','baseline_audit']:
        path=getattr(args,name)
        if path is not None:paths[name]=path;data[name]=json.loads(path.read_text())
    case=next(c for c in data['pitch']['cases'] if c['id']=='expanded-validation-02')
    names=['baseline_conv_backward','ozaki_cpu_replay_backward']
    def total(name):
        return next(r['total'] for r in data['longitudinal']['evaluations']['50'][name]['rows'] if r['id']==case['id'])
    difference=total(names[1])-total(names[0])
    cpp=data['export'];android=data['android']
    model=args.export/'speaker-update.pte'
    report={'schema':1,'date':'2026-12-07','user_preference':'long charging-time execution is acceptable',
            'scope':'fixed one-utterance speaker-loss CPU prototype, independent of LAMI production voice',
            'all_runtime_functional_gates_passed':cpp.get('status')=='host_cpp_one_update_passed' and android.get('functional_checks_passed',False),
            'android_gradient_update_and_save_executed':android.get('status')=='one_audio_one_update_saved',
            'android_optimizer_and_checkpoint_verified':android.get('android_adam_update_matches',False) and android.get('checkpoint_independently_verified',False),
            'original_eager_gradient_parity_passed':cpp.get('strict_eager_gradient_parity_passed',False) and android.get('strict_original_eager_gradient_parity_passed',False),
            'physical_phone_executed':False,'ozaki2_accelerator_in_android_prototype':False,
            'full_quality_objective_ported':False,'charging_scheduler_implemented':False,'process_restart_resume_verified':False,
            'production_voice_changed':False,'evidence':{k:{'path':str(p),'sha256':sha(p)} for k,p in paths.items()},
            'generated_model':{'path':str(model),'bytes':model.stat().st_size,'sha256':sha(model)},
            'portable_kernel_checks':{'passed':data['kernel_checks']['all_passed'],'backward_cases':len(data['kernel_checks']['rows']),
                                      'padding_cases':len(data['kernel_checks'].get('padding_rows',[]))},
            'pitch_outlier':{'id':case['id'],'text':case['text'],'total_loss_candidate_minus_baseline':difference,
                'weighted_pitch_term_differences':case['candidate_minus_baseline_weighted_pitch_terms'],
                'mean_height_fraction_of_total_excess':case['candidate_minus_baseline_weighted_pitch_terms']['mean_height']/difference,
                'teacher_praat':case['teacher_praat'],
                'variants':[{k:r[k] for k in ['variant','float32_praat','native_int8_praat']} for r in case['variants']]},
            'controlled_synthesis':{k:data['domain'][k] for k in ['candidate_minus_baseline_praat_median_semitones',
                                      'int8_minus_float_praat_median_semitones','native_rng_identical_to_training']},
            'export':{k:cpp.get(k) for k in ['status','protocol','adapter_gradient_error','original_joint_gradient_error',
                'rewrite_only_gradient_error','cpp_vs_joint_gradient_error','gradient_error','one_update_error_vs_original_eager',
                'pte_bytes','pte_sha256','process_peak_rss_mib','frozen_weights_unchanged','stages']},
            'android':android}
    for name in ['audit','baseline_android','baseline_audit']:
        if name in data:report[name]=data[name]
    write_json(args.output,report)
    print({'output':str(args.output),'functional_pass':report['all_runtime_functional_gates_passed'],
           'original_eager_parity_pass':report['original_eager_gradient_parity_passed']})


if __name__=='__main__':main()
