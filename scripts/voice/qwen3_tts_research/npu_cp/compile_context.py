#!/usr/bin/env python3
"""Convert a supplied FP32 CP ONNX and compile one SM8750 HTP context; no device access."""
import argparse,hashlib,json,os,subprocess
from pathlib import Path
p=argparse.ArgumentParser();p.add_argument('--sdk',type=Path,required=True);p.add_argument('--python',type=Path,required=True);p.add_argument('--onnx',type=Path,required=True);p.add_argument('--output',type=Path,required=True);p.add_argument('--float-bits',choices=['16','32'],default='32');a=p.parse_args()
sdk=a.sdk.resolve(strict=True);model=a.onnx.resolve(strict=True);out=a.output.resolve();out.mkdir(parents=True,exist_ok=False)
host='x86_64-linux-clang';bin=sdk/'bin'/host;lib=sdk/'lib'/host
env={**os.environ,'QNN_SDK_ROOT':str(sdk),'QAIRT_SDK_ROOT':str(sdk),'LD_LIBRARY_PATH':str(lib),'PYTHONPATH':str(sdk/'lib/python')+os.pathsep+os.environ.get('PYTHONPATH',''),'OMP_NUM_THREADS':'4','OPENBLAS_NUM_THREADS':'4'}
commands=[]
def run(cmd,log):
 cmd=list(map(str,cmd));commands.append(cmd)
 with (out/log).open('w') as f:subprocess.run(cmd,check=True,stdout=f,stderr=subprocess.STDOUT,cwd=out,env=env,timeout=600)
run([a.python,bin/'qnn-onnx-converter','--input_network',model,'--output_path',out/'model.cpp','--float_bitwidth',a.float_bits,'--preserve_io'],'convert.log')
run([a.python,bin/'qnn-model-lib-generator','-c',out/'model.cpp','-b',out/'model.bin','-o',out/'lib','-t',host],'library.log')
(out/'htp-graph.json').write_text(json.dumps({'graphs':[{'graph_names':['model'],'vtcm_mb':8}],'devices':[{'soc_model':69,'dsp_arch':'v79'}]}))
(out/'htp-config.json').write_text(json.dumps({'backend_extensions':{'shared_library_path':str(lib/'libQnnHtpNetRunExtensions.so'),'config_file_path':str(out/'htp-graph.json')}}))
run([bin/'qnn-context-binary-generator','--model',out/'lib'/host/'libmodel.so','--backend',lib/'libQnnHtp.so','--config_file',out/'htp-config.json','--binary_file','context','--output_dir',out,'--optimization_level_override','3','--log_level','info'],'compile.log')
run([bin/'qnn-context-binary-utility','--context_binary',out/'context.bin','--json_file',out/'context-info.json'],'context-info.log')
info=json.loads((out/'context-info.json').read_text())['info'];assert info['backendId']==6 and info['socModel']==69 and info['numGraphs']==1 and info['contextMetadata']['info']['dspArch']==79
def sha(x):return hashlib.file_digest(x.open('rb'),'sha256').hexdigest()
report={'commands':commands,'onnx_sha256':sha(model),'context_sha256':sha(out/'context.bin'),'context_bytes':(out/'context.bin').stat().st_size,'converter_float_bits':a.float_bits,'build_id':info['buildId'],'warning':'Converter FP32 request does not guarantee FP32 HTP arithmetic. Check output parity before any quality claim.'}
(out/'compile-receipt.json').write_text(json.dumps(report,indent=2)+'\n');print(json.dumps(report))
