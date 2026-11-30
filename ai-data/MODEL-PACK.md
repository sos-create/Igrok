# Igrok local neural model pack

## Active model

- Model: Qwen2.5-1.5B-Instruct
- Quantization: GGUF Q3_K_M
- File: `qwen2.5-1.5b-instruct-q3_k_m.gguf`
- Published size: approximately 924 MB
- Source: https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF
- SHA-256: `58cb5c05ecef48e82961f1a2be6544145ea26136f69dddda4bbbd092f0e4b993`
- License: Apache-2.0 (upstream model)
- Runtime: `de.kherud:llama:4.2.0`, based on llama.cpp, CPU inference.

The model is downloaded once to `plugins/Igrok/models/`. The plugin JAR includes the Java/JNI CPU runtime for upstream-supported platforms, but does not contain the 924 MB model weights.

## Inference limits

- One dedicated daemon inference worker.
- Bounded queue: 8 requests; rejected excess requests fall back to deterministic chat.
- CPU threads: 2 by default, configurable from 1 to 4.
- Context: 2048 tokens by default, configurable from 1024 to 4096.
- Strategic planning interval: 2400 ticks (120 seconds after the previous inference completes) by default, with event-driven chat requests.
- Generation cap: 100 tokens for strategic proposals, 180 for chat.
- GPU offload disabled by default for predictable CPU compatibility.
- Downloaded model is validated by size and SHA-256 before native load.
- Startup runs a real generation self-test before reporting the model ready.

## What the model knows and sees

The pretrained instruct model supplies general language and reasoning. Each request is grounded with relevant live server context:
- Curated Minecraft progression and survival knowledge.
- Actual Paper recipe registry and datapack recipes.
- Block interaction affordances and hazards.
- Visible terrain and nearby entities from server-side perception.
- Current health, hunger, experience, inventory and equipment.
- Current goal, task progress, skills and construction materials.
- Personality, player relationship/conversation summaries and learned lessons.
- Failed route and death-related cautions.

The dialogue seed corpus contains 1,000 Russian examples (100 intents × 10 phrasings). It is retrieved as prompt-time examples; it is not a fine-tuned checkpoint. No claim of model-weight training is made.

## Decision safety

The model returns a bounded goal proposal. Java/Paper remains authoritative for actual movement, mining, crafting, combat, inventory, permissions, world edits and safety. Flee/defense, water rescue, survival and explicit player pause cannot be overridden by the model. Model inference never runs on the Bukkit main thread and never runs every tick.

## Limitations to validate in CI and on a real server

- The model is small (1.5B parameters, 3-bit quantization); reasoning quality is limited compared with larger models.
- Native CPU inference performance depends on server CPU and memory bandwidth.
- A 924 MB file size is not the same as peak RAM use; model weights, context/KV cache, native buffers and JVM memory add together.
- The plugin does not fine-tune model weights. Fine-tuning would require a separate reproducible training pipeline and evaluation dataset.
