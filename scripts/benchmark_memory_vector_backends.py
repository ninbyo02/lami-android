#!/usr/bin/env python3
"""Synthetic-only DB-05d/e/06 evaluation. No personal DB, no remote endpoints, no auto-download."""
import argparse
import hashlib
import json
import math
import random
import sqlite3
import statistics
import struct
import time
import urllib.request
import urllib.parse

DOCS = [
    ("電気回路", "抵抗に流れる電流は電圧に比例する。オームの法則を学ぶ。"),
    ("鉄道旅行", "新幹線で遠方へ移動し、乗車券と指定席を予約する。"),
    ("ソフト開発", "KotlinでAndroidアプリを作り、ビルドとテストを行う。"),
    ("天気", "降水確率を調べて、雨の日には傘を携帯する。"),
    ("料理", "味噌汁にだしと豆腐を入れ、温かい夕食を作る。"),
    ("植物", "観葉植物は日光と適切な水やりが必要。"),
    ("自転車", "タイヤの空気圧を点検し、ブレーキを調整する。"),
    ("天体", "火星の赤い色は表面の酸化鉄に由来する。"),
    ("読書", "図書館で興味のある本を借り、返却日を確認する。"),
    ("音楽", "楽器の練習ではリズムとテンポを意識する。"),
    ("地理", "河川は山地から海へ流れ、流域を形成する。"),
    ("数学", "二次方程式の解は因数分解や解の公式で求められる。"),
]
QUERIES = [
    ("電圧とアンペアの関係は？", 0), ("列車の切符を事前に取りたい", 1),
    ("スマートフォンのプログラムの検証", 2), ("外出時に傘が必要か判断する", 3),
    ("豆腐を使った汁物", 4), ("室内の鉢植えの世話", 5),
    ("二輪車の整備", 6), ("赤い惑星の色の理由", 7),
    ("本を貸してくれる施設", 8), ("演奏の拍子を合わせる", 9),
    ("川と海のつながり", 10), ("平方を含む等式を解く", 11),
]

def now(): return time.perf_counter_ns()
def ms(start): return (now() - start) / 1e6
def stats(values):
    values = sorted(values)
    return {"p50_ms": round(statistics.median(values), 4),
            "p95_ms": round(values[min(len(values)-1,int(len(values)*.95))], 4)}
def unit(vector):
    if not vector or not all(math.isfinite(v) for v in vector):
        raise ValueError("nonfinite or empty vector")
    norm = math.sqrt(sum(v*v for v in vector))
    if norm <= 0 or not math.isfinite(norm): raise ValueError("invalid norm")
    return [v/norm for v in vector]
def dot(a,b): return sum(x*y for x,y in zip(a,b,strict=True))
def rank(rows, q, k):
    return sorted(range(len(rows)), key=lambda i:(-dot(rows[i],q),i))[:k]

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args,**kwargs): return None

def ollama_probe(port, model, expected_prefix):
    if not (1 <= port <= 65535 and len(expected_prefix)>=12 and all(c in "0123456789abcdef" for c in expected_prefix)):
        raise ValueError("explicit local port and expected hex digest prefix required")
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}),NoRedirect())
    base = f"http://127.0.0.1:{port}"
    def request(path, data=None):
        body = None if data is None else json.dumps(data).encode()
        req = urllib.request.Request(base+path, data=body, headers={"Content-Type":"application/json"})
        with opener.open(req,timeout=90) as response:
            raw=response.read(8*1024*1024+1)
            if len(raw)>8*1024*1024: raise ValueError("oversized response")
            return json.loads(raw)
    def digest():
        records = request("/api/tags")["models"]
        match = [m["digest"].removeprefix("sha256:") for m in records if m["name"]==model]
        if len(match)!=1 or not match[0].startswith(expected_prefix) or len(match[0])!=64:
            raise ValueError("local model missing or digest mismatch")
        return match[0]
    initial=digest()
    version=request("/api/version").get("version","unknown")
    def embed(inputs):
        start=now()
        # Explicit role prefixes; no silent truncation, CPU, no automatic cloud fallback.
        result=request("/api/embed",{"model":model,"input":inputs,"truncate":False,
                       "keep_alive":"2m","options":{"num_gpu":0,"num_thread":4}})
        vectors=result["embeddings"]
        if len(vectors)!=len(inputs) or any(len(v)!=768 for v in vectors):
            raise ValueError("embedding space mismatch")
        if digest()!=initial: raise ValueError("model changed during run")
        return [unit(v) for v in vectors],ms(start)
    docs,build_ms=embed([f"title: {title} | text: {text}" for title,text in DOCS])
    queries=[]; timings=[]
    for query,_ in QUERIES:
        vectors,t=embed([f"task: search result | query: {query}"])
        queries.append(vectors[0]); timings.append(t)
    top1=sum(rank(docs,q,1)[0]==label for q,(_,label) in zip(queries,QUERIES))/len(QUERIES)
    top3=sum(label in rank(docs,q,3) for q,(_,label) in zip(queries,QUERIES))/len(QUERIES)
    return {"model":model,"digest":initial,"runtime":version,"dimension":768,
            "pipeline":"ollama-local-cpu-explicit-retrieval-roles-v1","documents_ms":round(build_ms,2),
            "query":stats(timings),"top1":top1,"recall_at_3":top3,"queries":len(QUERIES)}

