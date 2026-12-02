package ru.soscreate.igrok;

import org.bukkit.Bukkit;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Monster;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityBreedEvent;
import org.bukkit.event.inventory.FurnaceExtractEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.server.ServerLoadEvent;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import org.bukkit.configuration.file.YamlConfiguration;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.List;
import java.util.Set;
import java.util.LinkedHashSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import com.destroystokyo.paper.profile.ProfileProperty;

public final class IgrokPlugin extends JavaPlugin implements Listener {
    private FakePlayerController controller;
    private ChatDialogue dialogue;
    private SocialLife socialLife;
    private HouseBuilder houseBuilder;
    private AgentBrain brain;
    private AgentMemory memory;
    private AgentSkillBook skills;
    private CognitiveNetwork cognition;
    private LocalMinecraftMind localMind;
    private ChunkAreaManager chunkAreaManager;
    private BukkitTask respawnTask;
    private BukkitTask respawnWatchdogTask;
    private boolean spawnPending;
    private boolean hasEverSpawned;
    private boolean startupComplete;
    private boolean initialSpawnScheduled;
    private BukkitTask initialSpawnRetryTask;
    private long nextRespawnAttemptAtMillis;
    private BukkitTask respawnSmokeTestTask;
    private boolean respawnSmokeTestStarted;
    private BukkitTask miningSmokeTestTask;
    private boolean miningSmokeTestStarted;
    private BukkitTask explorationSmokeTestTask;
    private boolean explorationSmokeTestStarted;
    private BukkitTask routeSegmentSmokeTestTask;
    private boolean routeSegmentSmokeTestStarted;
    private BukkitTask gapJumpSmokeTestTask;
    private boolean gapJumpSmokeTestStarted;
    private BukkitTask decorationSmokeTestTask;
    private boolean decorationSmokeTestStarted;
    private BukkitTask brainTask;
    private BukkitTask memorySaveTask;
    private BukkitTask stateSaveTask;
    private BukkitTask cognitionSaveTask;
    private BukkitTask inventorySaveTask;
    private BukkitTask skinFallbackTask;
    private File stateFile;
    private YamlConfiguration stateData;
    // Access-ordered and capped so UUIDs from players who left cannot accumulate forever.
    private final Map<UUID, Long> lastExplorationObservation =
            new java.util.LinkedHashMap<>(64, 0.75F, true);
    private final Map<String, Long> runtimeErrorLogTimes = new ConcurrentHashMap<>();
    // Recent block placements are remembered so obstacle recovery never deliberately
    // mines structures placed by players during the tracked server lifetime.
    private final Set<String> playerPlacedBlockKeys = new LinkedHashSet<>();
    private static final int MAX_TRACKED_PLAYER_BLOCKS = 50_000;
    private final Object persistentSaveLock = new Object();
    private boolean persistentSaveInProgress;
    private String pendingPersistentSnapshot;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        getConfig().addDefault("world-height.enabled", true);
        getConfig().addDefault("world-height.world", "world");
        getConfig().addDefault("world-height.min-y", -176);
        getConfig().addDefault("world-height.height", 496);
        getConfig().addDefault("world-height.logical-height", 384);
        getConfig().addDefault("chunks.enabled", false);
        getConfig().addDefault("chunks.player-view-distance", 5);
        getConfig().addDefault("chunks.view-radius", 8);
        getConfig().addDefault("chunks.active-radius", 1);
        getConfig().addDefault("chunks.scout-cache", 24);
        getConfig().addDefault("chunks.max-async-loads", 2);
        getConfig().addDefault("building.max-decorative-projects", 8);
        getConfig().addDefault("ai.enabled", true);
        getConfig().addDefault("ai.download-model", true);
        getConfig().addDefault("ai.model-file", "models/qwen2.5-1.5b-instruct-q3_k_m.gguf");
        getConfig().addDefault("ai.cpu-threads", 2);
        getConfig().addDefault("ai.context-size", 2048);
        getConfig().addDefault("ai.strategic-planning-interval-ticks", 2400);
        getConfig().options().copyDefaults(true);
        // Migrate only the previous stock defaults; preserve explicit owner tuning.
        if (getConfig().getInt("brain.mining.blocks-per-order", 4) == 4)
            getConfig().set("brain.mining.blocks-per-order", 12);
        if (getConfig().getInt("brain.mining.prospecting.max-tunnels-per-order", 3) == 3)
            getConfig().set("brain.mining.prospecting.max-tunnels-per-order", 2);
        if (getConfig().getInt("brain.mining.prospecting.max-blocks-per-order", 24) == 24)
            getConfig().set("brain.mining.prospecting.max-blocks-per-order", 96);
        if (getConfig().getInt("brain.mining.prospecting.max-steps-per-tunnel", 8) == 8)
            getConfig().set("brain.mining.prospecting.max-steps-per-tunnel", 48);
        if (!getConfig().contains("brain.mining.prospecting.max-blocks-per-tunnel"))
            getConfig().set("brain.mining.prospecting.max-blocks-per-tunnel", 96);
        if (getConfig().getInt("building.max-decorative-projects", 6) == 6
                || getConfig().getInt("building.max-decorative-projects", 8) == 8)
            getConfig().set("building.max-decorative-projects", 16);
        if (getConfig().getInt("ai.cpu-threads", 1) == 1)
            getConfig().set("ai.cpu-threads", 2);
        if (getConfig().getInt("ai.strategic-planning-interval-ticks", 12000) == 12000)
            getConfig().set("ai.strategic-planning-interval-ticks", 2400);
        // Apply the existing expanded Overworld bounds at STARTUP, before Paper
        // constructs chunks from region files.
        saveConfig();
        if (!spawnSurfacePolicySelfTest()) {
            throw new IllegalStateException("Igrok spawn-surface policy self-test failed");
        }
        getLogger().info("[IgrokAI] SPAWN_SURFACE_POLICY_SELF_TEST_OK");
        if(!MinecraftPolicyNetwork.selfTest())throw new IllegalStateException("Igrok Minecraft policy self-test failed");
        getLogger().info("[IgrokAI] MINECRAFT_POLICY_SELF_TEST_OK inputs=72 hidden=128x64 heads=26+8+5");
        new ExpandedWorldHeight(this).register();
        stateFile = new File(getDataFolder(), "agent-state.yml");
        stateData = YamlConfiguration.loadConfiguration(stateFile);
        playerPlacedBlockKeys.clear();
        playerPlacedBlockKeys.addAll(stateData.getStringList("safety.player-placed-blocks"));
        while (playerPlacedBlockKeys.size() > MAX_TRACKED_PLAYER_BLOCKS) {
            playerPlacedBlockKeys.remove(playerPlacedBlockKeys.iterator().next());
        }
        controller = new FakePlayerController(this);
        chunkAreaManager = new ChunkAreaManager(this, controller);
        houseBuilder = new HouseBuilder(this);
        if (!HouseBuilder.decorationBlueprintSelfTest()) {
            throw new IllegalStateException("Igrok decorative blueprint self-test failed");
        }
        getLogger().info("[IgrokAI] DECORATION_BLUEPRINT_SELF_TEST_OK variants=16 maxProjects=16");
        if (!HouseBuilder.settlementBlueprintSelfTest()) {
            throw new IllegalStateException("Igrok settlement blueprint self-test failed");
        }
        getLogger().info("[IgrokAI] SETTLEMENT_BLUEPRINT_SELF_TEST_OK projects=18");
        memory = new AgentMemory(getDataFolder());
        memory.load();
        if (!AgentMemory.compactionSelfTest()) {
            throw new IllegalStateException("Igrok long-term memory compaction self-test failed");
        }
        getLogger().info("[IgrokAI] MEMORY_COMPACTION_SELF_TEST_OK");
        skills = new AgentSkillBook(new File(getDataFolder(), "skills.yml"));
        skills.load();
        brain = new AgentBrain(this, memory);
        if (!AgentBrain.autonomyArbitrationSelfTest()) {
            throw new IllegalStateException("Igrok autonomy arbitration self-test failed");
        }
        getLogger().info("[IgrokAI] AUTONOMY_ARBITRATION_SELF_TEST_OK");
        if (!WeatherShelterRoutine.stallPolicySelfTest()) {
            throw new IllegalStateException("Igrok rain-shelter route watchdog self-test failed");
        }
        getLogger().info("[IgrokAI] RAIN_SHELTER_WATCHDOG_SELF_TEST_OK timeout-ticks=160");
        if (!SurvivalController.foodNutritionSelfTest()) {
            throw new IllegalStateException("Igrok vanilla food nutrition self-test failed");
        }
        getLogger().info("[IgrokAI] FOOD_NUTRITION_SELF_TEST_OK");
        if (!SurvivalController.miningCooldownPersistenceSelfTest()) {
            throw new IllegalStateException("Igrok mining cooldown persistence self-test failed");
        }
        getLogger().info("[IgrokAI] MINING_COOLDOWN_PERSISTENCE_SELF_TEST_OK");
        cognition = new CognitiveNetwork(new File(new File(getDataFolder(), "memory"), "cognition.yml"));
        if (!cognition.practicalOrderParserSelfTest()) {
            throw new IllegalStateException("Igrok practical-order parser self-test failed");
        }
        getLogger().info("[IgrokAI] PRACTICAL_ORDER_SELF_TEST_OK");
        if (!AgentBrain.resourceTargetRankingSelfTest()) {
            throw new IllegalStateException("Igrok resource target ranking self-test failed");
        }
        getLogger().info("[IgrokAI] RESOURCE_TARGET_RANKING_SELF_TEST_OK");
        if (!AgentBrain.prospectingStaircaseSelfTest()) {
            throw new IllegalStateException("Igrok ore staircase self-test failed");
        }
        getLogger().info("[IgrokAI] PROSPECTING_STAIRCASE_SELF_TEST_OK");
        if (!HouseBuilder.homeSiteSelectionSelfTest()
                || !HouseBuilder.shelterBlueprintSelfTest()) {
            throw new IllegalStateException("Igrok home site/shelter design self-test failed");
        }
        getLogger().info("[IgrokAI] HOME_SITE_SELECTION_SELF_TEST_OK");
        getLogger().info("[IgrokAI] SHELTER_BLUEPRINT_SELF_TEST_OK");
        if (!AlgorithmOrchestrator.selfTest()) {
            throw new IllegalStateException("Igrok algorithm orchestrator self-test failed");
        }
        getLogger().info("[IgrokAI] ALGORITHM_ORCHESTRATOR_SELF_TEST_OK");
        localMind = new LocalMinecraftMind(this);
        localMind.start();
        brain.loadState(stateData);
        if (!MiniBrainNetwork.replayBufferSelfTest()) {
            throw new IllegalStateException("Igrok learning replay self-test failed");
        }
        getLogger().info("[IgrokAI] LEARNING_REPLAY_SELF_TEST_OK");
        if (!BehaviorVariantEngine.selfTest()) {
            throw new IllegalStateException("Igrok 512-variant contextual policy self-test failed");
        }
        getLogger().info("[IgrokAI] BEHAVIOR_512_SELF_TEST_OK variants="
                + BehaviorVariantEngine.VARIANT_COUNT + " policy=8x8x8");
        if (!AgentNavigator.behaviorCostSelfTest()) {
            throw new IllegalStateException("Igrok route/risk A* policy self-test failed");
        }
        getLogger().info("[IgrokAI] ROUTE_RISK_ASTAR_SELF_TEST_OK");
        if (!AgentNavigator.obstacleBreakPolicySelfTest()) {
            throw new IllegalStateException("Igrok obstacle-break safety self-test failed");
        }
        getLogger().info("[IgrokAI] OBSTACLE_BREAK_POLICY_SELF_TEST_OK naturalBlocksOnly=true");
        if (!AgentNavigator.singleGapJumpSelfTest()) {
            throw new IllegalStateException("Igrok single-gap jump planning self-test failed");
        }
        getLogger().info("[IgrokAI] SINGLE_GAP_JUMP_SELF_TEST_OK");
        if (!AgentNavigator.segmentedRouteSelfTest()) {
            throw new IllegalStateException("Igrok segmented route planner self-test failed");
        }
        getLogger().info("[IgrokAI] SEGMENTED_ROUTE_PLANNER_SELF_TEST_OK");
        if (!AgentNavigator.jumpStepArcSelfTest()) {
            throw new IllegalStateException("Igrok one-block jump arc self-test failed");
        }
        getLogger().info("[IgrokAI] JUMP_STEP_ARC_SELF_TEST_OK samples=5 clearance=1.0");
        dialogue = new ChatDialogue(this);
        socialLife = new SocialLife(this);
        Bukkit.getPluginManager().registerEvents(this, this);
        Bukkit.getPluginManager().registerEvents(dialogue, this);
        Bukkit.getPluginManager().registerEvents(socialLife, this);
        brainTask = Bukkit.getScheduler().runTaskTimer(this, () -> runSafely("brain", brain::tick), 2L, 2L);
        memorySaveTask = Bukkit.getScheduler().runTaskTimer(this, () -> runSafely("memory-save", memory::save), 6000L, 6000L);
        stateSaveTask = Bukkit.getScheduler().runTaskTimer(this, () -> runSafely("state-save", this::savePersistentState), 1200L, 1200L);
        cognitionSaveTask = Bukkit.getScheduler().runTaskTimer(this, () -> runSafely("cognition-save", cognition::save), 6000L, 6000L);
        inventorySaveTask = Bukkit.getScheduler().runTaskTimer(this, () -> runSafely("inventory-save", controller::saveInventory), 6000L, 6000L);
        // A fake ServerPlayer does not have a real client lifecycle. Watchdog
        // catches missed death/removal transitions and restores the agent safely.
        respawnWatchdogTask = Bukkit.getScheduler().runTaskTimer(this,
                () -> runSafely("respawn-watchdog", this::checkBotRespawn), 40L, 20L);

