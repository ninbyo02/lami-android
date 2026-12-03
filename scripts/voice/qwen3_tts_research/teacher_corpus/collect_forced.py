#!/usr/bin/env python3
"""Distill a frozen LAMI teacher on split-preserving reference codec prefixes.

Uses the actual Japanese inference frontend, not the Auto-language SFT collator.
No audio decode, sampling, training, device commands, or model mutation occurs.
"""
import argparse, hashlib, json, os, time, unicodedata
from pathlib import Path
os.environ.setdefault("HF_HUB_OFFLINE","1")
os.environ.setdefault("TRANSFORMERS_OFFLINE","1")
import torch

# Artifact paths must be supplied explicitly; no local cache is a runtime dependency.
CK=SOURCE=SPLITS=FRESH=None
GOLDEN_NORMALIZED_SHA256={'bf0fe729c7455cc0b1618cc380c6163ead54c1a400a59678036989267c3a626a', '46c649f3ff5405e9bac784ae161dc0b9a156fa4c59ebf67697f0c3dcd116253c', 'e2abb9c62ffd324945a14836188c6bec8fb6a8937f203634873fb7979a9f65aa'}

def sha(path):
 h=hashlib.sha256()
 with Path(path).open("rb") as f:
  for b in iter(lambda:f.read(1024*1024),b""):h.update(b)
 return h.hexdigest()
def normalized(text):return "".join(unicodedata.normalize("NFKC",text).split())
def build_manifest(output):
 records=[json.loads(line)for line in SOURCE.read_text().splitlines() if line]
 by_audio={str(Path(x["audio"]).resolve()):x for x in records}
 assert len(by_audio)==len(records)==500
 protected=set(GOLDEN_NORMALIZED_SHA256)
 fresh=json.loads((FRESH/"corpus.json").read_text())
 protected.update(hashlib.sha256(normalized(x["text"]).encode()).hexdigest()for x in fresh["records"])
 entries=[];excluded=[];seen=set();seen_ids=set()
 audit=json.loads((SPLITS/"audit.json").read_text())
 for split in ("train","validation","test"):
  assert sha(SPLITS/(split+".jsonl"))==audit["splits"][split]["sha256"],split
  rows=[json.loads(line)for line in (SPLITS/(split+".jsonl")).read_text().splitlines() if line]
  for item in rows:
   assert item["id"]not in seen_ids,item["id"];seen_ids.add(item["id"])
   path=str(Path(item["audio"]).resolve());assert path not in seen;seen.add(path)
   source=by_audio[path]
   assert normalized(source["text"])==normalized(item["text"]),item["id"]
   assert sha(path)==item["sha256"],item["id"]
   code=torch.tensor(source["audio_codes"],dtype=torch.long)
   assert code.ndim==2 and code.shape[1]==16 and len(code)>0
   assert (code>=0).all() and (code<2048).all()
   entry={"id":"corpus-"+item["id"],"source_id":item["id"],"split":split,
          "text":source["text"],"text_sha256":hashlib.sha256(source["text"].encode()).hexdigest(),
          "audio":path,"audio_sha256":item["sha256"],"frames":len(code),"audio_codes":source["audio_codes"],
          "codec_sha256_i64le":hashlib.sha256(code.numpy().astype("<i8").tobytes()).hexdigest()}
   if hashlib.sha256(normalized(source["text"]).encode()).hexdigest()in protected:excluded.append({k:v for k,v in entry.items()if k not in ("text","audio_codes")})
   else:entries.append(entry)
 assert len(seen)==500
 manifest={"schema":1,"records":entries,"excluded_protected_utterances":excluded,
  "source_sha256":sha(SOURCE),"split_sha256":{s:sha(SPLITS/(s+".jsonl"))for s in ("train","validation","test")},
  "scope":"Reference-code teacher forcing from existing LAMI corpus; original 445/26/29 split retained except protected exclusions.",
  "reference_scope":"Original reference audio/codes were generated for earlier LAMI voice dataset; they are not new 0.6B teacher samples.",
  "teacher_has_seen_corpus_note":"The frozen LAMI teacher was previously adapted on this corpus. Split is held out from student fitting, not from teacher pretraining.",
  "fresh_40_and_original_3_excluded":True,
  "reserved_test_policy":"Test29 (including original final23) are inventory only; this collector does not offer a test collection mode."}
 output.write_text(json.dumps(manifest,ensure_ascii=False,indent=2)+"\n")
 return manifest

