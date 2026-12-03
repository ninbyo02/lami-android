#!/usr/bin/env python3
"""Rebuild the snapshotted CPU comparison runner from explicit existing dependency builds."""
import argparse,hashlib,json,subprocess
from pathlib import Path
p=argparse.ArgumentParser(description=__doc__)
for name in ['ndk','executorch-source','executorch-build','ggml-source','ggml-build','output']:p.add_argument('--'+name,type=Path,required=True)
a=p.parse_args();r=Path(__file__).resolve().parent;output=a.output.resolve();output.parent.mkdir(parents=True,exist_ok=True)
# The explicit ExecuTorch build must have the layout in this pinned recipe and
# be built for Android arm64. This helper does not rebuild those dependencies.
mapping={'SOURCE':str(r/'source'),'OUTPUT':str(output)+'.unstripped','OBJECT':str(output)+'.o','DEPFILE':str(output)+'.o.d'}
for key in ['ndk','executorch_source','executorch_build','ggml_source','ggml_build']:mapping[key.upper()]=str(getattr(a,key).resolve())
recipe=json.loads((r/'build-recipe.json').read_text())
commands={key:[part.format(**mapping) for part in recipe[key]] for key in ['compile','link']}
for key in ['compile','link']:
 with output.with_suffix('.'+key+'.log').open('w') as log:
  subprocess.run(commands[key],cwd=a.executorch_build,stdout=log,stderr=subprocess.STDOUT,check=True)
strip=a.ndk/'toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip'
subprocess.run([str(strip),'--strip-debug','-o',str(output),mapping['OUTPUT']],check=True)
def sha(path):
 with path.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
report={'compile':commands['compile'],'link':commands['link'],'cwd':str(a.executorch_build.resolve()),'source_sha256':sha(r/'source/qwen3_tts_bf16_runner/runner.cpp'),'tile2_header_sha256':sha(r/'source/qwen3_tts_bf16_runner/bf16_dot_linear.h'),'binary_sha256':sha(output),'bytes':output.stat().st_size,'scope':'Current capturedBFDOT2/tile2 body; delegate1/projection4; no device execution'}
output.with_suffix('.build.json').write_text(json.dumps(report,indent=2)+'\n');print(json.dumps(report))
