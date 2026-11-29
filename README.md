# Igrok 0.9.109

### Minecraft-specialized neural strategy (0.9.109)

Added a compact contextual policy trained from real in-game outcomes. It preserves the existing 30 MB survival network, 512 tactical profiles and embedded dialogue model.

- 72 Minecraft inputs: hunger, inventory, resources, tool tiers, workstations, construction requirements, skills, health, nearby mobs/animals, biome, dimension, light, weather, water and height.
- Three learned output heads: 26 progression/project phases, 8 strategic goals and 5 resource types.
- Mining, movement, hunting and progression successes reinforce the selected project/goal/resource. Stalls and failed searches penalize the current choice.
- The neural policy only adjusts ranking among already-valid planner candidates. Emergency survival checks, recipes, protection events, navigation validation and hard safety restrictions remain authoritative.
- A compressed, versioned policy snapshot is saved with agent state. The existing brain.bin and 512-profile learning are preserved.

This is a Minecraft-specific online policy, not a pre-trained human-level Minecraft model. It learns preferences from this server's outcomes; the controllers execute concrete actions.

### Автономность и восстановление задач (0.9.109)
- Новая защита активной добычи, охоты и разведки от ложного перехода в IDLE, когда планировщик предлагает крафт из инвентаря.
- Дождевое укрытие больше не может бесконечно удерживать управление: если маршрут не даёт движения 8 секунд, управление возвращается основному ИИ.
- CI проверяет арбитраж активной задачи и watchdog укрытия; предел JAR поднят до 400 MiB без искусственного увеличения расхода памяти.

- Запрошенная добыча больше не считается прогрессом сама по себе: для удержания цели MINE нужен найденный блок или фактическое продвижение добычи.
- После пустого поиска сбрасывается устаревшее стратегическое решение, начисляется отрицательная обратная связь и задаётся пауза перед повторным поиском этого ресурса.
- При поиске дерева стволы теперь обнаруживаются сквозь листву и в более высокой полосе обзора; для руд и остальных блоков правила видимости не ослабляются.
- Разведка использует резервные точки по фиксированным направлениям. После неудачного пути бот запоминает точку и проверяет другую, не загружая новые чанки.
- Self-test проверяет сценарий «запрос добычи есть, блока и прогресса нет».
- После неудачного автономного поиска ресурса его повторная добыча блокируется на время cooldown и для предложений большой языковой модели: вместо повторного MINE выбирается EXPLORE.
- При пустом поиске задержка выбора точки разведки сбрасывается, навигатор останавливается и сразу ищется новый безопасный маршрут. Ручные команды игрока не блокируются этим cooldown.
- Паузы после неудачного поиска древесины, камня и руд сохраняются в `agent-state.yml` и не исчезают после перезапуска.
- Диалоговые запросы получают приоритет перед ожидающими игровыми решениями в одной ограниченной очереди; число фоновых потоков остаётся равным одному по умолчанию.
- Paper CI дополнительно воспроизводит пустой поиск древесины и требует реального перемещения бота в разведку, а не только выбора цели EXPLORE.
- Для диалога сокращены размер игрового контекста и максимальная длина ответа, чтобы уменьшить вероятность таймаута CPU-модели. При недоступности модели резервный ответ остаётся активным.

В сети принятия решений уже 6 000 + 1 024 скрытых нейрона, а 512 тактических профилей составлены из 8 целей, 8 тактик маршрута и 8 профилей риска. Эта версия исправляет связь обучения с реальными действиями, а не добавляет неиспользуемые веса ради большего размера JAR.

Paper 1.21.4 server-side player agent (Java 21). Igrok is a lightweight autonomous survival agent built around a fake server-side Player, collision-aware pathfinding with learned obstacle avoidance and jump planning, utility-based goals, associative cognition and compact persistent memory.

### Embedded local Minecraft AI (0.9.109)

**No Ollama, Python, model download, or separate AI installation is required.** Put the single `Igrok-0.9.109.jar` into the Paper 1.21.4 `plugins` folder and start the server. On Windows x64 and Linux x64, Igrok automatically extracts the model and matching CPU runtime to `plugins/Igrok/embedded-ai/`, starts the local inference process on `127.0.0.1`, waits for it to become ready, and runs a short self-test. This startup work is asynchronous and does not block the Paper tick thread.

