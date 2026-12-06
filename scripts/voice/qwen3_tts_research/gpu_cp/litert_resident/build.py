#!/usr/bin/env python3
"""Build resident CP replay with explicit SDK/runtime/NDK paths. Never invokes ADB."""
import argparse,hashlib,json,os,subprocess
from pathlib import Path
p=argparse.ArgumentParser(description=__doc__)
p.add_argument('--sdk',type=Path,required=True,help='LiteRT2.3.0 source/CC SDK root containing litert/')
p.add_argument('--android-runtime',type=Path,required=True,help='Pinned arm64 LiteRT libraries')
p.add_argument('--ndk',type=Path,required=True)
p.add_argument('--output-dir',type=Path,required=True)
p.add_argument('--host-runtime',type=Path,help='Optional Linux x86_64 runtime directory; additionally builds CPU smoke runner')
a=p.parse_args();r=Path(__file__).resolve().parent;out=a.output_dir.resolve();out.mkdir(parents=True,exist_ok=True)
header=out/'include/litert/build_common/build_config.h';header.parent.mkdir(parents=True,exist_ok=True)
s=(a.sdk/'litert/build_common/build_config.h.in').read_text()
s=s.replace('#cmakedefine01 LITERT_BUILD_CONFIG_DISABLE_GPU','#define LITERT_BUILD_CONFIG_DISABLE_GPU 1')
s=s.replace('#cmakedefine01 LITERT_BUILD_CONFIG_DISABLE_NPU','#define LITERT_BUILD_CONFIG_DISABLE_NPU 1')
header.write_text(s)
def sha(path):
 with path.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
runtime_hashes={}
for name,expected in {'libLiteRt.so':'e5b7e3413a8b428b1a1b669f368cf613058868bc7b63e10d0b9c2e6ba55c97d8','libLiteRtClGlAccelerator.so':'c200369269a3994b646a8d0ac56ff29127c6ce742abcfd345a7d478eab3b6c6d'}.items():
 runtime_hashes[name]=sha(a.android_runtime/name)
 if runtime_hashes[name]!=expected:raise ValueError('Runtime does not match validatedLiteRT2.3.0: '+name)
source=r/'cp_resident_runner.cpp'
common=['-std=c++17','-O3','-Wall','-Wextra','-I'+str(out/'include'),'-I'+str(a.sdk),str(source)]
recipes=[('arm64',[str(a.ndk/'toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android29-clang++'),*common,'-static-libstdc++','-Wl,-z,max-page-size=16384','-L'+str(a.android_runtime),'-lLiteRt','-ldl'])]
if a.host_runtime:recipes.append(('host',['clang++',*common,'-DLAMI_HOST_CPU_ONLY','-L'+str(a.host_runtime),'-lLiteRt','-ldl','-Wl,-rpath,'+str(a.host_runtime)]))
receipt={'source_sha256':sha(source),'header_sha256':sha(header),'runtime_sha256':runtime_hashes,'builds':[]}
for name,command in recipes:
 target=out/('cp-resident-'+name);tmp=out/(target.name+'.new');command+=['-o',str(tmp)]
 with (out/(name+'.log')).open('w') as log:subprocess.run(command,stdout=log,stderr=subprocess.STDOUT,check=True)
 os.replace(tmp,target);receipt['builds'].append({'name':name,'path':str(target),'sha256':sha(target),'bytes':target.stat().st_size,'command':command})
(out/'build-receipt.json').write_text(json.dumps(receipt,indent=2)+'\n')
print(json.dumps(receipt,indent=2))
