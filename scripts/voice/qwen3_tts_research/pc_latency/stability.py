#!/usr/bin/env python3
"""One resident original-voice session, actual multi-turn LLM, and recovery check."""
from __future__ import annotations
import argparse
from dataclasses import asdict, replace
import gc
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import sys
import threading
import time
import traceback
from policy import add_policy_arguments, validate_policy_arguments, request_policy, keepalive_value

HERE = Path(__file__).resolve().parent
RESEARCH = HERE.parent
STREAMING = RESEARCH.parent/'qwen3_tts_streaming'

def dump(path, value):
    Path(path).write_text(json.dumps(value, ensure_ascii=False, indent=2)+'\n')

def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()

def context_budget(messages, num_predict, num_ctx):
    # Conservative byte-level bound, including a reserve for chat templates.
    estimate = sum(len(m['content'].encode('utf-8')) for m in messages) + 64*len(messages) + 128 + num_predict
    if estimate > num_ctx:
        raise ValueError(f'History budget exceeds context: {estimate} > {num_ctx}; history was not truncated')
    return estimate

def next_messages(system, history, user):
    return [{'role':'system','content':system}] + [dict(m) for m in history] + [{'role':'user','content':user}]

def compact_turn(row, turn_id):
    return dict(id=turn_id, status=row['status'], output=row['output_dir'],
        audio_seconds=row['playout']['audio_seconds'], first_pcm_ms=row['playout']['first_pcm_ms'],
        first_playback_ms=row['playout']['first_playback_ms'],
        first_server_started_ms=row['pulse_null']['first_server_started_ms'],
        software_underruns=row['playout']['underrun_count'],
        pulse_underruns=row['pulse_null']['recovered_underrun_count'],
        llm_request_active_overlap_with_tts_ms=row['llm_request_active_overlap_with_tts_ms'],
        llm_request_active_overlap_with_playback_ms=row['llm_request_active_overlap_with_playback_ms'],
        llm_completed_ns=row['llm']['completed_ns'], llm_request_ns=row['llm']['request_ns'],
        llm_terminal=row['llm']['terminal'], phrase_count=len(row['tts']),
        all_eos=all(r['eos_reached'] for r in row['tts']),
        all_early_pcm=all(r['pcm_before_eos'] for r in row['tts']),
        approximate_codebooks=sorted({r.get('approximate_codebooks') for r in row['tts']}),
        decoder_states=[r['decoder_state'] for r in row['tts']],
        audio=row['audio'], graph_replays_total=row['tts'][-1]['cp_graph_replays_total'],
        llm_reader_blocked_ms=row['llm_reader_blocked_ms'],
        source_generation_rtf=row['source_generation_rtf'])

def snapshot(tts, torch):
    status = {}
    for line in Path('/proc/self/status').read_text().splitlines():
        if line.startswith(('VmRSS:', 'Threads:')):
            k,v=line.split(':',1);status[k]=int(v.strip().split()[0])
    graph=tts._graph_generator
    safe=not tts.closed and not tts._graph_capture_failed and graph is not None and not graph.failed
    value=dict(monotonic_ns=time.monotonic_ns(),rss_kib=status.get('VmRSS'),proc_threads=status.get('Threads'),
        python_threads=[t.name for t in threading.enumerate()],fd_count=len(list(Path('/proc/self/fd').iterdir())),
        closed=tts.closed,poisoned=tts.poisoned,graph_failed=tts._graph_capture_failed,
        decoder=tts.decoder.statistics() if tts.decoder is not None else None)
    if safe:
        value.update(cuda_allocated_bytes=torch.cuda.memory_allocated(tts.device),
            cuda_reserved_bytes=torch.cuda.memory_reserved(tts.device),
            graph_identity=id(graph.graph),graph_setup_ms=graph.setup_ms,graph_replays=graph.replays,
            graph_input_pointer=None if graph.static_input is None else graph.static_input.data_ptr(),
            graph_output_pointer=None if graph.static_ids is None else graph.static_ids.data_ptr())
    return value

