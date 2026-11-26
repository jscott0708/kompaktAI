"""out/merged -> tuned.task for the phone (Gemma 3 1B). Follows Google's official guide:
https://ai.google.dev/gemma/docs/conversions/hf-to-mediapipe-task
Run in the venv from requirements-convert.txt.  Usage: python convert.py [--out out] [--kv-len 1280]
--kv-len MUST equal TUNED_CTX in app/build.gradle.kts (default 1280 for both)."""
import argparse, glob, os
try:
    from litert_torch.generative.examples.gemma3 import gemma3
    from litert_torch.generative.utilities import converter
    from litert_torch.generative.utilities.export_config import ExportConfig
    from litert_torch.generative.layers import kv_cache
except ImportError:   # older package name
    from ai_edge_torch.generative.examples.gemma3 import gemma3
    from ai_edge_torch.generative.utilities import converter
    from ai_edge_torch.generative.utilities.export_config import ExportConfig
    from ai_edge_torch.generative.layers import kv_cache
from mediapipe.tasks.python.genai import bundler

ap = argparse.ArgumentParser()
ap.add_argument("--out", default="out"); ap.add_argument("--kv-len", type=int, default=1280)
ap.add_argument("--prefill", type=int, default=512)
a = ap.parse_args()
src = os.path.join(a.out, "merged"); tmp = os.path.join(a.out, "tflite"); os.makedirs(tmp, exist_ok=True)

model = gemma3.build_model_1b(src)
cfg = ExportConfig(); cfg.kvcache_layout = kv_cache.KV_LAYOUT_TRANSPOSED; cfg.mask_as_input = True
convert = getattr(converter, "convert_to_tflite", None) or getattr(converter, "convert_to_litert")
convert(model, output_path=tmp, output_name_prefix="tuned", prefill_seq_len=a.prefill,
        kv_cache_max_len=a.kv_len, quantize="dynamic_int8", export_config=cfg)

tflite = sorted(glob.glob(os.path.join(tmp, "tuned*.tflite")))[-1]
task = os.path.join(a.out, "tuned.task")
# No prompt_prefix/suffix on purpose: the app already wraps prompts in the Gemma template itself.
bundler.create_bundle(bundler.BundleConfig(
    tflite_model=tflite, tokenizer_model=os.path.join(src, "tokenizer.model"),
    start_token="<bos>", stop_tokens=["<eos>", "<end_of_turn>"], output_filename=task))
print("Done:", task, "(", os.path.getsize(task) >> 20, "MB ) -> copy it to the phone as tuned.task")
