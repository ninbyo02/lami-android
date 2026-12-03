#!/usr/bin/env python3
"""Summarize separate validated workloads without pooling pilot and final runs."""
import argparse
import hashlib
import json
from pathlib import Path
import statistics


def read(path):
    return json.loads(Path(path).read_text())


def file_sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def compact(report):
    p = report['playout']
    llm = report.get('llm') or {}
    pulse = report.get('pulse_null')
    origin = report['origin_ns']
    rel = lambda key: None if llm.get(key) is None else (llm[key] - origin) / 1e6
    terminal = llm.get('terminal', {})
    evaluation_ms = terminal.get('eval_duration', 0) / 1e6
    spoken = [phrase for phrase in report['phrases'] if phrase['text'].strip()]
    return dict(
        output_dir=report['output_dir'], status=report['status'], error=report.get('error'),
        success_definition=report.get('success_definition'), mode=report['mode'],
        pcm_sink_configuration=report.get('pcm_sink_configuration'),
        realtime_sustainable=report.get('realtime_sustainable'),
        software_playout_gap_free=report.get('software_playout_gap_free'),
        null_sink_recovered_gap_free=report.get('null_sink_recovered_gap_free'),
        first_text_token_ms=rel('first_token_ns'),
        first_phrase_ms=spoken[0]['ready_ms'] if spoken else None,
        first_pcm_ms=p['first_pcm_ms'], first_non_silent_pcm_ms=p['first_non_silent_pcm_ms'],
        software_start_ms=p['first_playback_ms'],
        software_first_non_silent_playback_ms=p['first_non_silent_playback_ms'],
        source_rtf=report.get('source_generation_rtf'),
        source_generation_ms=report.get('source_generation_interval_ms'),
        wall_seconds=report['wall_seconds'], sink_setup_ms=report.get('sink_setup_ms'),
        audio_seconds=p['audio_seconds'], audio_frames=p['audio_frames'],
        pcm_f32_sha256=report['audio']['pcm_f32_sha256'],
        software_gap_count=p['underrun_count'], software_gap_total_ms=p['underrun_total_ms'],
        software_gap_max_ms=p['underrun_max_ms'],
        clock_max_wakeup_lateness_ms=p['clock_max_wakeup_lateness_ms'],
        pcm_producer_block_ms=p['producer_block_ms'],
        text=llm.get('text', ''), text_chars=len(llm.get('text', '')), spoken_phrases=len(spoken),
        text_sha256=hashlib.sha256(llm.get('text', '').encode()).hexdigest(),
        llm_request_ms=rel('request_ns'), llm_complete_ms=rel('completed_ns'),
        llm_request_active_overlap_with_tts_ms=report.get('llm_request_active_overlap_with_tts_ms'),
        llm_request_active_after_first_pcm_ms=report.get('llm_request_active_after_first_pcm_ms'),
        llm_request_active_overlap_with_playback_ms=report.get('llm_request_active_overlap_with_playback_ms'),
        overlap_note=report.get('overlap_note'),
        llm_reader_blocked_ms=report['llm_reader_blocked_ms'],
        llm_client_timings_backpressure_contaminated=report['llm_client_timings_backpressure_contaminated'],
        llm_server=dict(eval_count=terminal.get('eval_count'), eval_duration_ms=evaluation_ms or None,
            eval_tokens_per_second=(terminal.get('eval_count', 0) / (evaluation_ms / 1000)
                                    if evaluation_ms else None),
            total_duration_ms=terminal.get('total_duration', 0) / 1e6 or None,
            load_duration_ms=terminal.get('load_duration', 0) / 1e6 or None,
            prompt_eval_cached_count=terminal.get('prompt_eval_cached_count'),
            done_reason=terminal.get('done_reason')),
        pulse_null=None if pulse is None else {key:pulse.get(key) for key in [
            'measurement', 'transport', 'process_isolated', 'helper_pid', 'helper_exit_code',
            'parent_acknowledged_frames', 'transport_rpc_count', 'cleanup_errors',
            'callback_errors', 'callback_timestamp_origin',
            'first_server_started_ms', 'producer_first_pcm_ms', 'writer_start_ms',
            'recovered_underrun_count', 'recovered_underrun_total_ms', 'recovered_underrun_max_ms',
            'producer_block_ms', 'submitted_frames', 'requested_server_latency_ms',
            'requested_process_time_ms', 'pipe_capacity_bytes', 'application_queue_capacity_bytes',
            'observed_latency_min_ms', 'observed_latency_max_ms',
            'default_sink_unchanged', 'owned_module_unloaded']})