def sqlite_vec_probe(rows, queries, k):
    try: import sqlite_vec
    except ImportError: return {"status":"unavailable","reason":"sqlite-vec not installed in evaluation environment"}
    db=sqlite3.connect(":memory:")
    try:
        db.enable_load_extension(True)
        try: sqlite_vec.load(db)
        finally: db.enable_load_extension(False)
        version=db.execute("select vec_version()").fetchone()[0]
        dims=len(rows[0])
        db.execute(f"CREATE VIRTUAL TABLE vec USING vec0(embedding float[{dims}] distance_metric=cosine)")
        def pack(v): return struct.pack("<"+"f"*dims,*v)
        started=now()
        db.executemany("INSERT INTO vec(rowid,embedding) VALUES (?,?)", ((i+1,pack(row)) for i,row in enumerate(rows)))
        build_ms=ms(started)
        base=[]; timings=[]; recalls=[]; max_error=0.
        for q in queries:
            t=now(); expected=rank(rows,q,k); base.append(ms(t))
            t=now()
            result=db.execute("SELECT rowid,distance FROM vec WHERE embedding MATCH ? AND k = ? ORDER BY distance",(pack(q),k)).fetchall()
            timings.append(ms(t))
            retrieved=[i-1 for i,_ in result]
            recalls.append(len(set(expected)&set(retrieved))/k)
            for i,distance in result: max_error=max(max_error,abs((1-dot(rows[i-1],q))-distance))
        # Delete and verify the forgotten reference is not returned.
        removed=rank(rows,queries[0],1)[0]+1
        db.execute("DELETE FROM vec WHERE rowid = ?",(removed,))
        after=db.execute("SELECT rowid FROM vec WHERE embedding MATCH ? AND k = ?",(pack(queries[0]),k)).fetchall()
        deletion_ok=removed not in [x[0] for x in after]
        return {"status":"measured","version":version,"rows":len(rows),"dimension":dims,"queries":len(queries),
                "k":k,"build_ms":round(build_ms,3),"exact_python":stats(base),"sqlite_vec":stats(timings),
                "mean_recall_at_k":sum(recalls)/len(recalls),"max_cosine_distance_error":max_error,
                "deleted_reference_absent":deletion_ok}
    finally: db.close()

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--rows",type=int,default=1024)
    p.add_argument("--dimensions",type=int,default=128)
    p.add_argument("--ollama-port",type=int)
    p.add_argument("--model",default="embeddinggemma:300m-qat-q8_0")
    p.add_argument("--digest-prefix")
    args=p.parse_args()
    if not 16 <= args.rows <= 4096 or not 8 <= args.dimensions <= 768: p.error("bounds")
    rng=random.Random(20261225)
    rows=[unit([rng.uniform(-1,1) for _ in range(args.dimensions)]) for _ in range(args.rows)]
    queries=[unit([rng.uniform(-1,1) for _ in range(args.dimensions)]) for _ in range(20)]
    vector=sqlite_vec_probe(rows,queries,10)
    result={"scope":"synthetic host only; no production selection or Android performance", "sqlite_vec":vector}
    if args.ollama_port:
        if not args.digest_prefix: p.error("--digest-prefix required")
        result["embeddinggemma"]=ollama_probe(args.ollama_port,args.model,args.digest_prefix)
    print(json.dumps(result,ensure_ascii=False,indent=2))
    return int(vector.get("status")=="measured" and
               (vector["mean_recall_at_k"]<.999 or not vector["deleted_reference_absent"] or vector["max_cosine_distance_error"]>1e-4))
if __name__=="__main__": raise SystemExit(main())
