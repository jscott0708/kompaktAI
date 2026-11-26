"""Fold the LoRA adapter into the base model -> out/merged (plain Hugging Face folder).  Usage: python merge.py [--out out]"""
import argparse, json, os, shutil
import torch
from peft import PeftModel
from transformers import AutoModelForCausalLM, AutoTokenizer

ap = argparse.ArgumentParser(); ap.add_argument("--out", default="out"); a = ap.parse_args()
ad = os.path.join(a.out, "adapter"); dst = os.path.join(a.out, "merged")
base = json.load(open(os.path.join(ad, "base.json")))["base"]
m = AutoModelForCausalLM.from_pretrained(base, torch_dtype=torch.float32)   # fp32 on CPU: safest for the converter
m = PeftModel.from_pretrained(m, ad).merge_and_unload()
m.save_pretrained(dst, safe_serialization=True)
AutoTokenizer.from_pretrained(base).save_pretrained(dst)
if not os.path.exists(os.path.join(dst, "tokenizer.model")):      # the .task bundler needs the SentencePiece file
    from huggingface_hub import hf_hub_download
    shutil.copy(hf_hub_download(base, "tokenizer.model"), os.path.join(dst, "tokenizer.model"))
print("Merged model in", dst, "-> next: python convert.py (in the convert venv)")