The JAR contains:
- DPP-GPT V2.15 Pro 260M, Q3_K_M, Russian/English/French, 259M parameters and 4096-token context. The quantized weight file is about 130 MB. The model card describes 11.8 billion pre-training tokens and more than 16.5 million instruction-tuning tokens.
- llama.cpp b12835 CPU runtime archives for Windows x64 and Linux x64.
- Minecraft-focused Russian instructions, a compact reference pack, and the live context assembled from Paper: visible blocks/entities, the bot's inventory and health, server recipes, current goals, skills, personality and remembered conversations.

The model is compactly quantized to keep the complete cross-platform JAR below 200 MB. It is a general multilingual dialogue model, **not a model trained exclusively on Minecraft**. Minecraft specialization comes from the embedded instructions and reference knowledge plus the actual server state/recipe data. It can make mistakes, and the 260M model is not a human-level Minecraft player. In 0.9.83 the same embedded model is no longer limited to chat: at a configurable interval it receives a bounded snapshot of the bot's current position, nearby visible blocks/entities, health, hunger, inventory, skills, active task, crafting needs and recent lessons, then chooses a strategic gameplay goal (`MINE`, `EXPLORE`, `HUNT`, `SLEEP` or `IDLE`) and a mining resource where relevant. The chosen goal is passed into the real survival controllers, which execute movement, mining, combat, crafting and building using Minecraft physics and server recipes. Hard survival checks and player-issued follow/stop orders take priority over the model; malformed or unavailable model output falls back to the local learned policy. This is a hybrid neural-led agent, not direct neural control of every movement tick and not online fine-tuning of the large language model's weights. Its ongoing development comes from persistent experiences, saved failed routes/death lessons, skill progression and the small reward-trained policy network. If the native runtime or model fails to start, the plugin logs the reason and uses the policy fallback. It does not erase or replace `brain.bin`, `memory.dat`, `skills.yml` or the agent state.

Inference runs locally on CPU, uses a configurable small thread count, and listens only on loopback. No cloud AI endpoint is contacted. The first startup extracts the embedded assets once; subsequent starts reuse the verified files.

Configure under `local-mind` in `plugins/Igrok/config.yml`. Set `enabled: false` to disable model dialogue and neural-led strategic decisions; the learned local policy remains as a fallback.

Third-party notices and license texts for the model and llama.cpp are packaged in the JAR under `embedded-ai/licenses/`. The runtime downloads are pinned to checksums in `.github/scripts/download-embedded-ai.py`.

# Autonomous survival and neural-led strategic loop

- Chooses between collecting resources, exploring, hunting for food, sleeping, fighting nearby hostiles, following a player or resting.
- Uses its own inventory: picks up nearby item drops and experience, eats suitable food, selects tools from the full inventory and equips better armor when available.
- Crafts useful items using recipes registered by the running server: planks, sticks, crafting tables, tools, swords, shields, doors, bread, torches, furnaces, chests and beds when ingredients and a suitable work area are available.
- Places and uses a furnace to smelt raw meat, fish, potatoes and supported ores; collects output and supplies fuel from coal, charcoal or surplus planks.
- Finds nearby chests, creates one when possible, and stores surplus wood, stone, ores and selected farming supplies while retaining working materials in its personal inventory.
- Harvests mature nearby wheat, carrots, potatoes and beetroot, then replants only when it already has the appropriate seed or crop item.
- Tends existing farms: when no mature crop is ready, it can plant an empty space above existing farmland or soul sand using seeds already in its inventory. It never creates farmland, clears terrain or loads new chunks for farming; the low-frequency scan is configurable.
- Looks for a bed at night and sleeps when one is available. If it has enough materials, it plans and builds one compact shelter from its own inventory. The builder checks the full material bill first and consumes one item for every block placed.
- Avoids searching or building through unloaded chunks. Creepers within a larger danger radius trigger retreat rather than closing into melee range.

## Minecraft knowledge, crafting and block interaction (0.9.97)

