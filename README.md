# Igrok 1.2.0 — Paper 1.21.4 autonomous player with local neural AI

Igrok is a server-side player agent for **Paper 1.21.4 / Java 21**. It uses a real Paper player entity, inventory, recipes, world state, movement physics and server-side perception.

## Local neural model

- **Model:** Qwen2.5-1.5B-Instruct, GGUF Q3_K_M.
- **Model file:** approximately 924 MB (downloaded on first startup, not packed into the plugin JAR).
- **Runtime:** llama.cpp JNI through `de.kherud:llama`; CPU runtime is shaded into the plugin JAR for supported x64 Windows/Linux and other upstream-supported CPU platforms.
- **Integrity:** downloaded GGUF is checked against its expected SHA-256 before loading.
- **Default performance profile:** 1 CPU thread (configurable up to 2), 2048-token context, one inference worker and a bounded queue of 8 requests. Chat generation has no arbitrary fixed output-token cap; it ends at the Qwen end-of-turn marker or when the finite context window is exhausted.
- **Scheduling/recovery:** event-driven dialogue and strategic planning every 2400 ticks (120 seconds after the previous inference completes); never run inference every tick. Failed model downloads or native initialization are retried with 1/5/15/60-minute backoff while Java gameplay controllers continue.
- **Storage:** `plugins/Igrok/models/qwen2.5-1.5b-instruct-q3_k_m.gguf`.
- **License:** upstream Qwen2.5 model is Apache-2.0; see the model card and upstream repository before redistribution.

The model receives a bounded snapshot assembled on the Paper main thread: Minecraft knowledge, actual Paper recipe registry, visible blocks/entities, health, hunger, inventory/equipment, current goal and progress, skills, personality, player relationships and lessons from failed routes/deaths. Only the immutable text snapshot is passed to the AI worker; Bukkit objects are never accessed by the inference thread.

The model can:
1. Answer players in Russian using the current world state and compact dialogue examples.
2. Propose the next strategic goal (explore, mine, hunt, sleep or idle) and a resource target.
3. Explain its reasoning using known recipes, available resources and prior lessons.

**Safety boundary:** model output is only a proposal. The deterministic Paper controllers validate resources, movement, block interactions, combat, permissions, TNT restrictions and survival priorities. The model cannot directly change the world, inventory or player state. Emergency survival and combat rules always outrank model suggestions.

If the model is unavailable, download fails, the checksum is wrong or native initialization fails, the existing deterministic Java controllers continue operating and the plugin retries initialization with capped backoff. The model must still be downloaded and pass its SHA-256 check before neural inference is enabled.

## Minecraft behavior systems

- Fake ServerPlayer registered with Paper's player list.
- Safe world-spawn appearance and respawn.
- Survival priorities: food, health, shelter, sleep and combat retreat.
- Resource gathering, tool progression, crafting and mining.
- Exploration with bounded scans and route-failure memory.
- Navigation with route-risk scoring, stuck recovery and failed-waypoint memory.
- Hunting, farming checks, rain shelter and water rescue.
- Construction through a checked blueprint executor.
- Player dialogue, relationship memory, practical chat orders and permission checks.
- Persistent inventory, compact memory, learned policy state and cooldowns. When the compact vocabulary approaches its limit, old low-frequency phrase data is pruned while each player's recent conversation history and aggregate behavior statistics are retained.

## Knowledge and learning

- Minecraft progression, tool tiers, block affordances, hazards and common survival strategies are represented in the curated knowledge tree.
- Recipe answers use the live Paper recipe registry, including registered server/datapack recipes.
- `ai-data/dialogue-seed-ru.jsonl` contains 1,000 Russian dialogue seed examples (100 intents × 10 phrasings). These are retrieval/evaluation examples, not 1,000 separately trained conversations.
- Navigation failures, dangerous areas, deaths, player preferences and policy rewards are persisted by the Java learning systems.
- The GGUF checkpoint is a pretrained instruct model. The plugin does **not** claim to have fine-tuned its weights on the 1,000 examples; examples are supplied as prompt-time retrieval material.

## Installation

1. Use Paper 1.21.4 and Java 21 on a supported CPU platform.
2. Put `Igrok-1.2.0.jar` in `plugins/`.
3. Start the server with internet access for the first model download. The first startup downloads about 924 MB to `plugins/Igrok/models/`; subsequent starts reuse the verified file.
4. Review `plugins/Igrok/config.yml`. Defaults are 1 CPU thread (configurable up to 2) and a 2048-token context. There is no fixed chat reply-token count; the model stops at its end-of-turn marker, within the finite context window.
5. Restart after changing model or startup settings.

If the server is offline on first startup, set `ai.download-model: false` only when the verified GGUF file is already present. Without the model, chat falls back to the deterministic dialogue composer and neural strategic proposals remain unavailable.

## Build

```bash
gradle clean build
```

The shaded plugin JAR contains Java classes and native CPU inference runtime. The large GGUF weights are downloaded separately into the plugin data folder so the JAR stays manageable and the model can be updated independently.
