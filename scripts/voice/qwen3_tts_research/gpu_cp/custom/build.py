#!/usr/bin/env python3
"""Build isolated Code Predictor OpenCL replay with explicit SDK paths; no device commands."""
import argparse,hashlib,json,subprocess
from pathlib import Path
p=argparse.ArgumentParser(description=__doc__)
p.add_argument('--ndk',type=Path,required=True)
p.add_argument('--opencl-headers',type=Path,required=True)
p.add_argument('--output',type=Path,required=True);a=p.parse_args()
src=Path(__file__).resolve().parent;a.output.parent.mkdir(parents=True,exist_ok=True)
compiler=a.ndk/'toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android28-clang++'
cmd=[str(compiler),'-std=c++17','-O3','-static-libstdc++','-Wl,-z,max-page-size=16384','-I'+str(a.opencl_headers),str(src/'runner.cpp'),'-ldl','-o',str(a.output)]
subprocess.run(cmd,check=True)
def sha(path):
 with path.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
report={'command':cmd,'source_sha256':sha(src/'runner.cpp'),'output_sha256':sha(a.output),'bytes':a.output.stat().st_size,'scope':'Android arm64 standalone CLI; not an app library; no GPU/device execution performed by build'}
a.output.with_suffix('.build.json').write_text(json.dumps(report,indent=2)+'\n');print(json.dumps(report))