- The embedded model receives a larger Minecraft knowledge branch covering survival progression, tool tiers, ore-mining requirements, crafting-table versus personal-inventory recipes, furnaces, blast furnaces, smokers, stonecutters, smithing, anvils, brewing, farms, redstone, combat, building and dimensions.
- Recipe information is read from the live Paper recipe registry, including server/datapack registrations. The index counts recipe families and stations; exact output queries resolve ingredient amounts, alternatives such as any plank type, and the required station from the registered recipe instead of guessing.
- Russian material aliases now cover more tool tiers, weapons, armor and workstation items so questions such as 'алмазная кирка' can resolve to the matching Material and recipe.
- Block perception includes a wider set of interactive blocks, redstone components, crops, containers, stations, rails and utility blocks. Observations include live block state where available, such as crop growth, open/closed state, power state and facing.
- Supported actions are described separately from knowledge-only mechanics. Igrok can mine and place blocks through player events, open ordinary wooden doors/trapdoors/gates while pathfinding, use accessible chests/barrels, craft registered shaped/shapeless recipes and operate its supported furnace workflows. Protection events remain authoritative.
- Knowledge about an anvil, enchanting table, brewing stand, stonecutter, grindstone or complex redstone component does not imply automatic control of every inventory UI or mechanism. The model is told which interactions are currently supported and must not invent capabilities.
- The existing saved memory, skills, learned routes, reward-policy weights and bot state files are retained. The knowledge pack is expanded in the JAR; no memory wipe or external data download is required.
## Contextual tactical neural policy (0.9.97)

- The strategic policy is now paired with a second compact contextual neural head containing **512 distinct behavior variants**: 8 high-level goals × 8 route tactics × 8 risk profiles.
- Route tactics include fastest path, safe ground, wide scouting, cave-system approaches, resource-edge scouting, high-ground scouting, known corridors and unseen-territory exploration.
- Risk profiles include cautious, balanced, adventurous, health-first, food-conserving, tool-conserving, night-safe and opportunistic behavior. Critical survival checks remain hard rules and cannot be overridden by this layer.
- Each candidate is scored from a 48-feature summary of health, danger, hunger, air, water, tools, weapons, armor, inventory pressure, dimension, biome, weather, light and nearby entities. The selected variant also receives a small learned contextual score.
- Success and failure feedback train the selected 512-way policy head. Its compact weights, reward baselines and per-variant trial counts are compressed into the existing `agent-state.yml`; the old `brain.bin` format and learned strategic weights are preserved.
- The large embedded language model remains responsible for strategic goal proposals. It receives the current tactical strategy and more explicit multi-step planning guidance; route selection and risk handling are verified by the deterministic controllers.
- Startup runs a policy self-test that verifies all 512 goal/route/risk combinations are unique and that a rewarded choice changes the learned output. Linux and Windows Paper smoke tests require the self-test to pass.

## Self-learning and performance safeguards (0.9.97)

- Real action outcomes now enter a bounded replay buffer of up to 24 examples. Repeated observations of the same state are merged, and stronger success/failure feedback is selected before generic teacher examples.
- The replay buffer is serialized into the existing `agent-state.yml` and restored on restart. The neural architecture, `brain.bin` format and existing learned weights remain unchanged.
- Saving state no longer triggers an extra full back-propagation pass on the server thread. Untrained examples are saved and remain queued for the next permitted learning interval.
- Non-finite inputs and neural weights are rejected; invalid model files are backed up before a fresh policy is created. The plugin runs a bounded replay/persistence self-test at startup.
- Goal perception now counts inventory materials in one pass and nearby mobs/animals in one entity scan, reducing repeated Bukkit lookups. The rule-based survival layer remains authoritative over learned preferences.

## Branching development and self-model

- Development is split into independent branches: survival, exploration, craft, construction, combat, social play and fishing. Every branch is available from the start; none requires completing the others.
- Experience is earned through successful in-world actions such as mining, building, moving through new areas, farming, chatting, combat and cooking. Extra branches grow only when the bot actually performs the corresponding activity.
- The preferred branch emerges from the bot's accumulated experience. It influences autonomous priorities, so different histories can produce different choices.
- At higher development stages the planner gradually shifts from resource grinding toward self-chosen exploration, optional projects and ordinary downtime. Critical survival and immediate danger still take priority.
- "Self-awareness" is an algorithmic self-model: a compact summary of strengths, preferences and lessons from previous actions. It is not sentience or human-level consciousness.

