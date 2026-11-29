# Igrok 1.0.0 — model-free Minecraft survival agent

Igrok is a server-side player agent for **Paper 1.21.4 / Java 21**. It is not a chatbot wrapped in an NPC skin. It uses real Paper entities, inventory, recipes, blocks, movement physics and world state.

## Architecture

1. **Perception:** bounded observations of health, hunger, inventory, equipment, nearby entities, weather, time, biome, light, water and loaded terrain.
2. **Needs and safety:** health, food, hostile mobs, creepers, water rescue, shelter and sleep take priority over optional goals.
3. **Strategic planning:** compares useful projects such as tools, food, shelter, fuel, iron, exploration and construction. It is not locked to a single linear progression.
4. **Task execution:** survival, mining, hunting, navigation, shelter and building controllers perform actual Bukkit/Paper actions.
5. **Tactical movement:** risk-aware path selection, failed-node memory, stuck detection, movement intent and recovery use normal server physics.
6. **Learning and memory:** bounded policy weights, replay samples, failed routes, danger zones, mining cooldowns, player relationships and lessons persist across restarts.

## What changed in 1.0.0

- Removed the embedded DPP-GPT 260M model and the Linux/Windows llama.cpp native runtimes. They accounted for most of the previous ~178 MB JAR but only suggested high-level goals; they did not execute Minecraft actions.
- Reduced the learned survival policy from 6,000/1,024 hidden units (~30.8 MB of weights) to 512/128 (~0.8 MB), cutting its weight storage and dense inference work by about 39x. The old oversized policy is reset once; replay and agent memories remain.
- Removed model extraction, native process startup, loopback HTTP inference and the background inference queue.
- Made the in-process Minecraft-aware planners authoritative for strategic decisions. No language-model output can cancel a verified task or bypass safety checks.
- Chat uses the local intent, memory and personality system. It does not pretend that template-based dialogue is a general-purpose language model.
- The build rejects oversized JARs and accidental reintroduction of embedded model/runtime assets. The Paper smoke test also verifies that the learned policy file stays below 1 MiB.

## Gameplay systems

- Fake ServerPlayer registered with Paper's player list.
- Safe world-spawn appearance and respawn.
- Survival priorities: food, health, shelter, sleep and combat retreat.
- Resource gathering, tool progression, crafting and mining.
- Exploration with bounded scans and route-failure memory.
- Navigation with route-risk scoring and stuck recovery.
- Hunting, farming checks, rain shelter and water rescue.
- Construction through a checked blueprint executor.
- Player dialogue, relationship memory, practical chat orders and permission checks.
- Persistent inventory, compact memory, learned policy state and cooldowns.

## Limitations

This is a model-free autonomous game agent, not human-level general intelligence. Its decisions are bounded by implemented behaviors and available Paper actions. It does not yet understand arbitrary natural language, invent unrestricted building designs, or operate every Minecraft GUI and redstone contraption.

CI verifies compilation and selected Paper smoke scenarios. It does not prove that every world seed, structure, combat encounter or long-running survival session works perfectly. Real server testing remains necessary.

## Installation

1. Use Paper 1.21.4 and Java 21.
2. Put `Igrok-1.0.0.jar` in `plugins/`.
3. Start the server once and review `plugins/Igrok/config.yml`.
4. Restart after changing startup/world-height settings.

No model download, Python installation or native runtime extraction is required.

## Build

```bash
gradle clean build
```
