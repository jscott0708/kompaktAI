"""Merge the files the app's /export wrote (finetune_sft_*.jsonl, finetune_pairs_*.jsonl) into clean train files.
Usage: python prepare.py [data_dir]      (default ./data; put the exported files there)"""
import glob, json, os, sys

d = sys.argv[1] if len(sys.argv) > 1 else "data"

def read(pattern):
    for f in sorted(glob.glob(os.path.join(d, pattern))):
        for line in open(f, encoding="utf-8"):
            line = line.strip()
            if line:
                try: yield json.loads(line)
                except json.JSONDecodeError: pass

sft, seen = [], set()
for r in read("finetune_sft*.jsonl"):
    try:
        u, a = r["messages"][0]["content"].strip(), r["messages"][1]["content"].strip()
    except (KeyError, IndexError): continue
    if not u or len(a) < 2 or (u, a) in seen: continue
    seen.add((u, a))
    sft.append({"prompt": [{"role": "user", "content": u}], "completion": [{"role": "assistant", "content": a}]})

pairs, seen = [], set()
for r in read("finetune_pairs*.jsonl"):
    try: p, c, j = r["prompt"].strip(), r["chosen"].strip(), r["rejected"].strip()
    except (KeyError, AttributeError): continue
    if not p or not c or not j or c == j or (p, c, j) in seen: continue
    seen.add((p, c, j))
    pairs.append({"prompt": [{"role": "user", "content": p}], "chosen": [{"role": "assistant", "content": c}],
                  "rejected": [{"role": "assistant", "content": j}]})

def write(name, rows):
    with open(os.path.join(d, name), "w", encoding="utf-8") as f:
        for r in rows: f.write(json.dumps(r, ensure_ascii=False) + "\n")

write("sft.jsonl", sft); write("pairs.jsonl", pairs)
print(f"{len(sft)} SFT examples -> {d}/sft.jsonl, {len(pairs)} preference pairs -> {d}/pairs.jsonl")
if len(sft) < 200: print("Warning: under ~200 examples. Tuning will mostly just nudge style; keep using the app and export again.")