def anchor(tts, config, np, cancel=False):
    previous=tts.config;tts.config=replace(config,seed=1100)
    pieces=[];cancelled=threading.Event();requested=[];returned=None
    def receive(values):
        pieces.append(values.copy())
        if cancel and not requested:
            requested.append(time.monotonic_ns());cancelled.set()
    try:
        try:
            report=tts.generate('星がよく見えるね。空気が澄んでいるのかな。',receive,cancel_event=cancelled)
        except BaseException as exc:
            if not cancel or not requested:
                raise
            returned=time.monotonic_ns()
            from streaming_tts import TtsCancelled
            if not isinstance(exc,TtsCancelled):
                raise
            count=len(pieces);threading.Event().wait(.05)
            if len(pieces)!=count:raise AssertionError('PCM callback after cancelled request returned')
            return dict(cancelled=True,error_type=type(exc).__name__,callback_chunks=count,
                cancellation_after_first_pcm_ms=(returned-requested[0])/1e6)
        if cancel:raise AssertionError('Cancellation was ignored')
        pcm=np.concatenate(pieces);codes=np.asarray(report['codes'],dtype=np.int64)
        return dict(code_sha256=hashlib.sha256(codes.tobytes()).hexdigest(),
            pcm_f32_sha256=hashlib.sha256(pcm.tobytes()).hexdigest(),samples=len(pcm),
            eos_reached=report['eos_reached'],cp_graph_setup_ms=report['cp_graph_setup_ms'],
            cp_graph_replays_total=report['cp_graph_replays_total'])
    finally:tts.config=previous

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--tts-config',type=Path,required=True)
    p.add_argument('--output-dir',type=Path,required=True)
    p.add_argument('--suite',type=Path,default=HERE/'stability_suite.json')
    p.add_argument('--model',default='gemma3:4b')
    p.add_argument('--num-ctx',type=int,default=8192)
    p.add_argument('--llm-threads',type=int,default=2)
    p.add_argument('--min-audio-seconds',type=float,default=180)
    p.add_argument('--startup-ms',type=int,default=160)
    p.add_argument('--pcm-capacity-ms',type=int,default=2000)
    p.add_argument('--timeout',type=float,default=300)
    p.add_argument('--pulse-server',default='unix:/run/user/1000/pulse/native')
    add_policy_arguments(p)
    args=p.parse_args()
    validate_policy_arguments(args)
    suite=json.loads(args.suite.read_text());config_data=json.loads(args.tts_config.read_text())
    if config_data['mode']!='teacher' or len(suite['turns'])!=7:
        raise ValueError('Require original teacher config and the seven-turn suite')
    if not 1<=args.llm_threads<=8 or not 4096<=args.num_ctx<=16384 or not 0<args.timeout<=600 or not 0<args.min_audio_seconds<=900:
        raise ValueError('Unbounded test configuration')
    for row in suite['turns']:
        if not 1<=row['max_tokens']<=2048:raise ValueError('Unbounded turn token limit')
    args.output_dir.mkdir(parents=True,exist_ok=False)
    sys.path[:0]=[str(RESEARCH/'pc_stream'),str(RESEARCH/'pc_bench'),
        str(RESEARCH/'pc_quality/exact_cp/graph_experiment'),str(STREAMING/'bench'),str(STREAMING/'llm')]
    import numpy as np
    import torch
    from pc_streaming_tts import PcTtsConfig
    from priority_stream import PriorityOriginalGraphTts
    from run_pc_concurrent import CheckedTts,provenance
    from llm_stream import OllamaConfig,OllamaStream
    spec=importlib.util.spec_from_file_location('stability_existing_benchmark',STREAMING/'bench/run_benchmark.py')
    old=importlib.util.module_from_spec(spec);spec.loader.exec_module(old)
    args.phrase_queue=2;args.phrase_policy='natural';args.phrase_min_chars=6;args.phrase_target_chars=24;args.phrase_max_chars=48
    args.startup_deadline_ms=2000;args.pulse_null=False;args.pulse_process=True
    os.environ['PULSE_SERVER']=args.pulse_server
    config=PcTtsConfig(**config_data)
    llm=OllamaConfig(model=args.model,seed=0,temperature=0,num_predict=256,num_ctx=args.num_ctx,
        num_thread=args.llm_threads,num_gpu=-1,keep_alive=keepalive_value(args),timeout_seconds=min(args.timeout,180))
    result=dict(passed=False,status='running',scope='Seven actual history-growing LLM turns in one original-voice session; PC only, finite duration, no acoustic measurement',
        source_sha256={str(x):sha(x) for x in [Path(__file__),HERE/'policy.py',args.suite,args.tts_config,STREAMING/'bench/run_benchmark.py']},
        config=asdict(config),llm_config=asdict(llm),startup_policy_args={k:getattr(args,k) for k in ['startup_policy','startup_ms','long_response_tokens','long_startup_ms','llm_keep_alive_seconds']},min_audio_seconds=args.min_audio_seconds,turns=[],snapshots=[],
        timing_scope='Actual request-active overlap is retained separately; TTS playback after LLM completion is not called simultaneous GPU work')
    def save():dump(args.output_dir/'summary.json',result)
    save();tts=None;history=[]
    try:
        began=time.monotonic_ns();tts=PriorityOriginalGraphTts(config);checked=CheckedTts(tts)
        result['model_load_ms']=(time.monotonic_ns()-began)/1e6
        result['provenance']=provenance(config,tts)
        dump(args.output_dir/'tts-warmup.json',checked.generate('準備はこれで大丈夫です。',lambda values:None))
        result['anchor_before']=anchor(tts,config,np)
        dump(args.output_dir/'llm-warmup.json',old.collect_llm(replace(llm,num_predict=64),[{'role':'user','content':'準備できたと短い日本語の一文だけで答えてください。'}]))
        client=OllamaStream(llm)
        try:inspection=client.inspect()
        finally:client.close()
        dump(args.output_dir/'llm-placement.json',inspection)
        resident=[m for m in inspection['resident'].get('models',[]) if m.get('name')==args.model or m.get('model')==args.model]
        if len(resident)!=1 or resident[0].get('size_vram',0)<=0:raise AssertionError('GPU LLM residency not observed')
        baseline=snapshot(tts,torch);result['snapshots'].append(dict(stage='warm',**baseline));save()
        for index,task in enumerate(suite['turns'],1):
            messages=next_messages(suite['system'],history,task['user'])
            budget=context_budget(messages,task['max_tokens'],args.num_ctx)
            fixture=dict(messages=messages)
            request_args,startup_decision=request_policy(args,task['max_tokens'])
            dump(args.output_dir/f'turn-{index:02d}-request.json',dict(id=task['id'],conservative_token_budget=budget,startup_policy=startup_decision,fixture=fixture))
            row=old.run_case(checked,replace(llm,num_predict=task['max_tokens']),fixture,args.output_dir/f'turn-{index:02d}',request_args)
            summary=compact_turn(row,task['id']);summary['startup_policy']=startup_decision
            if summary['status']!='passed' or not summary['all_eos'] or not summary['all_early_pcm'] or summary['approximate_codebooks']!=[0]:raise AssertionError('Incomplete original-voice turn')
            for state in summary['decoder_states']:
                if state['failed'] or not state['finished'] or max(state['kv_frames_by_layer'],default=0)>71:raise AssertionError('Decoder cache/state invalid')
                if state.get('packed_convolutions',{}).get('max_geometries_per_module',0)>2:raise AssertionError('Packed decoder cache grew beyond its bound')
            history.extend([{'role':'user','content':task['user']},{'role':'assistant','content':row['llm']['text']}])
            result['turns'].append(summary);del row;gc.collect()
            snap=snapshot(tts,torch);result['snapshots'].append(dict(stage=f'turn-{index:02d}',**snap))
            for key in ['graph_identity','graph_input_pointer','graph_output_pointer','graph_setup_ms']:
                if snap.get(key)!=baseline.get(key):raise AssertionError('Graph rebuilt or buffers changed during resident session')
            forbidden={'qwen-pcm-decoder','tts-phrase-worker','phrase-dispatcher','pcm-clock','ollama-cancel'}
            if forbidden.intersection(snap['python_threads']):raise AssertionError('A request worker outlived its drained turn')
            result['total_audio_seconds']=sum(t['audio_seconds'] for t in result['turns']);save()
            print(json.dumps(dict(event='stability_turn_complete',turn=index,id=task['id'],audio_seconds=summary['audio_seconds'],total_audio_seconds=result['total_audio_seconds'],first_playback_ms=summary['first_playback_ms'],software_underruns=summary['software_underruns'],pulse_underruns=summary['pulse_underruns'],llm_overlap_playback_ms=summary['llm_request_active_overlap_with_playback_ms'],rss_kib=snap['rss_kib'],cuda_allocated_bytes=snap.get('cuda_allocated_bytes')),ensure_ascii=False),flush=True)
        result['cancellation']=anchor(tts,config,np,cancel=True)
        result['anchor_after']=anchor(tts,config,np)
        for key in ['code_sha256','pcm_f32_sha256','samples']:
            if result['anchor_before'][key]!=result['anchor_after'][key]:raise AssertionError('Voice/state changed after long session and cancellation')
        result['recovery_exact']=True
        result['snapshots'].append(dict(stage='recovered',**snapshot(tts,torch)))
        result['duration_target_met']=result['total_audio_seconds']>=args.min_audio_seconds
        result['software_underruns']=sum(t['software_underruns'] for t in result['turns'])
        result['pulse_underruns']=sum(t['pulse_underruns'] for t in result['turns'])
        result['gap_free']=result['software_underruns']==result['pulse_underruns']==0
        result['status']='completed_pending_close';save()
    except BaseException as error:
        result['status']='failed';result['error']=dict(type=type(error).__name__,message=str(error),traceback=traceback.format_exc());save();raise
    finally:
        try:
            if tts is not None:
                tts.close();result['session_closed']=tts.closed
                result['after_close']=snapshot(tts,torch)
        except BaseException as error:
            result['status']='failed_cleanup';result['cleanup_error']=dict(type=type(error).__name__,message=str(error));raise
        finally:save()
    if result['status']=='completed_pending_close':
        result['passed']=bool(result['duration_target_met'] and result['gap_free'] and result['recovery_exact'] and result['session_closed'])
        result['status']='passed' if result['passed'] else 'completed_performance_gate_not_met';save()
        print(json.dumps(dict(event='stability_complete',passed=result['passed'],total_audio_seconds=result['total_audio_seconds'],software_underruns=result['software_underruns'],pulse_underruns=result['pulse_underruns'],recovery_exact=result['recovery_exact']),ensure_ascii=False),flush=True)
        if not result['passed']:raise SystemExit(2)

if __name__=='__main__':main()
