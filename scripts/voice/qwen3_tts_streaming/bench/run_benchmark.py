#!/usr/bin/env python3
"""Real local LLM -> bounded phrases -> Qwen streaming TTS -> timed PCM sinks."""
from __future__ import annotations

import argparse
from dataclasses import asdict
import hashlib
import json
import os
from pathlib import Path
import queue
import resource
import sys
import threading
import time
import traceback
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
for directory in [ROOT / 'core', ROOT / 'decoder', ROOT / 'llm']:
    sys.path.insert(0, str(directory))

from playout import ClockedPcmSink, simulate_trace


PHRASE_DEFAULTS = dict(min_chars=6, target_chars=24, max_chars=40)



def phrase_policy(args):
    name = getattr(args, 'phrase_policy', 'current')
    if name not in ('current', 'natural'):
        raise ValueError('phrase-policy must be current or natural')
    return name


def phrase_chunker_class(args):
    if phrase_policy(args) == 'natural':
        from llm_stream import NaturalPhraseChunker
        return NaturalPhraseChunker
    from llm_stream import PhraseChunker
    return PhraseChunker


def phrase_settings(args):
    """Resolve CLI or embedding-call settings before creating outputs or models."""
    phrase_policy(args)
    settings = {name: getattr(args, 'phrase_' + name, default)
                for name, default in PHRASE_DEFAULTS.items()}
    if (any(type(value) is not int for value in settings.values()) or
            not 1 <= settings['min_chars'] <= settings['target_chars'] <= settings['max_chars']):
        raise ValueError('Require 1 <= phrase-min-chars <= phrase-target-chars <= phrase-max-chars')
    return settings


def dump(path, value):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n')


class Trace:
    def __init__(self):
        self.events = []
        self.lock = threading.Lock()

    def add(self, event):
        event = dict(event)
        event.setdefault('monotonic_ns', time.monotonic_ns())
        with self.lock:
            self.events.append(event)

    def mark(self, name, **values):
        self.add(dict(event=name, **values))

    def save(self, path, origin_ns):
        with self.lock:
            ordered = sorted(self.events, key=lambda row: row['monotonic_ns'])
        with Path(path).open('w') as stream:
            for event in ordered:
                stream.write(json.dumps(dict(event, t_ms=(event['monotonic_ns'] - origin_ns) / 1e6),
                                        ensure_ascii=False) + '\n')


def validate_llm(summary):
    if not summary.get('text', '').strip():
        raise RuntimeError('LLM returned no spoken text')
    if summary.get('thinking_chars', 0):
        raise RuntimeError('LLM unexpectedly produced a reasoning stream')
    terminal = summary.get('terminal', {})
    if terminal.get('done_reason') != 'stop':
        raise RuntimeError('LLM did not finish normally: ' + str(terminal.get('done_reason')))


def collect_llm(config, messages):
    from llm_stream import OllamaStream
    client = OllamaStream(config)
    deltas = []
    try:
        for delta in client.stream(messages):
            deltas.append(asdict(delta))
        validate_llm(client.summary)
        return dict(summary=client.summary, deltas=deltas)
    finally:
        client.close()


