"""Original FP32 LAMI Talker + frozen GRU tail with real incremental PCM on PC.
One generation per process preserves the original shared Torch sampling RNG.
"""
from __future__ import annotations
import gc, hashlib, sys, threading, time
from dataclasses import dataclass,asdict,replace
from pathlib import Path
import numpy as np
import torch
HERE = Path(__file__).resolve().parent
STREAMING = HERE.parent.parent / 'qwen3_tts_streaming'
for path in (HERE.parent/'student', STREAMING/'core', STREAMING/'decoder'):
    if str(path) not in sys.path: sys.path.insert(0,str(path))
from student_model import TailGRU
from streaming_tts import StreamingPipeline,TtsCancelled,TtsGenerationLimit
from incremental_decoder import IncrementalDecoder
from incremental_decoder_packed import PackedIncrementalDecoder
TEACHER_SHA256='c569a8502034a7aa1c4524f83bd9f0923378a3347e325bccc87ec43f2a4744b9'
STUDENT_SHA256='0f7b8c194886b0b3c659cbd2863459b2b7e3f00ef10f06869f12348a24063812'
_PROCESS_GENERATION=threading.Lock()
def _sha256(path):
    with Path(path).open('rb') as handle:return hashlib.file_digest(handle,'sha256').hexdigest()
@dataclass(frozen=True)
class PcTtsConfig:
    teacher_model:str
    student_checkpoint:str
    mode:str='student'
    device:str='cuda:0'
    torch_threads:int=2
    max_frames:int=128
    decoder_batch_frames:int=4
    first_decoder_batch_frames:int=1
    codec_queue_batches:int=4
    decoder_kind:str='packed'
    seed:int=42
    join_timeout:float=10.0
