"""Isolated cache128 int4 export from the same original QAT state as cache64/256."""
import hashlib,json,os,subprocess,sys,time
from pathlib import Path
from importlib import metadata
root=Path(__file__).resolve().parent
source=root/'export_main_cache_source.py'
original=Path('/home/sato/project/lami-android-qwen-stateful-20261112/scripts/voice/export_main_cache.py')
model=Path('/home/sato/project/lami-android-voice-dataset/releases/lami-cute-0.6b-partial-v1-rc1/model')
qat=Path('/home/sato/project/lami-android-voice-dataset/qat/lami-cute-8da4w-q20/main-final.pt')
output=root/'stateless-28-int4-cache128-et14.pte'
if output.exists():raise RuntimeError('Refusing to overwrite existing cache128 export')
def sha(path):
 with path.open('rb') as stream:return hashlib.file_digest(stream,'sha256').hexdigest()
provenance={'purpose':'cache capacity only; original full28 QAT Talker weights; no retraining, no context truncation','model_checkpoint':str(model),'model_config_sha256':sha(model/'config.json'),'qat_state':str(qat),'qat_state_bytes':qat.stat().st_size,'qat_state_sha256':sha(qat),'export_source_original':str(original),'export_source_copy':str(source),'export_source_sha256':sha(source),'python':sys.version,'packages':{pkg:metadata.version(pkg) for pkg in ['torch','torchao','executorch','qwen-tts','transformers']},'capacity':128,'precision':'int4','quantizer_groupsize':32}
# The canonical exporter now also supports an opt-in compact delta output.
# Pin its historical source separately; this helper still requests full output.
provenance['export_source_original_sha256']=sha(original)
assert provenance['export_source_original_sha256']=='ba6f81d7569200d1d8fd077c1e76b306e0c3b260447c6c3c53cec1ac00ff2e72'
provenance['kv_output']='full'
(root/'cache128-provenance.json').write_text(json.dumps(provenance,indent=2)+'\n')
command=[sys.executable,str(source),'--model',str(model),'--qat-state',str(qat),'--precision','int4','--capacity','128','--kv-output','full','--output',str(output),'--report',str(root/'cache128-export.json')]
print('EXPORT_COMMAND',json.dumps(command),flush=True)
env=dict(os.environ,HF_HUB_OFFLINE='1',TRANSFORMERS_OFFLINE='1',OPENBLAS_NUM_THREADS='1',OMP_NUM_THREADS='2',TOKENIZERS_PARALLELISM='false')
start=time.monotonic();result=subprocess.run(command,env=env,check=False)
provenance.update(export_exit_code=result.returncode,export_seconds=time.monotonic()-start)
if result.returncode==0:provenance.update(output=str(output),output_bytes=output.stat().st_size,output_sha256=sha(output))
(root/'cache128-provenance.json').write_text(json.dumps(provenance,indent=2)+'\n')
print('EXPORT_RESULT',json.dumps(provenance),flush=True)
raise SystemExit(result.returncode)
