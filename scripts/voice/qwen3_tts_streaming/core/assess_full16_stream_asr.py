#!/usr/bin/env python3
"""One local-ASR screen of the five preflight stream WAVs; no perceptual acceptance claim."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import time
import unicodedata
import wave

ROOT = Path(__file__).resolve().parent.parent
ASR_DEPS = Path('/mnt/cache/lami-qwen-runtime-pilot-20261113/litert/asr-python')
ASR_MODEL = Path('/home/sato/.cache/huggingface/hub/models--Systran--faster-whisper-small/snapshots/536b0662742c02347bc0e980a01041f333bce120')
PREVIOUS_HELPER = Path('/home/sato/project/lami-android/scripts/voice/qwen3_tts_fast/assess_feedback.py')


def digest(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def normalize(text):
    text = unicodedata.normalize('NFKC', text)
    return ''.join(char for char in text if unicodedata.category(char)[0] in 'LMN')


def distance(reference, hypothesis):
    previous = list(range(len(hypothesis) + 1))
    for i, left in enumerate(reference, 1):
        current = [i]
        for j, right in enumerate(hypothesis, 1):
            current.append(min(current[-1] + 1, previous[j] + 1,
                               previous[j - 1] + (left != right)))
        previous = current
    return previous[-1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--input-dir', type=Path, default=ROOT / 'core/full16-preflight')
    parser.add_argument('--reference', type=Path, default=ROOT / 'core/full16-reference/report.json')
    parser.add_argument('--output-dir', type=Path, required=True)
    parser.add_argument('--asr-model', type=Path, default=ASR_MODEL)
    parser.add_argument('--asr-deps', type=Path, default=ASR_DEPS)
    args = parser.parse_args()
    if args.output_dir.exists():
        parser.error('Use a fresh output directory')
    preflight_path = args.input_dir / 'report.json'
    preflight = json.loads(preflight_path.read_text())
    reference = json.loads(args.reference.read_text())
    texts = reference['fixture_texts']
    if len(texts) != 5 or len(preflight['cases']) != 5:
        raise ValueError('Expected all five actual and regression fixtures')
    if not (preflight['status'] == 'passed' and preflight['codebooks'] == 16
            and preflight['all_codes_identical'] and preflight['max_pcm16_error'] <= 1):
        raise ValueError('Numerical preflight must pass first')
    for index, (text, case) in enumerate(zip(texts, preflight['cases'], strict=True)):
        if unicodedata.normalize('NFC', text) != case['text']:
            raise ValueError('Exact source text mismatch')
        with wave.open(str(args.input_dir / f'case-{index}-streamed.wav')) as stream:
            if (stream.getnchannels(), stream.getsampwidth(), stream.getframerate()) != (1, 2, 24000):
                raise ValueError('Expected mono PCM16 at 24 kHz')
            if stream.getnframes() != case['codec_frames'] * 1920:
                raise ValueError('Audio length differs from complete generated frames')
    args.output_dir.mkdir(parents=True)
    sys.path.insert(0, str(args.asr_deps))
    import numpy as np
    from faster_whisper import WhisperModel
    started = time.monotonic()
    recognizer = WhisperModel(str(args.asr_model), device='cpu', compute_type='int8',
                              cpu_threads=2, num_workers=1, local_files_only=True)
    model_load_seconds = time.monotonic() - started
    rows = []
    with (args.output_dir / 'cases.jsonl').open('w') as progress:
        for index, (text, case) in enumerate(zip(texts, preflight['cases'], strict=True)):
            path = args.input_dir / f'case-{index}-streamed.wav'
            raw = subprocess.check_output([
                'ffmpeg', '-nostdin', '-v', 'error', '-threads', '1', '-i', str(path),
                '-ar', '16000', '-ac', '1', '-f', 'f32le', 'pipe:1'])
            begin = time.monotonic()
            segments, info = recognizer.transcribe(
                np.frombuffer(raw, dtype='<f4'), language='ja', beam_size=5,
                temperature=0, condition_on_previous_text=False, vad_filter=False)
            segments = list(segments)
            hypothesis = ''.join(segment.text for segment in segments).strip()
            source_norm, hypothesis_norm = normalize(text), normalize(hypothesis)
            errors = distance(source_norm, hypothesis_norm)
            row = dict(index=index, exact_input_text=text, reference_normalized=source_norm,
                       reference_characters=len(source_norm), asr_text=hypothesis,
                       asr_normalized=hypothesis_norm, character_errors=errors,
                       character_error_rate=errors / len(source_norm),
                       audio_path=str(path), audio_sha256=digest(path),
                       audio_seconds=case['codec_frames'] * 0.08,
                       asr_seconds=time.monotonic() - begin,
                       eos_reached=case['eos_reached'],
                       segments=[dict(start=s.start, end=s.end, text=s.text) for s in segments])
            rows.append(row)
            line = json.dumps(row, ensure_ascii=False)
            progress.write(line + '\n')
            progress.flush()
            print(line, flush=True)
    total_chars = sum(row['reference_characters'] for row in rows)
    total_errors = sum(row['character_errors'] for row in rows)
    result = dict(status='completed', scope='Local Japanese ASR screen of complete streaming output only',
                  source_preflight=str(preflight_path), source_preflight_sha256=digest(preflight_path),
                  exact_text_reference=str(args.reference), reference_sha256=digest(args.reference),
                  helper_sha256=digest(__file__), previous_helper_sha256=digest(PREVIOUS_HELPER),
                  normalization='NFKC, retaining Unicode categories L/M/N only, same as assess_feedback.py',
                  configuration=dict(model=str(args.asr_model), dependencies=str(args.asr_deps),
                                     device='cpu', compute_type='int8', cpu_threads=2,
                                     num_workers=1, local_files_only=True, language='ja', beam_size=5,
                                     temperature=0, condition_on_previous_text=False, vad_filter=False),
                  model_load_seconds=model_load_seconds, total_elapsed_seconds=time.monotonic()-started,
                  summary=dict(fixtures=len(rows), reference_characters=total_chars,
                               character_errors=total_errors, character_error_rate=total_errors/total_chars,
                               normalized_exact_matches=sum(row['character_errors'] == 0 for row in rows)),
                  rows=rows,
                  limitations=['ASR errors can originate in either synthesis or recognition.',
                               'Kanji/kana spelling variants count as character errors.',
                               'ASR cannot establish perceptual quality, pronunciation acceptance, or voice similarity.',
                               'No baseline ASR duplicate: generated codes already exactly match the old Q4 baseline and streaming/full PCM differs by at most one PCM16 unit.',
                               'These five fixtures do not establish general reliability.'])
    (args.output_dir / 'report.json').write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n')
    print(json.dumps(dict(status='completed', summary=result['summary'], output=str(args.output_dir)), ensure_ascii=False), flush=True)


if __name__ == '__main__':
    main()