## Decision diversity and performance

- Strategic choices keep a short novelty history. When several useful options are close, the agent temporarily avoids repeating the same activity and rotates between exploration, resource gathering, crafting and optional projects.
- The novelty penalty is bounded and cannot override urgent food/safety decisions or a clearly better task.
- The neural decision cache is keyed by the complete feature snapshot, so a prediction for an earlier location/health/inventory state is never reused for an unrelated state. Reward feedback stores the exact feature snapshot of the selected goal; one back-propagation pass is allowed per 15-second window.
- Expensive inventory and blueprint scans are reused for up to two seconds. Critical hunger bypasses the cache, and combat/navigation continue on their own faster loop.

## Decision and cognition

- The goal planner compares risk, food and material needs, curiosity, personality and active tasks.
- The goal planner now supplies real positive training targets for hunger-driven hunting and night-time rest, rather than teaching the policy network that these actions are always wrong. Successful hunting, mining jobs and completed exploration waypoints provide additional outcome feedback.
- Critical survival decisions can interrupt voluntary activities. Player orders are proposals, not commands that override the bot's own survival.
- The associative cognitive network links language concepts and intentions and learns weighted associations from observed interactions.
- Dialogue memory uses shared word IDs, phrase IDs and a sparse transition matrix.

This is a hybrid agent. The embedded language model now participates in high-level gameplay choices as well as dialogue; the learned local policy and hard survival rules remain fallback and safety layers. It is not human-level intelligence or consciousness.

## Persistence and performance

- Player profiles are capped at 50; up to 24 recent phrase references are kept per profile.
- Compact memory and cognitive weights load once and save every five minutes only when changed.
- Inventory, equipment, food, health, XP and player position/task state are persisted separately. Inventory is saved every five minutes and on normal shutdown.
- An unfinished construction is restored after restart or death. Its compact footprint and placement radius are reloaded asynchronously, with bounded retries; it never synchronously forces a large area of terrain to load.
- Scans for furnaces, chests, crops, beds and crafting are throttled; pathfinding is bounded and only reads already-loaded chunks.

## Player appearance and safe movement

- The fake player receives a two-chunk client view distance in the ServerPlayer constructor, before PlayerList registers it and creates chunk tickets.
- Navigation supplies a movement intent while the fake player applies acceleration and braking once per server tick; vanilla knockback is preserved and head/body turning remains independently smoothed.
- The same restricted ClientInformation is used by the fake packet listener and the PlayerList login cookie. Post-registration Bukkit limits are a second guard, not the primary restriction.
- An optional signed Mojang skin can be selected with skin-owner in config.yml. Lookup is asynchronous and has a five-second startup fallback; a slow skin service never blocks server startup.
- Pathfinding only examines already-loaded chunks, revalidates waypoints before movement, rejects common damaging blocks and checks combat sidesteps against safe ground.
- On initial startup and every death respawn, Igrok first tries the exact configured world-spawn position, then searches outward up to 32 blocks using the no-leaves motion-blocking height map. It checks only already-loaded chunks and never loads extra terrain for this search.
- Safe full solid spawn platforms are accepted even when made from glass or other non-occluding blocks. Leaves, logs, fences, walls, stairs, slabs, doors, trapdoors, panes, bars, liquids and hazardous blocks are rejected.
- A startup self-test checks the support-material policy; [IgrokAI] SPAWN_SURFACE_OK records the selected offset and support block. Failure logs the world-spawn Y and actual top block instead of silently hiding the reason.

## Chat and interaction

