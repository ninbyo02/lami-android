#!/usr/bin/env python3
"""Compare diagnostic metrics only on explicit IDs with identical teacher WAVs."""
import argparse,hashlib,json,statistics
from pathlib import Path
if not __debug__:
 raise RuntimeError("Run without -O: input, hash and reserved-test validation must remain enabled")
METRICS=('paired_ECAPA_cosine','abs_median_F0_error_semitones',
 'F0_distribution_error_semitones','duration_ratio',
 'ASR_vs_text_character_distance','ASR_vs_teacher_hypothesis_distance')
def sha(path):return hashlib.sha256(Path(path).read_bytes()).hexdigest()
def main():
 p=argparse.ArgumentParser(description=__doc__)
 p.add_argument('--entry',action='append',nargs=3,metavar=('NAME','REPORT','PAIRS'),required=True)
 p.add_argument('--ids',nargs='+',required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args()
 ids=set(a.ids);assert len(ids)==len(a.ids) and ids
 assert len({x[0] for x in a.entry})==len(a.entry),'Entry names must be unique'
 assert not a.output.exists(),'Preserve previous comparison'
 output={'scope':'Same explicit development IDs and byte-identical teacher WAVs; descriptive comparison, not a quality-pass threshold',
  'matched_ids':sorted(ids),'variants':{},'reference_sha256':{}}
 references=None;configuration=None
 for name,report_path,pairs_path in a.entry:
  d=json.loads(Path(report_path).read_text());pairs=json.loads(Path(pairs_path).read_text())
  assert d['input_manifest_sha256']==sha(pairs_path),'Metric report input manifest differs'
  if configuration is not None:assert configuration==d['configuration'],'Evaluation model or analysis configuration differs across entries'
  configuration=d['configuration']
  rows=[x for x in d['results'] if x['id'] in ids]
  assert len(rows)==len(ids) and {x['id'] for x in rows}==ids,'Need exactly one variant per entry and every selected ID'
  manifests=[x for x in pairs['records'] if x['id'] in ids]
  assert len(manifests)==len(ids) and {x['id'] for x in manifests}==ids
  assert all(x['split']=='dev' for x in manifests),'This descriptive comparison is development-only'
  ref={x['id']:x['reference']['sha256'] for x in manifests}
  if references is not None:assert references==ref,'Teacher WAV bytes differ across entries'
  references=ref
  summary={'cases':len(rows),'report_sha256':sha(report_path),'pairs_sha256':sha(pairs_path),'metrics':{}}
  for metric in METRICS:
   values=[x[metric] for x in rows if x[metric] is not None]
   summary['metrics'][metric]={'mean':statistics.mean(values) if values else None,'valid_observations':len(values)}
  summary['review_flags']={x['id']:x['review_flags'] for x in rows if x['review_flags']}
  output['variants'][name]=summary
 output['reference_sha256']=references
 output['configuration']=configuration
 a.output.write_text(json.dumps(output,ensure_ascii=False,indent=2)+'\n')
 print(json.dumps(output,ensure_ascii=False))
if __name__=='__main__':main()
