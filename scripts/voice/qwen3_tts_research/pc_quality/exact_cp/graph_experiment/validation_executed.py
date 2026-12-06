#!/usr/bin/env python3
"""Matched original/graph voices and lifecycle proof; no synthetic codec frames."""
from __future__ import annotations
import dataclasses, hashlib, json, sys, threading, time
from pathlib import Path
import numpy as np
import soundfile as sf
import torch
RESEARCH=Path('/home/sato/project/lami-android/scripts/voice/qwen3_tts_research')
GRAPH=RESEARCH/'pc_quality/exact_cp/graph_experiment'
sys.path[:0]=[str(GRAPH),str(RESEARCH/'pc_stream')]
from graph_books import GraphBookGenerator
from pc_original_graph import PcOriginalGraphTts
from pc_streaming_tts import PcStreamingTts,PcTtsConfig
ROOT=Path('/mnt/cache/lami-qwen-pc-natural-20261117/exact_accel')
OUT=ROOT/'targets'
def sha(path):return hashlib.sha256(Path(path).read_bytes()).hexdigest()
def td(tensor):return hashlib.sha256(tensor.cpu().numpy().tobytes()).hexdigest()
def main():
    OUT.mkdir(exist_ok=False)
    config=dataclasses.replace(PcTtsConfig(**json.loads(Path('/mnt/cache/lami-qwen-pc-realtime-20261116/student-config.json').read_text())),mode='teacher',max_frames=256)
    report=dict(schema=1,passed=False,cases=[],fixtures=[],lifecycle={},config=dataclasses.asdict(config),
                source_sha256={str(p):sha(p) for p in [Path(__file__),GRAPH/'graph_books.py',GRAPH/'fixed_books_graphsafe.py',GRAPH/'pc_original_graph.py',RESEARCH/'pc_stream/pc_streaming_tts.py']},
                runtime=dict(torch=torch.__version__,hip=torch.version.hip))
    cases=[
        dict(id='greeting',text='こんにちは。',seed=42),
        dict(id='long-natural',text='\nさらに、動きやすい服装を選び、タオルやウェットティッシュも用意しておくと便利です。',seed=1300),
        dict(id='long-stability',text='今日は少し疲れているみたいだから、予定を詰め込みすぎずに、温かいお茶でも飲みながらゆっくりお話ししようか。',seed=1301),
    ]
    references={}
    def save():(OUT/'report.json').write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n')
    save()
    try:
        with PcStreamingTts(config) as tts:
            original=tts._original_cp;graph=GraphBookGenerator(tts.cp)
            try:
                fixtures=torch.load(ROOT/'gate-2/fixtures.pt',weights_only=False)
                retained=[]
                for index in [0,1,0]:
                    fixture=fixtures[index]
                    torch.set_rng_state(fixture['rng_cpu_before'])
                    torch.cuda.set_rng_state(fixture['rng_gpu_before'],tts.device)
                    with torch.inference_mode():
                        result=graph(**dict(fixture['kwargs'],inputs_embeds=fixture['input'].to(tts.device)))
                    assert torch.equal(result.sequences.cpu(),fixture['codes'])
                    assert torch.equal(torch.get_rng_state(),fixture['rng_cpu_after'])
                    assert torch.equal(torch.cuda.get_rng_state(tts.device),fixture['rng_gpu_after'])
                    retained.append((result.sequences,fixture['codes']))
                    assert all(torch.equal(ids.cpu(),expected) for ids,expected in retained)
                    report['fixtures'].append(dict(index=index,codes_equal=True,cpu_rng_equal=True,gpu_rng_equal=True,previous_outputs_owned=True))
                rejected=False
                with torch.cuda.stream(torch.cuda.Stream(device=tts.device)),torch.inference_mode():
                    try:graph(**dict(fixtures[0]['kwargs'],inputs_embeds=fixtures[0]['input'].to(tts.device)))
                    except ValueError:rejected=True
                assert rejected
                report['cross_stream_rejected']=True
                report['graph_setup_ms']=graph.setup_ms
                for mode,generate in [('original',original),('graph15',graph)]:
                    tts._original_cp=generate
                    tts.generate('準備ができたよ。',lambda pcm:None)
                for case in cases:
                    tts.config=dataclasses.replace(config,seed=case['seed'])
                    entry=dict(case,variants={'original':[],'graph15':[]})
                    report['cases'].append(entry)
                    reference=None
                    for repeat in range(2):
                        for mode,generate in [('original',original),('graph15',graph)]:
                            tts._original_cp=generate
                            chunks=[];callbacks=[]
                            def receive(pcm):
                                callbacks.append(time.monotonic_ns());chunks.append(pcm.copy())
                            result=tts.generate(case['text'],receive)
                            audio=np.concatenate(chunks).astype('<f4')
                            codes=np.asarray(result['codes'],dtype=np.int64)
                            assert result['eos_reached'] and result['pcm_before_eos'] and result['codebooks']==16
                            assert np.isfinite(audio).all() and np.abs(audio).max()<1
                            assert len(audio)==len(codes)*1920==result['pcm_samples']
                            current=(codes.copy(),audio.copy(),td(torch.get_rng_state()),td(torch.cuda.get_rng_state(tts.device)))
                            if reference is None:reference=current;references[case['id']]=current
                            assert np.array_equal(current[0],reference[0])
                            assert np.array_equal(current[1],reference[1])
                            assert current[2:]==reference[2:]
                            directory=OUT/case['id']/f'{mode}-{repeat+1}';directory.mkdir(parents=True)
                            sf.write(directory/'speech.wav',audio,24000,subtype='PCM_16')
                            np.save(directory/'codes.npy',codes,allow_pickle=False)
                            (directory/'generation.json').write_text(json.dumps(result,ensure_ascii=False,indent=2)+'\n')
                            row=dict(mode=mode,repeat=repeat+1,rtf=result['elapsed_ms']/(len(audio)/24),
                                elapsed_ms=result['elapsed_ms'],audio_seconds=len(audio)/24000,samples=len(audio),
                                first_pcm_ms=(callbacks[0]-result['started_ns'])/1e6,
                                cp_host_ms=result['cp_host_ms'],cp_gpu_ms=result['cp_gpu_ms'],
                                frames=len(codes),codebooks=16,eos_reached=True,pcm_before_eos=True,
                                codes_equal_original=True,pcm_equal_original=True,rng_equal_original=True,
                                pcm_f32_sha256=hashlib.sha256(audio.tobytes()).hexdigest(),
                                cpu_rng_sha256=current[2],gpu_rng_sha256=current[3],
                                peak=float(np.abs(audio).max()),clipped_samples=0,
                                wav=str(directory/'speech.wav'),wav_sha256=sha(directory/'speech.wav'),
                                codes=str(directory/'codes.npy'),codes_file_sha256=sha(directory/'codes.npy'),
                                generation_report=str(directory/'generation.json'))
                            entry['variants'][mode].append(row)
                            save()
                            print(json.dumps(dict(case=case['id'],mode=mode,repeat=repeat+1,rtf=row['rtf'],first_pcm_ms=row['first_pcm_ms'],frames=len(codes),parity=True),ensure_ascii=False),flush=True)
            finally:
                tts._original_cp=original
                graph.close();graph.close()
                report['direct_graph_double_close']=graph.closed and graph.static_input is None and graph.static_ids is None and graph.cp is None
        # Exercise the exact adapter that the caller will use with a TTS worker.
        tts=PcOriginalGraphTts(config)
        try:
            cancel=threading.Event();cancelled_at=[];caught=None
            def cancel_pcm(pcm):
                if not cancel.is_set():
                    cancelled_at.append(time.monotonic_ns());cancel.set()
            try:tts.generate('こんにちは。',cancel_pcm,cancel_event=cancel)
            except BaseException as error:caught=type(error).__name__
            returned=time.monotonic_ns()
            assert cancelled_at and caught=='TtsCancelled',(cancelled_at,caught)
            report['lifecycle']['cancel_after_first_pcm']=dict(exception=caught,response_ms=(returned-cancelled_at[0])/1e6)
            recovered=[]
            r=tts.generate('こんにちは。',lambda pcm:recovered.append(pcm.copy()))
            recovered_pcm=np.concatenate(recovered).astype('<f4')
            expected=references['greeting']
            assert np.array_equal(np.asarray(r['codes']),expected[0])
            assert np.array_equal(recovered_pcm,expected[1])
            assert (td(torch.get_rng_state()),td(torch.cuda.get_rng_state(tts.device)))==expected[2:]
            report['lifecycle']['recovery_matches_original']=True
            outcome={};failure=[]
            def worker():
                try:
                    chunks=[];outcome['stream']=torch.cuda.current_stream(tts.device).cuda_stream
                    value=tts.generate('こんにちは。',lambda pcm:chunks.append(pcm.copy()))
                    outcome['codes']=value['codes'];outcome['pcm']=np.concatenate(chunks).astype('<f4')
                    outcome['rng']=(td(torch.get_rng_state()),td(torch.cuda.get_rng_state(tts.device)))
                except BaseException as error:failure.append(str(error))
            thread=threading.Thread(target=worker);thread.start();thread.join(30)
            assert not thread.is_alive() and not failure,failure
            assert np.array_equal(np.asarray(outcome['codes']),expected[0])
            assert np.array_equal(outcome['pcm'],expected[1])
            assert outcome['rng']==expected[2:]
            report['lifecycle']['worker_thread_matches_original']=True
            report['lifecycle']['worker_cuda_stream']=outcome['stream']
            report['lifecycle']['adapter_backend']=r['cp_backend']
        finally:
            held=tts._graph_generator
            tts.close();tts.close()
            report['lifecycle']['adapter_double_close']=tts.closed and tts._graph_generator is None and held.closed
        report['passed']=True
    except BaseException as error:
        report['error']=dict(type=type(error).__name__,message=str(error))
        raise
    finally:save()
    print(json.dumps(dict(passed=report['passed'],lifecycle=report['lifecycle']),ensure_ascii=False),flush=True)
if __name__=='__main__':main()