class FrontendReady(Exception):pass
@torch.inference_mode()
def frontend(q,text):
 capture={};talker=q.model.talker;original=talker.generate
 def capture_generate(*args,**kwargs):
  capture.update(kwargs);raise FrontendReady()
 talker.generate=capture_generate
 try:
  try:q.generate_custom_voice(text=text,language="Japanese",speaker="lami_cute",non_streaming_mode=True,max_new_tokens=128)
  except FrontendReady:pass
 finally:talker.generate=original
 assert "inputs_embeds"in capture and "tts_pad_embed"in capture
 assert capture["inputs_embeds"].shape[0]==1
 assert capture["trailing_text_hidden"].shape==(1,1,1024)
 assert torch.equal(capture["trailing_text_hidden"],capture["tts_pad_embed"])
 return capture["inputs_embeds"],capture["tts_pad_embed"]

@torch.inference_mode()
def forced_trace(q,text,codes,cp_batch=64):
 talker=q.model.talker;cp=talker.code_predictor
 codes=codes.to(device=q.device,dtype=torch.long);n=len(codes)
 prefill,pad=frontend(q,text);p=prefill.shape[1]
 # Identical embedding aggregation geometry/order to ordinary Qwen generation.
 embeddings=torch.stack([talker.get_input_embeddings()(codes[:,0])]+[
  cp.get_input_embeddings()[j-1](codes[:,j])for j in range(1,16)],dim=1)
 feedback=embeddings.sum(1)+pad[0]
 inputs=torch.cat((prefill,feedback[:-1].unsqueeze(0)),dim=1)
 mask=torch.ones(inputs.shape[:2],device=inputs.device,dtype=torch.long)
 positions,_=talker.get_rope_index(mask)
 main=talker.model(inputs_embeds=inputs,attention_mask=mask,position_ids=positions,
                   use_cache=False,output_hidden_states=False,return_dict=True).last_hidden_state[0,p-1:]
 assert main.shape==(n,1024)
 cp_inputs=torch.cat((main[:,None],embeddings[:,:15]),dim=1)
 assert cp_inputs.shape==(n,16,1024)
 hidden=[];logits=[]
 for start in range(0,n,cp_batch):
  batch=cp_inputs[start:start+cp_batch]
  values=cp.model(inputs_embeds=cp.small_to_mtp_projection(batch),use_cache=False,
                  output_hidden_states=False,return_dict=True).last_hidden_state
  assert values.shape==(len(batch),16,1024)
  hidden.append(values[:,1:])
  logits.append(torch.stack([cp.lm_head[j](values[:,j+1])for j in range(15)],dim=1))
 result={"inputs":cp_inputs.cpu(),"hidden":torch.cat(hidden).cpu(),"logits":torch.cat(logits).cpu(),
         "residual_codes":codes[:,1:].cpu()}
 assert all(torch.isfinite(v).all()for v in result.values()if v.is_floating_point())
 return result,{"prefill_positions":p,"frames":n,"cp_batch":cp_batch}

def compare_tensor(candidate,reference):
 a=candidate.double();b=reference.double();delta=a-b
 return {"max_abs":delta.abs().max().item(),"relative_l2":(delta.norm()/b.norm().clamp_min(1e-20)).item(),
         "rms":delta.square().mean().sqrt().item()}
@torch.inference_mode()
def probe(q,output):
 reference_path=FRESH/"teacher/train-000.pt"
 receipt=json.loads(reference_path.with_suffix(".json").read_text())
 assert sha(reference_path)==receipt["trace_sha256"],"Reference trace hash mismatch"
 # Existing local traces store torch.__version__ as this string subclass.
 with torch.serialization.safe_globals([torch.torch_version.TorchVersion]):
  reference=torch.load(reference_path,weights_only=True,map_location="cpu")
 codes=torch.from_numpy(__import__("numpy").load(FRESH/"teacher/train-000.codes.npy",allow_pickle=False))
 text=reference["metadata"]["text"]
 torch.cuda.synchronize();started=time.monotonic()
 candidate,meta=forced_trace(q,text,codes)
 torch.cuda.synchronize();elapsed=time.monotonic()-started
 comparisons={key:compare_tensor(candidate[key],reference[key])for key in ("inputs","hidden","logits")}
 assert torch.equal(candidate["residual_codes"],reference["residual_codes"])
 head_equal=(candidate["logits"].argmax(-1)==reference["logits"].argmax(-1))
 report={"schema":1,"passed":False,"scope":"Full causal teacher forcing versus saved autoregressive teacher trace, same generated train utterance",
         "reference_id":"train-000","reference_sha256":sha(FRESH/"teacher/train-000.pt"),
         "frames":len(codes),"seconds":elapsed,"frames_per_second":len(codes)/elapsed,
         "comparison":comparisons,"teacher_argmax_equal":int(head_equal.sum()),"teacher_argmax_total":head_equal.numel(),**meta}
 # No bitwise claim: different GEMM batch widths change FP32 accumulation.
 report["passed"]=all(v["relative_l2"]<=2e-4 for v in comparisons.values()) and bool(head_equal.all())
 (output/"probe.json").write_text(json.dumps(report,indent=2)+"\n")
 torch.save(candidate,output/"probe-trace.pt")
 print(json.dumps(report),flush=True)
 assert report["passed"],"Teacher forcing parity/position probe failed"
 return report

