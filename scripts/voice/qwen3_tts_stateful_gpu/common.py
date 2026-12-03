"""Local artifact/fixture helpers; importing this module does not load a model."""
from pathlib import Path
import hashlib,json,re,wave
import numpy as np

HERE=Path(__file__).resolve().parent
CHECKPOINT_SHA='836b7b357f5ea43e889936a3709af68dfe3751881acefe4ecf0dbd30ba571258'
MODEL_SHA='5c6c1c84805902b6c33f97259f9c8479fc3a79fb38117e1131223cf594d252dc'
COS_SHA='00b9bab732d907ca6a87b99d2ed514ca29e60de748071f2950a175df8de456d8'
SIN_SHA='a50ce779fe749ebb5e5f3972efdb1e4758cdb634ceaca229dc43fc4528a9ae13'
INPUT_SHAPES=[[1,16,8],[8,16,71,64],[8,16,71,64],[132352],[9120],[1,1,8,64],[1,1,8,64],[1,1,8,79]]
OUTPUT_SHAPES=[[1,1,15360],*INPUT_SHAPES[1:5]]

def digest(path):
    with Path(path).open('rb') as stream:return hashlib.file_digest(stream,'sha256').hexdigest()

def verify_checkpoint(path):
    path=Path(path).resolve()
    if not path.is_file() or digest(path)!=CHECKPOINT_SHA:raise ValueError('Expected the pinned original speech-tokenizer model.safetensors SHA256 '+CHECKPOINT_SHA)
    return path

def fresh_directory(path):
    path=Path(path)
    path.mkdir(parents=True,exist_ok=False)
    return path

def local_file(root,name):
    if not name or Path(name).is_absolute():raise ValueError('Expected a relative fixture path')
    base=Path(root).resolve();path=(base/name).resolve()
    if not path.is_relative_to(base) or path==base or not path.is_file():raise ValueError('Invalid fixture file')
    return path

def read_wav(path):
    with wave.open(str(path),'rb') as stream:
        if (stream.getnchannels(),stream.getsampwidth(),stream.getframerate(),stream.getcomptype())!=(1,2,24000,'NONE'):raise ValueError('Expected mono 24kHz PCM16 WAV')
        return np.frombuffer(stream.readframes(stream.getnframes()),dtype='<i2').copy()

def load_fixtures(manifest=HERE/'fixtures/manifest.json'):
    manifest=Path(manifest);data=json.loads(manifest.read_text())
    if (data['schema'],data['sample_rate'],data['codebooks'],data['samples_per_frame'],data['codes_layout'])!=(1,24000,16,1920,'codebook-major'):raise ValueError('Unsupported fixture ABI')
    result=[];seen=set()
    for item in data['cases']:
        name=item['id'];frames=item['frames']
        if not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9_-]{0,48}',name) or name in seen or not 1<=frames<=128:raise ValueError('Invalid fixture identity/length')
        seen.add(name)
        code_path=local_file(manifest.parent,item['codes_file']);gold_path=local_file(manifest.parent,item['golden_wav'])
        if code_path.stat().st_size!=item['codes_bytes'] or item['codes_bytes']!=16*frames*8:raise ValueError('Invalid codec size')
        if digest(code_path)!=item['codes_sha256'] or digest(gold_path)!=item['golden_sha256']:raise ValueError('Fixture SHA256 mismatch')
        codes=np.fromfile(code_path,dtype='<i8').reshape(16,frames).T.copy();golden=read_wav(gold_path)
        if np.any(codes<0) or np.any(codes>2047) or len(golden)!=frames*1920 or item['samples']!=len(golden):raise ValueError('Invalid fixture values/sample count')
        if not item.get('golden_scope'):raise ValueError('Fixture must describe its reference scope')
        result.append(dict(item,codes=codes,golden=golden))
    return result

def pcm16(audio):
    # Kotlin roundToInt uses ties toward positive infinity. Keep FP32 operations.
    audio=np.asarray(audio,dtype=np.float32)
    return np.floor(np.clip(audio,-1,1)*np.float32(32767)+np.float32(.5)).astype(np.int32)

def compare_pcm16(actual,reference):
    left=np.asarray(actual,dtype=np.int32);right=np.asarray(reference,dtype=np.int32)
    if left.shape!=right.shape or not left.size:raise ValueError('Unequal or empty aligned PCM')
    error=left.astype(np.float64)-right;power=float(np.dot(right.astype(np.float64),right));noise=float(np.dot(error,error))
    return {'max_abs_pcm16':int(np.max(np.abs(error))),'different_samples':int(np.count_nonzero(error)),
            'rms_pcm16':float(np.sqrt(noise/left.size)),'snr_db':float(10*np.log10(power/noise))if power and noise else None}

def difference(actual,reference):
    actual=np.asarray(actual);reference=np.asarray(reference)
    if actual.shape!=reference.shape or not np.isfinite(actual).all() or not np.isfinite(reference).all():raise ValueError('Invalid float PCM comparison')
    delta=actual.astype(np.float64)-reference.astype(np.float64);error=float(np.dot(delta,delta));signal=float(np.dot(reference.astype(np.float64),reference))
    return {'max_abs':float(abs(delta).max()),'rms':float(np.sqrt(np.mean(delta*delta))),
            'float_snr_db':float(10*np.log10(signal/error))if signal and error else None,
            **compare_pcm16(pcm16(actual),pcm16(reference))}

def write_audio(directory,name,audio):
    directory=Path(directory);np.save(directory/(name+'.f32.npy'),np.asarray(audio,dtype=np.float32),allow_pickle=False)
    with wave.open(str(directory/(name+'.wav')),'wb') as stream:
        stream.setnchannels(1);stream.setsampwidth(2);stream.setframerate(24000);stream.writeframes(pcm16(audio).astype('<i2').tobytes())

def save_report(directory,report):
    (Path(directory)/'report.json').write_text(json.dumps(report,ensure_ascii=False,indent=2,allow_nan=False)+'\n')

def numpy_controls(cosine,sine,position):
    if position%8 or not 0<=position<=120:raise ValueError('Expected aligned position0..120')
    query=np.arange(8)+position;key=np.arange(79)+position-71
    valid=(key[None,:]>=0)&(key[None,:]<=query[:,None])&(key[None,:]>query[:,None]-72)
    mask=np.where(valid,np.float32(0),np.finfo(np.float32).min)[None,None,:,:]
    return [cosine[position:position+8][None,None,:,:],sine[position:position+8][None,None,:,:],mask]
