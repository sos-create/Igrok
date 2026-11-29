# Igrok cognitive pack — draft manifest

## Selected base model

- Model: Qwen2.5-1.5B-Instruct
- Format: GGUF, Q4_K_M
- Target file size: approximately 0.986 GB (varies by quantizer/repository)
- Preferred source: https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF
- Runtime target: llama.cpp, CPU-first, one inference worker, bounded context and token budget.
- Model license: Apache-2.0 for the original Qwen2.5-1.5B-Instruct model; verify the exact GGUF mirror's provenance before distributing its binary.

## Why this model

It is a small instruction-following model with multilingual support including Russian, and GGUF quantization is suitable for llama.cpp. It is intended for dialogue, intent clarification, summarizing experience and proposing plans. It is NOT the authority for block breaking, crafting, movement, inventory mutation, combat safety or permissions.

## Runtime policy

1. The Java/Paper controllers remain authoritative and execute only validated actions.
2. The model receives a compact observation snapshot; it never reads Bukkit objects off the main thread.
3. Inference is event-driven (chat, task failure, major state change), never every tick.
4. One request at a time; queue is bounded; duplicate requests are coalesced.
5. Suggested generation defaults: context 2048 tokens, max output 128 tokens, temperature 0.35, top-p 0.85, CPU threads capped to 2 by default. Server owner can tune these.
6. If the model is missing, fails to start, times out, or returns invalid output, deterministic Java planners continue unchanged.
7. No model output can bypass region protection, inventory checks, recipe registry, movement validation, TNT restrictions or survival priorities.

## Knowledge/data layout

- The Paper recipe registry is the authoritative source for recipes and datapack additions.
- Block and item facts come from the live Material registry plus curated Minecraft 1.21.4 knowledge.
- `dialogue-seed-ru.jsonl` contains 1,000 Russian dialogue examples for retrieval/evaluation and future fine-tuning.
- Training is not claimed complete: this repository contains a curated seed corpus, not a trained checkpoint. Fine-tuning requires a reproducible training job and evaluation set.

## Integration status

This manifest describes the intended model package. The GGUF binary and native llama.cpp runtime are not embedded in this source-only commit. The runtime bridge, model downloader/checksum verification, training pipeline and in-game evaluation must be implemented and CI-tested before describing the neural model as active.