- Igrok replies when addressed by its configured name or Игрок.
- Ordinary chat can start naturally when only one non-spectator player is within the listening radius; the same player can continue the conversation for the configured session window without repeating the bot name.
- When several players are nearby, Igrok does not intrude on their conversation unless directly addressed or already in a conversation with that player.
- Player requests are expressed in ordinary chat; the bot may accept or refuse them.
- Igrok does not greet players first, request items, invite anyone to explore or suggest joint activities. He keeps pursuing his own survival, crafting, resource and exploration goals.
- Routine activity narration is disabled: Igrok does not announce mining progress, travel, combat status, or construction progress/completion in public chat. Direct replies to a player-initiated conversation or interaction remain enabled and are sent only to that player.
- Conversation begins when a player addresses Igrok or starts ordinary chat with him. Gift pickup can trigger a brief thank-you because the player initiated that interaction.
- Player gifts are recognized when Igrok actually picks up an item thrown by that player. Gift events, conversations and negative actions change the persistent per-player relationship record.
- There is no ambient unsolicited speech or invitation scheduler. Social memory and trust still change through player conversations and gifts.
- No slash-command interface is required.
- TNT and ignition remain forbidden.

## Notes

The plugin is compiled against Paper 1.21.4. Version 0.9.51 preserves an active construction across death and respawn, saves the last bot location before replacement, and resumes near a safe saved position with a world-spawn fallback. Version 0.9.50 also strengthened independent goal continuity, removed chat-driven interruption of autonomous work, reset temporary orders on restart, and hardened sleep/build recovery. A successful CI build verifies source compilation and artifact packaging, but actual movement, crop interaction, furnace behavior and protection-plugin compatibility must still be tested on the target live server.

Unexpected runtime failures in chat, the brain and construction are isolated: a failed construction step cancels that build, a failed brain tick pauses and retries instead of cancelling the scheduler, and duplicate stack traces are rate-limited. Chat input is length-limited before parsing. These safeguards prevent cascading errors; they do not repair invalid chunk data already stored in a world region file.

Igrok is explicitly placed in Survival mode and is never an operator. It starts with an empty inventory, 20 health, 20 food and normal saturation; saved inventory and vitals are restored across restarts. Vanilla item entities handle pickup, so the bot no longer vacuums items from four blocks away. Mining, farming, container access and building are limited to ordinary player reach and line of sight; building walks to a legal standing position and respects BlockPlaceEvent cancellation. Death uses vanilla inventory and experience loss before automatic respawn.

Chat messages are coalesced and duplicate text is ignored for one minute, except valid answers to a recent bot question. Unrelated chat cannot replace a pending message addressed to Igrok. Responses are intentionally delayed by a configurable 20–30 seconds after the last queued message. The autonomous planner runs at 10 Hz while the Minecraft player entity continues to receive normal server physics ticks. Crafting, farming, furnace, storage and bed scans run less frequently; A* has a smaller node budget and mining search radius.

The fake-player architecture is adapted from https://github.com/skylhcss/my-bot-mod, distributed under MIT; see UPSTREAM-LICENSE.


Dialogue parsing recognizes Russian and English words with Unicode-aware tokenization, uses sentence-level question detection instead of treating every occurrence of "what/how" as a question, and distinguishes imperative forms from ordinary conversation. Repeated identical answers are varied without forcing a question at the end of every reply. Interaction and attack reactions are rate-limited; cancelled server events do not affect memory or trust.

The Russian question detector uses Unicode-safe word boundaries. Standalone negation words are separated from ordinary phrases such as "без проблем", so casual positive wording does not suppress an otherwise valid action request.

Wood and nature recognition also covers common Russian forms such as дерево, деревья, деревянный, древесина and доски.

Repeated identical dialogue replies are replaced with a distinct non-question response, rather than repeating the same question with an added sentence. Chat events cancelled by other plugins are ignored.

## Independent life routines (0.9.46)

- During overworld storms Igrok searches only already-loaded chunks for a safe position under a roof, then temporarily pauses its current voluntary route and resumes it when the storm ends. The scan radius and interval are bounded in config.
- Gifts add experience to the social/cooperation development branch. The existing independent skill branches remain optional and continue to grow from actual in-world actions.


## Social and weather bug fixes (0.9.47)

