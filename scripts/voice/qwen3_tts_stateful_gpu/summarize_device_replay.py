"""Summarize an already-pulled stateful comparison report; no phone actions."""
import argparse,json
from pathlib import Path
def main():
 p=argparse.ArgumentParser(description=__doc__);p.add_argument("report",type=Path);p.add_argument("--output",type=Path,required=True);a=p.parse_args()
 assert not a.output.exists()
 d=json.loads(a.report.read_text());routes={x["id"]:x for x in d["routes"]};cpu=routes.get("cpu_stream8",{});gpu=routes.get("gpu_stateful8",{})
 reference={x["id"]:x for x in cpu.get("cases",[])};rows=[]
 for c in gpu.get("cases",[]):
  rr=c.get("measurements",[]);base=reference.get(c["id"],{});ct=base.get("median_decode_ms");gt=c.get("median_decode_ms")
  rows.append(dict(id=c["id"],frames=c["frames"],golden_scope=c.get("golden_scope"),cpu_ms=ct,gpu_ms=gt,
   waveform_speedup=ct/gt if ct and gt else None,first_chunk_ms=[r["first_chunk_ready_ms"] for r in rr],gpu_rtf=[r["decode_rtf"] for r in rr],
   max_pcm16_golden=max([r["versus_fixture_golden"]["max_abs_pcm16"] for r in rr],default=None),
   max_pcm16_fresh_cpu=max([r["versus_cpu_stream8"]["max_abs_pcm16"] for r in rr],default=None),
   raw_repeat_identical=len(set(r["raw_sha256"] for r in rr))==1 if rr else None))
 result=dict(passed=d["passed"],error=d.get("error"),scope="Waveform-only fixed-code replay; no whole-pipeline, listening, playback or LLM-overlap claim",
  source=str(a.report),hardware=gpu.get("hardware"),gpu_load_ms=gpu.get("load_ms"),cpu_load_ms=cpu.get("load_ms"),cases=rows,
  caller_thread_hop=gpu.get("caller_thread_hop"),invalid_code_rejection=gpu.get("invalid_code_rejection"))
 a.output.write_text(json.dumps(result,ensure_ascii=False,indent=2)+"\n");print(json.dumps(result,ensure_ascii=False))
if __name__=="__main__":main()