def group(directory, label):
    directory = Path(directory)
    paths = sorted(directory.glob('concurrent-*/report.json'))
    raw = [read(path) for path in paths]
    runs = [compact(report) for report in raw]
    replay_path = directory / 'tts-only-replay/report.json'
    replay_raw = read(replay_path) if replay_path.exists() else None
    replay = compact(replay_raw) if replay_raw else None
    isolated = read(directory / 'llm-alone.json')['summary']
    isolated_terminal = isolated['terminal']
    for report, run in zip(raw, runs):
        llm = report.get('llm') or {}
        terminal = llm.get('terminal', {})
        if replay_raw:
            identity = dict(
                text_equal=llm.get('text') == (replay_raw.get('llm') or {}).get('text'),
                pcm_hash_equal=report['audio']['pcm_f32_sha256'] == replay_raw['audio']['pcm_f32_sha256'],
                codec_sequences_equal=[x['codes'] for x in report['tts']] ==
                                      [x['codes'] for x in replay_raw['tts']])
            comparable = all(identity.values()) and report['status'] == replay_raw['status'] == 'passed'
            run['matched_replay'] = dict(**identity, comparison_valid=comparable,
                source_duration_change_percent=((run['source_rtf'] / replay['source_rtf'] - 1) * 100
                                                if comparable else None),
                first_pcm_change_ms=(run['first_pcm_ms'] - replay['first_pcm_ms'] if comparable else None),
                software_start_change_ms=(run['software_start_ms'] - replay['software_start_ms']
                                          if comparable else None))
        same_text = llm.get('text') == isolated['text']
        same_count = terminal.get('eval_count') == isolated_terminal['eval_count']
        run['llm_vs_isolated'] = dict(text_equal=same_text, eval_count_equal=same_count,
            isolated_eval_count=isolated_terminal['eval_count'],
            isolated_eval_duration_ms=isolated_terminal['eval_duration'] / 1e6,
            concurrent_eval_duration_change_percent=(
                (terminal['eval_duration'] / isolated_terminal['eval_duration'] - 1) * 100
                if same_text and same_count else None))
    valid = [run for run in runs if run['status'] == 'passed']
    metrics = ['first_pcm_ms', 'software_start_ms', 'source_rtf',
               'software_gap_count', 'software_gap_total_ms', 'software_gap_max_ms']
    stats = {key:dict(median=statistics.median(values), minimum=min(values), maximum=max(values))
             for key in metrics if (values := [run[key] for run in valid if run[key] is not None])}
    manifest = read(directory / 'run-manifest.json')
    return dict(label=label, directory=str(directory.resolve()), n_attempted=len(runs),
        n_completed_valid=len(valid), n_failed=len(runs) - len(valid),
        source_manifest_sha256=file_sha(directory / 'run-manifest.json'),
        source_sha256=manifest['source_sha256'], arguments=manifest['arguments'],
        native_library_sha256=manifest.get('native_library_sha256'),
        native_source_sha256=manifest.get('native_source_sha256'),
        environment=manifest['environment'], tts_load_seconds=manifest['tts_load_seconds'],
        residency=read(directory / 'llm-resident-before-concurrent.json'),
        successful_run_statistics=stats, individual_runs=runs, matched_tts_only_replay=replay)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--gpu', type=Path, required=True)
    parser.add_argument('--cpu', type=Path, required=True)
    parser.add_argument('--pilot-gpu', type=Path)
    parser.add_argument('--pilot-cpu4', type=Path)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    result = dict(
        measurement='Actual local LLM/TTS with measured PCM arrival and silent software/server sinks; no Android hardware or acoustic measurements.',
        success_definition='Completed text/EOS and data consistency; realtime and gap-free gates are separate.',
        statistics_note='Each condition is summarized separately. Pilot runs are not pooled with final candidates. A single CPU trial is not a repeated estimate.',
        conditions=dict(gpu=group(args.gpu, 'final GPU LLM'), cpu=group(args.cpu, 'final CPU LLM')),
        pilots={})
    for key, path in [('gpu', args.pilot_gpu), ('cpu4', args.pilot_cpu4)]:
        if path is not None:
            result['pilots'][key] = group(path, 'single-trial in-process Pulse baseline ' + key)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n')
    print(json.dumps(dict(output=str(args.output), conditions={key:{
        'n_completed_valid':value['n_completed_valid'], 'statistics':value['successful_run_statistics']}
        for key,value in result['conditions'].items()}), ensure_ascii=False))


if __name__ == '__main__':
    main()
