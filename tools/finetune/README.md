# Fine-tune a model on your own EinkChat usage (runs on a PC, not the phone)

_Optional: this is the only way to change the model itself, because the phone cannot. The app already adapts on-device without it (see main README)._

The app logs every answer with implicit signals (thanks, retries, "no...", copy, Stop, ...). `/export` turns that into training data.
This folder trains a LoRA on it and packages the result as `tuned.task`, which the app loads via the **Tuned** button.

Needs: a PC with an NVIDIA GPU (12+ GB comfortable; Colab/rented GPU is fine), Python 3.10+, a Hugging Face account
(accept the Gemma license at huggingface.co/google/gemma-3-1b-it, then `huggingface-cli login`).
Tested here: `prepare.py` only. train/merge/convert follow current TRL/PEFT and Google's official conversion guide but could not be run in this environment; if a library API has moved, the error will name the line.

1. On the phone, type `/export` (check `/signals` first: aim for 200+ examples). Copy `finetune_*.jsonl` (plain text, so delete them afterwards) from your output folder
   (Folder button, or Android/data/com.example.einkchat/files/outputs/) into `tools/finetune/data/`. Repeat exports are fine; duplicates are merged.
2. `pip install -r requirements.txt` then `python prepare.py`
3. `python train.py` (add `--dpo` once you have 30+ re-ask pairs) then `python merge.py`
4. In a second venv: `pip install -r requirements-convert.txt` then `python convert.py`  -> `out/tuned.task`
5. Put `tuned.task` on the phone (see main README, "Install"), tap the model button until it says **Tuned**.

Notes
- Base is Gemma 3 1B because Google's converter officially supports it. The built-in Qwen model has no scripted path.
- `--kv-len` in convert.py must equal TUNED_CTX in app/build.gradle.kts (both 1280). Larger = more RAM and slower.
- The app injects skills/lessons/style hints into prompts; training uses your raw prompts so the model absorbs the habits itself.
- Fine-tuning does not replace lessons: lessons adapt instantly, tuning consolidates them occasionally. Under ~200 examples expect subtle changes.
- Always compare: keep the Built-in tier and ask the same few questions on both.
