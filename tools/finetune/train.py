"""LoRA fine-tune on your exported data: SFT on liked answers, then (optional) DPO on re-ask pairs.
Usage: python train.py [--base google/gemma-3-1b-it] [--data data] [--out out] [--dpo]"""
import argparse, inspect, json, os
import torch
from datasets import load_dataset
from peft import LoraConfig
from transformers import AutoModelForCausalLM, AutoTokenizer
from trl import DPOConfig, DPOTrainer, SFTConfig, SFTTrainer

ap = argparse.ArgumentParser()
ap.add_argument("--base", default="google/gemma-3-1b-it")   # gated on Hugging Face: accept the license, then `huggingface-cli login`
ap.add_argument("--data", default="data")
ap.add_argument("--out", default="out")
ap.add_argument("--epochs", type=float, default=2)
ap.add_argument("--lr", type=float, default=1e-4)
ap.add_argument("--max-len", type=int, default=1024)
ap.add_argument("--dpo", action="store_true", help="after SFT, also train on pairs.jsonl (needs ~30+ pairs)")
a = ap.parse_args()

bf16 = torch.cuda.is_available() and torch.cuda.is_bf16_supported()
dtype = torch.bfloat16 if bf16 else torch.float32
tok = AutoTokenizer.from_pretrained(a.base)
model = AutoModelForCausalLM.from_pretrained(a.base, torch_dtype=dtype, attn_implementation="eager")
model.config.use_cache = False

def kw(cfg_cls, **k):   # TRL renamed a few args between versions; keep only what this version knows
    ok = inspect.signature(cfg_cls).parameters
    if "max_length" in k and "max_length" not in ok and "max_seq_length" in ok: k["max_seq_length"] = k.pop("max_length")
    return cfg_cls(**{x: v for x, v in k.items() if x in ok})

sft_path = os.path.join(a.data, "sft.jsonl")
if not os.path.exists(sft_path) or os.path.getsize(sft_path) == 0:
    raise SystemExit("No data/sft.jsonl. Run prepare.py first (and make sure you exported from the app).")
sft = load_dataset("json", data_files=sft_path, split="train")
lora = LoraConfig(r=16, lora_alpha=32, lora_dropout=0.05, target_modules="all-linear", task_type="CAUSAL_LM")
cfg = kw(SFTConfig, output_dir=os.path.join(a.out, "sft"), num_train_epochs=a.epochs, learning_rate=a.lr,
         per_device_train_batch_size=1, gradient_accumulation_steps=8, lr_scheduler_type="cosine", warmup_ratio=0.05,
         logging_steps=5, save_strategy="no", report_to="none", bf16=bf16, max_length=a.max_len,
         gradient_checkpointing=True)
trainer = SFTTrainer(model=model, args=cfg, train_dataset=sft, processing_class=tok, peft_config=lora)
trainer.train()
model = trainer.model

pairs_path = os.path.join(a.data, "pairs.jsonl")
if a.dpo and os.path.exists(pairs_path) and os.path.getsize(pairs_path) > 0:
    pairs = load_dataset("json", data_files=pairs_path, split="train")
    if len(pairs) < 30: print(f"Only {len(pairs)} pairs; DPO on so few is mostly noise. Skipping (rerun later with more).")
    else:
        dcfg = kw(DPOConfig, output_dir=os.path.join(a.out, "dpo"), num_train_epochs=1, learning_rate=2e-5, beta=0.1,
                  per_device_train_batch_size=1, gradient_accumulation_steps=8, logging_steps=5, save_strategy="no",
                  report_to="none", bf16=bf16, max_length=a.max_len, gradient_checkpointing=True)
        # model is already a PEFT model, so TRL uses the adapter-disabled model as the reference.
        DPOTrainer(model=model, ref_model=None, args=dcfg, train_dataset=pairs, processing_class=tok).train()
elif a.dpo:
    print("--dpo given but no data/pairs.jsonl; skipping.")

ad = os.path.join(a.out, "adapter"); os.makedirs(ad, exist_ok=True)
model.save_pretrained(ad); tok.save_pretrained(ad)
json.dump({"base": a.base}, open(os.path.join(ad, "base.json"), "w"))
print("Adapter saved to", ad, "-> next: python merge.py")
