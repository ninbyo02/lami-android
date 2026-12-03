#!/usr/bin/env python3
"""Real-code incremental waveform parity; timings are diagnostic, not a benchmark."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import time
import wave


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--checkpoint', type=Path, default=Path('/home/sato/project/lami-android-voice-dataset/releases/lami-cute-0.6b-partial-v1-rc1/model/speech_tokenizer'))
    parser.add_argument('--fixtures', type=Path, default=Path('/mnt/cache/lami-cp-dot-20261116/quality/q4-k-prefix8-cached'))
    parser.add_argument('--output-dir', type=Path, required=True)
    parser.add_argument('--continue-on-numerical-failure', action='store_true')
    args = parser.parse_args()
    if args.output_dir.exists():
        parser.error('Use a new output directory')
    os.environ['HF_HUB_OFFLINE'] = '1'
    os.environ['TRANSFORMERS_OFFLINE'] = '1'
    os.environ['OPENBLAS_NUM_THREADS'] = '1'
    os.environ['TOKENIZERS_PARALLELISM'] = 'false'
    import numpy as np
    import torch
    from qwen_tts.core.tokenizer_12hz.modeling_qwen3_tts_tokenizer_v2 import Qwen3TTSTokenizerV2Model
    from incremental_decoder import IncrementalDecoder
    torch.set_num_threads(2)
    torch.set_num_interop_threads(1)
    tokenizer = Qwen3TTSTokenizerV2Model.from_pretrained(str(args.checkpoint), local_files_only=True,
        dtype=torch.float32, attn_implementation='eager')
    original = tokenizer.decoder.eval()
    del tokenizer
    original.config.num_quantizers = 8
    incremental = IncrementalDecoder(original, codebooks=8)
    source_report = json.loads((args.fixtures / 'report.json').read_text())
    fixtures = {f'case-{i}':np.load(args.fixtures / f'audio/case-{i}-codes.npy') for i in range(4)}
    fixtures['boundary-129'] = np.tile(fixtures['case-3'], (2, 1))[:129].copy()
    args.output_dir.mkdir(parents=True)
    results = []
    for name, codes in fixtures.items():
        reference = incremental.decode_full(codes)
        assert len(reference) == len(codes) * 1920 and np.isfinite(reference).all()
        for width in (2, 1, 8, 'startup2-then8'):
            incremental.reset()
            chunks = []
            sizes = []
            joins = []
            cursor = 0
            started = time.perf_counter()
            while cursor < len(codes):
                count = 2 if width == 'startup2-then8' and cursor == 0 else (8 if isinstance(width,str) else width)
                count = min(count, len(codes) - cursor)
                pcm = incremental.append(codes[cursor:cursor+count])
                assert pcm.dtype == np.float32 and len(pcm) == count * 1920
                assert np.isfinite(pcm).all() and np.max(np.abs(pcm)) <= 1
                if cursor:
                    joins.append(cursor * 1920)
                chunks.append(pcm)
                sizes.append(count)
                cursor += count
                state = incremental.statistics()
                assert state['decoded_frames'] == cursor
                assert max(state['kv_frames_by_layer']) <= 71
            final = incremental.finish()
            assert len(final) == 0 and len(incremental.finish()) == 0
            actual = np.concatenate(chunks)
            assert actual.shape == reference.shape
            delta = actual.astype(np.float64) - reference
            join_errors = [abs(float(actual[j]-actual[j-1]) - float(reference[j]-reference[j-1])) for j in joins]
            stats = dict(fixture=name, frames=len(codes), pattern=width, batch_frames=sizes,
                samples=len(actual), max_abs=float(np.max(np.abs(delta))), rms=float(np.sqrt(np.mean(delta*delta))),
                first_1920_max_abs=float(np.max(np.abs(delta[:1920]))),
                last_1920_max_abs=float(np.max(np.abs(delta[-1920:]))),
                max_join_delta_error=max(join_errors, default=0),
                pcm16_max_abs=int(np.max(np.abs(np.rint(actual*32767).astype(np.int32)-np.rint(reference*32767).astype(np.int32)))),
                peak=float(np.max(np.abs(actual))), clipped_samples=int(np.sum(np.abs(actual)>=1)),
                decoder_state=state, diagnostic_wall_seconds=time.perf_counter()-started,
                reference_sha256=hashlib.sha256(reference.tobytes()).hexdigest(), actual_sha256=hashlib.sha256(actual.tobytes()).hexdigest())
            stats['passed'] = stats['max_abs'] <= 1e-5 and stats['rms'] <= 1e-6 and stats['max_join_delta_error'] <= 2e-5
            results.append(stats)
            print(json.dumps(stats), flush=True)
            (args.output_dir/'partial.json').write_text(json.dumps(results, indent=2)+'\n')
            if not stats['passed'] and not args.continue_on_numerical_failure:
                raise RuntimeError(f'Waveform parity failed: {name}, pattern {width}')
            if width == 'startup2-then8' and name != 'boundary-129':
                with wave.open(str(args.output_dir/(name+'.wav')), 'wb') as wav:
                    wav.setnchannels(1);wav.setsampwidth(2);wav.setframerate(24000)
                    wav.writeframes(np.rint(actual*32767).astype('<i2').tobytes())
                np.save(args.output_dir/(name+'-codes.npy'), codes)
        # Finish blocks append; reset resumes a fresh utterance.
        try:
            incremental.append(codes[:1])
            raise AssertionError('append accepted after finish')
        except RuntimeError:
            pass
    incremental.reset()
    prefix = incremental.append(fixtures['case-0'][:2])
    incremental.reset()  # Cancelling a partly decoded utterance discards all its state.
    assert np.array_equal(prefix, incremental.append(fixtures['case-0'][:2]))
    before = incremental.statistics()
    for bad in [np.zeros((1,8),np.float32), np.zeros((9,8),np.int64), np.full((1,8),-1,np.int64), np.zeros((1,7),np.int64)]:
        try:
            incremental.append(bad)
            raise AssertionError('Invalid codec input was accepted')
        except ValueError:
            assert incremental.statistics() == before
    # A failed forward advances no emitted PCM and cannot be resumed accidentally.
    saved = original.pre_transformer.forward
    def injected_failure(*unused, **unused_keywords):
        raise RuntimeError('injected transformer failure')
    original.pre_transformer.forward = injected_failure
    try:
        try:
            incremental.append(fixtures['case-0'][:1])
            raise AssertionError('Injected failure did not fire')
        except RuntimeError as exc:
            assert 'injected' in str(exc)
        assert incremental.statistics()['failed']
    finally:
        original.pre_transformer.forward = saved
    try:
        incremental.append(fixtures['case-0'][:1])
        raise AssertionError('Poisoned decoder resumed')
    except RuntimeError:
        pass
    incremental.reset()
    assert np.array_equal(prefix, incremental.append(fixtures['case-0'][:2]))
    incremental.close()
    passed = all(row['passed'] for row in results)
    report = dict(status='passed' if passed else 'numeric_gate_failed', scope='Real saved Q4-K8 codec frames; waveform-only numeric parity, not live LLM/TTS timing',
        fixed_texts=source_report['fixture_texts'], threads=2, cases=results,
        max_abs_tolerance=1e-5, rms_tolerance=1e-6, tested_batches=[1,2,8,'startup2-then8'],
        control_tests=['finish idempotence','append-after-finish refusal','partial cancellation/reset recovery',
                       'invalid input state preservation','injected decoder failure/poison/reset recovery'],
        limitations=['No acoustic device playback test','Wall times may include concurrent setup work',
                     'boundary-129 is a real-code repetition fixture, not a natural generated utterance'])
    (args.output_dir/'report.json').write_text(json.dumps(report, indent=2, ensure_ascii=False)+'\n')
    print(json.dumps({'status':report['status'],'cases':len(results),'output':str(args.output_dir)}),flush=True)
    if not passed:
        raise SystemExit(2)


if __name__ == '__main__':
    main()
