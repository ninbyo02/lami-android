#!/usr/bin/env python3
"""Save real incremental PC TTS, optionally stream raw PCM to stdout."""
from __future__ import annotations
import argparse
import contextlib
import dataclasses
import hashlib
import json
import os
import sys
import time
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--config', type=Path, required=True)
    parser.add_argument('--tts-backend', choices=['standard', 'original-graph'], default='standard')
    parser.add_argument('--tts-stream-priority', choices=['normal', 'high'], default='normal')
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument('--text')
    source.add_argument('--text-file', type=Path)
    parser.add_argument('--output', type=Path, required=True, help='New artifact directory')
    parser.add_argument('--warmup-text', help='Separate, untimed warmup utterance; omitted means cold request')
    parser.add_argument('--full-reference', action='store_true', help='Decode same final codes after timing for waveform parity')
    parser.add_argument('--pcm-stdout', action='store_true', help='Write mono 24000 Hz little-endian float32 chunks as they arrive')
    args = parser.parse_args()
    if args.tts_stream_priority == 'high' and args.tts_backend != 'original-graph':
        parser.error('High stream priority requires the original-graph backend')
    raw_stdout = None
    if args.pcm_stdout:
        # Preserve the binary destination, then route fd1 itself to stderr.
        # This also catches native printf/write(1) diagnostics that bypass Python.
        sys.stdout.flush()
        raw_stdout = os.fdopen(os.dup(sys.stdout.fileno()), 'wb', buffering=0)
        os.dup2(sys.stderr.fileno(), sys.stdout.fileno())
    import numpy as np
    import soundfile as sf
    from pc_streaming_tts import PcTtsConfig, PcStreamingTts
    config = PcTtsConfig(**json.loads(args.config.read_text()))
    tts_factory = PcStreamingTts
    if args.tts_backend == 'original-graph':
        sys.path.insert(0, str(Path(__file__).resolve().parents[1]/'pc_quality/exact_cp/graph_experiment'))
        if args.tts_stream_priority == 'high':
            from priority_stream import PriorityOriginalGraphTts
            tts_factory = PriorityOriginalGraphTts
        else:
            from pc_original_graph import PcOriginalGraphTts
            tts_factory = PcOriginalGraphTts
    text = args.text if args.text is not None else args.text_file.read_text().strip()
    if not text.strip():
        parser.error('Text must not be empty')
    args.output.mkdir(parents=True, exist_ok=False)
    chunks, callbacks, events = [], [], []
    stdout_bytes = 0
    receipt = {'schema': 1, 'passed': False, 'config': dataclasses.asdict(config),
               'tts_backend': args.tts_backend, 'tts_stream_priority': args.tts_stream_priority,
               'sample_rate': 24000, 'pcm_stdout_format': 'f32le mono' if args.pcm_stdout else None}
    def receive(pcm):
        nonlocal stdout_bytes
        callbacks.append(time.monotonic_ns())
        chunks.append(pcm.copy())
        if args.pcm_stdout:
            pending = memoryview(pcm.astype('<f4', copy=False).tobytes())
            while pending:
                count = raw_stdout.write(pending)
                if count is None or count <= 0:
                    raise BrokenPipeError('PCM consumer stopped accepting bytes')
                stdout_bytes += count
                pending = pending[count:]
            raw_stdout.flush()
    try:
        # Model diagnostics go to stderr, leaving optional binary stdout uncontaminated.
        with contextlib.redirect_stdout(sys.stderr), tts_factory(config) as tts:
            receipt['load_ms'] = tts.load_ms
            import torch
            properties = torch.cuda.get_device_properties(config.device)
            receipt['runtime'] = dict(torch=torch.__version__, hip=torch.version.hip,
                device=str(config.device), device_name=properties.name,
                device_total_memory_bytes=properties.total_memory,
                device_multiprocessors=properties.multi_processor_count)
            if args.warmup_text:
                warm = tts.generate(args.warmup_text, lambda pcm: None)
                receipt['warmup'] = {key: value for key, value in warm.items() if key != 'codes'}
            report = tts.generate(text, receive, on_event=events.append)
            audio = np.concatenate(chunks)
            codes = np.asarray(report['codes'], dtype=np.int64)
            assert report['eos_reached'] and report['codebooks'] == 16
            assert len(audio) == report['pcm_samples'] == len(codes) * 1920
            wav = args.output / 'stream.wav'
            sf.write(wav, audio, 24000, subtype='PCM_16')
            np.save(args.output / 'codes.npy', codes, allow_pickle=False)
            receipt.update(report=report, callback_monotonic_ns=callbacks, events=events,
                           first_callback_ms=(callbacks[0] - report['started_ns']) / 1e6,
                           rtf=report['elapsed_ms'] / (1000 * report['duration_seconds']),
                           wav=str(wav.resolve()), wav_sha256=hashlib.sha256(wav.read_bytes()).hexdigest(),
                           pcm_stdout_bytes=stdout_bytes if args.pcm_stdout else None)
            if args.full_reference:
                reference = tts.decode_full(codes)
                target = args.output / 'full-reference.wav'
                sf.write(target, reference, 24000, subtype='PCM_16')
                error = audio - reference
                units = np.abs(np.round(audio * 32768).astype(np.int64)
                               - np.round(reference * 32768).astype(np.int64))
                receipt['reference'] = dict(wav=str(target.resolve()),
                    wav_sha256=hashlib.sha256(target.read_bytes()).hexdigest(),
                    max_abs_error=float(np.max(np.abs(error))),
                    rms_error=float(np.sqrt(np.mean(error ** 2))),
                    pcm16_max_units=int(units.max()))
            receipt['passed'] = True
    except BaseException as exc:
        receipt['error'] = {'type': type(exc).__name__, 'message': str(exc)}
        raise
    finally:
        (args.output / 'report.json').write_text(json.dumps(receipt, ensure_ascii=False, indent=2) + '\n')
        if raw_stdout is not None:
            raw_stdout.close()
    print(json.dumps({key: receipt[key] for key in ['passed', 'wav', 'first_callback_ms', 'rtf']},
                     ensure_ascii=False), file=sys.stderr)


if __name__ == '__main__':
    main()