- Public chat from nearby players is no longer automatically treated as addressed to Igrok. Players can talk to the bot by name; short follow-ups and explicit answers to a pending invitation remain supported.
- Invitation answers are matched against the active invitation even when the player is outside the normal chat range. Negative wording takes precedence over a preceding casual "да".
- A food invitation no longer increases trust or social skill before the food is actually received; gift pickup records the real interaction.
- Gift attribution uses the dropped item's thrower UUID and no longer rejects a genuine gift just because the giver walked away before pickup.
- When rain stops or the rain-shelter routine is disabled, it releases the navigator so the autonomous planner regains full movement control.

## Companion dialogue and ordinary chat (0.9.48)

- The existing parser, associative cognitive network, stable personality, social reputation and compact conversation memory remain the core of the bot's mind; the new dialogue layer is integrated with them rather than replacing them.
- Players can speak naturally in the normal Minecraft chat. No slash commands, dialogue wheel, special prefix or external model service is required.
- The conversation layer understands additional personal topics: home and shelter, rest and sleep, hunger, danger and fear, gifts, trust and friendship, remembered conversations, plans, interests and skill development.
- Replies use the bot's current survival state and nearby world conditions where applicable. For example, answers about hunger use its actual food level and inventory; answers about danger inspect nearby hostile mobs.
- Conversation wording is newly written for Igrok. The social interaction categories are reimplemented independently; Borya's source code, assets and dialogue lines are not copied.
- This remains an adaptive algorithmic dialogue system, not a pretrained language model or human consciousness.


## Independent goals and player requests (0.9.49)

- Igrok no longer initiates greetings, asks for food, invites players to explore or proposes doing things together. It spends its time on its own survival and development goals.
- Players can still start ordinary chat or make a request in chat. Igrok evaluates requests against current danger, construction, its active goal, personality and its relationship with the player; it may accept or refuse.
- Even requests to gather wood or stone are no longer automatically accepted. Immediate danger and an active construction cannot be interrupted by a normal request.
- Social memory and gift recognition remain. A brief thank-you is sent only after Igrok actually receives a player-thrown item.


## Autonomy and stability improvements (0.9.50)

- Addressing Igrok in chat no longer makes him walk away from his work or cancel a construction. He answers through chat and keeps the current goal.
- A restart discards temporary player orders and stale navigation targets. Skills, memory, personality and learned danger lessons remain; the planner selects a fresh goal after startup.
- Communication experience is awarded only after the message passes cooldown and duplicate checks, preventing rapid chat spam from farming social skills.
- The resource planner counts Nether stems, hyphae and bamboo blocks as wood, so agents in those biomes can progress with the materials they actually have.

- Version 0.9.50 also caps communication-skill gains to one award per player per 30 seconds; the planner recognises Overworld logs, Nether stems/hyphae and bamboo blocks as wood.


## Death and construction recovery (0.9.51)

- If Igrok dies while building, the plugin saves the current block cursor and world position before replacing the fake player. The builder task is not cancelled; it waits for the respawned player and rebinds its navigator.
- In version 0.9.83 automatic respawn always returns to the configured vanilla world-spawn area and finds a safe surface above ground. The previous death location is retained for memory and learning, not reused as the next spawn point.
- Builder recovery uses a 60-second wall-clock timeout so low build speeds, chunk loading and server lag do not consume the retry window too quickly.


## Расширенная нейросеть (0.9.64)

Встроенная сеть 64-448-256-8: 64 контекстных признака, 448 нейронов первого скрытого слоя, 256 второго и 8 оценок целей. 145 408 обучаемых float32-весов занимают 581 632 байта (около 568 KiB), плюс смещения. В прямом проходе активируются оба скрытых слоя; сеть оценивает цели, а `GoalPlanner` смешивает её результат с безопасными правилами. Обучение сочетает ограниченное подражание безопасным оценкам планировщика и онлайн-обратное распространение ошибки по реальным последствиям: измеримый прогресс даёт положительную обратную связь, застревание и гибель — отрицательную. Обратная связь относится к фактически выбранной цели после правил выживания и автономного планировщика. Влияние сети постепенно растёт после 200 обновлений и ограничено 15%; абсолютные правила выживания всегда выше неё. Снимок модели сжимается и сохраняется в `agent-state.yml`. Это обучаемая локальная политика выбора целей, а не предобученная универсальная языковая модель; качество будет расти постепенно и зависит от наблюдаемого опыта.
