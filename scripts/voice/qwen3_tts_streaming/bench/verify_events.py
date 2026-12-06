"""Independent post-run reconstruction from accepted-PCM event timestamps."""
import argparse
from array import array
import hashlib
import json
from pathlib import Path


def verify(directory):
    directory = Path(directory)
    report = json.loads((directory / 'report.json').read_text())
    events = [json.loads(line) for line in (directory / 'events.jsonl').read_text().splitlines()]
    rate = report['playout']['sample_rate']
    accepted = [event for event in events if event['event'] == 'pcm_accepted']
    available = [event for event in events if event['event'] == 'pcm_available']
    starts = [event for event in events if event['event'] == 'playback_started']
    problems = []
    if len(starts) != (1 if accepted else 0):
        problems.append('Unexpected number of whole-conversation playback starts')
    first_start = starts[0]['monotonic_ns'] if starts else None
    # Independent sample-balance integration: drain the accumulated queue by
    # elapsed wall time, then add the newly accepted samples. This deliberately
    # does not call PlayoutLedger or reproduce its per-segment scheduling code.
    last_wall = first_start
    buffered_samples = 0.0
    had_audio = False
    gaps = []
    for event in accepted:
        arrival = max(first_start, event['monotonic_ns'])
        needed_samples = (arrival - last_wall) * rate / 1e9
        if had_audio and needed_samples - buffered_samples > 1e-7:
            empty_at = last_wall + round(buffered_samples * 1e9 / rate)
            gaps.append((empty_at, arrival))
        buffered_samples = max(0.0, buffered_samples - needed_samples) + event['frames']
        last_wall = arrival
        had_audio = True
    end = None if last_wall is None else last_wall + round(buffered_samples * 1e9 / rate)
    accepted_frames = sum(row['frames'] for row in accepted)
    available_frames = sum(row['frames'] for row in available)
    pcm = (directory / 'speech.f32').read_bytes()
    stored_frames = len(pcm) // 4
    if len(pcm) % 4:
        problems.append('PCM byte alignment')
    tts_frames = sum(row['pcm_samples'] for row in report['tts'])
    if len({accepted_frames, available_frames, stored_frames, tts_frames,
            report['playout']['audio_frames'], report['audio']['frames']}) != 1:
        problems.append('PCM frame conservation failed')
    if hashlib.sha256(pcm).hexdigest() != report['audio']['pcm_f32_sha256']:
        problems.append('PCM digest mismatch')
    reconstructed_total = sum(last - first for first, last in gaps) / 1e6
    if len(gaps) != report['playout']['underrun_count']:
        problems.append('Underrun count reconstruction differs')
    if abs(reconstructed_total - report['playout']['underrun_total_ms']) > 1e-4:
        problems.append('Underrun duration reconstruction differs')
    expected_end_ms = None if end is None else (end - report['origin_ns']) / 1e6
    if (expected_end_ms is None) != (report['playout']['playback_end_ms'] is None) or (
            expected_end_ms is not None and abs(expected_end_ms - report['playout']['playback_end_ms']) > 1e-4):
        problems.append('Playback end reconstruction differs')
    if report['playout']['unplayed_accepted_frames']:
        problems.append('Successful run did not play all accepted samples')
    spoken = [row for row in report['phrases'] if row['text'].strip()]
    if len(spoken) != len(report['tts']):
        problems.append('Phrase loss or duplication')
    if ''.join(row['text'] for row in report['phrases']) != report['llm']['text']:
        problems.append('Phrase text reconstruction differs from LLM')
    for phrase, tts in zip(spoken, report['tts']):
        if phrase['index'] != tts['phrase_index'] or phrase['text'] != tts['text']:
            problems.append('Phrase order mismatch')
    return dict(passed=not problems, problems=problems,
        reconstructed_underrun_count=len(gaps), reconstructed_underrun_total_ms=reconstructed_total,
        reconstructed_playback_end_ms=expected_end_ms, accepted_pcm_frames=accepted_frames,
        available_pcm_frames=available_frames, stored_pcm_frames=stored_frames,
        tts_pcm_frames=tts_frames, spoken_phrases=len(spoken),
        method='Independent sample-balance integration from actual accepted PCM timestamps; drains queued samples by elapsed wall time before adding new arrivals')


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('directory', type=Path)
    args = parser.parse_args()
    result = verify(args.directory)
    (args.directory / 'event-verification.json').write_text(json.dumps(result, indent=2) + '\n')
    print(json.dumps(result))
    raise SystemExit(0 if result['passed'] else 1)
