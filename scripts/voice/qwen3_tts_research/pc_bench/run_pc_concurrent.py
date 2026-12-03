#!/usr/bin/env python3
"""Actual local Ollama + PC streaming TTS with bounded, silent audio-server playback."""
from __future__ import annotations
import argparse
from dataclasses import asdict
import hashlib
import importlib.util
import importlib.metadata
import inspect
import json
import os
import platform
from pathlib import Path
import sys
import time
import traceback

ROOT = Path(__file__).resolve().parents[1]
STREAMING = ROOT.parent / 'qwen3_tts_streaming'
sys.path.insert(0, str(ROOT/'pc_latency'))
from policy import add_policy_arguments, validate_policy_arguments, request_policy, keepalive_value

def dump(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + '\n')

def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

def provenance(config, tts):
    files = {}
    objects = [tts, getattr(tts, 'q', None), getattr(getattr(tts, 'q', None), 'model', None), getattr(tts, 'eager_decoder', None)]
    for obj in objects:
        if obj is None:
            continue
        source = inspect.getsourcefile(type(obj))
        if source and Path(source).is_file():
            files[source] = sha(Path(source))
    student_source = ROOT/'student/student_model.py'
    if student_source.is_file():
        files[str(student_source)] = sha(student_source)
    teacher = getattr(config, 'teacher_model', None)
    if teacher:
        directory = Path(teacher)
        for source in sorted(directory.rglob('*')):
            if source.is_file() and source.suffix in ('.json', '.txt'):
                files[str(source)] = sha(source)
        decoder = directory/'speech_tokenizer/model.safetensors'
        if decoder.is_file():
            files[str(decoder)] = sha(decoder)
    versions = {}
    for name in ['torch', 'transformers', 'qwen-tts', 'numpy']:
        try:
            versions[name] = importlib.metadata.version(name)
        except importlib.metadata.PackageNotFoundError:
            versions[name] = None
    return dict(versions=versions, runtime_and_frontend_sha256=files,
                note='Main teacher/student weight SHA values are separately verified and returned by the core')

class CheckedTts:
    """Reject completion claims unless real PCM, all codebooks and normal EOS agree."""
    def __init__(self, inner):
        self.inner = inner
        self.config = inner.config

    def generate(self, text, on_pcm, *, cancel_event=None, on_event=None):
        import numpy as np
        count = 0
        chunks = 0
        out_of_range = 0
        peak = 0.0
        def checked_pcm(values):
            nonlocal count, chunks, out_of_range, peak
            if cancel_event is not None and cancel_event.is_set():
                raise InterruptedError('Cancelled before PCM delivery')
            data = np.asarray(values)
            if data.dtype != np.float32 or data.ndim != 1 or not data.size or not np.isfinite(data).all():
                raise ValueError('Invalid nonempty mono float32 PCM')
            out_of_range += int(np.count_nonzero(np.abs(data) > 1))
            peak = max(peak, float(np.max(np.abs(data))))
            on_pcm(data)
            count += int(data.size)
            chunks += 1
        if cancel_event is not None and cancel_event.is_set():
            raise InterruptedError('Cancelled before generation')
        report = self.inner.generate(text, checked_pcm, cancel_event=cancel_event, on_event=on_event)
        if cancel_event is not None and cancel_event.is_set():
            raise InterruptedError('Cancelled before accepting completed generation')
        if report.get('eos_reached') is not True or report.get('codebooks') != 16:
            raise ValueError('TTS did not finish with normal EOS and all 16 codebooks')
        codes = report.get('codes')
        if not isinstance(codes, list) or not codes or any(len(row) != 16 for row in codes):
            raise ValueError('Missing complete codec sequence')
        if any(type(code) is not int or code < 0 or code >= 2048 for row in codes for code in row):
            raise ValueError('Invalid codec IDs')
        if not count or count != report.get('pcm_samples') or count != len(codes)*1920:
            raise ValueError('PCM/codebook sample count mismatch')
        report['independent_callback_samples'] = count
        report['independent_callback_chunks'] = chunks
        report['independent_callback_out_of_range_samples'] = out_of_range
        report['independent_callback_peak'] = peak
        return report

