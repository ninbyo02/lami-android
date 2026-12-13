#!/usr/bin/env python3
"""Local ASR/Praat observations for initial, host and Android INT8 clips."""
import argparse
import importlib.metadata
import json
from pathlib import Path
import subprocess
import sys
import numpy as np
from analyze_longitudinal_native import normalize
from host_backend import error_metrics
from profile_training import sha, write_json, event


def edit_distance(left, right):
    previous = list(range(len(right) + 1))
    for i, a in enumerate(left, 1):
        current = [i]
        for j, b in enumerate(right, 1):
            current.append(min(current[-1] + 1, previous[j] + 1, previous[j-1] + (a != b)))
        previous = current
    return previous[-1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--clone-root', type=Path, default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    parser.add_argument('--native', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--host-variant', default='host6')
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=False)
    sys.path[:0] = [str(args.clone_root/'reports/qwen-clear-high-20261124'),
                   str(args.clone_root/'evaluation/asr_deps'), str(args.clone_root/'research/pitch-audit/deps')]
    from analyze_target import acoustic
    from faster_whisper import WhisperModel
    pin = json.loads((args.clone_root/'evaluation/asr-model-manifest.json').read_text())
    for item in pin['files']:
        assert sha(Path(pin['directory'])/item['name']) == item['sha256']
    recognizer = WhisperModel(pin['directory'], device='cpu', compute_type='int8', cpu_threads=2, num_workers=1, local_files_only=True)
    manifest = json.loads(args.native.read_text())
    by_key = {(r['variant'], r['id']): r for r in manifest['rows']}
    cache, pitch_cache, rows = {}, {}, []

    def recognize(path):
        key = sha(path)
        if key not in cache:
            raw = subprocess.check_output(['ffmpeg', '-nostdin', '-v', 'error', '-threads', '1', '-i', str(path), '-ar', '16000', '-ac', '1', '-f', 'f32le', 'pipe:1'])
            segments, _ = recognizer.transcribe(np.frombuffer(raw, dtype='<f4'), language='ja', beam_size=5, temperature=0,
                                               condition_on_previous_text=False, vad_filter=False)
            cache[key] = ''.join(s.text for s in segments)
        return cache[key]

    def pitch(path):
        key = sha(path)
        if key not in pitch_cache:
            pitch_cache[key] = acoustic(path)
        return pitch_cache[key]

    for row in manifest['rows']:
        assert sha(row['audio']) == row['sha256'] and sha(row['reference_audio']) == row['reference_sha256']
        baseline, initial = (by_key[(variant, row['id'])] for variant in [args.host_variant, 'initial'])
        assert sha(row['float_audio']) == row['float_sha256']
        actual, reference, original = (np.load(r['float_audio']) for r in [row, baseline, initial])
        assert actual.shape == reference.shape == original.shape
        transcript, control_transcript, initial_transcript = (recognize(r['audio']) for r in [row, baseline, initial])
        expected = normalize(row['text'])
        item = dict(variant=row['variant'], id=row['id'], split=row['split'], expected_text=row['text'], transcript=transcript,
                    host_transcript=control_transcript, initial_transcript=initial_transcript,
                    normalized_asr_matches_host=normalize(transcript) == normalize(control_transcript),
                    normalized_asr_matches_initial=normalize(transcript) == normalize(initial_transcript),
                    raw_character_error_rate=edit_distance(normalize(transcript), expected)/max(1, len(expected)),
                    audio_difference_from_host=error_metrics(actual, reference),
                    audio_difference_from_initial=error_metrics(actual, original),
                    native_metrics={k: row[k] for k in ['seconds', 'peak', 'clipped_fraction']},
                    praat=pitch(row['audio']), teacher_praat=pitch(row['reference_audio']))
        rows.append(item)
        event('clip_analyzed', variant=row['variant'], id=row['id'], asr_matches_host=item['normalized_asr_matches_host'])
    summaries = {}
    for variant in dict.fromkeys(r['variant'] for r in rows):
        candidate = [r for r in rows if r['variant'] == variant and r['split'] == 'validation']
        summaries[variant] = dict(validation_clips=len(candidate), asr_matches_host_count=sum(r['normalized_asr_matches_host'] for r in candidate),
            asr_matches_initial_count=sum(r['normalized_asr_matches_initial'] for r in candidate),
            clipped_clip_count=sum(r['native_metrics']['clipped_fraction'] > 0 for r in candidate),
            max_wave_relative_l2_from_host=max(r['audio_difference_from_host']['relative_l2'] for r in candidate))
    write_json(args.output/'native-analysis.json', dict(schema=1, scope='existing development validation6 plus fixed train phrase; ASR hypotheses and Praat observations, not a quality pass',
        native_manifest_sha256=sha(args.native), asr_model_revision=pin['revision'], faster_whisper=importlib.metadata.version('faster-whisper'),
        summaries=summaries, rows=rows, raw_character_error_rate_caveat='No reading/kanji normalization; not a Japanese pronunciation score',
        perceptual_voice_quality_reviewed=False, speaker_identity_quality_validated=False, physical_device_measured=False))
    write_json(args.output/'asr-cache.json', cache)


if __name__ == '__main__':
    main()
