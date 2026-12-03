#!/usr/bin/env python3
"""Model-free package integrity, fixture and unchanged-equation checks."""
from pathlib import Path
import ast,hashlib,json,math
import numpy as np
from common import HERE,load_fixtures,pcm16,compare_pcm16,numpy_controls

def main():
    for path in HERE.glob('*.py'):ast.parse(path.read_text(),filename=str(path))
    shapes=json.loads((HERE/'state_shapes.json').read_text())
    assert sum(math.prod(value)for value in shapes['conv_shapes'].values())==132352
    assert sum(math.prod(value)for value in shapes['transpose_shapes'].values())==9120
    original=json.loads((HERE/'SOURCE_PROVENANCE.json').read_text())['original_math_ast_sha256']
    for filename,expected in original.items():
        tree=ast.parse((HERE/filename).read_text());cls=next(node for node in tree.body if isinstance(node,ast.ClassDef))
        actual={node.name:hashlib.sha256(ast.dump(node,include_attributes=False).encode()).hexdigest()for node in cls.body if isinstance(node,ast.FunctionDef)and node.name!='__init__'}
        assert actual==expected,(filename,actual,expected)
    fixtures=load_fixtures();assert [row['frames']for row in fixtures]==[35,39,61,83,128]
    for fixture in fixtures:
        codes=fixture['codes'];reconstructed=np.concatenate([codes[start:start+8]for start in range(0,len(codes),8)])
        assert np.array_equal(codes,reconstructed)and ((len(codes)+7)//8)*8<=128
    zeros=np.zeros(24,dtype=np.float32);assert compare_pcm16(pcm16(zeros),pcm16(zeros))['max_abs_pcm16']==0
    a=np.array([-1,0,1],dtype=np.float32);assert np.array_equal(pcm16(a),[-32767,0,32767])
    c=np.zeros((128,64),np.float32)
    first=numpy_controls(c,c,0)[2][0,0];last=numpy_controls(c,c,120)[2][0,0]
    assert np.array_equal(np.sum(first==0,axis=1),np.arange(1,9))
    assert np.array_equal(np.sum(last==0,axis=1),np.full(8,72))
    print(json.dumps({'passed':True,'scope':'Model-free checks only; no checkpoint, model conversion or inference','fixtures':len(fixtures),
        'fixture_samples':sum(row['samples']for row in fixtures),'original_math_ast_unchanged':True,'shape_totals':[132352,9120]}))
if __name__=='__main__':main()
