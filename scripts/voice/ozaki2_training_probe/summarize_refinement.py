#!/usr/bin/env python3
"""Keep persistence passes separate from unresolved precision/quality gates."""
import argparse
import json
from pathlib import Path
from profile_training import write_json,sha


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root',type=Path,default=Path('artifacts/ondevice-tts-20261207-refinement'))
    parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args()
    locations={'gate':args.root/'gate-analysis/gate-sensitivity.json','trace':args.root/'trace-analysis.json',
        'resume':args.root/'resume-v3/resume-result.json','idempotency':args.root/'idempotency/idempotency-result.json',
        'charging':args.root/'charging/charging-result.json','high_precision':args.root/'float64-reproduction/float64-control.json',
        'android':args.root/'android-gate-trace/android-result.json'}
    data={name:json.loads(path.read_text()) for name,path in locations.items()}
    assert data['resume']['status']=='restart_and_interruption_checks_passed'
    assert data['resume']['continuous_equals_restart_byte_exact'] and data['idempotency']['all_passed']
    assert (args.root/'resume-v3/continuous-state.bin').read_bytes()==(args.root/'resume-v3/resumed-state.bin').read_bytes()
    assert data['charging']['status']=='charging_boundary_checks_passed'
    assert data['charging']['unplug_preserved_checkpoint_byte_exact']
    assert not data['gate']['quality_gate_waived'] and not data['android']['strict_original_eager_gradient_parity_passed']
    source_paths=[Path('diagnostics/voice-learning-smoke/src/main/java/io/github/ninbyo02/lami/voicelearningprobe')/name
                  for name in ['ProbeActivity.java','ResumeProbeActivity.java','TrainingState.java']]
    report={'schema':1,'date':'2026-12-07','scope':'fixed one-utterance speaker-loss Android x86_64 emulator refinement',
        'physical_phone_executed':False,'production_voice_changed':False,'full_quality_objective_ported':False,
        'automatic_scheduler_implemented':False,'native_call_preemptible':False,'production_ready':False,
        'persistence_checks_passed':True,'charging_boundary_checks_passed':True,
        'strict_original_gradient_gate_passed':False,'branch_counterfactual_is_a_model_fix':False,
        'evidence':{name:{'path':str(path),'sha256':sha(path)} for name,path in locations.items()},
        'current_android_source_hashes':{str(path):sha(path) for path in source_paths},
        'gradient_diagnosis':data['gate'],'trace_group_maxima':data['trace']['group_maxima'],
        'trace_observation_did_not_change_gradient':data['trace']['android_gradient_error_with_vs_without_trace_outputs'],
        'high_precision_control':data['high_precision'],'resume':data['resume'],
        'idempotency':data['idempotency'],'charging':data['charging']}
    write_json(args.output,report)
    print({'output':str(args.output),'persistence_passed':True,'charging_boundaries_passed':True,'original_gradient_gate_passed':False})


if __name__=='__main__':main()
