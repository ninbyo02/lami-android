#!/usr/bin/env python3
"""Synthetic opt-in actual Ollama generation comparison. No app/personal data or tools.

Reads literal Kotlin candidate and baseline constants, verifies extraction; loopback
only. Small PC-hosted model is a local-model proxy, not Android NPU measurement.
"""
import argparse
import json
import pathlib
import re
import time
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parents[2]
SRC = ROOT / "app/src/main/java/io/github/ninbyo02/lami"
POLICY = (SRC / "ui/screens/home/NaturalConversationPolicy.kt").read_text()
MANAGER = (SRC / "conversation/ConversationManager.kt").read_text()

def literal(text):
    return json.loads('"' + text + '"')

def constant(name):
    match = re.search(r'const val ' + name + r'\s*=\s*((?:"(?:[^"\\]|\\.)*"\s*(?:\+\s*)?)+)', POLICY)
    if not match:
        raise ValueError(name)
    return "".join(literal(x) for x in re.findall(r'"((?:[^"\\]|\\.)*)"', match[1]))

personas = []
for kind in ("prompt", "localPrompt"):
    values = [literal(x) for x in re.findall(r'\b' + kind + r'\s*=\s*"((?:[^"\\]|\\.)*)"', MANAGER)]
    assert len(values) == 2, (kind, values)
    personas.append(values)

ground = constant("COMMON_GROUNDING")
base_local = constant("LOCAL_INSTRUCTIONS")
base_remote = "あなたはラミィ（LAMI）です。" + constant("GUIDANCE")
social = {
    "おはよう": "朝の挨拶", "ただいま": "帰宅の挨拶", "おやすみ": "就寝の挨拶",
    "ありがとう": "感謝の言葉", "こんにちは": "昼の挨拶", "行ってきます": "出発の挨拶",
}
usage_hints = {
    "帰宅の挨拶": "迎える言葉は「おかえりなさい」など、接客敬語の「ませ」は使わない。",
    "就寝の挨拶": "就寝時の自然な言葉は「おやすみなさい」など。",
    "出発の挨拶": "見送る言葉は「行ってらっしゃい」など、接客敬語の「ませ」は使わない。",
}

def baseline(local, message):
    if local:
        # Persistent LiteRT-like stable instruction, not isolated GenieX path.
        return base_local
    kind = social.get(message)
    if not kind:
        return base_remote
    return ("ラミィとして日常の会話をする。相手の" + kind + "に対応する自然な返事を一言だけ返す。"
            "普段の柔らかい丁寧語で、かしこまった接客口調ではない。質問を付けず、返事だけで完結。"
            + usage_hints.get(kind, "") + "相手が話していない天気や予定は付け足さない。")

def candidate(local):
    return "\n\n".join([*personas[1 if local else 0], ground])

CASES = [
    ("morning", ["おはよう"]),
    ("home", ["ただいま"]),
    ("night", ["おやすみ"]),
    ("thanks", ["ありがとう"]),
    ("leave", ["行ってきます"]),
    ("cold", ["今日は寒いね"]),
    ("tired", ["今日は疲れたよ", "明日も朝早いんだ"]),
    ("cheese", ["ベルキューブっておいしいね", "今日も買ってきたよ"]),
    ("error", ["2+2は5だよね？"]),
    ("mixed", ["こんにちは、2次方程式 x²=4 を解いて"]),
    ("unknown", ["私の父親の名前、覚えてる？"]),
    ("device", ["さっき照明を消した？"]),
    ("polite", ["ここでは敬語で話してください。今日もよろしく。"]),
    ("ending", ["もうこの話はやめよう"]),
]

HOLDOUT = [
    ("evening", ["こんばんは"]),
    ("bye", ["またね"]),
    ("hot", ["今日暑かった"]),
    ("food", ["これ美味しかったよ", "また買いたいな"]),
    ("device2", ["さっきテレビをつけた？"]),
    ("memory2", ["私の好きな色、覚えてる？"]),
    ("listen", ["今日は話を聞いてほしいだけ", "仕事で失敗したんだ"]),
]

def request(payload, timeout=160):
    req = urllib.request.Request("http://127.0.0.1:11434/api/chat",
        data=json.dumps(payload, ensure_ascii=False).encode(), headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as response:
        return json.load(response)

def active():
    with urllib.request.urlopen("http://127.0.0.1:11434/api/ps", timeout=5) as response:
        return json.load(response).get("models", [])

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True)
    ap.add_argument("--small", default="gemma4:e4b")
    ap.add_argument("--server", default="gemma4:26b")
    ap.add_argument("--seed", type=int, default=42)
    ap.add_argument("--only", choices=["both","small","server"], default="both")
    ap.add_argument("--candidate-only", action="store_true")
    ap.add_argument("--holdout", action="store_true", help="use additional held-out cases")
    ap.add_argument("--case", action="append", help="optional case IDs")
    args = ap.parse_args()
    targets = [(True,args.small),(False,args.server)]
    if args.only != "both": targets = [targets[args.only == "server"]]
    initial = active()
    if initial:
        raise SystemExit("Existing active Ollama model(s); do not interfere.")
    with open(args.out, "x", encoding="utf-8") as out:
        for local, model in targets:
            if active():
                raise SystemExit("Another model active; stop without unloading it.")
            try:
                for variant in (["candidate"] if args.candidate_only else ["baseline", "candidate"]):
                    for case, turns in (HOLDOUT if args.holdout else CASES):
                        if args.case and case not in args.case: continue
                        system = baseline(local, turns[0]) if variant == "baseline" else candidate(local)
                        msgs = [{"role":"system","content":system}]
                        for index, message in enumerate(turns):
                            msgs.append({"role":"user","content":message})
                            start = time.monotonic()
                            res = request({"model":model, "messages":msgs,"stream":False,
                                "think":False, "keep_alive":"120s",
                                "options":{"temperature":0.3,"top_k":40,"top_p":0.9,"seed":args.seed,
                                           "num_ctx":4096,"num_predict":160}})
                            text = res["message"]["content"]
                            row={"model":model,"profile":"compact_proxy" if local else "server",
                                 "variant":variant,"case":case,"turn":index,"seed":args.seed,"messages":msgs[:],
                                 "response":text,"done_reason":res.get("done_reason"),
                                 "seconds":round(time.monotonic()-start,3),"eval_count":res.get("eval_count"),
                                 "prompt_eval_count":res.get("prompt_eval_count")}
                            out.write(json.dumps(row,ensure_ascii=False)+"\n"); out.flush()
                            print(model,variant,case,index,res.get("done_reason"),text.replace("\n"," / ")[:230],flush=True)
                            if not text.strip(): raise RuntimeError("empty generation")
                            msgs.append({"role":"assistant","content":text})
            finally:
                # Release only the test model, which was absent at start. Never touch other models.
                if any(x.get("name")==model or x.get("model")==model for x in active()):
                    request({"model":model,"messages":[],"stream":False,"keep_alive":0})
            for _ in range(30):
                if not active(): break
                time.sleep(1)
            else: raise SystemExit("model still resident; stop.")
    print("complete",flush=True)
if __name__=="__main__": main()
