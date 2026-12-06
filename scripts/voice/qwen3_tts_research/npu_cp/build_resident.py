#!/usr/bin/env python3
"""Build the owned-metadata CP runner against one explicitly selected QAIRT SDK."""
import argparse,hashlib,json,subprocess
from pathlib import Path
p=argparse.ArgumentParser();p.add_argument('--sdk',type=Path,required=True);p.add_argument('--ndk',type=Path,required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args()
sdk=a.sdk.resolve(strict=True);ndk=a.ndk.resolve(strict=True);out=a.output.resolve();assert not out.exists()
source=Path(__file__).resolve().with_name('resident.cpp')
compiler=ndk/'toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android28-clang++'
cmd=[str(compiler),'-std=c++17','-O2','-g','-static-libstdc++','-I'+str(sdk/'include/QNN'),'-I'+str(sdk/'include/QNN/System'),str(source),'-ldl','-o',str(out)]
out.parent.mkdir(parents=True,exist_ok=True)
subprocess.run(cmd,check=True)
def sha(p):return hashlib.file_digest(p.open('rb'),'sha256').hexdigest()
receipt={'command':cmd,'source_sha256':sha(source),'binary_sha256':sha(out),'qnn_interface_header_sha256':sha(sdk/'include/QNN/QnnInterface.h'),'qnn_types_header_sha256':sha(sdk/'include/QNN/QnnTypes.h')}
out.with_suffix(out.suffix+'.build.json').write_text(json.dumps(receipt,indent=2)+'\n')
print(json.dumps(receipt))
