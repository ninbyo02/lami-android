#!/usr/bin/env python3
"""Matched phrase-boundary and explicit greeting-punctuation auditions on PC."""
from __future__ import annotations
import argparse
from dataclasses import asdict, replace
import hashlib
import json
from pathlib import Path
import sys
import time

import numpy as np
import soundfile as sf

RESEARCH = Path('/home/sato/project/lami-android/scripts/voice/qwen3_tts_research')
STREAMING = RESEARCH.parent / 'qwen3_tts_streaming'
sys.path[:0] = [str(RESEARCH / 'pc_stream'), str(STREAMING / 'llm')]
from pc_streaming_tts import PcTtsConfig, PcStreamingTts
from llm_stream import Delta, PhraseChunker, NaturalPhraseChunker


def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def split_text(text, natural):
    cls = NaturalPhraseChunker if natural else PhraseChunker
    chunker = cls(min_chars=6, target_chars=24, max_chars=48 if natural else 40)
    phrases = []
    # Character delivery tests incremental boundaries; these timestamps are NOT
    # a latency measurement or a simulated claim about actual LLM token speed.
    for index, character in enumerate(text):
        phrases.extend(chunker.feed(Delta(character, index, index)))
    phrases.extend(chunker.finish(len(text)))
    assert ''.join(p.text for p in phrases) == text
    return [asdict(p) for p in phrases]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--config', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=False)
    config = replace(PcTtsConfig(**json.loads(args.config.read_text())), max_frames=256)
    cases = [
        dict(id='boundary-01', kind='sentence_boundary', seed=1300,
             text='\nさらに、動きやすい服装を選び、タオルやウェットティッシュも用意しておくと便利です。'),
        dict(id='boundary-02', kind='sentence_boundary', seed=1301,
             text='今日は少し疲れているみたいだから、予定を詰め込みすぎずに、温かいお茶でも飲みながらゆっくりお話ししようか。'),
        dict(id='greeting-01', kind='explicit_punctuation_audition', seed=42,
             text='こんにちは。', candidate_text='こんにちは！'),
    ]
    result = dict(schema=1, passed=False, cases=[], config=asdict(config),
                  scope='PC warm solo incremental TTS. Authored development sentences; subjective naturalness pending. No concurrent LLM or acoustic-onset measurement.',
                  source_sha256={str(p): sha(p) for p in [Path(__file__),
                      STREAMING/'llm/llm_stream.py', RESEARCH/'pc_stream/pc_streaming_tts.py']},
                  automatic_text_rewriting=False, waveform_postprocessing=False,
                  natural_max_chars=48,
                  rejected_experiment='/mnt/cache/lami-qwen-pc-prosody-20261117/comparison/report.json')
    def save():
        (args.output/'report.json').write_text(json.dumps(result, ensure_ascii=False, indent=2)+'\n')
    save()
    try:
        with PcStreamingTts(config) as tts:
            result['load_ms'] = tts.load_ms
            warm = tts.generate('準備ができたよ。', lambda pcm: None)
            result['warmup'] = {k:v for k,v in warm.items() if k != 'codes'}
            def generate_variant(case, name, text, natural):
                tts.config = replace(config, seed=case['seed'])
                phrases = split_text(text, natural)
                directory = args.output/case['id']/name
                directory.mkdir(parents=True)
                chunks, reports, durations, callback_times = [], [], [], []
                for index, phrase in enumerate(phrases):
                    if not phrase['text'].strip():
                        continue
                    pcm_chunks, callback = [], []
                    def receive(pcm):
                        stamp = time.monotonic_ns()
                        callback.append(stamp)
                        callback_times.append(stamp)
                        pcm_chunks.append(pcm.copy())
                    report = tts.generate(phrase['text'], receive)
                    pcm = np.concatenate(pcm_chunks)
                    codes = np.asarray(report['codes'], dtype=np.int64)
                    assert report['eos_reached'] and report['pcm_before_eos'] and report['codebooks'] == 16
                    assert len(pcm) == report['pcm_samples'] == len(codes)*1920
                    assert np.isfinite(pcm).all() and np.abs(pcm).max() < 1
                    # Reference decoding and artifact writing are excluded from
                    # per-phrase producer timings; combined audio is for audition.
                    reference = tts.decode_full(codes)
                    difference = np.abs(np.round(pcm*32768).astype(np.int64) - np.round(reference*32768).astype(np.int64))
                    assert difference.max() <= 1
                    np.save(directory/f'phrase-{index}.codes.npy', codes, allow_pickle=False)
                    (directory/f'phrase-{index}.json').write_text(json.dumps(report, ensure_ascii=False, indent=2)+'\n')
                    entry = dict(phrase, samples=len(pcm), frames=len(codes),
                        elapsed_ms=report['elapsed_ms'], eos_reached=True,
                        pcm_before_eos=True, full_decode_pcm16_max_units=int(difference.max()),
                        first_pcm_ms=(callback[0]-report['started_ns'])/1e6,
                        codes_sha256=hashlib.sha256(codes.tobytes()).hexdigest(),
                        pcm_f32_sha256=hashlib.sha256(pcm.tobytes()).hexdigest())
                    reports.append(entry)
                    chunks.append(pcm)
                    durations.append(report['elapsed_ms'])
                audio = np.concatenate(chunks)
                wav = directory/'speech.wav'
                sf.write(wav, audio, 24000, subtype='PCM_16')
                row = dict(text=text, phrases=reports, wav=str(wav.resolve()), wav_sha256=sha(wav),
                    pcm_f32_sha256=hashlib.sha256(audio.tobytes()).hexdigest(),
                    sample_rate=24000, samples=len(audio), audio_seconds=len(audio)/24000,
                    eos_reached=True, pcm_before_eos=True, finite=True, clipped_samples=0,
                    peak=float(np.abs(audio).max()), rms=float(np.sqrt(np.mean(audio**2))),
                    generation_ms=sum(durations), generation_rtf=sum(durations)/1000/(len(audio)/24000),
                    first_tts_pcm_ms=reports[0]['first_pcm_ms'],
                    assembled_audio_note='Complete generated phrase PCM concatenated without silence insertion, gain, pitch shift or crossfade. Not a speaker recording or a measurement of boundary scheduling gaps.',
                    text_policy='natural_sentence_v1/max48' if natural else 'sentence_first_v2/max40')
                print(json.dumps(dict(case=case['id'],variant=name,phrases=[p['text'] for p in reports],rtf=row['generation_rtf'],seconds=row['audio_seconds']),ensure_ascii=False),flush=True)
                return row
            for case in cases:
                entry = dict(case, split='dev', variants={})
                result['cases'].append(entry)
                entry['variants']['current'] = generate_variant(case, 'current', case['text'], False)
                entry['variants']['candidate'] = generate_variant(case, 'candidate', case.get('candidate_text',case['text']), True)
                save()
            long_control = result['cases'][1]['variants']
            assert long_control['current']['pcm_f32_sha256'] == long_control['candidate']['pcm_f32_sha256']
            result['long_sentence_fallback_control_equal'] = True
            control = dict(id='unchanged-control', text='準備ができたよ。', seed=42)
            current = generate_variant(control, 'current', control['text'], False)
            natural = generate_variant(control, 'candidate', control['text'], True)
            assert current['pcm_f32_sha256'] == natural['pcm_f32_sha256']
            assert current['wav_sha256'] == natural['wav_sha256']
            result['unchanged_short_control'] = dict(passed=True, current=current, candidate=natural)
            # Re-segment previous actual LLM arrivals without rewriting or
            # reusing their saved phrase boundaries. This is read-only analysis.
            traces = []
            source_root = Path('/mnt/cache/lami-qwen-pc-realtime-20261116/matrix')
            for path in sorted(source_root.glob('*/concurrent-*/report.json')):
                old = json.loads(path.read_text())
                if old.get('llm', {}).get('status') != 'complete' or not old.get('deltas'):
                    continue
                variants = {}
                for name, cls, bound in [('current',PhraseChunker,40),('natural',NaturalPhraseChunker,48)]:
                    splitter = cls(min_chars=6,target_chars=24,max_chars=bound)
                    parts = []
                    for delta in old['deltas']:
                        parts.extend(splitter.feed(Delta(delta['text'],delta['received_ns'],delta['index'])))
                    parts.extend(splitter.finish(old['llm']['completed_ns']))
                    assert ''.join(p.text for p in parts) == old['llm']['text']
                    variants[name] = [asdict(p) for p in parts]
                traces.append(dict(source=str(path),source_sha256=sha(path),variants=variants,
                    first_phrase_extra_wait_ms=(variants['natural'][0]['received_ns']-variants['current'][0]['received_ns'])/1e6))
            result['recorded_llm_resegmentation'] = traces
            result['passed'] = True
    except BaseException as error:
        result['error'] = dict(type=type(error).__name__,message=str(error))
        raise
    finally:
        save()


if __name__ == '__main__':
    main()