def parser():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--tts-config', type=Path, required=True)
    p.add_argument('--tts-backend', choices=['standard', 'original-graph'], default='standard')
    p.add_argument('--tts-stream-priority', choices=['normal', 'high'], default='normal')
    p.add_argument('--output-dir', type=Path, required=True)
    p.add_argument('--fixture', type=Path, default=STREAMING/'llm/fixture.json')
    p.add_argument('--model', default='gemma3:4b')
    p.add_argument('--llm-num-gpu', type=int, choices=[-1,0], required=True)
    p.add_argument('--llm-threads', type=int, default=2)
    p.add_argument('--max-tokens', type=int, default=256)
    p.add_argument('--rounds', type=int, default=1)
    p.add_argument('--startup-ms', type=int, default=480)
    p.add_argument('--pcm-capacity-ms', type=int, default=2000)
    p.add_argument('--startup-deadline-ms', type=int, default=2000)
    p.add_argument('--phrase-queue', type=int, default=2)
    p.add_argument('--phrase-policy', choices=('current', 'natural'), default='current',
                   help='natural waits for sentence endings or the character bound; no wall-clock deadline')
    p.add_argument('--phrase-min-chars', type=int, default=6)
    p.add_argument('--phrase-target-chars', type=int, default=24)
    p.add_argument('--phrase-max-chars', type=int, default=40)
    p.add_argument('--timeout', type=float, default=300)
    p.add_argument('--replay', action='store_true')
    p.add_argument('--software-only', action='store_true', help='Omit actual Pulse server; label results accordingly')
    add_policy_arguments(p)
    return p

