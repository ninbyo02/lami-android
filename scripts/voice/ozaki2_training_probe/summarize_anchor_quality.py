#!/usr/bin/env python3
"""Summarize the YIN repair, train-only calibration and both training scopes."""
import argparse
import json
from pathlib import Path
from profile_training import sha,write_json,event


def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--root',type=Path,required=True);p.add_argument('--output',type=Path,required=True)
    args=p.parse_args();root=args.root
    paths=dict(assessment=root/'assessment/quality-port.json',independent_pitch=root/'independent-pitch.json',
        calibration=root/'host/calibration.json',host_protocol=root/'host/protocol.json',host_ablation=root/'host/ablation.json',
        quality_export=root/'quality-export/quality-export.json',full_export=root/'full-export/full-quality-export.json',
        android_features=root/'android-features/android-quality-features.json',android_training=root/'android-full/android-full-quality.json',
        android_audit=root/'audit/full-quality-audit.json',joint_check=root/'joint-check.json',
        host_native=root/'host-native/native.json',host_native_analysis=root/'host-native-analysis/native-analysis.json',host_native_quality=root/'host-native-quality/native-speaker.json',
        device_native=root/'native/native.json',device_native_analysis=root/'native-analysis/native-analysis.json',device_native_quality=root/'native-quality/native-speaker.json')
    data={key:json.loads(path.read_text()) for key,path in paths.items()}
    assessment,calibration,host,features,training,audit=(data[key] for key in ['assessment','calibration','host_ablation','android_features','android_training','android_audit'])
    assert assessment['quality_revision']=='anchor_ac_v1' and assessment['all_padded_train29_passed'] and assessment['all_real_generated_cases_passed'] and assessment['all_synthetic_cases_passed']
    assert data['independent_pitch']['all_checks_passed']
    assert len(features['rows'])==29 and features['all_reference_quality_train29_passed'] and all(row['voiced_mask_equal'] for row in features['rows'])
    fixed=[row for row in features['rows'] if row['previous_false_frame_11_voiced'] is not None]
    assert len(fixed)==2 and all(row['previous_false_frame_11_voiced'] is False for row in fixed)
    assert all(row['voiced_count']==0 and row['refused'] for row in features['invalid_input_checks'])
    assert calibration['calibration_train_count']==29 and not calibration['validation_used']
    assert all(row['status']=='complete' and row['completed_updates']==29 for row in host['conditions'])
    assert host['frozen_weights_unchanged'] and not host['validation_used_for_training'] and not host['validation_used_for_calibration']
    assert training['status']=='three_full_quality_updates_and_guards_passed' and training['quality_revision']=='anchor_ac_v1'
    assert training['dataset_sha256']==audit['dataset_sha256'] and audit['quality_revision']=='anchor_ac_v1'
    assert training['calibration_sha256']==sha(paths['calibration'])==data['full_export']['calibration_sha256']
    assert features['apk_sha256']==training['apk_sha256']==sha(root/'anchor-quality-tested.apk')
    assert sha(root/'android-full/step-0003.bin')==training['final_checkpoint_sha256']
    for group,count in [('host_native',28),('device_native',21)]:
        assert len(data[group]['rows'])==count and data[group]['source_stock_voice_unchanged']
    snapshot=json.loads((root/'tested-source-sha256.json').read_text())
    assert all(sha(root/'tested-source'/name)==digest for name,digest in snapshot.items())
    result=dict(schema=1,date='2026-12-07',scope='corrected YIN anchor policy and train-only robust calibration; host train29 ablation; API35 emulator fixed-text 3-update proof',
        quality_revision='anchor_ac_v1',anchor_ac_rms_relative_floor=.03,anchor_ac_rms_absolute_floor=1e-4,
        hard_and_soft_voicing_require_anchor_energy=True,original_training_sources_patched=False,
        host_quality_feature_and_mask_checks_passed=True,android_quality_train29_checks_passed=True,
        android_max_quality_feature_relative_l2=max(row['quality_error_vs_corrected_reference']['relative_l2'] for row in features['rows']),
        fixed_false_voiced_frames=[dict(id=row['id'],frame=11,voiced=False,corrected_voiced_count=row['quality_voiced_count']) for row in fixed],
        independent_pitch_checks=data['independent_pitch'],android_invalid_input_checks=features['invalid_input_checks'],
        android_quality_only_gradient_error=features['quality_backward']['error_vs_corrected_reference'],
        quality_only_gradient_test_weights={key:calibration['old_weights'][key] for key in ['pitch_weight','spectral_weight']},
        speaker_feature_cache_reused=True,speaker_cache_report_sha256=features['speaker_cache_report_sha256'],
        corrected_quality_features_recomputed_on_android=True,quality_feature_pipeline_seconds=features['elapsed_seconds'],
        calibration_executed_on='host',calibration_train_count=29,calibration_aggregation=calibration['aggregation'],
        calibration=calibration,validation_used_for_calibration=False,validation_used_for_training=False,test_split_used=False,
        host_condition_update_counts={row['condition']:row['completed_updates'] for row in host['conditions']},
        host_common_evaluation_revision=host['common_evaluation_revision'],host_common_evaluation_weights=host['common_evaluation_weights'],
        host_validation_ratios_to_initial=host['validation_ratios_to_initial'],host_validation=host['validation'],
        android_matched_text='「ありがとう」',android_matched_text_count=1,android_committed_updates=3,
        android_full_objective_execution_passed=True,android_update_metrics=training['updates'],
        independent_adam_checks=training['independent_adam_checks'],invalid_native_outputs_rejected=training['invalid_native_output_checks'],
        nonfinite_target_rejected=True,idempotent_retry_skipped_update=training['idempotent_retry']['already_committed'],
        android_queue_seconds=training['queue_elapsed_seconds'],android_sampled_process_hwm_mib=training['sampled_process_hwm_mib'],
        strict_gradient_relative_l2_limit=1e-4,strict_android_ttl_gradient_checks_passed=audit['all_strict_gradient_checks_passed'],
        same_state_audits=audit['same_state_audits'],saved_joint_vs_eager_check_passed=data['joint_check']['passed'],
        android_final_trajectory_error=audit['final_trajectory_error'],android_validation_ratios_to_initial=audit['validation_ratios_to_initial'],
        android_validation=audit['validation'],host_native_audio_quality=data['host_native_quality']['summaries'],
        host_native_asr_praat_summaries=data['host_native_analysis']['summaries'],device_native_audio_quality=data['device_native_quality']['summaries'],
        device_native_asr_praat_summaries=data['device_native_analysis']['summaries'],native_audio_objective_excludes_TE_and_anchor=True,
        host_native_clips=28,device_native_clips=21,host_29_text_results_are_not_android_3_update_results=True,
        arbitrary_generated_text_training_on_android_supported=False,physical_phone_executed=False,ozaki2_android_acceleration_used=False,
        perceptual_voice_quality_reviewed=False,quality_acceptance_established=False,production_voice_changed=False,accuracy_gate_waived=False,
        evidence={key:dict(path=str(path),sha256=sha(path)) for key,path in paths.items()},
        tested_apk=dict(path=str(root/'anchor-quality-tested.apk'),sha256=sha(root/'anchor-quality-tested.apk')),
        source_snapshot_manifest=dict(path=str(root/'tested-source-sha256.json'),sha256=sha(root/'tested-source-sha256.json')))
    args.output.parent.mkdir(parents=True,exist_ok=True);write_json(args.output,result)
    event('complete',yin_repair=True,calibration=True,android_execution=True,android_gradient=result['strict_android_ttl_gradient_checks_passed'],quality_acceptance=False)


if __name__=='__main__':main()