def main():
 global CK,SOURCE,SPLITS,FRESH
 p=argparse.ArgumentParser()
 p.add_argument("--checkpoint",type=Path,required=True)
 p.add_argument("--source",type=Path,required=True)
 p.add_argument("--splits",type=Path,required=True)
 p.add_argument("--fresh-dir",type=Path,required=True)
 p.add_argument("--output",type=Path,required=True)
 p.add_argument("--manifest-only",action="store_true")
 p.add_argument("--probe-only",action="store_true")
 p.add_argument("--split",choices=["train","validation"],default="train")
 p.add_argument("--limit",type=int,default=0)
 p.add_argument("--cp-batch",type=int,default=64)
 a=p.parse_args()
 if a.limit<0 or not 1<=a.cp_batch<=128:p.error("Require nonnegative limit and CP batch1..128")
 CK,SOURCE,SPLITS,FRESH=a.checkpoint,a.source,a.splits,a.fresh_dir
 a.output.mkdir(exist_ok=False,parents=True);torch.set_num_threads(4)
 manifest=build_manifest(a.output/"corpus.json")
 if a.manifest_only:
  print(json.dumps({"counts":{s:sum(x["split"]==s for x in manifest["records"])for s in ("train","validation","test")},"excluded":len(manifest["excluded_protected_utterances"])}));return
 from qwen_tts import Qwen3TTSModel
 started=time.monotonic()
 q=Qwen3TTSModel.from_pretrained(str(CK),device_map="cuda:0",dtype=torch.float32,attn_implementation="eager")
 q.model.eval().requires_grad_(False)
 probe_report=probe(q,a.output)
 if a.probe_only:return
 dest=a.output/"teacher";dest.mkdir()
 selected=[x for x in manifest["records"]if x["split"]==a.split]
 if a.limit:selected=selected[:a.limit]
 rows=[]
 for row in selected:
  t=time.monotonic();trace,meta=forced_trace(q,row["text"],torch.tensor(row["audio_codes"]),a.cp_batch)
  trace["metadata"]={k:v for k,v in row.items()if k!="audio_codes"}
  trace["metadata"].update(teacher_kind="LAMI0.6B FP32 PyTorch Japanese inference frontend, reference-prefix forced",
    residual_code_scope="Reference audio GT codes, not sampled from the current teacher",
    source_kind="corpus_reference_forced",seed=None,checkpoint=str(CK),**meta)
  path=dest/(row["id"]+".pt");temporary=path.with_suffix(".partial.pt")
  torch.save(trace,temporary);temporary.replace(path)
  receipt={**trace["metadata"],"trace_sha256":sha(path),"seconds":time.monotonic()-t}
  (dest/(row["id"]+".json")).write_text(json.dumps(receipt,ensure_ascii=False,indent=2)+"\n")
  rows.append({k:v for k,v in receipt.items()if k not in ("text","audio")})
  (a.output/"progress.json").write_text(json.dumps({"rows":rows,"completed":len(rows),"requested":len(selected),"elapsed_seconds":time.monotonic()-started},indent=2)+"\n")
  print(json.dumps({"id":row["id"],"frames":meta["frames"],"seconds":receipt["seconds"],"completed":len(rows),"requested":len(selected)}),flush=True)
 report={"schema":1,"passed":True,"split":a.split,"utterances":len(rows),"frames":sum(x["frames"]for x in rows),
         "elapsed_seconds":time.monotonic()-started,"rows":rows,"probe":probe_report,
         "checkpoint_sha256":sha(CK/"model.safetensors"),"script_sha256":sha(__file__),
         "scope":"Frozen teacher distillation traces, no student fitting or perceptual quality claim."}
 (a.output/"report.json").write_text(json.dumps(report,indent=2)+"\n")
 print(json.dumps({k:v for k,v in report.items()if k not in ("rows","probe")}),flush=True)
if __name__=="__main__":main()
