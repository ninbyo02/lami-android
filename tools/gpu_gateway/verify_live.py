"""Explicit live switching/concurrency checks against the three public APIs."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import threading
import time
import urllib.request


URLS = {"lemonade": "http://127.0.0.1:13305/api/v1/chat/completions",
        "strata": "http://127.0.0.1:18080/v1/chat/completions",
        "ollama": "http://127.0.0.1:11434/api/generate"}
MODELS = {"lemonade": "Qwen4-35B-A3B-Loom", "strata": "qwen4-35b-a3b-ud-q4_k_xl",
          "ollama": "granite4.1:3b"}
STATE_URLS = {"lemonade": "http://127.0.0.1:23305/api/v1/health",
              "strata": "http://127.0.0.1:28080/running", "ollama": "http://127.0.0.1:21434/api/ps"}


def get(url):
    return json.load(urllib.request.urlopen(url, timeout=8))


def loaded(name):
    data = get(STATE_URLS[name])
    if name == "lemonade":
        return [m["model_name"] for m in data["all_models_loaded"]]
    if name == "strata":
        return [m["model"] for m in data["running"]]
    return [m["name"] for m in data["models"]]


def generate(name, prompt="Reply only GPU_OK", *, first=None, limit=64):
    body = {"model": MODELS[name], "stream": True}
    if name == "ollama":
        body.update(prompt=prompt, think=False, options={"num_predict": limit, "temperature": 0})
    else:
        body.update(messages=[{"role": "user", "content": prompt}], max_tokens=limit, temperature=0,
                    reasoning_effort="none" if name == "lemonade" else "low")
        if name == "lemonade":
            body["chat_template_kwargs"] = {"enable_thinking": False}
    request = urllib.request.Request(URLS[name], data=json.dumps(body).encode(),
                                     headers={"Content-Type": "application/json"})
    start = time.monotonic()
    text, done, finish = [], False, None
    with urllib.request.urlopen(request, timeout=240) as response:
        for raw in response:
            line = raw.decode().strip()
            if name != "ollama":
                if line == "data: [DONE]":
                    done = True
                    continue
                if not line.startswith("data: "):
                    continue
                line = line[6:]
            if not line:
                continue
            item = json.loads(line)
            if item.get("error"):
                raise RuntimeError(item["error"])
            if first:
                first.set()
            if name == "ollama":
                text.append(item.get("response", ""))
                done = item.get("done", done)
                finish = item.get("done_reason", finish)
            else:
                for choice in item.get("choices", []):
                    text.append(choice.get("delta", {}).get("content", ""))
                    finish = choice.get("finish_reason") or finish
    result = {"service": name, "seconds": round(time.monotonic() - start, 3),
              "text": "".join(text), "done": done, "finish_reason": finish}
    if not done or not result["text"]:
        raise RuntimeError(result)
    print(json.dumps(result, ensure_ascii=False), flush=True)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--execute", action="store_true")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if not args.execute:
        parser.error("--execute is required: these checks run real GPU inference")
    results = {"sequential": [], "concurrent": [], "samples": [], "errors": []}
    stop = threading.Event()

    def monitor():
        with ThreadPoolExecutor(max_workers=3) as pool:
            while not stop.is_set():
                try:
                    before = get("http://127.0.0.1:13305/_gpu/status")
                    futures = {name: pool.submit(loaded, name) for name in URLS}
                    models = {name: f.result() for name, f in futures.items()}
                    after = get("http://127.0.0.1:13305/_gpu/status")
                    if before == after and after["phase"] in ("idle", "serving"):
                        sample = {"time": time.time(), "state": after, "models": models}
                        results["samples"].append(sample)
                        if sum(bool(x) for x in models.values()) > 1:
                            results["errors"].append({"overlap": sample})
                except Exception as error:
                    results["errors"].append({"monitor": type(error).__name__})
                stop.wait(0.1)

    monitor_thread = threading.Thread(target=monitor, daemon=True)
    monitor_thread.start()
    try:
        for name in ("ollama", "strata", "lemonade"):
            results["sequential"].append(generate(name))
            resident = {n: loaded(n) for n in URLS}
            if any(resident[n] for n in URLS if n != name):
                raise RuntimeError({"residency_after": name, "models": resident})
        first = threading.Event()
        with ThreadPoolExecutor(max_workers=3) as pool:
            initial = pool.submit(generate, "lemonade", "List numbers from 1 to 200, with no explanation.", first=first, limit=512)
            if not first.wait(30):
                raise RuntimeError("First generation never started")
            second = pool.submit(generate, "strata")
            third = pool.submit(generate, "ollama")
            results["concurrent"] = [f.result() for f in (initial, second, third)]
        results["final"] = generate("lemonade")
    except Exception as error:
        results["errors"].append({"verification": str(error)})
        raise
    finally:
        stop.set()
        monitor_thread.join(10)
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(results, ensure_ascii=False, indent=2) + "\n")
    if results["errors"]:
        raise SystemExit("Live verification recorded errors; inspect the output")
    print("PASS: three-service switching and concurrent requests;", len(results["samples"]), "occupancy samples", flush=True)


if __name__ == "__main__":
    main()
