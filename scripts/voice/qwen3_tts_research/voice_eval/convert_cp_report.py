#!/usr/bin/env python3
"""Convert completed full-utterance teacher/student cases to pinned evaluator input."""
import argparse,hashlib,json,wave
from pathlib import Path
if not __debug__:
 raise RuntimeError("Run without -O: input, hash and reserved-test validation must remain enabled")
def sha(p):return hashlib.sha256(Path(p).read_bytes()).hexdigest()
def main():
 p=argparse.ArgumentParser(description=__doc__);p.add_argument('--source',type=Path,required=True);p.add_argument('--variant',required=True)
 p.add_argument('--output',type=Path,required=True);p.add_argument('--expected-cases',type=int);p.add_argument('--limit',type=int);a=p.parse_args()
 source=json.loads(a.source.read_text());cases=source['cases']
 if a.limit:cases=cases[:a.limit]
 assert cases
 if a.expected_cases is not None:assert len(cases)==a.expected_cases,"Case set not complete"
 rows=[]
 for case in cases:
  teacher=Path(case['teacher']['wav']);student=Path(case['student']['wav'])
  if not teacher.is_absolute():teacher=a.source.parent/teacher
  if not student.is_absolute():student=a.source.parent/student
  for path in [teacher,student]:
   with wave.open(str(path)) as w:assert w.getnchannels()==1 and w.getsampwidth()==2 and w.getnframes()>0
  row={'id':case['id'],'variant':a.variant,'text':case['text'],'audio':str(student),'sha256':sha(student),
       'reference':{'path':str(teacher),'sha256':sha(teacher)},'split':case['split'],
       'source_scope':{'case_seed':case.get('seed'), **{kind:{k:v for k,v in case[kind].items() if k not in ['codes','token_ids']} for kind in ['teacher','student']}}}
  rows.append(row)
 kind=source.get('kind','unknown')
 scope=('Original unchanged LAMI teacher with seed+1 versus original seed on matched text; descriptive natural-variation control, not an acceptance threshold' if kind=='same_model_seed_variation_control' else 'Full saved closed-loop CP outputs paired with same-text teacher; seed relationship belongs to retained source metadata; no snippets/cropping; EOS evidence retained')
 output={'comparison_kind':kind,'scope':scope,
  'original_source_scope':source.get('scope'),'source_report':str(a.source),'source_report_sha256':sha(a.source),'records':rows}
 assert not a.output.exists(),'Preserve previous evaluator manifest'
 a.output.write_text(json.dumps(output,ensure_ascii=False,indent=2)+'\n');print(json.dumps({'cases':len(rows),'output':str(a.output)}))
if __name__=='__main__':main()
