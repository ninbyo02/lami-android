#!/usr/bin/env python3
"""One isolated high-priority stream experiment; changes no installed backend."""
from __future__ import annotations
import dataclasses, hashlib, json, os, sys, threading, time
from pathlib import Path
import numpy as np
import soundfile as sf
import torch
RESEARCH=Path('/home/sato/project/lami-android/scripts/voice/qwen3_tts_research')
GRAPH=RESEARCH/'pc_quality/exact_cp/graph_experiment'
sys.path[:0]=[str(GRAPH),str(RESEARCH/'pc_stream'),str(RESEARCH/'pc_bench')]
import pc_original_graph
from pc_streaming_tts import PcTtsConfig
OriginalGraphTts=pc_original_graph.PcOriginalGraphTts
ROOT=Path('/mnt/cache/lami-qwen-pc-natural-20261117')
HERE=Path(__file__).resolve().parent

class PriorityOriginalGraphTts(OriginalGraphTts):
    """Wrap all producer operations in one serial high-priority stream."""
    def __init__(self,config):
        self._priority_guard=threading.Lock()
        self._priority_stream=None
        self._priority_actual=None
        super().__init__(config)
        try:
            self._check_session()
            if self._graph_capture_failed or (self._graph_generator is not None and self._graph_generator.failed):
                raise RuntimeError('Invalid graph session before stream creation')
            self._priority_stream=torch.cuda.Stream(device=self.device,priority=-1)
            self._priority_stream.wait_stream(torch.cuda.current_stream(self.device))
            self._priority_actual=self._priority_stream.priority
        except BaseException:
            super().close()
            raise

    def generate(self,text,on_pcm,**kwargs):
        if not self._priority_guard.acquire(blocking=False):
            raise RuntimeError('Concurrent priority session use is unsupported')
        try:
            # No stream API/device operation may run before these guards.
            self._check_session()
            if self._graph_capture_failed or (self._graph_generator is not None and self._graph_generator.failed):
                raise RuntimeError('Graph capture failed; discard process')
            if self._priority_stream is None:
                raise RuntimeError('Priority stream is unavailable')
            with torch.cuda.stream(self._priority_stream):
                result=super().generate(text,on_pcm,**kwargs)
            result.update(gpu_stream_priority_requested=-1,gpu_stream_priority_actual=self._priority_actual,
                          gpu_stream_source_sha256=hashlib.sha256(Path(__file__).read_bytes()).hexdigest())
            return result
        finally:
            self._priority_guard.release()

    def close(self):
        if not self._priority_guard.acquire(blocking=False):
            raise RuntimeError('Cancel and join priority generation before closing')
        try:
            if self.closed:
                return
            stalled=getattr(self,'stalled_pipeline',None)
            if stalled is not None and stalled.thread.is_alive():
                raise RuntimeError('A PCM callback remains active')
            # A poisoned capture must not enter/synchronize another GPU stream.
            failed=self.poisoned or self._graph_capture_failed or (
                self._graph_generator is not None and self._graph_generator.failed)
            if not failed and self._priority_stream is not None:
                self._priority_stream.synchronize()
            super().close()
            self._priority_stream=None
        finally:
            self._priority_guard.release()

def sha(p):return hashlib.sha256(Path(p).read_bytes()).hexdigest()
def gate():
    output=HERE/'parity';output.mkdir(exist_ok=False)
    config=PcTtsConfig(**json.loads((ROOT/'dev-000-config.json').read_text()))
    report=dict(passed=False,scope='One high-priority stream voice-equivalence gate before concurrent trial',
                source_sha256=sha(__file__),config=dataclasses.asdict(config))
    try:
        with PriorityOriginalGraphTts(config) as tts:
            chunks=[]
            r=tts.generate('星がよく見えるね。空気が澄んでいるのかな。',lambda pcm:chunks.append(pcm.copy()))
            audio=np.concatenate(chunks)
            codes=np.asarray(r['codes'],dtype=np.int64)
            reference=Path('/mnt/cache/lami-qwen-pc-quality-20261117/prefix-comparison/dev-000/original')
            assert r['eos_reached'] and r['pcm_before_eos'] and r['codebooks']==16
            assert r['approximate_codebooks']==0 and r['cp_backend']=='original_graph'
            assert len(audio)==r['pcm_samples']==len(codes)*1920 and np.isfinite(audio).all()
            assert np.array_equal(codes,np.load(reference/'codes.npy',allow_pickle=False))
            sf.write(output/'speech.wav',audio,24000,subtype='PCM_16')
            assert (output/'speech.wav').read_bytes()==(reference/'stream.wav').read_bytes()
            np.save(output/'codes.npy',codes,allow_pickle=False)
            (output/'generation.json').write_text(json.dumps(r,ensure_ascii=False,indent=2)+'\n')
            report.update(passed=True,codes_equal_original=True,wav_byte_equal_original=True,
                          wav_sha256=sha(output/'speech.wav'),gpu_stream_priority_actual=tts._priority_actual,
                          cpu_rng_sha256=hashlib.sha256(torch.get_rng_state().numpy().tobytes()).hexdigest(),
                          gpu_rng_sha256=hashlib.sha256(torch.cuda.get_rng_state(tts.device).numpy().tobytes()).hexdigest())
    except BaseException as error:
        report['error']=dict(type=type(error).__name__,message=str(error));raise
    finally:(output/'report.json').write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n')
    print(json.dumps(report,ensure_ascii=False),flush=True)

def main():
    gate()
    # Only this process's factory is substituted. Source files/defaults stay intact.
    pc_original_graph.PcOriginalGraphTts=PriorityOriginalGraphTts
    import run_pc_concurrent
    os.environ['PULSE_SERVER']='unix:/run/user/1000/pulse/native'
    sys.argv=['run_pc_concurrent.py','--tts-config',str(ROOT/'original-graph-config.json'),
        '--tts-backend','original-graph','--output-dir',str(ROOT/'priority-trial'),
        '--llm-num-gpu','-1','--llm-threads','2','--rounds','2',
        '--startup-ms','160','--phrase-policy','natural','--phrase-max-chars','48','--timeout','180']
    (HERE/'command.json').write_text(json.dumps(sys.argv,indent=2)+'\n')
    run_pc_concurrent.main()
if __name__=='__main__':main()