class PcStreamingTts:
    def __init__(self,config:PcTtsConfig):
        if config.mode not in ('teacher','student') or config.decoder_kind not in ('packed','eager'):raise ValueError('Unsupported PC TTS mode or decoder')
        if config.torch_threads<1 or config.max_frames<2:raise ValueError('Invalid thread or generation limit')
        self.config=config;self._loaded_config=config;self.q=self.decoder=self.eager_decoder=self.student=self.cp=None;self._original_cp=self._original_talker_generate=None;self.guard=threading.Lock();self.closed=False;self.poisoned=False
        self.stalled_pipeline=None;self._pipeline=None;self._active_mode=config.mode;self._cp_times=[];self._cp_events=[];self._termination={}
        self.device=torch.device(config.device)
        if self.device.type!='cuda':raise ValueError('PC producer uses ROCm/CUDA; portable CPU student exports remain separate')
        teacher=Path(config.teacher_model)
        if _sha256(teacher/'model.safetensors')!=TEACHER_SHA256:raise ValueError('Teacher weights differ from pinned LAMI checkpoint')
        if _sha256(config.student_checkpoint)!=STUDENT_SHA256:raise ValueError('Student weights differ from selected expanded GRU256')
        import os
        os.environ.setdefault('HF_HUB_OFFLINE','1');os.environ.setdefault('TRANSFORMERS_OFFLINE','1')
        from qwen_tts import Qwen3TTSModel
        try:
            with _PROCESS_GENERATION:
                torch.set_num_threads(config.torch_threads)
                if torch.get_num_interop_threads()!=1:torch.set_num_interop_threads(1)
                started=time.monotonic_ns()
                self.q=Qwen3TTSModel.from_pretrained(str(teacher),device_map=str(self.device),dtype=torch.float32,attn_implementation='eager')
                self.q.model.eval()
                tokenizer=self.q.model.speech_tokenizer
                tokenizer.model.to(device='cpu',dtype=torch.float32);tokenizer.device=torch.device('cpu')
                self.eager_decoder=tokenizer.model.decoder.eval();self.eager_decoder.config.num_quantizers=16
                factory=PackedIncrementalDecoder if config.decoder_kind=='packed' else IncrementalDecoder
                self.decoder=factory(self.eager_decoder,codebooks=16)
                checkpoint=torch.load(config.student_checkpoint,map_location='cpu',weights_only=False)
                if checkpoint['config']['kind']!='tailgru' or checkpoint['config']['keep']!=2 or checkpoint['config']['width']!=256:raise ValueError('Unexpected pinned checkpoint architecture')
                self.student=TailGRU(2,256).eval().to(self.device);self.student.load_state_dict(checkpoint['model'],strict=True);self.student.requires_grad_(False)
                self.cp=self.q.model.talker.code_predictor;self._original_cp=self.cp.generate;self._original_talker_generate=self.q.model.talker.generate
                self.cp.generate=self._generate_cp;self.q.model.talker.generate=self._generate_talker
                self.load_ms=(time.monotonic_ns()-started)/1e6
        except BaseException as failure:
            try:self._release_resources()
            except BaseException as cleanup:failure.add_note('PC TTS constructor cleanup failed: '+str(cleanup))
            self.closed=True
            raise
    def _generate_talker(self,*args,**kwargs):
        result=self._original_talker_generate(*args,**kwargs);last=int(result.sequences[0,-1])
        self._termination=dict(eos_reached=last==2150,last_token=last,sequence_tokens=int(result.sequences.shape[1]));return result
    def _generate_cp(self,*args,**kwargs):
        if self._pipeline is not None:self._pipeline.check()
        started=time.monotonic_ns();first=torch.cuda.Event(enable_timing=True);last=torch.cuda.Event(enable_timing=True);first.record(torch.cuda.current_stream(self.device))
        if self._active_mode=='teacher':result=self._original_cp(*args,**kwargs)
        else:
            initial=kwargs['inputs_embeds'];kwargs['max_new_tokens']=1;kwargs['output_hidden_states']=True
            result=self._original_cp(*args,**kwargs);assert result.sequences.shape==(1,1)
            hidden=result.hidden_states[-1][-1][:,-1,:];previous=self.cp.get_input_embeddings()[0](result.sequences[:,-1])
            state=self.student.init_state(initial[:,0],hidden,previous);codes=[]
            for index in range(14):
                if self._pipeline is not None:self._pipeline.check()
                logits,state=self.student.step(state,previous,index);scaled=logits[0]/.9;threshold=scaled.topk(50).values[-1]
                probabilities=scaled.masked_fill(scaled<threshold,float('-inf')).softmax(-1)
                sampled=torch.multinomial(probabilities.unsqueeze(0),num_samples=1)[0];codes.append(sampled)
                if index<13:previous=self.cp.get_input_embeddings()[index+1](sampled)
            result.sequences=torch.cat((result.sequences,torch.stack(codes).reshape(1,14)),dim=1)
        assert result.sequences.shape==(1,15)
        last.record(torch.cuda.current_stream(self.device));self._cp_events.append((first,last));self._cp_times.append((time.monotonic_ns()-started)/1e6);return result
    def _check_session(self):
        if self.closed or self.poisoned:raise RuntimeError('PC TTS session is closed or unusable')
    def generate(self,text,on_pcm,*,on_codec_frame=None,cancel_event=None,on_event=None):
        if not self.guard.acquire(blocking=False):raise RuntimeError('Concurrent utterances on one PC TTS session are unsupported')
        process_guard=False;pipeline=None;hook=None;started=time.monotonic_ns();frames=[]
        try:
            self._check_session()
            if not _PROCESS_GENERATION.acquire(blocking=False):raise RuntimeError('Only one PC TTS generation may own the process RNG')
            process_guard=True
            active=replace(self.config);self._active_mode=active.mode
            for field in ('teacher_model','student_checkpoint','device','torch_threads','decoder_kind'):
                if getattr(active,field)!=getattr(self._loaded_config,field):raise ValueError('Loaded-resource configuration cannot change: '+field)
            if not isinstance(text,str) or not text.strip():raise ValueError('TTS requires nonempty text')
            if active.mode not in ('teacher','student'):raise ValueError('Unsupported producer mode')
            self._cp_times.clear();self._cp_events.clear();self._termination.clear()
            pipeline=StreamingPipeline(self.decoder,on_pcm,codebooks=16,batch_frames=active.decoder_batch_frames,first_batch_frames=active.first_decoder_batch_frames,queue_batches=active.codec_queue_batches,cancel_event=cancel_event,on_event=on_event,join_timeout=active.join_timeout)
            self._pipeline=pipeline;pipeline.event('utterance_start',text=text)
            def capture(module,args,output):
                pipeline.check();value=output.hidden_states[1]
                if value is None:
                    torch.cuda.synchronize(self.device)
                    pipeline.event('prefill_done',tokens=int(output.hidden_states[0][-1].shape[1]))
                else:
                    frame=value[0].detach().cpu().numpy().astype(np.int64,copy=True);assert frame.shape==(16,)
                    frames.append(frame);pipeline.event('codec_frame',index=len(frames)-1,frame_count=len(frames))
                    if on_codec_frame is not None:on_codec_frame(frame.copy())
                    pipeline.push(frame)
            hook=self.q.model.talker.register_forward_hook(capture)
            with torch.inference_mode():
                torch.manual_seed(active.seed);self.q._validate_languages(['Japanese']);self.q._validate_speakers(['lami_cute'])
                tokens=self.q._tokenize_texts([self.q._build_assistant_text(text)])
                options=self.q._merge_generate_kwargs(max_new_tokens=active.max_frames,do_sample=True,top_k=50,top_p=1.,temperature=.9,repetition_penalty=1.05,subtalker_dosample=True,subtalker_top_k=50,subtalker_top_p=1.,subtalker_temperature=.9)
                pipeline.event('prefill_start',text_tokens=int(tokens[0].numel()))
                generated,_=self.q.model.generate(input_ids=tokens,instruct_ids=[None],languages=['Japanese'],speakers=['lami_cute'],non_streaming_mode=True,**options)
                if not self._termination.get('eos_reached',False):
                    pipeline.event('generation_limit',frames=len(frames));raise TtsGenerationLimit('Phrase did not reach natural EOS; emitted PCM is incomplete')
                actual=generated[0].detach().cpu().numpy()
                if not frames or not np.array_equal(np.stack(frames),actual):raise RuntimeError('Streamed frames differ from original Talker output')
                if len(self._cp_times)!=len(frames):raise RuntimeError('CP/frame count mismatch')
                codec_eos=time.monotonic_ns();pipeline.event('codec_eos',frames=len(frames));pcm=pipeline.finish();torch.cuda.synchronize(self.device)
            completed=time.monotonic_ns()
            return dict(text=text,effective_config=asdict(active),mode=active.mode,codebooks=16,codec_frames=len(frames),codes=np.stack(frames).tolist(),started_ns=started,codec_eos_ns=codec_eos,completed_ns=completed,elapsed_ms=(completed-started)/1e6,pcm_before_eos=pcm['first_pcm_ns'] is not None and pcm['first_pcm_ns']<codec_eos,cp_calls=len(self._cp_times),cp_host_ms=sum(self._cp_times),cp_gpu_ms=sum(a.elapsed_time(b) for a,b in self._cp_events),decoder_state=self.decoder.statistics(),teacher_sha256=TEACHER_SHA256,student_sha256=STUDENT_SHA256 if active.mode=='student' else None,sampling='Original Torch top50/temperature0.9; repeat1.05; all16 embeddings fed back',backend='PC ROCm FP32 producer + original CPU FP32 incremental waveform decoder',**self._termination,**pcm)
        except BaseException:
            if pipeline is not None:
                try:pipeline.abort()
                finally:
                    if pipeline.thread.is_alive():self.poisoned=True;self.stalled_pipeline=pipeline
            raise
        finally:
            if hook is not None:hook.remove()
            self._pipeline=None
            if process_guard:_PROCESS_GENERATION.release()
            self.guard.release()
    def decode_full(self,codes):
        if not self.guard.acquire(blocking=False):raise RuntimeError('Full reference decode cannot overlap generation')
        try:self._check_session();return self.decoder.decode_full(codes)
        finally:self.guard.release()
    def _release_resources(self, *, clear_cuda_cache=True):
        if self.cp is not None and self._original_cp is not None:self.cp.generate=self._original_cp
        if self.q is not None and self._original_talker_generate is not None:self.q.model.talker.generate=self._original_talker_generate
        if self.decoder is not None:self.decoder.close()
        self._original_cp=self._original_talker_generate=None
        self.cp=self.student=self.eager_decoder=self.decoder=self.q=None
        self._cp_events.clear();gc.collect()
        if clear_cuda_cache and torch.cuda.is_available() and (self.device.index is None or self.device.index<torch.cuda.device_count()):
            with torch.cuda.device(self.device):torch.cuda.empty_cache()
    def close(self):
        if not self.guard.acquire(blocking=False):raise RuntimeError('Cancel and join generation before closing')
        try:
            if self.stalled_pipeline is not None and self.stalled_pipeline.thread.is_alive():raise RuntimeError('A PCM callback is still active; release it before closing')
            if not self.closed:self._release_resources();self.closed=True
        finally:self.guard.release()
    def __enter__(self):return self
    def __exit__(self,exc_type,exc,traceback):self.close()