def run_case(tts, llm_config, fixture, output, args, replay=None):
    from llm_stream import OllamaStream
    requested_chunk_settings = phrase_settings(args)
    chunk_settings = (requested_chunk_settings if replay is None else
                      replay.get('phrase_chunking_settings'))
    if replay is None:
        chunker_class = phrase_chunker_class(args)
        chunk_policy = getattr(chunker_class, 'POLICY_VERSION', 'unversioned')
        chunk_policy_name = phrase_policy(args)
    else:
        # Replay preserves the already-selected source phrases; it does not
        # resegment deltas or apply newly requested policy/settings.
        chunk_policy = replay.get('phrase_chunking_policy', 'unknown_legacy_replay')
        chunk_policy_name = replay.get('phrase_policy')
    output.mkdir(parents=True)
    trace = Trace()
    cancel = threading.Event()
    pulse = None
    sink = None
    client = None
    phrase_queue = queue.Queue(maxsize=args.phrase_queue)
    phrase_inbox = queue.Queue(maxsize=32)
    end = object()
    phrases = []
    deltas = []
    tts_reports = []
    failures = []
    worker = None
    dispatcher = None
    reader_blocked_ns = 0
    reader_block_events = 0
    setup_started = time.monotonic_ns()
    process_sink = getattr(args, 'pulse_process', False)
    if args.pulse_null or process_sink:
        if process_sink:
            from pulse_null_process import PulseNullSink
        else:
            from pulse_null import PulseNullSink
        pulse = PulseNullSink(origin_ns=0, startup_ms=args.startup_ms,
            capacity_ms=args.pcm_capacity_ms, startup_deadline_ms=args.startup_deadline_ms,
            cancel_event=cancel, on_event=trace.add)
    origin = time.monotonic_ns()
    if pulse is not None:
        pulse.origin_ns = origin
    sink = ClockedPcmSink(origin_ns=origin, startup_ms=args.startup_ms,
        capacity_ms=args.pcm_capacity_ms, startup_deadline_ms=args.startup_deadline_ms,
        on_event=trace.add, cancel_event=cancel)
    trace.mark('request_started', monotonic_ns=origin,
               input_mode='timestamp_replay' if replay is not None else 'actual_llm')

    def put_queue(value):
        while True:
            if cancel.is_set():
                raise InterruptedError('Conversation cancelled')
            try:
                phrase_queue.put(value, timeout=.05)
                return
            except queue.Full:
                pass

    def put_inbox(value):
        nonlocal reader_blocked_ns, reader_block_events
        began = None
        while True:
            if cancel.is_set():
                raise InterruptedError('Conversation cancelled')
            try:
                if began is None:
                    phrase_inbox.put_nowait(value)
                else:
                    phrase_inbox.put(value, timeout=.05)
                if began is not None:
                    blocked = time.monotonic_ns() - began
                    reader_blocked_ns += blocked
                    reader_block_events += 1
                    trace.mark('llm_reader_inbox_blocked', duration_ms=blocked / 1e6)
                return
            except queue.Full:
                if began is None:
                    began = time.monotonic_ns()

    def accept_phrase(phrase):
        row = asdict(phrase) if not isinstance(phrase, dict) else dict(phrase)
        row['index'] = len(phrases)
        row['ready_ns'] = row.pop('received_ns')
        row['ready_ms'] = (row['ready_ns'] - origin) / 1e6
        trace.mark('phrase_ready', monotonic_ns=row['ready_ns'], phrase=row['index'],
                   text=row['text'], start=row['start'], end=row['end'], reason=row['reason'])
        if not row['text'].strip():
            row.update(skipped_whitespace=True, enqueued_ns=time.monotonic_ns(), enqueue_block_ms=0)
            phrases.append(row)
            return
        # The LLM reader has its own bounded inbox. Normal four-sentence replies
        # cannot be stalled by the deliberately small TTS work queue.
        phrases.append(row)
        put_inbox(row)
        row['inbox_enqueued_ns'] = time.monotonic_ns()

    def dispatch_phrases():
        try:
            while not cancel.is_set():
                try:
                    row = phrase_inbox.get(timeout=.05)
                except queue.Empty:
                    continue
                if row is end:
                    put_queue(end)
                    return
                row['enqueue_begin_ns'] = time.monotonic_ns()
                put_queue(row)
                row['enqueued_ns'] = time.monotonic_ns()
                row['enqueue_block_ms'] = (row['enqueued_ns'] - row['enqueue_begin_ns']) / 1e6
                trace.mark('phrase_enqueued', monotonic_ns=row['enqueued_ns'], phrase=row['index'],
                           queue_size=phrase_queue.qsize(), block_ms=row['enqueue_block_ms'])
        except BaseException as exc:
            failures.append((exc, traceback.format_exc()))
            cancel.set()
            if client is not None:
                client.close()

    def consume_pcm(values):
        # Both use real generated samples. Null sink has a separate bounded queue.
        sink.put(values)
        if pulse is not None:
            pulse.put(values)

    def speech_worker():
        try:
            while not cancel.is_set():
                try:
                    phrase = phrase_queue.get(timeout=.05)
                except queue.Empty:
                    continue
                if phrase is end:
                    break
                began = time.monotonic_ns()
                trace.mark('tts_phrase_started', monotonic_ns=began, phrase=phrase['index'],
                           ready_to_start_ms=(began - phrase['ready_ns']) / 1e6)
                def event(value):
                    trace.add(dict(value, phrase=phrase['index'], source='tts'))
                report = tts.generate(phrase['text'], consume_pcm,
                                      cancel_event=cancel, on_event=event)
                finished = time.monotonic_ns()
                report.update(phrase_index=phrase['index'], text=phrase['text'],
                    generation_begin_ns=began, generation_end_ns=finished,
                    phrase_ready_to_generation_ms=(began - phrase['ready_ns']) / 1e6)
                tts_reports.append(report)
                trace.mark('tts_phrase_finished', monotonic_ns=finished, phrase=phrase['index'])
                print(json.dumps(dict(event='tts_phrase_complete', output=str(output),
                    phrase=phrase['index'], frames=len(report.get('codes', [])),
                    pcm_samples=report.get('pcm_samples'), elapsed_ms=report.get('elapsed_ms'))), flush=True)
        except BaseException as exc:
            failures.append((exc, traceback.format_exc()))
            cancel.set()
            if client is not None:
                client.close()

    worker = threading.Thread(target=speech_worker, name='tts-phrase-worker', daemon=True)
    worker.start()
    dispatcher = threading.Thread(target=dispatch_phrases, name='phrase-dispatcher', daemon=True)
    dispatcher.start()
    llm_summary = None
    error = None
    try:
        if replay is None:
            client = OllamaStream(llm_config)
            chunker = chunker_class(**chunk_settings)
            for delta in client.stream(fixture['messages'], cancel_event=cancel, on_event=trace.add):
                deltas.append(asdict(delta))
                for phrase in chunker.feed(delta):
                    accept_phrase(phrase)
            llm_summary = client.summary
            validate_llm(llm_summary)
            for phrase in chunker.finish(llm_summary.get('completed_ns')):
                accept_phrase(phrase)
            if ''.join(row['text'] for row in phrases) != llm_summary['text']:
                raise AssertionError('Phrase chunker lost or duplicated text')
        else:
            for old in replay['phrases']:
                target = origin + round(old['ready_ms'] * 1e6)
                while time.monotonic_ns() < target:
                    if cancel.wait(min(.05, max(0, target - time.monotonic_ns()) / 1e9)):
                        raise InterruptedError('Replay cancelled')
                accept_phrase(dict(text=old['text'], start=old['start'], end=old['end'],
                                   reason=old['reason'], received_ns=time.monotonic_ns(),
                                   replay_target_ns=target,
                                   replay_arrival_lateness_ms=(time.monotonic_ns() - target) / 1e6))
            llm_summary = dict(input_mode='timestamp_replay_no_llm_compute',
                               text=''.join(row['text'] for row in phrases),
                               source_run=str(replay.get('output_dir')))
        text_done_ns = time.monotonic_ns()
        trace.mark('text_source_finished', monotonic_ns=text_done_ns)
        put_inbox(end)
        dispatcher.join(args.timeout)
        if dispatcher.is_alive():
            raise TimeoutError('Phrase dispatcher did not finish')
        worker.join(args.timeout)
        if worker.is_alive():
            raise TimeoutError('TTS worker did not finish')
        if failures:
            raise RuntimeError('TTS generation failed') from failures[0][0]
        trace.mark('all_tts_finished')
        sink.end_input()
        if pulse is not None:
            pulse.end_input()
        sink.drain(args.timeout)
        if pulse is not None:
            pulse.drain(args.timeout)
    except BaseException as exc:
        error = dict(type=type(exc).__name__, message=str(exc), traceback=traceback.format_exc(),
                     worker_failures=[item[1] for item in failures])
        cancel.set()
        if client is not None:
            client.close()
        sink.cancel()
        if pulse is not None:
            pulse.cancel()
        worker.join(15)
        dispatcher.join(15)
    finally:
        if client is not None:
            client.close()
    finished_ns = time.monotonic_ns()
    audio = sink.save_audio(output)
    playout = sink.report()
    # Fixed measured arrivals only; alternative buffering analyses cannot predict
    # how a different queue bound would change producer backpressure or compute.
    arrivals = [(s.available_ns, s.frames) for s in sink.ledger.segments]
    alternatives = {}
    for reserve in (160, 480, 960):
        alternatives[str(reserve)] = simulate_trace(arrivals, startup_ms=reserve,
            startup_deadline_ms=args.startup_deadline_ms, eos_ns=sink.ledger.eos_ns or finished_ns,
            origin_ns=origin)
    source_interval_ns = (tts_reports[-1]['generation_end_ns'] -
                          tts_reports[0]['generation_begin_ns']) if tts_reports and not error else None
    source_rtf = ((source_interval_ns / 1e9) / playout['audio_seconds']
                  if source_interval_ns is not None and playout['audio_seconds'] else None)
    overlap_ms = None
    overlap_after_pcm_ms = None
    overlap_playback_ms = None
    if replay is None and tts_reports and llm_summary and not error:
        llm_began = llm_summary.get('request_ns')
        llm_ended = llm_summary.get('completed_ns')
        if llm_began is not None and llm_ended is not None:
            overlap_ms = max(0, min(llm_ended, tts_reports[-1]['generation_end_ns']) -
                             max(llm_began, tts_reports[0]['generation_begin_ns'])) / 1e6
            if sink.ledger.first_pcm_ns is not None:
                overlap_after_pcm_ms = max(0, min(llm_ended, tts_reports[-1]['generation_end_ns']) -
                                           max(llm_began, sink.ledger.first_pcm_ns)) / 1e6
            if sink.ledger.start_ns is not None and sink.ledger.end_ns is not None:
                overlap_playback_ms = max(0, min(llm_ended, sink.ledger.end_ns) -
                                          max(llm_began, sink.ledger.start_ns)) / 1e6
    pulse_report = None if pulse is None else pulse.report()
    result = dict(status='failed' if error else 'pending_verification', error=error,
        success_definition='Completed all text with normal EOS and successful sample/event consistency checks; this is not a realtime or gap-free performance gate.',
        realtime_sustainable=None if source_rtf is None else source_rtf <= 1.0,
        software_playout_gap_free=None if error else playout['underrun_count'] == 0,
        null_sink_recovered_gap_free=(None if error or pulse_report is None else
                                     pulse_report['recovered_underrun_count'] == 0),
        mode='tts_only_replay' if replay is not None else 'actual_llm_and_tts',
        output_dir=str(output.resolve()), origin_ns=origin, finished_ns=finished_ns,
        wall_seconds=(finished_ns - origin) / 1e9, sink_setup_ms=(origin - setup_started) / 1e6,
        llm=llm_summary, llm_config=asdict(llm_config), phrases=phrases, deltas=deltas,
        phrase_policy=chunk_policy_name, phrase_chunking_policy=chunk_policy,
        phrase_chunking_settings=chunk_settings,
        llm_reader_inbox_capacity=32, llm_reader_blocked_ms=reader_blocked_ns / 1e6,
        llm_reader_block_events=reader_block_events,
        llm_client_timings_backpressure_contaminated=bool(reader_block_events),
        source_generation_rtf=source_rtf,
        source_generation_rtf_note='Includes input waits and bounded sink backpressure; standalone immediate-consumer measurements report unconstrained synthesis throughput separately.',
        parent_peak_rss_kib=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,
        source_generation_interval_ms=None if source_interval_ns is None else source_interval_ns / 1e6,
        llm_request_active_overlap_with_tts_ms=overlap_ms,
        llm_request_active_after_first_pcm_ms=overlap_after_pcm_ms,
        llm_request_active_overlap_with_playback_ms=overlap_playback_ms,
        overlap_note='Client request-to-terminal interval overlapping TTS generation; not a GPU/CPU kernel trace. Server eval timings are reported separately.',
        tts=tts_reports, tts_config=asdict(tts.config), playout=playout, audio=audio,
        pulse_null=pulse_report,
        pcm_sink_configuration=('software plus process-isolated null sink' if process_sink else
                                'software plus in-process null sink' if pulse is not None else 'software only'),
        fixed_arrival_buffer_sweeps=alternatives,
        limitations=[
            'Primary underruns are software playout buffer starvation calculated from actual wall-clock PCM arrival.',
            'Null-sink callbacks, when enabled, measure a real audio server but not speakers or acoustic onset.',
            'When a null sink is enabled, software and null sinks are both active bounded consumers; either may backpressure TTS. The null sink is not a passive observer.',
            'Null-sink underflow notification counts include server scheduling and instrumentation effects; their receipt timestamps do not measure physical audible gaps.',
            'Model load and dedicated warm-up are excluded; their timings are reported separately.',
            'LLM token receipt may be delayed by bounded phrase-queue backpressure; server eval timings are separate.',
            'Fixed-arrival sweeps do not re-run producer scheduling or changed backpressure.'
        ])
    trace.save(output / 'events.jsonl', origin)
    dump(output / 'report.json', result)
    if not error:
        try:
            from verify_events import verify
            verification = verify(output)
            dump(output / 'event-verification.json', verification)
            if not verification['passed']:
                raise AssertionError('Playback event verification failed: ' + str(verification['problems']))
            result['status'] = 'passed'
        except BaseException as exc:
            error = dict(type=type(exc).__name__, message=str(exc), traceback=traceback.format_exc())
            result.update(status='failed', error=error, realtime_sustainable=None,
                          software_playout_gap_free=None, null_sink_recovered_gap_free=None)
        dump(output / 'report.json', result)
    print(json.dumps(dict(event='case_complete', output=str(output), status=result['status'],
        first_pcm_ms=playout['first_pcm_ms'], first_playback_ms=playout['first_playback_ms'],
        underruns=playout['underrun_count'], underrun_total_ms=playout['underrun_total_ms'],
        audio_seconds=playout['audio_seconds'], wall_seconds=result['wall_seconds'],
        source_generation_rtf=source_rtf, llm_request_active_overlap_with_tts_ms=overlap_ms), ensure_ascii=False), flush=True)
    if error:
        raise RuntimeError('Benchmark case failed: ' + error['message'])
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output-dir', type=Path, required=True)
    parser.add_argument('--fixture', type=Path, default=ROOT / 'llm/fixture.json')
    parser.add_argument('--model', default='gemma3:4b')
    parser.add_argument('--rounds', type=int, default=3)
    parser.add_argument('--startup-ms', type=int, default=480)
    parser.add_argument('--pcm-capacity-ms', type=int, default=2000)
    parser.add_argument('--startup-deadline-ms', type=int, default=2000)
    parser.add_argument('--phrase-queue', type=int, default=2)
    parser.add_argument('--phrase-policy', choices=('current', 'natural'), default='current',
                        help='natural waits for sentence endings or the explicit character bound; no wall-clock deadline')
    parser.add_argument('--phrase-min-chars', type=int, default=PHRASE_DEFAULTS['min_chars'])
    parser.add_argument('--phrase-target-chars', type=int, default=PHRASE_DEFAULTS['target_chars'])
    parser.add_argument('--phrase-max-chars', type=int, default=PHRASE_DEFAULTS['max_chars'])
    parser.add_argument('--decoder-batch-frames', type=int, default=8)
    parser.add_argument('--first-decoder-batch-frames', type=int, default=2)
    parser.add_argument('--codebooks', type=int, choices=(8, 16), default=16)
    parser.add_argument('--llm-num-gpu', type=int, default=-1)
    parser.add_argument('--llm-threads', type=int, default=2)
    parser.add_argument('--max-tokens', type=int, default=256)
    parser.add_argument('--talker-library', type=Path)
    parser.add_argument('--talker-small-model', type=Path)
    parser.add_argument('--talker-middle-model', type=Path)
    parser.add_argument('--talker-cache-mode', choices=('full', 'audit', 'slot'), default='slot')
    parser.add_argument('--no-talker-prefix-cache', action='store_true')
    parser.add_argument('--packed-decoder', action='store_true')
    parser.add_argument('--executorch-threads', type=int, default=2)
    parser.add_argument('--torch-threads', type=int, default=2)
    pulse_options = parser.add_mutually_exclusive_group()
    pulse_options.add_argument('--pulse-null', action='store_true')
    pulse_options.add_argument('--pulse-process', action='store_true')
    parser.add_argument('--skip-replay', action='store_true')
    parser.add_argument('--timeout', type=float, default=300)
    parser.add_argument('--library', type=Path, default=ROOT / 'native/host/liblami_cp_host.so')
    args = parser.parse_args()
    try:
        chunk_settings = phrase_settings(args)
    except ValueError as exc:
        parser.error(str(exc))
    if args.output_dir.exists():
        parser.error('Use a new output directory')
    if not 1 <= args.rounds <= 10 or not 1 <= args.phrase_queue <= 8:
        parser.error('Invalid repetition or queue count')
    args.output_dir.mkdir(parents=True)
    os.environ.setdefault('OPENBLAS_NUM_THREADS', '1')
    os.environ.setdefault('TOKENIZERS_PARALLELISM', 'false')
    os.environ['HF_HUB_OFFLINE'] = '1'
    os.environ['TRANSFORMERS_OFFLINE'] = '1'
    from streaming_tts import TtsConfig, StreamingTts
    from incremental_decoder import IncrementalDecoder
    decoder_class = IncrementalDecoder
    if args.packed_decoder:
        from incremental_decoder_packed import PackedIncrementalDecoder
        decoder_class = PackedIncrementalDecoder
    from llm_stream import OllamaConfig
    fixture = json.loads(args.fixture.read_text())
    llm_config = OllamaConfig(model=args.model, seed=0, temperature=0.0,
        num_predict=args.max_tokens, num_ctx=4096, num_thread=args.llm_threads,
        num_gpu=args.llm_num_gpu, keep_alive='120s')
    settings = dict(library=str(args.library), head_backend='native', codebooks=args.codebooks,
                    decoder_batch_frames=args.decoder_batch_frames,
                    executorch_threads=args.executorch_threads, torch_threads=args.torch_threads,
                    talker_library=None if args.talker_library is None else str(args.talker_library),
                    talker_small_model=None if args.talker_small_model is None else str(args.talker_small_model),
                    talker_middle_model=None if args.talker_middle_model is None else str(args.talker_middle_model),
                    talker_cache_mode=args.talker_cache_mode,
                    talker_prefix_cache=not args.no_talker_prefix_cache)
    if 'first_decoder_batch_frames' in TtsConfig.__dataclass_fields__:
        settings['first_decoder_batch_frames'] = args.first_decoder_batch_frames
    elif args.first_decoder_batch_frames != args.decoder_batch_frames:
        parser.error('Installed core does not support a distinct first decoder batch')
    began = time.monotonic_ns()
    config = TtsConfig(**settings)
    tts = StreamingTts(config, decoder_factory=lambda decoder: decoder_class(decoder, codebooks=config.codebooks))
    load_seconds = (time.monotonic_ns() - began) / 1e9
    receipt = dict(arguments={k:str(v) if isinstance(v, Path) else v for k,v in vars(args).items()}, fixture=fixture,
        source_sha256={str(p.relative_to(ROOT)):hashlib.sha256(p.read_bytes()).hexdigest()
            for directory in [ROOT / 'bench', ROOT / 'core', ROOT / 'decoder', ROOT / 'llm']
            for p in directory.glob('*.py')}, tts_load_seconds=load_seconds,
        native_library_sha256=hashlib.sha256(args.library.read_bytes()).hexdigest(),
        talker_library_sha256=None if args.talker_library is None else hashlib.sha256(args.talker_library.read_bytes()).hexdigest(),
        talker_native_sources={} if args.talker_library is None else {str(p):hashlib.sha256(p.read_bytes()).hexdigest() for p in args.talker_library.parent.parent.glob('*') if p.suffix in ('.cpp','.h','.py','.map')},
        parent_peak_rss_kib_after_load=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,
        memory_scope='Parent TTS process only; excludes Ollama and audio helper',
        native_source_sha256={str(p.relative_to(ROOT)):hashlib.sha256(p.read_bytes()).hexdigest()
            for p in (ROOT / 'native').rglob('*') if p.is_file() and
            (p.suffix in ('.cpp', '.cc', '.cxx', '.h', '.hpp') or p.name == 'CMakeLists.txt')},
        phrase_policy=phrase_policy(args),
        phrase_chunking_policy=getattr(phrase_chunker_class(args), 'POLICY_VERSION', 'unversioned'),
        phrase_chunking_settings=chunk_settings,
        environment={name:os.environ.get(name) for name in
            ['OPENBLAS_NUM_THREADS','OMP_WAIT_POLICY','GOMP_SPINCOUNT','OMP_NUM_THREADS']})
    dump(args.output_dir / 'run-manifest.json', receipt)
    reports = []
    try:
        warm = tts.generate('準備はこれで大丈夫です。', lambda samples: None)
        dump(args.output_dir / 'tts-warmup.json', warm)
        # An actual generation warms the LLM. A second isolated actual generation
        # gives warm LLM-only server timing before the concurrent measurements.
        dump(args.output_dir / 'llm-warmup.json', collect_llm(llm_config, fixture['messages']))
        isolated_llm = collect_llm(llm_config, fixture['messages'])
        dump(args.output_dir / 'llm-alone.json', isolated_llm)
        server_state = {}
        for endpoint in ('version', 'ps'):
            with urllib.request.urlopen(llm_config.base_url + '/api/' + endpoint, timeout=10) as response:
                server_state[endpoint] = json.load(response)
        dump(args.output_dir / 'llm-resident-before-concurrent.json', server_state)
        for index in range(args.rounds):
            reports.append(run_case(tts, llm_config, fixture,
                args.output_dir / f'concurrent-{index + 1:02d}', args))
        if not args.skip_replay:
            reports.append(run_case(tts, llm_config, fixture,
                args.output_dir / 'tts-only-replay', args, replay=reports[0]))
        dump(args.output_dir / 'summary.json', dict(status='passed', runs=[{
            'mode':x['mode'], 'output_dir':x['output_dir'], 'playout':x['playout'],
            'phrase_policy':x['phrase_policy'], 'phrase_chunking_policy':x['phrase_chunking_policy'],
            'phrase_chunking_settings':x['phrase_chunking_settings'],
            'success_definition':x['success_definition'],
            'realtime_sustainable':x['realtime_sustainable'],
            'software_playout_gap_free':x['software_playout_gap_free'],
            'null_sink_recovered_gap_free':x['null_sink_recovered_gap_free'],
            'audio':x['audio'], 'llm':x['llm'], 'wall_seconds':x['wall_seconds'],
            'source_generation_rtf':x['source_generation_rtf'],
            'source_generation_interval_ms':x['source_generation_interval_ms'],
            'llm_request_active_overlap_with_tts_ms':x['llm_request_active_overlap_with_tts_ms'],
            'llm_request_active_after_first_pcm_ms':x['llm_request_active_after_first_pcm_ms'],
            'llm_request_active_overlap_with_playback_ms':x['llm_request_active_overlap_with_playback_ms'],
            'pulse_null':x['pulse_null']} for x in reports]))
    except BaseException as exc:
        dump(args.output_dir / 'failure.json', dict(type=type(exc).__name__, message=str(exc),
            traceback=traceback.format_exc(), completed_runs=[x['output_dir'] for x in reports]))
        raise
    finally:
        tts.close()


if __name__ == '__main__':
    main()
