#!/usr/bin/env python3
"""Stage only verified ARM64 realtime libraries; leave legacy runtimes intact."""
import argparse,hashlib,json,os,shutil,struct
from pathlib import Path
NAMES=('liblami_qwen_talker.so','liblami_qwen_realtime_cp.so')
def sha(p):
 with p.open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
def verify_elf(p):
 data=p.read_bytes()
 if data[:6]!=b'\x7fELF\x02\x01' or struct.unpack_from('<HH',data,16)!=(3,183):
  raise ValueError('Expected little-endian ARM64 shared library: '+str(p))
 offset=struct.unpack_from('<Q',data,32)[0];size,count=struct.unpack_from('<HH',data,54)
 loads=[struct.unpack_from('<IIQQQQQQ',data,offset+i*size) for i in range(count) if struct.unpack_from('<I',data,offset+i*size)[0]==1]
 if not loads or any(x[7]<16384 or (x[2]-x[3])%16384 for x in loads):
  raise ValueError('Expected 16 KiB compatible PT_LOAD alignment: '+str(p))
def main():
 p=argparse.ArgumentParser();p.add_argument('--bundle',type=Path);p.add_argument('--manifest-sha256',default='');p.add_argument('--output',required=True,type=Path);a=p.parse_args()
 output=a.output.resolve();manifest=[]
 if a.bundle is not None:
  source=a.bundle.resolve();m=source/'manifest.json'
  if len(a.manifest_sha256)!=64 or sha(m)!=a.manifest_sha256:raise ValueError('Realtime native manifest SHA256 mismatch')
  rows=json.loads(m.read_text())['libraries']
  if set(rows)!=set(NAMES):raise ValueError('Unexpected realtime library set')
  for name in NAMES:
   file=source/'arm64-v8a'/name
   if file.is_symlink() or not file.is_file() or sha(file)!=rows[name]['sha256']:raise ValueError('Realtime library digest mismatch: '+name)
   verify_elf(file);manifest.append(dict(name=name,sha256=sha(file),bytes=file.stat().st_size))
 elif a.manifest_sha256:raise ValueError('Manifest hash requires a bundle')
 # All configured inputs are checked before mutating the generated directory.
 output.mkdir(parents=True,exist_ok=True);abi=output/'arm64-v8a';abi.mkdir(exist_ok=True)
 if a.bundle is None:
  for name in NAMES:(abi/name).unlink(missing_ok=True)
 else:
  for name in NAMES:
   temporary=abi/(name+'.tmp');shutil.copyfile(source/'arm64-v8a'/name,temporary);os.replace(temporary,abi/name)
 (output/'stage-manifest.json').write_text(json.dumps(dict(available=bool(manifest),libraries=manifest),indent=2)+'\n')
 print(json.dumps(dict(available=bool(manifest),libraries=manifest)))
if __name__=='__main__':main()