def main():
    args = parser().parse_args()
    validate_policy_arguments(args)
    if args.tts_stream_priority == 'high' and args.tts_backend != 'original-graph':
        raise ValueError('High stream priority requires the original-graph backend')
    if not 1 <= args.rounds <= 3 or not 1 <= args.llm_threads <= 8:
        raise ValueError('Unbounded rounds/threads')
    args.output_dir.mkdir(parents=True, exist_ok=False)
    sys.path.insert(0, str(STREAMING/'bench'))
    sys.path.insert(0, str(ROOT/'pc_stream'))
    spec = importlib.util.spec_from_file_location('lami_existing_stream_benchmark', STREAMING/'bench/run_benchmark.py')
    old = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(old)
    from llm_stream import OllamaConfig, OllamaStream
    from pc_streaming_tts import PcTtsConfig, PcStreamingTts
    old.phrase_settings(args)
    args.pulse_null = False
    args.pulse_process = not args.software_only
    request_args, startup_decision = request_policy(args, args.max_tokens)
    config = PcTtsConfig(**json.loads(args.tts_config.read_text()))
    fixture = json.loads(args.fixture.read_text())
    llm_config = OllamaConfig(model=args.model, seed=0, temperature=0, num_predict=args.max_tokens,
                             num_ctx=4096, num_thread=args.llm_threads, num_gpu=args.llm_num_gpu,
                             keep_alive=keepalive_value(args), timeout_seconds=min(args.timeout, 180))
    sources = [Path(__file__)]
    for base in [ROOT/'pc_stream',STREAMING/'bench',STREAMING/'llm',STREAMING/'core',STREAMING/'decoder',
                 ROOT/'pc_quality/exact_cp/graph_experiment', ROOT/'pc_latency']:
        sources.extend(sorted(base.glob('*.py')))
    manifest = dict(scope='PC only; not Android performance or perceived voice quality',
                    args={k:str(v) if isinstance(v,Path) else v for k,v in vars(args).items()},
                    tts_config=asdict(config), llm_config=asdict(llm_config), startup_policy=startup_decision,
                    fixture_sha256=sha(args.fixture), tts_config_sha256=sha(args.tts_config),
                    source_sha256={str(x):sha(x) for x in sources},
                    environment={k:os.environ.get(k) for k in ['OPENBLAS_NUM_THREADS','OMP_WAIT_POLICY','GOMP_SPINCOUNT','PULSE_SERVER']},
                    status='running', hardware_scope='PC only, actual local LLM and generated PCM', host=platform.node(), platform=platform.platform(), llm_placement_observation='Resident snapshot after warmup and before measured requests; not per-token kernel profiling or proof of full GPU offload')
    dump(args.output_dir/'run-manifest.json',manifest)
    tts = None
    try:
        started = time.monotonic_ns()
        if args.tts_backend == 'original-graph':
            sys.path.insert(0, str(ROOT/'pc_quality/exact_cp/graph_experiment'))
            if args.tts_stream_priority == 'high':
                from priority_stream import PriorityOriginalGraphTts
                tts = PriorityOriginalGraphTts(config)
            else:
                from pc_original_graph import PcOriginalGraphTts
                tts = PcOriginalGraphTts(config)
        else:
            tts = PcStreamingTts(config)
        manifest['tts_load_ms'] = (time.monotonic_ns()-started)/1e6
        manifest['runtime_provenance'] = provenance(config, tts)
        checked = CheckedTts(tts)
        warm = checked.generate('準備はこれで大丈夫です。', lambda values:None)
        dump(args.output_dir/'tts-warmup.json',warm)
        warm_llm = old.collect_llm(llm_config,[dict(role='user',content='準備できたと短い日本語で一文だけ答えてください。')])
        dump(args.output_dir/'llm-warmup.json',warm_llm)
        client = OllamaStream(llm_config)
        try:
            inspection = client.inspect()
        finally:
            client.close()
        dump(args.output_dir/'llm-placement.json',inspection)
        resident = [m for m in inspection['resident'].get('models',[]) if m.get('name') == args.model or m.get('model') == args.model]
        if len(resident) != 1:
            raise ValueError('Selected LLM residency was not observed')
        size_vram = resident[0].get('size_vram')
        if args.llm_num_gpu == 0 and size_vram != 0:
            raise ValueError('CPU LLM requested but GPU residency observed')
        if args.llm_num_gpu == -1 and not (isinstance(size_vram,int) and size_vram > 0):
            raise ValueError('GPU LLM requested but GPU residency absent')
        results = []
        for index in range(args.rounds):
            case = old.run_case(checked,llm_config,fixture,args.output_dir/('concurrent-%d'%(index+1)),request_args)
            results.append(case)
        if args.replay:
            results.append(old.run_case(checked,llm_config,fixture,args.output_dir/'tts-only-replay',request_args,replay=results[0]))
        summary = []
        for row in results:
            summary.append(dict(mode=row['mode'],status=row['status'],source_generation_rtf=row['source_generation_rtf'], startup_policy=startup_decision,
                                phrase_policy=row.get('phrase_policy'),
                                phrase_chunking_policy=row.get('phrase_chunking_policy'),
                                phrase_chunking_settings=row.get('phrase_chunking_settings'),
                                audio_seconds=row['playout']['audio_seconds'],
                                first_pcm_ms=row['playout']['first_pcm_ms'],first_playback_ms=row['playout']['first_playback_ms'],
                                underrun_count=row['playout']['underrun_count'],underrun_total_ms=row['playout']['underrun_total_ms'],
                                pulse_recovered_underrun_count=None if row['pulse_null'] is None else row['pulse_null']['recovered_underrun_count'],
                                overlap_playback_ms=row['llm_request_active_overlap_with_playback_ms'],
                                all_phrases_eos=all(t['eos_reached'] for t in row['tts']),
                                all_phrases_early_pcm=all(t.get('pcm_before_eos',False) for t in row['tts']),
                                output=row['output_dir']))
        manifest['status']='completed_pending_close'
        summary_data=dict(passed=False,results=summary,
             scope='Completion/integrity pass; realtime, gap-free playback, first latency and perceived voice are separate assessments')
        dump(args.output_dir/'summary.json',summary_data)
    except BaseException as error:
        manifest['status']='failed'
        dump(args.output_dir/'failure.json',dict(type=type(error).__name__,message=str(error),traceback=traceback.format_exc()))
        raise
    finally:
        try:
            if tts is not None:
                tts.close()
        except BaseException as error:
            manifest['status']='failed_cleanup'
            dump(args.output_dir/'cleanup-failure.json',dict(type=type(error).__name__,message=str(error),traceback=traceback.format_exc()))
            raise
        finally:
            dump(args.output_dir/'run-manifest.json',manifest)
    if manifest['status']=='completed_pending_close':
        summary_data['passed']=True
        manifest['status']='passed'
        dump(args.output_dir/'summary.json',summary_data)
        dump(args.output_dir/'run-manifest.json',manifest)
        print(json.dumps({'passed':True,'results':summary_data['results']},ensure_ascii=False),flush=True)

if __name__ == '__main__':
    main()
