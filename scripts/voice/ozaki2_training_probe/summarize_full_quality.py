#!/usr/bin/env python3
"""Record full-objective execution without promoting failed accuracy/quality."""
import argparse
import json
from pathlib import Path
from profile_training import sha,write_json,event


def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--root',type=Path,required=True);p.add_argument('--output',type=Path,required=True)
    args=p.parse_args();r=args.root
    paths=dict(float32_assessment=r/'assessment-v2/quality-port.json',float64_assessment=r/'assessment-v4-fp64/quality-port.json',
        isolated_quality_export=r/'quality-export-v1/quality-export.json',full_export=r/'full-export-v2/full-quality-export.json',
        android_features=r/'android-features/android-quality-features.json',android_updates=r/'android-full/android-full-quality.json',
        audit=r/'audit-final/full-quality-audit.json',yin_diagnosis=r/'yin-anchor-diagnosis.json',
        joint_check=r/'joint-check.json',export_diagnosis=r/'export-diagnosis/full-export-diagnosis.json',
        native=r/'native/native.json',native_analysis=r/'native-analysis/native-analysis.json',native_speaker=r/'native-speaker/native-speaker.json')
    data={k:json.loads(path.read_text()) for k,path in paths.items()}
    features,updates,audit=(data[k] for k in ['android_features','android_updates','audit'])
    assert updates['status']=='three_full_quality_updates_and_guards_passed'
    assert features['apk_sha256']==updates['apk_sha256']==sha(r/'full-quality-tested.apk')
    assert updates['model_sha256']==data['full_export']['model_sha256']
    assert updates['dataset_sha256']==audit['dataset_sha256']
    assert sha(r/'android-full/step-0003.bin')==updates['final_checkpoint_sha256']
    assert len(updates['updates'])==3 and len(updates['invalid_native_output_checks'])==2
    assert all(row['checkpoint_remained_initial'] for row in updates['invalid_native_output_checks'])
    assert len(data['native']['rows'])==21 and data['native']['source_stock_voice_unchanged']
    diagnosis=data['yin_diagnosis']['rows']
    assert all(row['anchor_ac_rms']==0 and row['compared_raw_span_range']==0 and row['float32_voiced'] for row in diagnosis)
    acoustic={(row['variant'],row['id']):row for row in data['native_analysis']['rows']}
    native_pitch=[]
    for (variant,id),row in acoustic.items():
        if variant=='android3' and row['split']=='validation':
            host=acoustic['host3',id]
            native_pitch.append(dict(id=id,android_median_f0_hz=row['praat']['median_f0_hz'],host_median_f0_hz=host['praat']['median_f0_hz'],
                median_f0_relative_difference=row['praat']['median_f0_hz']/host['praat']['median_f0_hz']-1,
                voiced_frame_difference=row['praat']['voiced_frames']-host['praat']['voiced_frames']))
    snapshot=json.loads((r/'tested-source-sha256.json').read_text())
    assert all(sha(r/'tested-source'/name)==digest for name,digest in snapshot.items())
    result=dict(schema=1,date='2026-12-07',scope='API35 x86_64 emulator; fixed matched text usual-thanks; three mixed-precision full-objective updates',
        all_original_loss_terms_implemented=True,quality_compute_precision='float64',tts_wavlm_ttl_precision='float32',
        calibration_weights=data['full_export']['calibration'],train29_speaker_centroid_computed_on_android=True,
        all_android_speaker_features_passed=features['all_speaker_features_passed'],selected_quality_target_passed=features['selected_quality_target_passed'],
        all_original_quality_train29_passed=features['all_original_quality_train29_passed'],
        failed_original_quality_ids=[row['id'] for row in features['rows'] if not row['original_quality_passed']],
        original_constant_anchor_voicing_issue_confirmed=True,yin_diagnosis=diagnosis,
        original_float32_quality_math_equivalence_established=False,original_quality_algorithm_changed=False,calibration_recomputed=False,
        quality_only_android_gradient_passed=features['quality_backward']['strict_gradient_passed'],
        quality_only_android_gradient_error=features['quality_backward']['error_vs_original_float64_quality'],
        float64_host_real_wave_controls_passed=data['float64_assessment']['all_real_generated_cases_passed'],
        float64_host_harmonic_controls_passed=data['float64_assessment']['all_synthetic_cases_passed'],
        committed_updates=3,full_objective_android_execution_passed=True,updates=updates['updates'],
        independent_adam_checks=updates['independent_adam_checks'],native_invalid_voiced_outputs_rejected=updates['invalid_native_output_checks'],
        nonfinite_quality_target_rejected=True,idempotent_retry_skipped_update=updates['idempotent_retry']['already_committed'],
        queue_elapsed_seconds=updates['queue_elapsed_seconds'],sampled_process_hwm_mib=updates['sampled_process_hwm_mib'],
        teacher_feature_elapsed_seconds=features['elapsed_seconds'],centroid_errors=updates['centroid_errors'],
        strict_ttl_gradient_relative_l2_limit=1e-4,strict_ttl_gradient_checks_passed=audit['all_strict_gradient_checks_passed'],
        same_state_audits=audit['same_state_audits'],portable_eager_controls_passed=audit['all_portable_controls_passed'],
        saved_joint_vs_eager_check_passed=data['joint_check']['passed'],
        joint_capture_error=data['export_diagnosis']['joint_capture_error'],portable_rewrite_only_error=data['export_diagnosis']['rewrite_only_error'],
        final_trajectory_error=audit['final_trajectory_error'],validation_ratio_checks_passed=audit['all_validation_ratio_checks_passed'],
        validation_ratio_limits=audit['validation_ratio_limits'],validation_ratios_android_to_host=audit['validation_ratios_android_to_host'],
        validation_ratios_to_initial=audit['validation_ratios_to_initial'],
        validation=audit['validation'],native_clip_count=len(data['native']['rows']),native_asr=data['native_analysis']['summaries'],
        native_speaker=data['native_speaker']['summaries'],native_speaker_metric_independent=False,
        native_pitch_comparison=native_pitch,guard_finite_gradient_verification_runtime='host C++',
        guard_android_observation='invalid quality output rejected; initialized checkpoint preserved at step zero',
        physical_phone_executed=False,ozaki2_android_acceleration_used=False,arbitrary_generated_text_training_supported=False,
        perceptual_voice_quality_reviewed=False,quality_acceptance_established=False,production_voice_changed=False,accuracy_gate_waived=False,
        evidence={key:dict(path=str(path),sha256=sha(path)) for key,path in paths.items()},
        tested_apk=dict(path=str(r/'full-quality-tested.apk'),sha256=sha(r/'full-quality-tested.apk')),
        source_snapshot_manifest=dict(path=str(r/'tested-source-sha256.json'),sha256=sha(r/'tested-source-sha256.json')))
    args.output.parent.mkdir(parents=True,exist_ok=True);write_json(args.output,result)
    event('complete',functional=True,strict_ttl_gradient=result['strict_ttl_gradient_checks_passed'],quality_acceptance=False)


if __name__=='__main__':main()
