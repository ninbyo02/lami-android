#!/usr/bin/env python3
"""Keep functional passes separate from failed accuracy and untested quality."""
import argparse
import json
from pathlib import Path
from profile_training import sha, write_json, event


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    paths = dict(export=args.root/'export/cached-export.json', teacher=args.root/'teacher-cache/android-teacher-features.json',
                 android=args.root/'android-run2/multi-training-result.json', host=args.root/'host/host-training.json',
                 comparison=args.root/'comparison/cached-comparison.json', native=args.root/'native/native.json',
                 analysis=args.root/'native-analysis/native-analysis.json', speaker=args.root/'native-speaker/native-speaker.json',
                 repeatability=args.root/'native-repeatability.json')
    reports = {key: json.loads(path.read_text()) for key, path in paths.items()}
    a, t, c, n, s = (reports[key] for key in ['android', 'teacher', 'comparison', 'native', 'speaker'])
    assert a['status'] == 'six_updates_restart_and_input_checks_passed'
    assert t['all_feature_checks_passed'] and a['apk_sha256'] == t['apk_sha256'] == sha(args.root/'multi-training-tested.apk')
    assert a['model_sha256'] == c['model_sha256'] == reports['export']['model_sha256']
    assert a['dataset_sha256'] == c['dataset_sha256'] == reports['host']['dataset_sha256']
    assert n['source_stock_voice_unchanged'] and not n['production_voice_changed']
    assert len(n['rows']) == 21 and all(row['samples'] > 0 for row in n['rows'])
    assert reports['repeatability']['all_repeats_byte_exact']
    assert a['continuous_equals_restart_byte_exact'] and all(r['checkpoint_unchanged'] for r in a['negative_checks'])
    assert sha(args.root/'android-run2/main-step-0006.bin') == a['final_checkpoint_sha256']
    assert (args.root/'android-run2/main-step-0006.bin').read_bytes() == (args.root/'android-run2/restart-step-0006.bin').read_bytes()
    durations = []
    for path in (args.root/'android-run2').glob('report-multi6b_step*-*.json'):
        report = json.loads(path.read_text())
        if report.get('status') == 'updates_saved':
            durations.append(report['elapsed_ms']/1000)
    assert len(durations) == 6
    resource = json.loads((args.root/'resource-observations.json').read_text())
    asleep = 'mWakefulness=Asleep' in (args.root/'power-during-multi-training.txt').read_text()
    assert asleep
    acoustic = {(r['variant'], r['id']): r for r in reports['analysis']['rows']}
    pitch_rows = []
    for (variant, id), row in acoustic.items():
        if variant == 'android6' and row['split'] == 'validation':
            host = acoustic['host6', id]
            pitch_rows.append(dict(id=id, android_median_f0_hz=row['praat']['median_f0_hz'],
                host_median_f0_hz=host['praat']['median_f0_hz'],
                median_f0_relative_difference=row['praat']['median_f0_hz']/host['praat']['median_f0_hz']-1,
                android_voiced_frames=row['praat']['voiced_frames'], host_voiced_frames=host['praat']['voiced_frames']))
    snapshot = json.loads((args.root/'tested-source-sha256.json').read_text())
    # Documentation and this summarizer can be added after the long device run.
    snapshot_verified = all(sha(args.root/'tested-source'/name) == digest for name, digest in snapshot.items())
    assert snapshot_verified
    result = dict(schema=1, date='2026-12-07', scope='API35 x86_64 emulator CPU; 3 cached teacher targets x 2 rounds; fixed generated text',
        functional_checks_passed=True, multi_audio_training_executed_on_android=True,
        android_teacher_extraction_passed=t['all_feature_checks_passed'], screen_asleep_during_compute=asleep,
        committed_updates=6, ordered_sample_ids=[r['sample_id'] for r in a['updates']],
        cursor_restored_at_step=4, continuous_equals_restart_byte_exact=a['continuous_equals_restart_byte_exact'],
        rejected_input_changes=[r['test'] for r in a['negative_checks']], idempotent_retry_passed=a['idempotent_retry']['already_committed'],
        independent_adam_max_ttl_rms=max(r['errors']['ttl']['rms'] for r in a['independent_adam_checks']),
        independent_adam_max_m_relative_l2=max(r['errors']['m']['relative_l2'] for r in a['independent_adam_checks']),
        independent_adam_max_v_relative_l2=max(r['errors']['v']['relative_l2'] for r in a['independent_adam_checks']),
        update_elapsed_seconds=durations, six_update_queue_elapsed_seconds=a['background_elapsed_seconds'],
        max_sampled_compute_process_hwm_mib=max(r['vm_hwm_kib'] for r in resource['rows'])/1024,
        resource_caveat='Emulator measurements, including cold start; not NX733J speed, total app memory, thermal or energy measurements',
        strict_gradient_relative_l2_limit=c['strict_gradient_relative_l2_limit'],
        strict_gradient_checks_passed=c['all_strict_gradient_checks_passed'],
        same_state_gradient_errors=[dict(step=r['step'], **r['gradient_error'], passed=r['passed']) for r in c['same_state_audits']],
        final_style_trajectory_passed=c['final_style_trajectory_passed'], final_trajectory_error=c['final_trajectory_error'],
        train_only_losses=c['train_only_losses'], native_clip_count=len(n['rows']),
        native_asr_summaries=reports['analysis']['summaries'], native_speaker_summaries=s['summaries'],
        native_pitch_comparison=pitch_rows, native_fixed_seed_repeatability_byte_exact=True,
        native_repeatability_control_calls=len(reports['repeatability']['records']),
        native_speaker_metric_independent=False, perceptual_voice_quality_reviewed=False,
        full_quality_objective_ported=False, arbitrary_generated_text_training_supported=False,
        physical_phone_executed=False, ozaki2_android_acceleration_used=False,
        quality_acceptance_established=False, production_voice_changed=False, accuracy_gate_waived=False,
        tested_source_snapshot_verified=True, evidence={key: dict(path=str(path), sha256=sha(path)) for key, path in paths.items()},
        tested_apk=dict(path=str(args.root/'multi-training-tested.apk'), sha256=sha(args.root/'multi-training-tested.apk')),
        source_snapshot_manifest=dict(path=str(args.root/'tested-source-sha256.json'), sha256=sha(args.root/'tested-source-sha256.json')),
        final_checkpoint=dict(path=str(args.root/'android-run2/main-step-0006.bin'), sha256=a['final_checkpoint_sha256']))
    args.output.parent.mkdir(parents=True, exist_ok=True)
    write_json(args.output, result)
    event('complete', functional_pass=True, strict_gradient_pass=result['strict_gradient_checks_passed'])


if __name__ == '__main__':
    main()
