#!/usr/bin/env python3
"""Aggregate background reliability and teacher-feature evidence without waiving TTS gates."""
import argparse
import json
from pathlib import Path
from profile_training import write_json,sha


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root',type=Path,default=Path('artifacts/ondevice-tts-20261207-background'))
    parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args();root=args.root
    paths={'background':root/'background-v4/background-result.json',
        'multi_audio':root/'multi-audio/multi-audio-assessment.json',
        'portable_features':root/'android-teacher-features/android-teacher-features.json',
        'xnnpack_features':root/'android-teacher-features-xnnpack/android-teacher-features.json',
        'feature_export':root/'teacher-features/teacher-features.json',
        'xnnpack_export':root/'teacher-features-xnnpack-v2/teacher-features.json'}
    data={key:json.loads(path.read_text()) for key,path in paths.items()}
    assert data['background']['status']=='background_charging_and_recovery_passed'
    assert all(data[key]['all_feature_checks_passed'] for key in ['portable_features','xnnpack_features'])
    assert data['multi_audio']['all_cached_targets_passed'] and data['multi_audio']['all_masked_padding_passed']
    assert data['portable_features']['apk_sha256']==data['xnnpack_features']['apk_sha256']
    assert sha(root/'background-tested.apk')==data['background']['apk_sha256']
    previous=Path('artifacts/ondevice-tts-20261207-refinement/resume-v3/continuous-state.bin')
    assert (root/'background-v4/state-final.bin').read_bytes()==previous.read_bytes()
    power=(root/'background-v4/power-during-native.txt').read_text();assert 'mWakefulness=Asleep' in power
    comparisons=[]
    for row in data['portable_features']['rows']:
        fast=next(r for r in data['xnnpack_features']['rows'] if r['id']==row['id'])
        comparisons.append({'id':row['id'],'seconds':row['valid_samples']/24000,
            'portable_ms':row['elapsed_ms'],'xnnpack_ms':fast['elapsed_ms'],
            'portable_max_feature_relative_l2':max(e['relative_l2'] for e in row['errors_vs_original_unpadded_torch'].values()),
            'xnnpack_max_feature_relative_l2':max(e['relative_l2'] for e in fast['errors_vs_original_unpadded_torch'].values())})
    sources=[Path('diagnostics/voice-learning-smoke/src/main/java/io/github/ninbyo02/lami/voicelearningprobe')/name
             for name in ['TrainingState.java','TrainingSession.java','TrainingProcessService.java','ChargingTrainingWorker.java','BackgroundProbeActivity.java','TeacherFeaturesActivity.java']]
    report={'schema':1,'date':'2026-12-07','scope':'API35 x86_64 emulator; finite one-audio training queue and variable-length frozen teacher-feature extraction',
        'physical_phone_executed':False,'production_voice_changed':False,'tts_gradient_gate_waived':False,
        'tts_gradient_equivalence_passed':False,'full_quality_objective_ported':False,'multi_audio_training_executed_on_android':False,
        'background_queue_tests_passed':True,'screen_asleep_during_compute':True,
        'native_stop_uses_process_exit':True,'native_kernel_cooperative_cancellation':False,
        'background_equals_previous_foreground_state_byte_exact':True,
        'worker_process_recovery_trigger':data['background']['worker_process_recovery_trigger'],
        'system_only_recovery_within_90_seconds_verified':data['background']['worker_process_recovery_trigger']=='system',
        'teacher_feature_comparison':comparisons,
        'evidence':{key:{'path':str(path),'sha256':sha(path)} for key,path in paths.items()},
        'current_source_hashes':{str(path):sha(path) for path in sources},**data}
    write_json(args.output,report)
    print({'output':str(args.output),'background_passed':True,'teacher_features_passed':True,'TTS_gradient_gate_passed':False})


if __name__=='__main__':main()