        if (getConfig().getBoolean("auto-spawn", true)) {
            getLogger().info("Igrok automatic spawn is armed; waiting for Paper to finish loading worlds.");
        }
        getLogger().info("Igrok " + getDescription().getVersion() + " survival player agent enabled for Paper 1.21.4 (vanilla physics enabled).");
        getLogger().info("[IgrokAI] PLUGIN_ENABLE_COMPLETE enabled=true brainTask=true");
    }

    @Override
    public void onDisable() {
        if (localMind != null) localMind.close();
        if (initialSpawnRetryTask != null) initialSpawnRetryTask.cancel();
        if (respawnTask != null) respawnTask.cancel();
        if (respawnWatchdogTask != null) respawnWatchdogTask.cancel();
        if (respawnSmokeTestTask != null) respawnSmokeTestTask.cancel();
        if (miningSmokeTestTask != null) miningSmokeTestTask.cancel();
        if (explorationSmokeTestTask != null) explorationSmokeTestTask.cancel();
        if (routeSegmentSmokeTestTask != null) routeSegmentSmokeTestTask.cancel();
        if (gapJumpSmokeTestTask != null) gapJumpSmokeTestTask.cancel();
        if (decorationSmokeTestTask != null) decorationSmokeTestTask.cancel();
        if (chunkAreaManager != null) chunkAreaManager.stop();
        if (skinFallbackTask != null) skinFallbackTask.cancel();
        if (dialogue != null) dialogue.shutdown();
        if (brainTask != null) brainTask.cancel();
        if (stateSaveTask != null) stateSaveTask.cancel();
        if (cognitionSaveTask != null) cognitionSaveTask.cancel();
        if (inventorySaveTask != null) inventorySaveTask.cancel();
        if (controller != null) controller.saveInventory();
        savePersistentState();
        if (memorySaveTask != null) memorySaveTask.cancel();
        if (houseBuilder != null) houseBuilder.cancel(false);
        if (memory != null) memory.save();
        if (skills != null) skills.save();
        if (cognition != null) cognition.save();
        if (!AsyncFileWriter.awaitIdle(20, TimeUnit.SECONDS)) {
            getLogger().warning("[Igrok] Некоторые фоновые сохранения не успели завершиться за 20 секунд.");
        }
        // Do not disconnect the embedded ServerPlayer from onDisable().
        // Paper 1.21.4 disables plugins before PlayerList.removeAll() during
        // server shutdown, while Bukkit.isStopping() may still be false here.
        // Calling controller.remove() retires the entity scheduler once, then
        // Paper retires it again and aborts shutdown with "Already retired".
        // Inventory and plugin state were saved above; Paper owns player teardown.
    }


    /**
     * STARTUP plugins are enabled before Bukkit has finished constructing worlds.
     * Start the fake player only after Paper has emitted its final startup event.
     * If the configured spawn world is loaded later, onWorldLoad retries scheduling.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onServerStartupComplete(ServerLoadEvent event) {
        if (event.getType() != ServerLoadEvent.LoadType.STARTUP) return;
        startupComplete = true;
        scheduleInitialSpawnWhenWorldReady();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onAdditionalWorldLoad(WorldLoadEvent event) {
        if (startupComplete) scheduleInitialSpawnWhenWorldReady();
    }

    private void scheduleInitialSpawnWhenWorldReady() {
        if (!startupComplete || !isEnabled() || !getConfig().getBoolean("auto-spawn", true)
                || controller == null || controller.isSpawned() || spawnPending || initialSpawnScheduled
                || initialSpawnRetryTask != null) return;

        String configuredWorld = getConfig().getString("spawn-world", "").trim();
        if (!configuredWorld.isBlank() && Bukkit.getWorld(configuredWorld) == null) {
            getLogger().warning("Igrok is waiting for configured spawn-world '" + configuredWorld
                    + "' to load before spawning.");
            return;
        }
        if (configuredWorld.isBlank() && Bukkit.getWorlds().isEmpty()) {
            getLogger().warning("Igrok is waiting for the first world to load before spawning.");
            return;
        }

        initialSpawnScheduled = true;
        getLogger().info("Paper startup is complete; scheduling Igrok spawn after world initialization.");
        Bukkit.getScheduler().runTaskLater(this, () -> {
            initialSpawnScheduled = false;
            if (!isEnabled() || controller == null || controller.isSpawned() || spawnPending) return;
            spawnWithConfiguredSkin();
        }, 1L);
    }

    private void scheduleInitialSpawnRetry(String reason) {
        if (!isEnabled() || !getConfig().getBoolean("auto-spawn", true) || hasEverSpawned
                || initialSpawnRetryTask != null || controller == null || controller.isSpawned()) return;
        getLogger().warning("Igrok could not spawn yet: " + reason + ". Retrying in 10 seconds.");
        initialSpawnRetryTask = Bukkit.getScheduler().runTaskLater(this, () -> {
            initialSpawnRetryTask = null;
            if (!isEnabled() || hasEverSpawned || controller == null || controller.isSpawned()) return;
            finishSpawn();
        }, 200L);
    }

    /**
     * Keeps an unexpected plugin exception from cancelling a repeating Bukkit task.
     * Identical stack traces are logged at most once per component every 30 seconds.
     */
    private void runSafely(String component, Runnable operation) {
        if (!isEnabled()) return;
        try {
            operation.run();
        } catch (RuntimeException error) {
            reportRuntimeError(component, error);
        }
    }

    void reportRuntimeError(String component, RuntimeException error) {
        if (error == null) return;
        long now = System.currentTimeMillis();
        String key = component + ":" + error.getClass().getName();
        long previous = runtimeErrorLogTimes.getOrDefault(key, 0L);
        if (now - previous >= 30_000L) {
            runtimeErrorLogTimes.put(key, now);
            getLogger().log(Level.SEVERE,
                    "[Igrok] Ошибка в модуле '" + component
                            + "'. Повтор этой ошибки будет ограничен; стек ниже нужен для диагностики.",
                    error);
        }
        if (runtimeErrorLogTimes.size() > 128) {
            runtimeErrorLogTimes.entrySet().removeIf(entry -> now - entry.getValue() > 120_000L);
        }
    }

    private void spawnWithConfiguredSkin() {
        String skinOwner = getConfig().getString("skin-owner", "").trim();
        if (skinOwner.isBlank()) {
            controller.setSkinProperties(List.of());
            finishSpawn();
            return;
        }

        final org.bukkit.profile.PlayerProfile lookupProfile;
        try {
            lookupProfile = Bukkit.createProfile(skinOwner);
        } catch (IllegalArgumentException error) {
            getLogger().warning("Invalid skin-owner '" + skinOwner + "'. Using the standard Minecraft skin: "
                    + error.getMessage());
            controller.setSkinProperties(List.of());
            finishSpawn();
            return;
        }

        AtomicBoolean decided = new AtomicBoolean(false);
        // Never hold up server startup waiting for Mojang profile services.
        skinFallbackTask = Bukkit.getScheduler().runTaskLater(this, () -> {
            if (!decided.compareAndSet(false, true)) return;
            getLogger().warning("Skin lookup for '" + skinOwner
                    + "' timed out after 5 seconds; spawning with the standard Minecraft skin.");
            controller.setSkinProperties(List.of());
            finishSpawn();
        }, 100L);

        try {
            lookupProfile.update().whenComplete((updated, error) -> {
                if (!isEnabled()) return;
                Bukkit.getScheduler().runTask(this, () -> {
                    if (!isEnabled() || !decided.compareAndSet(false, true)) return;

                    if (skinFallbackTask != null) {
                        skinFallbackTask.cancel();
                        skinFallbackTask = null;
                    }

                    List<ProfileProperty> textures = List.of();
                    if (error == null
                            && updated instanceof com.destroystokyo.paper.profile.PlayerProfile paperProfile) {
                        textures = paperProfile.getProperties().stream()
                                .filter(property -> "textures".equals(property.getName()))
                                .filter(property -> property.getValue() != null && !property.getValue().isBlank())
                                .filter(property -> property.getSignature() != null
                                        && !property.getSignature().isBlank())
                                .toList();
                    } else if (error != null) {
                        getLogger().warning("Could not resolve skin for '" + skinOwner + "': "
                                + error.getMessage());
                    }
                    if (textures.isEmpty()) {
                        getLogger().warning("No signed Minecraft skin texture found for '" + skinOwner
                                + "'. Using the standard Minecraft skin.");
                    } else {
                        getLogger().info("Loaded signed Minecraft skin texture from '" + skinOwner + "'.");
                    }
                    controller.setSkinProperties(textures);
                    finishSpawn();
                });
            });
        } catch (Throwable error) {
            if (decided.compareAndSet(false, true)) {

                if (skinFallbackTask != null) {
                    skinFallbackTask.cancel();
                    skinFallbackTask = null;
                }
                getLogger().warning("Could not start skin lookup for '" + skinOwner + "': "
                        + error.getMessage() + ". Using the standard Minecraft skin.");
                controller.setSkinProperties(List.of());
                finishSpawn();
            }
        }
    }

    private void finishSpawn() {
        if (controller.isSpawned()) return;
        // Igrok always starts at the same world spawn used for ordinary player respawns.
        // Saved coordinates are retained for memory/history, but never used as a spawn point.
        if (!spawnAtDefaultWorldSpawn()) {
            scheduleInitialSpawnRetry("the configured world respawn point is not available yet");
        }
    }

    /**
     * Loads only the official world-spawn chunk asynchronously. This is a temporary
     * chunk access, not a force-load ticket; no server thread is blocked.
     */
    private void loadSpawnChunk(Location target) {
        if (target == null || target.getWorld() == null || !isEnabled()) return;
        if (spawnPending) return;
        spawnPending = true;
        World world = target.getWorld();
        int chunkX = target.getBlockX() >> 4;
        int chunkZ = target.getBlockZ() >> 4;
        world.getChunkAtAsync(chunkX, chunkZ, true).whenComplete((chunk, error) -> {
            if (!isEnabled()) return;
            Bukkit.getScheduler().runTask(this, () -> {
                spawnPending = false;
                if (!isEnabled() || controller.isSpawned()) return;
                if (error != null || chunk == null) {
                    nextRespawnAttemptAtMillis = System.currentTimeMillis() + 10_000L;
                    getLogger().warning("Could not asynchronously load Igrok spawn chunk at "
                            + chunkX + ", " + chunkZ + ": " + (error == null ? "chunk unavailable" : error.getMessage()));
                    scheduleInitialSpawnRetry("the official world-spawn chunk could not be loaded");
                    return;
                }
                Location safe = findSafeSpawn(target);
                if (safe == null) {
                    org.bukkit.block.Block centerSurface = world.getHighestBlockAt(
                            target.getBlockX(), target.getBlockZ(), HeightMap.MOTION_BLOCKING_NO_LEAVES);
                    getLogger().warning("No safe surface was found within the 32-block search radius of world spawn "
                            + world.getName() + " at " + target.getBlockX() + ", " + target.getBlockZ()
                            + " (spawnY=" + target.getBlockY() + ", topY=" + centerSurface.getY()
                            + ", topBlock=" + centerSurface.getType().name()
                            + ", solid=" + centerSurface.getType().isSolid()
                            + ", occluding=" + centerSurface.getType().isOccluding() + "). "
                            + "Igrok will retry; no blocks were changed.");
                    nextRespawnAttemptAtMillis = System.currentTimeMillis() + 10_000L;
                    scheduleInitialSpawnRetry("no safe surface was found near the official world spawn");
                    return;
                }
                if (!controller.spawn(safe, getConfig().getString("bot-name", "Igrok"))) {
                    nextRespawnAttemptAtMillis = System.currentTimeMillis() + 10_000L;
                    getLogger().severe("Igrok spawn failed after the target chunk was loaded; see the preceding error.");
                    scheduleInitialSpawnRetry("Paper rejected the fake-player registration");
                    return;
                }
                hasEverSpawned = true;
                nextRespawnAttemptAtMillis = 0L;
                getLogger().info("Igrok spawned successfully on the world-spawn surface at "
                        + world.getName() + " " + safe.getBlockX() + " " + safe.getBlockY() + " "
                        + safe.getBlockZ() + (safe.getBlockX() == target.getBlockX()
                            && safe.getBlockZ() == target.getBlockZ()
                            ? " (exact world spawn column)." : " (nearest safe surface beside world spawn)."));
                org.bukkit.block.Block support = world.getBlockAt(
                        safe.getBlockX(), safe.getBlockY() - 1, safe.getBlockZ());
                int offsetX = safe.getBlockX() - target.getBlockX();
                int offsetZ = safe.getBlockZ() - target.getBlockZ();
                getLogger().info("[IgrokAI] SPAWN_SURFACE_OK offset=" + offsetX + "," + offsetZ
                        + " support=" + support.getType().name());
                // A construction paused for combat must be rebound to the new
                // fake-player entity before the general saved-state restore runs.
                houseBuilder.onBotRespawn(controller.bukkitPlayer());
                houseBuilder.resumeSavedState(stateData);
                if (chunkAreaManager != null && getConfig().getBoolean("chunks.enabled", true)) {
                    chunkAreaManager.start();
                }
                startRespawnSmokeTestIfRequested();
            });
        });
    }

    /**
     * CI-only end-to-end lifecycle test: kill the first fake player and require a
     * new ServerPlayer instance to register under the same name after automatic respawn.
     * Disabled on ordinary servers unless the JVM flag is explicitly enabled.
     */
    private void startRespawnSmokeTestIfRequested() {
        if (!Boolean.getBoolean("igrok.test.respawn") || respawnSmokeTestStarted) return;
        Player first = controller == null ? null : controller.bukkitPlayer();
        if (first == null) return;
        respawnSmokeTestStarted = true;
        int originalEntityId = first.getEntityId();
        getLogger().info("[IgrokAI] RESPAWN_SMOKE_TEST_ARMED entity=" + originalEntityId);
        respawnSmokeTestTask = Bukkit.getScheduler().runTaskLater(this, () -> {
            respawnSmokeTestTask = null;
            Player target = controller == null ? null : controller.bukkitPlayer();
            if (target == null || target.getEntityId() != originalEntityId) {
                getLogger().severe("[IgrokAI] RESPAWN_SMOKE_TEST_FAILED: original player vanished before test damage.");
                return;
            }
            target.setInvulnerable(false);
            target.setNoDamageTicks(0);
            target.setLastDamage(0.0);
            // CraftLivingEntity#setHealth(0) calls the NMS death path and fires
            // PlayerDeathEvent. A plain damage() call is not reliable for this
            // socket-free ServerPlayer test double.
            target.setHealth(0.0);
            getLogger().warning("[IgrokAI] RESPAWN_SMOKE_TEST_KILLING entity=" + originalEntityId
                    + " dead=" + target.isDead() + " health=" + target.getHealth());

            final int[] waitedTicks = {0};
            respawnSmokeTestTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
                waitedTicks[0] += 10;
                Player replacement = controller == null ? null : controller.bukkitPlayer();
                if (replacement != null && replacement.isValid() && !replacement.isDead()
                        && replacement.getEntityId() != originalEntityId) {
                    respawnSmokeTestTask.cancel();
                    respawnSmokeTestTask = null;
                    getLogger().info("[IgrokAI] RESPAWN_SMOKE_TEST_OK oldEntity="
                            + originalEntityId + " newEntity=" + replacement.getEntityId());
                    startChatCommandSmokeTestIfRequested(replacement);
                    return;
                }
                if (waitedTicks[0] >= 600) {
                    respawnSmokeTestTask.cancel();
                    respawnSmokeTestTask = null;
                    getLogger().severe("[IgrokAI] RESPAWN_SMOKE_TEST_FAILED: no replacement entity after 30 seconds.");
                }
            }, 10L, 10L);
        }, 40L);
    }

    
    /**
     * CI-only end-to-end order test. It pushes a real Russian owner command through
     * ChatDialogue's queue, permission checks, cognitive parser and AgentBrain task
     * activation before the independent mining movement test starts.
     */
    private void startChatCommandSmokeTestIfRequested(Player bot) {
        if (!Boolean.getBoolean("igrok.test.chat-orders")) {
            startMiningSmokeTestIfRequested(bot);
            return;
        }
        if (bot == null || !bot.isOnline() || dialogue == null || brain == null) {
            getLogger().severe("[IgrokAI] CHAT_COMMAND_PIPELINE_SMOKE_TEST_FAILED: bot/dialogue/brain unavailable.");
            return;
        }

        org.bukkit.permissions.PermissionAttachment attachment = null;
        boolean accepted = false;
        try {
            // The test bot stands in for an authorized owner only inside this CI run.
            // Remove the temporary permission before the ordinary movement test begins.
            brain.stop();
            attachment = bot.addAttachment(this, "igrok.control", true);
            String botName = getConfig().getString("bot-name", "Igrok");
            if (botName == null || botName.isBlank()) botName = "Igrok";

            // Authorized owner orders are processed synchronously by queueMessage().
            // Assert immediately: the regular brain tick may already advance an empty
            // resource search to exploration on the following tick.
            dialogue.submitSyntheticMessageForSmokeTest(bot, botName + " добудь булыжник");
            accepted = brain.hasManualMiningOrderForSmokeTest("stone");
            if (accepted) {
                getLogger().info("[IgrokAI] CHAT_COMMAND_PIPELINE_SMOKE_TEST_OK "
                        + "source=ChatDialogue action=stone goal=MINE permission=igrok.control");
            } else {
                getLogger().severe("[IgrokAI] CHAT_COMMAND_PIPELINE_SMOKE_TEST_FAILED "
                        + "command=добудь_булыжник state=" + brain.state());
            }
        } catch (RuntimeException error) {
            getLogger().severe("[IgrokAI] CHAT_COMMAND_PIPELINE_SMOKE_TEST_FAILED: "
                    + error.getClass().getSimpleName() + ": " + error.getMessage());
        } finally {
            if (attachment != null && bot.isOnline()) bot.removeAttachment(attachment);
        }

        // Continue the rest of the independent movement suite even if this assertion
        // fails; the required success marker still makes the workflow fail correctly.
        startMiningSmokeTestIfRequested(bot);
    }

    /**
     * CI-only real gameplay check: with a basic wooden pickaxe, Igrok must
     * physically break the first block of a branch-mining tunnel and walk into
     * the newly cleared cell. This catches regressions where it only scans while
     * standing still. Disabled on normal servers.
     */
    private void startMiningSmokeTestIfRequested(Player bot) {
        if (!Boolean.getBoolean("igrok.test.mining") || miningSmokeTestStarted) return;
        if (brain == null || bot == null || !bot.isOnline()) return;
        miningSmokeTestStarted = true;

        bot.getInventory().setItem(0, new org.bukkit.inventory.ItemStack(Material.WOODEN_PICKAXE, 1));
        bot.getInventory().setHeldItemSlot(0);
        Location start = bot.getLocation().clone();

        // The smoke world may spawn on a perfectly flat grass surface with no
        // exposed rock within view. Provide a disposable, supported two-block
        // stone face next to the bot so this test verifies actual mining/movement,
        // not an unrelated seed-dependent cliff location.
        int[][] miningDirections = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        int preparedFaces = 0;
        for (int[] direction : miningDirections) {
            int x = start.getBlockX() + direction[0];
            int z = start.getBlockZ() + direction[1];
            if (!start.getWorld().isChunkLoaded(x >> 4, z >> 4)
                    || !start.getWorld().getWorldBorder().isInside(
                            new Location(start.getWorld(), x + 0.5, start.getBlockY(), z + 0.5))) {
                continue;
            }
            org.bukkit.block.Block floor = start.getWorld().getBlockAt(x, start.getBlockY() - 1, z);
            if (!floor.getType().isSolid() || floor.isLiquid()) continue;
            start.getWorld().getBlockAt(x, start.getBlockY(), z).setType(Material.STONE, false);
            start.getWorld().getBlockAt(x, start.getBlockY() + 1, z).setType(Material.STONE, false);
            preparedFaces++;
        }
        if (preparedFaces == 0) {
            getLogger().severe("[IgrokAI] MINING_SMOKE_TEST_FAILED: could not prepare a safe exposed stone face.");
            return;
        }
        getLogger().info("[IgrokAI] MINING_SMOKE_TEST_FIXTURE_OK exposedFaces=" + preparedFaces);

        // Verify player-like vision independently of mining: the exposed face is
        // visible, but an identical stone block directly behind an opaque wall is not.
        int visionX = start.getBlockX() + 1;
        int visionY = start.getBlockY();
        int visionZ = start.getBlockZ();
        if (!start.getWorld().isChunkLoaded((visionX + 1) >> 4, visionZ >> 4)) {
            getLogger().severe("[IgrokAI] VISION_SMOKE_TEST_FAILED: hidden-block test column is not loaded.");
            return;
        }
        org.bukkit.block.Block exposedWall = start.getWorld().getBlockAt(visionX, visionY, visionZ);
        org.bukkit.block.Block exposedUpper = start.getWorld().getBlockAt(visionX, visionY + 1, visionZ);
        org.bukkit.block.Block hiddenBlock = start.getWorld().getBlockAt(visionX + 1, visionY, visionZ);
        exposedWall.setType(Material.STONE, false);
        exposedUpper.setType(Material.STONE, false);
        hiddenBlock.setType(Material.STONE, false);
        boolean seesExposed = BlockPerception.canSee(bot.getEyeLocation(), exposedWall, 4.5);
        boolean seesThroughWall = BlockPerception.canSee(bot.getEyeLocation(), hiddenBlock, 4.5);
        if (!seesExposed || seesThroughWall) {
            getLogger().severe("[IgrokAI] VISION_SMOKE_TEST_FAILED: exposed="
                    + seesExposed + " hiddenThroughWall=" + seesThroughWall);
            return;
        }
        getLogger().info("[IgrokAI] VISION_LINE_OF_SIGHT_SMOKE_TEST_OK exposed=true hiddenThroughWall=false");

        if (!brain.requestMining("stone")) {
            getLogger().severe("[IgrokAI] MINING_SMOKE_TEST_FAILED: could not start mining task.");
            return;
        }
        getLogger().info("[IgrokAI] MINING_SMOKE_TEST_ARMED start="
                + start.getBlockX() + "," + start.getBlockY() + "," + start.getBlockZ());

        final int[] waitedTicks = {0};
        miningSmokeTestTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
            waitedTicks[0] += 10;
            Player current = controller == null ? null : controller.bukkitPlayer();
            if (current == null || !current.isOnline() || current.isDead()) return;
            int mined = brain.miningProgressForSmokeTest();
            double moved = current.getLocation().distanceSquared(start);
            if (mined >= 1 && moved >= 0.75) {
                miningSmokeTestTask.cancel();
                miningSmokeTestTask = null;
                getLogger().info("[IgrokAI] MINING_SMOKE_TEST_OK mined=" + mined
                        + " movedDistance=" + String.format(java.util.Locale.ROOT, "%.2f", Math.sqrt(moved))
                        + " state=" + brain.state());
                startExplorationSmokeTestIfRequested(current, start);
                return;
            }
            if (waitedTicks[0] >= 1200) {
                miningSmokeTestTask.cancel();
                miningSmokeTestTask = null;
                getLogger().severe("[IgrokAI] MINING_SMOKE_TEST_FAILED: no real tunnel progress after 60 seconds. "
                        + "mined=" + mined + " moved=" + String.format(java.util.Locale.ROOT, "%.2f", Math.sqrt(moved))
                        + " state=" + brain.state());
            }
        }, 10L, 10L);
    }

    /** CI-only check: empty wood search must lead to actual exploration movement. */
    private void startExplorationSmokeTestIfRequested(Player bot, Location origin) {
        if (!Boolean.getBoolean("igrok.test.exploration") || explorationSmokeTestStarted) return;
        if (brain == null || bot == null || !bot.isOnline() || origin == null
                || origin.getWorld() != bot.getWorld()) return;
        explorationSmokeTestStarted = true;
        if (!bot.teleport(origin) || !brain.beginWoodRecoverySmokeTest()) {
            getLogger().severe("[IgrokAI] EXPLORATION_SMOKE_TEST_FAILED: could not start empty-wood recovery.");
            return;
        }
        Location start = bot.getLocation().clone();
        getLogger().info("[IgrokAI] EXPLORATION_SMOKE_TEST_ARMED start="
                + start.getBlockX() + "," + start.getBlockY() + "," + start.getBlockZ());
        final int[] waitedTicks = {0};
        explorationSmokeTestTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
            waitedTicks[0] += 10;
            Player current = controller == null ? null : controller.bukkitPlayer();
            if (current == null || !current.isOnline() || current.isDead()) return;
            double moved = current.getLocation().distanceSquared(start);
            if (moved >= 4.0) {
                explorationSmokeTestTask.cancel();
                explorationSmokeTestTask = null;
                getLogger().info("[IgrokAI] EXPLORATION_SMOKE_TEST_OK movedDistance="
                        + String.format(java.util.Locale.ROOT, "%.2f", Math.sqrt(moved))
                        + " state=" + brain.state() + " navigation=" + brain.navigationStatus());
                if (Boolean.getBoolean("igrok.test.route-segments")) {
                    startSegmentedRouteSmokeTestIfRequested(current);
                } else {
                    startDecorationSmokeTestIfRequested(current);
                }
                return;
            }
            if (waitedTicks[0] >= 1200) {
                explorationSmokeTestTask.cancel();
                explorationSmokeTestTask = null;
                getLogger().severe("[IgrokAI] EXPLORATION_SMOKE_TEST_FAILED: no movement after empty wood search. "
                        + "moved=" + String.format(java.util.Locale.ROOT, "%.2f", Math.sqrt(moved))
                        + " state=" + brain.state());
            }
        }, 10L, 10L);
    }

    /** CI-only integration test for a long route that must be split into A* legs. */
    private void startSegmentedRouteSmokeTestIfRequested(Player bot) {
        if (!Boolean.getBoolean("igrok.test.route-segments") || routeSegmentSmokeTestStarted
                || bot == null || !bot.isOnline() || bot.isDead() || brain == null) return;
        routeSegmentSmokeTestStarted = true;
        World world = bot.getWorld();
        Location origin = bot.getLocation().clone();
        int startX = origin.getBlockX();
        int startZ = origin.getBlockZ();
        int floorY = origin.getBlockY() - 1;
        int minX = startX - 2;
        int maxX = startX + 40;
        int minZ = startZ - 6;
        int maxZ = startZ + 6;

        // The whole test corridor must already be loaded. The test deliberately
        // does not request chunk generation or alter any live user's world.
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)
                        || !world.getWorldBorder().isInside(new Location(world, x + 0.5, floorY, z + 0.5))) {
                    getLogger().severe("[IgrokAI] SEGMENTED_ROUTE_SMOKE_TEST_FAILED: corridor is not already loaded.");
                    return;
                }
            }
        }
        if (floorY <= world.getMinHeight() || floorY + 4 >= world.getMaxHeight()) {
            getLogger().severe("[IgrokAI] SEGMENTED_ROUTE_SMOKE_TEST_FAILED: invalid test height.");
            return;
        }

        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                world.getBlockAt(x, floorY, z).setType(Material.STONE, false);
                for (int y = floorY + 1; y <= floorY + 3; y++) {
                    world.getBlockAt(x, y, z).setType(Material.AIR, false);
                }
            }
        }
        // A two-block-high wall blocks the direct line. A* must go around either
        // end and then continue through a second local planning window.
        int wallX = startX + 11;
        for (int z = startZ - 2; z <= startZ + 2; z++) {
            world.getBlockAt(wallX, floorY + 1, z).setType(Material.COBBLESTONE, false);
            world.getBlockAt(wallX, floorY + 2, z).setType(Material.COBBLESTONE, false);
        }

        Location target = new Location(world, startX + 35.5, floorY + 1.0, startZ + 0.5);
        if (!brain.beginSegmentedRouteSmokeTest(bot, target)) {
            getLogger().severe("[IgrokAI] SEGMENTED_ROUTE_SMOKE_TEST_FAILED: could not start route controller.");
            return;
        }
        Location start = bot.getLocation().clone();
        getLogger().info("[IgrokAI] SEGMENTED_ROUTE_SMOKE_TEST_ARMED start="
                + start.getBlockX() + "," + start.getBlockY() + "," + start.getBlockZ()
                + " target=" + target.getBlockX() + "," + target.getBlockY() + "," + target.getBlockZ());
        final int[] waitedTicks = {0};
        routeSegmentSmokeTestTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
            waitedTicks[0] += 10;
            Player current = controller == null ? null : controller.bukkitPlayer();
            if (current == null || !current.isOnline() || current.isDead()) return;
            double remaining = current.getLocation().distanceSquared(target);
            double travelled = current.getLocation().distanceSquared(start);
            if (remaining <= 2.0 && travelled >= 400.0) {
                String navigation = brain.navigationStatus();
                int completedLegs = 0;
                for (String part : navigation.split(",")) {
                    if (!part.startsWith("legs=")) continue;
                    try { completedLegs = Integer.parseInt(part.substring("legs=".length())); }
                    catch (NumberFormatException ignored) { completedLegs = 0; }
                }
                routeSegmentSmokeTestTask.cancel();
                routeSegmentSmokeTestTask = null;
                if (completedLegs < 2) {
                    getLogger().severe("[IgrokAI] SEGMENTED_ROUTE_SMOKE_TEST_FAILED: target reached without two A* legs. "
                            + "travelled=" + String.format(java.util.Locale.ROOT, "%.2f", Math.sqrt(travelled))
                            + " navigation=" + navigation);
                    brain.finishSegmentedRouteSmokeTest();
                    return;
                }
                brain.finishSegmentedRouteSmokeTest();
                getLogger().info("[IgrokAI] SEGMENTED_ROUTE_SMOKE_TEST_OK travelled="
                        + String.format(java.util.Locale.ROOT, "%.2f", Math.sqrt(travelled))
                        + " remaining=" + String.format(java.util.Locale.ROOT, "%.2f", Math.sqrt(remaining))
                        + " legs=" + completedLegs + " navigation=" + navigation);
                startGapJumpSmokeTestIfRequested(current);
                return;
            }
            if (waitedTicks[0] >= 1600) {
                routeSegmentSmokeTestTask.cancel();
                routeSegmentSmokeTestTask = null;
                getLogger().severe("[IgrokAI] SEGMENTED_ROUTE_SMOKE_TEST_FAILED: did not reach target. travelled="
                        + String.format(java.util.Locale.ROOT, "%.2f", Math.sqrt(travelled))
                        + " remaining=" + String.format(java.util.Locale.ROOT, "%.2f", Math.sqrt(remaining))
                        + " state=" + brain.state() + " navigation=" + brain.navigationStatus());
                brain.finishSegmentedRouteSmokeTest();
            }
        }, 10L, 10L);
    }

    /**
     * CI-only real movement test: a narrow lane with one unsupported cell has
     * no walk-around path. Igrok must plan a jump and land beyond the gap.
     */
    private void startGapJumpSmokeTestIfRequested(Player bot) {
        if (!Boolean.getBoolean("igrok.test.gap-jump") || gapJumpSmokeTestStarted
                || bot == null || !bot.isOnline() || bot.isDead() || brain == null) return;
        gapJumpSmokeTestStarted = true;
        World world = bot.getWorld();
        Location anchor = bot.getLocation().clone();
        int startX = anchor.getBlockX() - 10;
        int laneZ = anchor.getBlockZ() + 5;
        int floorY = anchor.getBlockY() - 1;
        int minX = startX - 1;
        int maxX = startX + 19;
        int minZ = laneZ - 2;
        int maxZ = laneZ + 2;

        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)
                        || !world.getWorldBorder().isInside(new Location(world, x + 0.5, floorY, z + 0.5))) {
                    getLogger().severe("[IgrokAI] GAP_JUMP_SMOKE_TEST_FAILED: lane is not already loaded.");
                    return;
                }
            }
        }
        if (floorY <= world.getMinHeight() || floorY + 4 >= world.getMaxHeight()) {
            getLogger().severe("[IgrokAI] GAP_JUMP_SMOKE_TEST_FAILED: invalid test height.");
            return;
        }

        // Remove all nearby support so the NPC cannot walk around the obstacle.
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int y = floorY; y <= floorY + 3; y++) {
                    world.getBlockAt(x, y, z).setType(Material.AIR, false);
                }
            }
        }
        for (int x = startX; x <= startX + 18; x++) {
            if (x != startX + 8) world.getBlockAt(x, floorY, laneZ).setType(Material.STONE, false);
            else world.getBlockAt(x, floorY - 1, laneZ).setType(Material.STONE, false);
            // The test gap is one block deep with a solid bottom: a failed
            // jump is recoverable, unlike a route that sends Igrok over a ravine.
            // Two-block-high side rails make the one-block-wide test lane
            // physically bounded without placing any block in the jump arc.
            for (int side : new int[]{-1, 1}) {
                world.getBlockAt(x, floorY + 1, laneZ + side).setType(Material.COBBLESTONE, false);
                world.getBlockAt(x, floorY + 2, laneZ + side).setType(Material.COBBLESTONE, false);
            }
        }

        Location start = new Location(world, startX + 0.5, floorY + 1.0, laneZ + 0.5);
        Location target = new Location(world, startX + 17.5, floorY + 1.0, laneZ + 0.5);
        if (!bot.teleport(start) || !brain.beginSegmentedRouteSmokeTest(bot, target)) {
            getLogger().severe("[IgrokAI] GAP_JUMP_SMOKE_TEST_FAILED: could not position or start NPC.");
            return;
        }
        getLogger().info("[IgrokAI] GAP_JUMP_SMOKE_TEST_ARMED start="
                + start.getBlockX() + "," + start.getBlockY() + "," + start.getBlockZ()
                + " gapX=" + (startX + 8) + " target=" + target.getBlockX());
        final int[] waitedTicks = {0};
        gapJumpSmokeTestTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
            waitedTicks[0] += 10;
            Player current = controller == null ? null : controller.bukkitPlayer();
            if (current == null || !current.isOnline() || current.isDead()) return;
            double remaining = current.getLocation().distanceSquared(target);
            double travelled = current.getLocation().distanceSquared(start);
            if (remaining <= 2.0 && travelled >= 196.0) {
                String navigation = brain.navigationStatus();
                int jumps = 0;
                for (String part : navigation.split(",")) {
                    if (!part.startsWith("gapJumps=")) continue;
                    try { jumps = Integer.parseInt(part.substring("gapJumps=".length())); }
                    catch (NumberFormatException ignored) { jumps = 0; }
                }
                gapJumpSmokeTestTask.cancel();
                gapJumpSmokeTestTask = null;
                brain.finishSegmentedRouteSmokeTest();
                if (jumps < 1) {
                    getLogger().severe("[IgrokAI] GAP_JUMP_SMOKE_TEST_FAILED: reached lane end without a recorded gap jump. "
                            + "travelled=" + String.format(java.util.Locale.ROOT, "%.2f", Math.sqrt(travelled))
                            + " navigation=" + navigation);
                    return;
                }
                getLogger().info("[IgrokAI] GAP_JUMP_SMOKE_TEST_OK travelled="
                        + String.format(java.util.Locale.ROOT, "%.2f", Math.sqrt(travelled))
                        + " gapJumps=" + jumps + " navigation=" + navigation);
                startDecorationSmokeTestIfRequested(current);
                return;
            }
            if (waitedTicks[0] >= 800) {
                gapJumpSmokeTestTask.cancel();
                gapJumpSmokeTestTask = null;
                getLogger().severe("[IgrokAI] GAP_JUMP_SMOKE_TEST_FAILED: did not reach lane end. travelled="
                        + String.format(java.util.Locale.ROOT, "%.2f", Math.sqrt(travelled))
                        + " remaining=" + String.format(java.util.Locale.ROOT, "%.2f", Math.sqrt(remaining))
                        + " state=" + brain.state() + " navigation=" + brain.navigationStatus());
                brain.finishSegmentedRouteSmokeTest();
            }
        }, 10L, 10L);
    }

    /**
     * CI-only real-world builder test. It creates a temporary flat pad in the
     * disposable test world, gives the fake player paid materials, and requires
     * the normal navigator/BlockPlaceEvent/build executor to finish decor_1.
     */
    private void startDecorationSmokeTestIfRequested(Player bot) {
        if (!Boolean.getBoolean("igrok.test.decoration") || decorationSmokeTestStarted
                || bot == null || !bot.isOnline() || bot.isDead() || houseBuilder == null) return;
        decorationSmokeTestStarted = true;
        World world = bot.getWorld();
        Location searchAnchor = bot.getLocation().clone();
        // HouseBuilder tests candidates in increasing distance, with (-6, 0)
        // as the first candidate. Center the disposable CI pad there.
        int centerX = searchAnchor.getBlockX() - 6;
        int centerZ = searchAnchor.getBlockZ();
        int floorY = world.getMinHeight() + 2;

        // Natural terrain can vary by several blocks and tree leaves can extend
        // above the motion-blocking heightmap. Find the highest surface in the
        // whole 15x15 footprint before laying a perfectly level test platform.
        for (int x = centerX - 7; x <= centerX + 7; x++) {
            for (int z = centerZ - 7; z <= centerZ + 7; z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)
                        || !world.getWorldBorder().isInside(new Location(world, x + 0.5, floorY, z + 0.5))) {
                    getLogger().severe("[IgrokAI] DECORATION_SMOKE_TEST_FAILED: test pad is not in loaded chunks or world border.");
                    return;
                }
                floorY = Math.max(floorY, world.getHighestBlockYAt(x, z));
            }
        }
        if (floorY + 6 >= world.getMaxHeight()) {
            getLogger().severe("[IgrokAI] DECORATION_SMOKE_TEST_FAILED: no build height above the test pad.");
            return;
        }

        for (int x = centerX - 7; x <= centerX + 7; x++) {
            for (int z = centerZ - 7; z <= centerZ + 7; z++) {
                // Clear enough vertical space for the blueprint, then place a
                // common solid floor at the exact same Y in every column.
                int clearTo = Math.min(world.getMaxHeight() - 1, floorY + 40);
                for (int y = floorY + 1; y <= clearTo; y++) {
                    world.getBlockAt(x, y, z).setType(Material.AIR, false);
                }
                world.getBlockAt(x, floorY, z).setType(Material.DIRT, false);
            }
        }

        // Verify the exact invariant HouseBuilder.findSite/isSuitableSite needs.
        for (int x = centerX - 7; x <= centerX + 7; x++) {
            for (int z = centerZ - 7; z <= centerZ + 7; z++) {
                if (world.getHighestBlockYAt(x, z) != floorY) {
                    getLogger().severe("[IgrokAI] DECORATION_SMOKE_TEST_FAILED: heightmap is not level at "
                            + x + "," + z + " expectedY=" + floorY
                            + " actualY=" + world.getHighestBlockYAt(x, z));
                    return;
                }
                for (int y = floorY + 1; y <= floorY + 5; y++) {
                    if (!world.getBlockAt(x, y, z).isEmpty()) {
                        getLogger().severe("[IgrokAI] DECORATION_SMOKE_TEST_FAILED: test pad is obstructed at "
                                + x + "," + y + "," + z);
                        return;
                    }
                }
            }
        }

        bot.getInventory().clear();
        bot.getInventory().setItem(0, new org.bukkit.inventory.ItemStack(Material.COBBLESTONE, 64));
        bot.getInventory().setItem(1, new org.bukkit.inventory.ItemStack(Material.OAK_PLANKS, 64));
        bot.getInventory().setItem(2, new org.bukkit.inventory.ItemStack(Material.TORCH, 64));
        bot.setGameMode(org.bukkit.GameMode.SURVIVAL);

        // Place the fake player on the outer edge of the pad, outside the
        // blueprint footprint. The builder still performs normal navigation,
        // range and line-of-sight checks for every placed block.
        Location staging = new Location(world, centerX + 3.5, floorY + 1, centerZ + 0.5,
                searchAnchor.getYaw(), 0.0F);
        if (!bot.teleport(staging)) {
            getLogger().severe("[IgrokAI] DECORATION_SMOKE_TEST_FAILED: could not move test player to the flat pad.");
            return;
        }
        if (!houseBuilder.startDecorationSmokeTest(bot, searchAnchor)) {
            getLogger().severe("[IgrokAI] DECORATION_SMOKE_TEST_FAILED: inspect DECORATION_SMOKE_TEST_PREP_FAILED or SITE_FAILED above.");
            return;
        }
        getLogger().info("[IgrokAI] DECORATION_SMOKE_TEST_ARMED project=decor_1");
        final int[] waitedTicks = {0};
        decorationSmokeTestTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
            waitedTicks[0] += 10;
            Player current = controller == null ? null : controller.bukkitPlayer();
            if (waitedTicks[0] % 400 == 0 && houseBuilder != null) {
                getLogger().info("[IgrokAI] DECORATION_SMOKE_TEST_PROGRESS tick="
                        + waitedTicks[0] + " " + houseBuilder.diagnosticStatus(current));
            }
            if (houseBuilder != null && !houseBuilder.isBuilding()) {
                decorationSmokeTestTask.cancel();
                decorationSmokeTestTask = null;
                if (houseBuilder.hasCompletedProject("decor_1")) {
                    getLogger().info("[IgrokAI] DECORATION_SMOKE_TEST_OK project=decor_1");
                } else {
                    getLogger().severe("[IgrokAI] DECORATION_SMOKE_TEST_FAILED: builder stopped before completion; "
                            + houseBuilder.diagnosticStatus(current));
                }
                return;
            }
            if (waitedTicks[0] >= 2400) {
                decorationSmokeTestTask.cancel();
                decorationSmokeTestTask = null;
                getLogger().severe("[IgrokAI] DECORATION_SMOKE_TEST_FAILED: build did not finish within 120 seconds; "
                        + (houseBuilder == null ? "builder=null" : houseBuilder.diagnosticStatus(current)));
            }
        }, 10L, 10L);
    }

    private void savePersistentState() {
        if (stateData == null) return;

        try {
            // Bukkit/world state is captured on the server thread. Only immutable
            // serialized text is handed to the disk worker below.
            if (brain != null) brain.saveState(stateData);
            if (houseBuilder != null) houseBuilder.saveState(stateData);
            if (skills != null) skills.save();
            Player bot = controller == null ? null : controller.bukkitPlayer();
            if (bot != null) {
                Location loc = bot.getLocation();
                stateData.set("bot.world", loc.getWorld().getName());
                stateData.set("bot.x", loc.getX());
                stateData.set("bot.y", loc.getY());
                stateData.set("bot.z", loc.getZ());
                stateData.set("bot.yaw", loc.getYaw());
                stateData.set("bot.pitch", loc.getPitch());
            }
            stateData.set("safety.player-placed-blocks", new ArrayList<>(playerPlacedBlockKeys));
            String snapshot = stateData.saveToString();

            synchronized (persistentSaveLock) {
                if (persistentSaveInProgress) {
                    // Keep the newest snapshot only. The single writer will commit
                    // it after the in-flight write, including during plugin shutdown.
                    pendingPersistentSnapshot = snapshot;
                    return;
                }
                persistentSaveInProgress = true;
            }
            writePersistentSnapshot(snapshot);
        } catch (RuntimeException error) {
            synchronized (persistentSaveLock) {
                if (pendingPersistentSnapshot == null) persistentSaveInProgress = false;
            }
            throw error;
        }
    }

    private void writePersistentSnapshot(String snapshot) {
        try {
            AsyncFileWriter.execute(() -> {
                try {
                    AsyncFileWriter.writeTextAtomically(stateFile, snapshot);
                } catch (IOException error) {
                    getLogger().severe("Could not save Igrok state: " + error.getMessage());
                } finally {
                    String next;
                    synchronized (persistentSaveLock) {
                        next = pendingPersistentSnapshot;
                        pendingPersistentSnapshot = null;
                        if (next == null) persistentSaveInProgress = false;
                    }
                    if (next != null) writePersistentSnapshot(next);
                }
            });
        } catch (RuntimeException rejected) {
            synchronized (persistentSaveLock) {
                persistentSaveInProgress = false;
            }
            getLogger().severe("Could not queue Igrok state save: " + rejected.getMessage());
        }
    }

    private boolean spawnAtDefaultWorldSpawn() {
        String configuredWorld = getConfig().getString("spawn-world", "");
        World world = configuredWorld == null || configuredWorld.isBlank()
                ? Bukkit.getWorlds().stream().findFirst().orElse(null)
                : Bukkit.getWorld(configuredWorld);
        if (world == null) {
            getLogger().severe("Igrok spawn world was not found. Check spawn-world in config.yml.");
            return false;
        }
        Location spawn = world.getSpawnLocation().clone();
        spawn.setX(spawn.getBlockX() + 0.5);
        spawn.setZ(spawn.getBlockZ() + 0.5);
        getLogger().info("Igrok will use the official world respawn point: " + world.getName()
                + " " + spawn.getBlockX() + " " + spawn.getBlockY() + " " + spawn.getBlockZ() + ".");
        loadSpawnChunk(spawn);
        return true;
    }

    /**
     * Finds a safe outdoor surface at the official world-spawn column first.
     * Some real servers use glass or other full solid blocks for their spawn
     * platform, so support must be solid, not necessarily light-blocking.
     * Only already-loaded chunks are inspected; no extra terrain is generated.
     */
    private Location findSafeSpawn(Location origin) {
        if (origin == null || origin.getWorld() == null) return null;
        World world = origin.getWorld();
        int baseX = origin.getBlockX();
        int baseZ = origin.getBlockZ();

        // The custom-height world can contain stale/incorrect heightmaps after
        // extending its minimum Y. Never trust a heightmap result below the
        // official spawn's vertical band: that was the cause of Y=-49 spawns.
        int minSurfaceY = Math.max(world.getMinHeight() + 1, origin.getBlockY() - 24);
        int maxSurfaceY = Math.min(world.getMaxHeight() - 3, origin.getBlockY() + 96);

        // Prefer the exact world-spawn column, scanning real blocks rather than
        // relying on a possibly stale heightmap. Search only already-loaded chunks.
        for (int radius = 0; radius <= 32; radius++) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != radius) continue;
                    int x = baseX + dx;
                    int z = baseZ + dz;
                    if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
                    // Use a plausible heightmap as a fast hint, but never accept
                    // stale values outside the official spawn-height band.
                    int hintedY = world.getHighestBlockYAt(x, z);
                    if (hintedY >= minSurfaceY && hintedY <= maxSurfaceY) {
                        Material hintedSupport = world.getBlockAt(x, hintedY, z).getType();
                        if (isSafeSpawnSupport(hintedSupport)) {
                            Location hinted = new Location(world, x + 0.5, hintedY + 1, z + 0.5,
                                    origin.getYaw(), origin.getPitch());
                            if (isSafeSpawn(hinted)) return hinted;
                        }
                    }
                    // Fallback for custom-height worlds with stale heightmaps:
                    // only inspect the spawn-height band, not the whole 100-block column.
                    int fallbackTop = Math.min(maxSurfaceY, origin.getBlockY() + 24);
                    for (int supportY = fallbackTop; supportY >= minSurfaceY; supportY--) {
                        if (supportY == hintedY) continue;
                        Material support = world.getBlockAt(x, supportY, z).getType();
                        if (!isSafeSpawnSupport(support)) continue;
                        Location candidate = new Location(world, x + 0.5, supportY + 1, z + 0.5,
                                origin.getYaw(), origin.getPitch());
                        if (isSafeSpawn(candidate)) return candidate;
                    }
                }
            }
        }
        return null;
    }

    private boolean isSafeSpawn(Location location) {
        if (location == null || location.getWorld() == null) return false;
        World world = location.getWorld();
        int x = location.getBlockX();
        int y = location.getBlockY();
        int z = location.getBlockZ();
        if (y <= world.getMinHeight() || y + 1 >= world.getMaxHeight()
                || !world.isChunkLoaded(x >> 4, z >> 4)
                || !world.getWorldBorder().isInside(location)) return false;
        org.bukkit.block.Block feet = world.getBlockAt(x, y, z);
        org.bukkit.block.Block head = world.getBlockAt(x, y + 1, z);
        org.bukkit.block.Block floor = world.getBlockAt(x, y - 1, z);
        return feet.isPassable() && head.isPassable() && !feet.isLiquid()
                && !head.isLiquid() && !isHazardBlock(feet.getType()) && !isHazardBlock(head.getType())
                && isSafeSpawnSupport(floor.getType());
    }

    private static boolean isSafeSpawnSupport(Material material) {
        if (material == null || material.isAir()
                || material == Material.WATER || material == Material.LAVA
                || !material.isSolid() || isHazardBlock(material)) return false;
        String name = material.name();
        return !name.endsWith("_LEAVES")
                && !name.endsWith("_LOG") && !name.endsWith("_WOOD")
                && !name.endsWith("_STEM") && !name.endsWith("_HYPHAE")
                && !name.endsWith("_FENCE") && !name.endsWith("_WALL")
                && !name.endsWith("_STAIRS") && !name.endsWith("_SLAB")
                && !name.endsWith("_TRAPDOOR") && !name.endsWith("_DOOR")
                && !name.endsWith("_PANE") && !name.endsWith("_BARS");
    }

    private static String placedBlockKey(org.bukkit.block.Block block) {
        if (block == null || block.getWorld() == null) return "";
        return block.getWorld().getUID() + ":" + block.getX() + ":" + block.getY() + ":" + block.getZ();
    }

    private void rememberPlayerPlacedBlock(org.bukkit.block.Block block) {
        String key = placedBlockKey(block);
        if (key.isEmpty()) return;
        playerPlacedBlockKeys.remove(key);
        playerPlacedBlockKeys.add(key);
        while (playerPlacedBlockKeys.size() > MAX_TRACKED_PLAYER_BLOCKS) {
            playerPlacedBlockKeys.remove(playerPlacedBlockKeys.iterator().next());
        }
    }

    boolean isKnownPlayerPlacedBlock(org.bukkit.block.Block block) {
        String key = placedBlockKey(block);
        return !key.isEmpty() && playerPlacedBlockKeys.contains(key);
    }

    private static boolean spawnSurfacePolicySelfTest() {
        return isSafeSpawnSupport(Material.GRASS_BLOCK)
                && isSafeSpawnSupport(Material.STONE)
                && isSafeSpawnSupport(Material.GLASS)
                && isSafeSpawnSupport(Material.BLACK_STAINED_GLASS)
                && !isSafeSpawnSupport(Material.AIR)
                && !isSafeSpawnSupport(Material.WATER)
                && !isSafeSpawnSupport(Material.LAVA)
                && !isSafeSpawnSupport(Material.MAGMA_BLOCK)
                && !isSafeSpawnSupport(Material.OAK_LEAVES)
                && !isSafeSpawnSupport(Material.OAK_SLAB)
                && !isSafeSpawnSupport(Material.COBBLESTONE_WALL)
                && !isSafeSpawnSupport(Material.IRON_BARS);
    }

    private static boolean isHazardBlock(Material material) {
        return switch (material) {
            case FIRE, SOUL_FIRE, MAGMA_BLOCK, CACTUS, CAMPFIRE, SOUL_CAMPFIRE,
                    WITHER_ROSE, SWEET_BERRY_BUSH, POWDER_SNOW, POINTED_DRIPSTONE -> true;
            default -> false;
        };
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerBlockBreak(BlockBreakEvent event) {
        playerPlacedBlockKeys.remove(placedBlockKey(event.getBlock()));
        memory.observeAction(event.getPlayer().getUniqueId(), "mine");
        cognition.observeBehavior("mine");
        if (controller != null && controller.isBot(event.getPlayer()) && skills != null) {
            skills.gain("mining", 2);
            skills.gain("awareness", 1);
            Material type = event.getBlock().getType();
            if (isCropMaterial(type)) { skills.gain("farming", 2); skills.gain("harvesting", 1); }
            String blockName = type.name();
            if (blockName.endsWith("_LOG") || blockName.endsWith("_WOOD")
                    || blockName.endsWith("_STEM") || blockName.endsWith("_HYPHAE")
                    || blockName.equals("BAMBOO_BLOCK")) skills.gain("woodcutting", 2);
            if (type == Material.DIRT || type == Material.GRAVEL || type == Material.SAND || type == Material.CLAY) skills.gain("excavation", 1);
            if (blockName.endsWith("_ORE") || blockName.equals("ANCIENT_DEBRIS")) skills.gain("ore_lore", 2);
            if (isEngineeringMaterial(type)) { skills.gain("engineering", 1); skills.gain("redstone", 1); }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerBlockPlace(BlockPlaceEvent event) {
        rememberPlayerPlacedBlock(event.getBlockPlaced());
        memory.observeAction(event.getPlayer().getUniqueId(), "build");
        cognition.observeBehavior("build");
        if (controller != null && controller.isBot(event.getPlayer()) && skills != null) {
            skills.gain("building", 1);
            Material type = event.getBlockPlaced().getType();
            if (isCropMaterial(type) || type == Material.FARMLAND) { skills.gain("farming", 1); skills.gain("gardening", 1); }
            String blockName = type.name();
            if (blockName.contains("STAIRS") || blockName.contains("SLAB") || blockName.contains("BRICK") || blockName.contains("QUARTZ")) skills.gain("architecture", 1);
            if (blockName.contains("BANNER") || blockName.contains("CARPET") || blockName.contains("FLOWER") || blockName.contains("CANDLE") || blockName.contains("GLAZED")) skills.gain("decoration", 1);
            if (blockName.contains("WALL") || blockName.contains("FENCE") || blockName.contains("BARS") || blockName.contains("GATE")) skills.gain("fortification", 1);
            if (isEngineeringMaterial(type)) { skills.gain("engineering", 1); skills.gain("redstone", 1); }
        }
    }

    @EventHandler
    public void onMobKilled(EntityDeathEvent event) {
        Player killer = event.getEntity().getKiller();
        if (killer != null) {
            memory.observeAction(killer.getUniqueId(), "combat");
            cognition.observeBehavior("combat");
            if (controller != null && controller.isBot(killer) && skills != null) {
                if (brain != null) brain.onMobKilled(event.getEntity());
                skills.gain("combat", 3);
                skills.gain("survival", 1);
                if (event.getEntity() instanceof Monster) skills.gain("melee_combat", 2);
                else skills.gain("hunting", 2);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerExplore(PlayerMoveEvent event) {
        if (event.getTo() == null || event.getFrom().getWorld() != event.getTo().getWorld()) return;
        if ((event.getFrom().getBlockX() >> 4) == (event.getTo().getBlockX() >> 4)
                && (event.getFrom().getBlockZ() >> 4) == (event.getTo().getBlockZ() >> 4)) return;
        long now = System.currentTimeMillis();
        UUID id = event.getPlayer().getUniqueId();
        long previous = lastExplorationObservation.getOrDefault(id, 0L);
        if (now - previous >= 15_000L) {
            memory.observeAction(id, "explore");
            cognition.observeBehavior("explore");
            if (controller != null && controller.isBot(event.getPlayer()) && skills != null) {
                skills.gain("exploration", 1);
                skills.gain("navigation_memory", 1);
                skills.gain("exploration_lore", 1);
            }
            lastExplorationObservation.put(id, now);
            if (lastExplorationObservation.size() > 512) {
                java.util.Iterator<UUID> oldest = lastExplorationObservation.keySet().iterator();
                while (lastExplorationObservation.size() > 384 && oldest.hasNext()) {
                    oldest.next();
                    oldest.remove();
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBotFishing(PlayerFishEvent event) {
        if (controller == null || skills == null || !controller.isBot(event.getPlayer())) return;
        if (event.getState() == PlayerFishEvent.State.CAUGHT_FISH) {
            skills.gain("fishing", 3);
            skills.gain("fishing_lore", 2);
            skills.gain("survival", 1);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBotBreed(EntityBreedEvent event) {
        if (!(event.getBreeder() instanceof Player breeder)
                || controller == null || skills == null || !controller.isBot(breeder)) return;
        skills.gain("animal_care", 3);
        skills.gain("herding", 2);
        skills.gain("survival", 1);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBotCook(FurnaceExtractEvent event) {
        if (controller == null || skills == null || !controller.isBot(event.getPlayer())) return;
        String material = event.getItemType().name();
        if (material.startsWith("COOKED_") || material.equals("BAKED_POTATO")) {
            int amount = Math.max(1, Math.min(3, event.getItemAmount()));
            skills.gain("cooking", amount);
            skills.gain("cooking_lore", amount);
        }
    }

    private boolean isCropMaterial(Material material) {
        return switch (material) {
            case WHEAT, CARROTS, POTATOES, BEETROOTS, MELON_STEM, PUMPKIN_STEM,
                    ATTACHED_MELON_STEM, ATTACHED_PUMPKIN_STEM, NETHER_WART, COCOA,
                    SWEET_BERRY_BUSH -> true;
            default -> false;
        };
    }

    private boolean isEngineeringMaterial(Material material) {
        String name = material.name();
        return name.contains("REDSTONE") || name.contains("REPEATER")
                || name.contains("COMPARATOR") || name.contains("OBSERVER")
                || name.contains("PISTON") || name.equals("LEVER")
                || name.endsWith("_BUTTON") || name.endsWith("_PRESSURE_PLATE");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBotInteract(PlayerInteractEntityEvent event) {
        if (!(event.getRightClicked() instanceof Player clicked) || !controller.isBot(clicked)) return;
        if (event.getPlayer().getUniqueId().equals(clicked.getUniqueId())) return;
        brain.onPlayerInteraction(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBotHit(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Player target) || !controller.isBot(target)) return;
        // Vanilla knockback must remain visible to the fake player. Release the
        // previous movement intent before the server applies the hit impulse.
        if (target instanceof org.bukkit.craftbukkit.entity.CraftPlayer craftPlayer
                && craftPlayer.getHandle() instanceof IgrokServerPlayer fakePlayer) {
            fakePlayer.releaseMovementForExternalImpulse();
        }
        try {
            LivingEntity attacker = null;
            if (event.getDamager() instanceof LivingEntity living) {
                attacker = living;
            } else if (event.getDamager() instanceof Projectile projectile
                    && projectile.getShooter() instanceof LivingEntity shooter) {
                attacker = shooter;
            }
            if (attacker instanceof Player player) {
                brain.onPlayerAttack(player);
            } else if (attacker instanceof Monster monster) {
                brain.onMonsterAttack(monster);
            }
        } catch (RuntimeException error) {
            reportRuntimeError("combat-event", error);
        }
    }


    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBotDropItem(PlayerDropItemEvent event) {
        if (controller != null && controller.isBot(event.getPlayer())) {
            // Igrok has no casual toss behavior yet. Protect every item until a
            // deliberate, validated disposal action is implemented.
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onBotDeath(PlayerDeathEvent event) {
        if (!controller.isBot(event.getEntity())) return;
        // Vanilla death rules: inventory and experience are dropped/lost normally.
        // The delayed respawn saves the post-death inventory state before creating a new player.
        EntityDamageEvent lastDamage = event.getEntity().getLastDamageCause();
        String cause = lastDamage == null ? "UNKNOWN" : lastDamage.getCause().name();
        String killerType = lastDamage != null && lastDamage instanceof EntityDamageByEntityEvent byEntity
                ? byEntity.getDamager().getType().name() : "";
        brain.learnFromDeath(event.getEntity().getLocation(), cause, killerType);
        brain.stop();

        // Persist the death location, learned lesson and current builder cursor
        // before replacing the fake player. Do not cancel the builder's own task:
        // it temporarily waits for the replacement player and rebinds its navigator.
        savePersistentState();
        if (!getConfig().getBoolean("auto-respawn", true)) return;
        scheduleBotRespawn();
    }

    /** Retries a missed death event or an unexpectedly removed fake player. */
    private void checkBotRespawn() {
        if (!getConfig().getBoolean("auto-respawn", true) || !hasEverSpawned
                || respawnTask != null || spawnPending || controller == null
                || System.currentTimeMillis() < nextRespawnAttemptAtMillis) return;
        Player bot = controller.bukkitPlayer();
        if (bot != null && bot.isValid() && !bot.isDead()) return;
        getLogger().warning("[Igrok] Обнаружено отсутствие живого NPC; запускаю восстановление.");
        scheduleBotRespawn();
    }

    private void scheduleBotRespawn() {
        if (!isEnabled() || respawnTask != null || spawnPending) return;
        respawnTask = Bukkit.getScheduler().runTaskLater(this, () -> {
            respawnTask = null;
            if (!isEnabled() || spawnPending) return;
            Player current = controller == null ? null : controller.bukkitPlayer();
            if (current != null && current.isValid() && !current.isDead()) return;
            if (controller != null && !controller.remove()) {
                nextRespawnAttemptAtMillis = System.currentTimeMillis() + 2_000L;
                getLogger().warning("Igrok respawn will retry after the previous fake player is fully removed from PlayerList.");
                return;
            }
            // Paper may finish removing the old embedded ServerPlayer asynchronously.
            // Never register a second profile with the same name while the first one
            // is still present in PlayerList; let the watchdog retry after the list clears.
            String botName = getConfig().getString("bot-name", "Igrok");
            if (botName != null && Bukkit.getPlayerExact(botName) != null) {
                nextRespawnAttemptAtMillis = System.currentTimeMillis() + 2_000L;
                getLogger().warning("Igrok respawn is waiting for the previous fake-player session to leave PlayerList.");
                return;
            }
            // Death respawn uses the same official world-spawn point as a normal player.
            // The previous death location remains in memory only; Igrok never reappears underground.
            if (!spawnAtDefaultWorldSpawn()) {
                nextRespawnAttemptAtMillis = System.currentTimeMillis() + 10_000L;
            }
        }, 40L);
    }

    FakePlayerController controller() { return controller; }
    ChatDialogue dialogue() { return dialogue; }
    SocialLife socialLife() { return socialLife; }
    HouseBuilder houseBuilder() { return houseBuilder; }
    AgentBrain brain() { return brain; }
    CognitiveNetwork cognition() { return cognition; }
    LocalMinecraftMind localMind() { return localMind; }
    AgentSkillBook skills() { return skills; }
}
