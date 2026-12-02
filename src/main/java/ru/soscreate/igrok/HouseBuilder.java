package ru.soscreate.igrok;

import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Door;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Resource-aware shelter builder.
 *
 * Every placed block is paid from Igrok's own inventory. The plan is checked
 * before site search so the bot does not walk away and discover half-way
 * through that it cannot afford the cabin.
 */
final class HouseBuilder {
    private static final int MAX_DECORATIVE_PROJECTS = 16;

    private record BlockStep(int x, int y, int z, Material material,
                             BlockData data, boolean consumeItem) { }

    private final IgrokPlugin plugin;
    private final List<BlockStep> plan = new ArrayList<>();
    private BukkitTask task;
    private Location base;
    private Location homeAnchor;
    private Player actor;
    private int cursor;
    private int placed;
    private boolean completed;
    private String projectType = "shelter";
    private final Set<String> completedProjects = new HashSet<>();
    private Material wallMaterial = Material.OAK_PLANKS;
    private Material decorationLightMaterial;
    private Material glassMaterial;
    private Material doorMaterial;
    private Material fenceMaterial;
    private Material gateMaterial;
    private Material flowerMaterial;
    private AgentNavigator navigator;
    private Location workStandPosition;
    private int navigationFailures;
    private final Set<String> rejectedStandPositions = new HashSet<>();
    private Location lastNavigationPosition;
    private double lastNavigationDistanceSquared = Double.POSITIVE_INFINITY;
    private int stalledNavigationChecks;
    private long actorUnavailableSinceMillis;
    private boolean resumePending;
    private boolean pausedForCombat;
    private int resumeAttempts;
    private long resumeGeneration;

    private record ChunkCoordinate(int x, int z) { }

    HouseBuilder(IgrokPlugin plugin) {
        this.plugin = plugin;
    }

    void saveState(YamlConfiguration data) {
        data.set("builder.active", isBuilding());
        data.set("builder.completed", completed);
        data.set("builder.project-type", projectType);
        data.set("builder.completed-projects", new ArrayList<>(completedProjects));
        if (homeAnchor != null && homeAnchor.getWorld() != null) {
            data.set("builder.home-world", homeAnchor.getWorld().getName());
            data.set("builder.home-x", homeAnchor.getX());
            data.set("builder.home-y", homeAnchor.getY());
            data.set("builder.home-z", homeAnchor.getZ());
        }
        if (!isBuilding() || base == null || base.getWorld() == null) return;
        data.set("builder.world", base.getWorld().getName());
        data.set("builder.x", base.getX());
        data.set("builder.y", base.getY());
        data.set("builder.z", base.getZ());
        data.set("builder.cursor", cursor);
        data.set("builder.placed", placed);
        data.set("builder.wall-material", wallMaterial.name());
        data.set("builder.decoration-light-material",
                decorationLightMaterial == null ? "" : decorationLightMaterial.name());
        data.set("builder.glass-material", glassMaterial == null ? "" : glassMaterial.name());
        data.set("builder.door-material", doorMaterial == null ? "" : doorMaterial.name());
        data.set("builder.fence-material", fenceMaterial == null ? "" : fenceMaterial.name());
        data.set("builder.gate-material", gateMaterial == null ? "" : gateMaterial.name());
        data.set("builder.flower-material", flowerMaterial == null ? "" : flowerMaterial.name());
    }

    void resumeSavedState(YamlConfiguration data) {
        completed = data.getBoolean("builder.completed", false);
        // Existing servers may already have a completed house but no skills.yml
        // because the progression system did not exist in older versions.
        if (completed && plugin.skills().level("building") < 2) {
            plugin.skills().gain("building", 22);
        }
        completedProjects.clear();
        completedProjects.addAll(data.getStringList("builder.completed-projects"));
        World homeWorld = Bukkit.getWorld(data.getString("builder.home-world", ""));
        if (homeWorld != null) {
            Location savedHome = new Location(homeWorld, data.getDouble("builder.home-x"),
                    data.getDouble("builder.home-y"), data.getDouble("builder.home-z"));
            if (savedHome.getBlockY() > homeWorld.getMinHeight()
                    && savedHome.getBlockY() + 6 < homeWorld.getMaxHeight()
                    && homeWorld.getWorldBorder().isInside(savedHome)) {
                homeAnchor = savedHome;
            }
        }
        projectType = data.getString("builder.project-type", "shelter");
        if (!Set.of("shelter", "watchtower", "workshop", "piston_lab",
                "storage_hut", "animal_pen", "smeltery", "flower_garden",
                "town_hall", "windmill").contains(projectType)
                && !isDecorationProject(projectType)) {
            projectType = "shelter";
        }
        if (!data.getBoolean("builder.active", false) || isBuilding()) return;

        World world = Bukkit.getWorld(data.getString("builder.world", ""));
        if (world == null) {
            plugin.getLogger().warning("Igrok could not resume its saved build: the original world is not loaded.");
            return;
        }

        base = new Location(world, data.getDouble("builder.x"),
                data.getDouble("builder.y"), data.getDouble("builder.z"));
        if (base.getBlockY() <= world.getMinHeight()
                || base.getBlockY() + 6 >= world.getMaxHeight()
                || !world.getWorldBorder().isInside(base)) {
            plugin.getLogger().warning("Igrok discarded an invalid saved build location outside the usable world area.");
            base = null;
            data.set("builder.active", false);
            return;
        }

        wallMaterial = materialOr(data.getString("builder.wall-material", ""), Material.OAK_PLANKS);
        decorationLightMaterial = optionalMaterial(data.getString("builder.decoration-light-material", ""));
        glassMaterial = optionalMaterial(data.getString("builder.glass-material", ""));
        doorMaterial = optionalMaterial(data.getString("builder.door-material", ""));
        fenceMaterial = optionalMaterial(data.getString("builder.fence-material", ""));
        gateMaterial = optionalMaterial(data.getString("builder.gate-material", ""));
        flowerMaterial = optionalMaterial(data.getString("builder.flower-material", ""));
        plan.clear();
        createProjectPlan(projectType);
        cursor = Math.max(0, Math.min(plan.size(), data.getInt("builder.cursor", 0)));
        placed = Math.max(0, data.getInt("builder.placed", cursor));
        workStandPosition = null;
        navigationFailures = 0;
        actorUnavailableSinceMillis = 0L;

        if (cursor >= plan.size()) {
            finish();
            return;
        }

        // The bot's spawn chunk is not necessarily the chunk where the unfinished
        // build stands. Keep the project marked active while only its small footprint
        // and the surrounding 4-block placement radius are loaded asynchronously.
        beginResumeChunkLoad();
    }

    private void beginResumeChunkLoad() {
        if (resumePending || base == null || task == null && plan.isEmpty()) return;
        resumePending = true;
        resumeAttempts = 0;
        long generation = ++resumeGeneration;
        requestResumeChunks(generation);
        // An async provider or disk stall must not leave the planner blocked forever.
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (resumePending && generation == resumeGeneration) {
                failResume("chunk recovery timed out after 60 seconds");
            }
        }, 1200L);
    }

    private void requestResumeChunks(long generation) {
        if (!resumePending || generation != resumeGeneration || !plugin.isEnabled() || base == null) return;

        World world = base.getWorld();
        if (world == null) {
            failResume("the saved build world is no longer available");
            return;
        }

        int minX = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxZ = Integer.MIN_VALUE;
        for (int i = cursor; i < plan.size(); i++) {
            BlockStep step = plan.get(i);
            minX = Math.min(minX, base.getBlockX() + step.x());
            maxX = Math.max(maxX, base.getBlockX() + step.x());
            minZ = Math.min(minZ, base.getBlockZ() + step.z());
            maxZ = Math.max(maxZ, base.getBlockZ() + step.z());
        }
        if (minX == Integer.MAX_VALUE) {
            completeResume(generation, Set.of(), null);
            return;
        }

        int minChunkX = (minX - 4) >> 4;
        int maxChunkX = (maxX + 4) >> 4;
        int minChunkZ = (minZ - 4) >> 4;
        int maxChunkZ = (maxZ + 4) >> 4;
        Set<ChunkCoordinate> required = new HashSet<>();
        for (int chunkX = minChunkX; chunkX <= maxChunkX; chunkX++) {
            for (int chunkZ = minChunkZ; chunkZ <= maxChunkZ; chunkZ++) {
                required.add(new ChunkCoordinate(chunkX, chunkZ));
            }
        }

        // Current blueprints are deliberately compact. Refuse an unexpected
        // oversized/corrupt footprint instead of flooding the server with loads.
        if (required.isEmpty() || required.size() > 16) {
            failResume("the saved build footprint exceeded the safe chunk-load limit");
            return;
        }

        // Load chunks one at a time. This is slower than a burst, but recovery
        // cannot create a sudden disk/CPU spike on an already busy server.
        CompletableFuture<Void> loadChain = CompletableFuture.completedFuture(null);
        for (ChunkCoordinate coordinate : required) {
            loadChain = loadChain.thenCompose(ignored ->
                    world.getChunkAtAsync(coordinate.x(), coordinate.z(), true)
                            .thenApply(chunk -> (Void) null));
        }

        loadChain.whenComplete((ignored, error) -> {
            if (!plugin.isEnabled()) return;
            try {
                Bukkit.getScheduler().runTask(plugin,
                        () -> completeResume(generation, required, error));
            } catch (RuntimeException ignoredSchedulingDuringShutdown) {
                // Server shutdown invalidates pending callbacks; saved state remains on disk.
            }
        });
    }

    private void completeResume(long generation, Set<ChunkCoordinate> required, Throwable loadError) {
        if (!resumePending || generation != resumeGeneration || !plugin.isEnabled()) return;

        World world = base == null ? null : base.getWorld();
        Player bot = plugin.controller().bukkitPlayer();
        boolean chunksReady = world != null && loadError == null
                && required.stream().allMatch(chunk -> world.isChunkLoaded(chunk.x(), chunk.z()));
        boolean botReady = bot != null && bot.isOnline() && !bot.isDead()
                && world != null && bot.getWorld().equals(world);

        if (!chunksReady || !botReady) {
            resumeAttempts++;
            if (resumeAttempts <= 10) {
                Bukkit.getScheduler().runTaskLater(plugin, () -> requestResumeChunks(generation), 40L);
            } else {
                failResume(!chunksReady
                        ? "the saved build chunks could not be loaded after several attempts"
                        : "the bot did not return to the saved build world");
            }
            return;
        }

        actor = bot;
        navigator = new AgentNavigator(actor, plugin.skills());
        workStandPosition = null;
        navigationFailures = 0;
        actorUnavailableSinceMillis = 0L;
        resumePending = false;
        resumeAttempts = 0;
        if (task == null) {
            int interval = Math.max(1, plugin.getConfig().getInt("building.block-interval-ticks", 2));
            task = Bukkit.getScheduler().runTaskTimer(plugin, this::runPlacementSafely, 20L, interval);
        }
    }

    private void failResume(String reason) {
        resumePending = false;
        pausedForCombat = false;
        resumeAttempts = 0;
        resumeGeneration++;
        if (task != null) {
            task.cancel();
            task = null;
        }
        plan.clear();
        workStandPosition = null;
        actorUnavailableSinceMillis = 0L;
        if (navigator != null) navigator.stop();
        navigator = null;
        actor = null;
        plugin.getLogger().warning("Igrok could not resume its saved build: " + reason
                + ". The already placed blocks were left untouched.");
    }

    boolean isBuilding() {
        return task != null || resumePending || pausedForCombat;
    }

    /** Compact, read-only diagnostics for CI and owner troubleshooting. */
    String diagnosticStatus(Player observer) {
        String position = observer == null ? "none"
                : observer.getWorld().getName() + ":"
                + observer.getLocation().getBlockX() + ","
                + observer.getLocation().getBlockY() + ","
                + observer.getLocation().getBlockZ();
        String stand = workStandPosition == null ? "none"
                : workStandPosition.getBlockX() + ","
                + workStandPosition.getBlockY() + ","
                + workStandPosition.getBlockZ();
        String next = "none";
        if (cursor >= 0 && cursor < plan.size()) {
            BlockStep step = plan.get(cursor);
            next = step.material().name() + "@"
                    + (base.getBlockX() + step.x()) + ","
                    + (base.getBlockY() + step.y()) + ","
                    + (base.getBlockZ() + step.z());
        }
        return "project=" + projectType + ",active=" + isBuilding()
                + ",task=" + (task != null) + ",resumePending=" + resumePending
                + ",pausedCombat=" + pausedForCombat + ",cursor=" + cursor
                + "/" + plan.size() + ",placed=" + placed
                + ",navFailures=" + navigationFailures + ",navStall=" + stalledNavigationChecks
                + ",rejectedStands=" + rejectedStandPositions.size() + ",next=" + next
                + ",stand=" + stand
                + (navigator == null ? ",navigator=none" : ",navigator={" + navigator.diagnosticStatus() + "}")
                + ",player=" + position;
    }

    boolean isPausedForCombat() {
        return pausedForCombat;
    }

    /** Pause construction without discarding the blueprint or its placement cursor. */
    void pauseForCombat() {
        if (!isBuilding() || pausedForCombat) return;
        if (task != null) {
            task.cancel();
            task = null;
        }
        // Invalidate any in-flight chunk reload. It will be requested again when
        // the danger has passed, avoiding a late callback restarting construction.
        resumeGeneration++;
        resumePending = false;
        resumeAttempts = 0;
        pausedForCombat = true;
        actorUnavailableSinceMillis = 0L;
        workStandPosition = null;
        if (navigator != null) navigator.stop();
    }

    void resumeAfterCombat(Player bot) {
        if (!pausedForCombat || bot == null || !bot.isOnline() || bot.isDead()) return;
        if (base == null || base.getWorld() != bot.getWorld()) {
            failResume("the bot returned in a different world from the saved construction");
            return;
        }
        pausedForCombat = false;
        actor = bot;
        navigator = new AgentNavigator(actor, plugin.skills());
        workStandPosition = null;
        resetNavigationRecovery();
        navigationFailures = 0;
        actorUnavailableSinceMillis = 0L;
        beginResumeChunkLoad();
    }

    /** Called after the replacement fake player has successfully spawned. */
    void onBotRespawn(Player bot) {
        if (pausedForCombat) resumeAfterCombat(bot);
    }

    boolean hasCompleted() {
        return completed;
    }

    boolean canBuild(Player bot) {
        if (bot == null || !bot.isOnline() || isBuilding() || completed
                || !plugin.getConfig().getBoolean("building.enabled", true)) return false;
        actor = bot;
        projectType = "shelter";
        choosePalette();
        plan.clear();
        createProjectPlan(projectType);
        return hasAllMaterials();
    }

    boolean hasCompletedProject(String type) {
        return completedProjects.contains(type);
    }

    String currentProjectType() {
        return projectType;
    }

    String projectDisplayName(String type) {
        return switch (type == null ? "" : type) {
            case "shelter" -> "убежище";
            case "watchtower" -> "смотровая башня";
            case "workshop" -> "мастерская";
            case "storage_hut" -> "сарай-хранилище";
            case "animal_pen" -> "загон для животных";
            case "smeltery" -> "плавильная станция";
            case "flower_garden" -> "цветник";
            case "piston_lab" -> "поршневая мастерская";
            case "town_hall" -> "ратуша";
            case "windmill" -> "ветряная мельница";
            default -> isDecorationProject(type) ? "декоративный проект" : "новая постройка";
        };
    }

    String currentProjectSummary(Player bot) {
        if (bot == null || !bot.isOnline()) return "Инвентарь пока недоступен.";
        Map<Material, Integer> missing = missingMaterials(bot);
        if (missing.isEmpty()) return projectDisplayName(projectType) + ": материалы собраны.";
        StringBuilder result = new StringBuilder(projectDisplayName(projectType))
                .append(": не хватает ");
        boolean first = true;
        for (Map.Entry<Material, Integer> entry : missing.entrySet()) {
            if (!first) result.append(", ");
            first = false;
            result.append(entry.getValue()).append(" × ")
                    .append(BlockPerception.russianName(entry.getKey()));
        }
        return result.toString();
    }

    String settlementPortfolioSummary() {
        return "убежище=" + (completed ? "готово" : "нет")
                + "; башня=" + done("watchtower")
                + "; мастерская=" + done("workshop")
                + "; плавильня=" + done("smeltery")
                + "; хранилище=" + done("storage_hut")
                + "; загон=" + done("animal_pen")
                + "; цветник=" + done("flower_garden")
                + "; поршневой стенд=" + done("piston_lab")
                + "; ратуша=" + done("town_hall")
                + "; мельница=" + done("windmill")
                + "; декорации=" + completedProjects.stream().filter(HouseBuilder::isDecorationProject).count()
                + "; домашняя точка=" + (homeAnchor == null ? "не сохранена"
                    : homeAnchor.getWorld().getName() + " "
                        + homeAnchor.getBlockX() + "," + homeAnchor.getBlockY() + "," + homeAnchor.getBlockZ());
    }

    private String done(String project) {
        return completedProjects.contains(project) ? "готово" : "не построено";
    }

    /** Exact number of a material still needed by the currently prepared project. */
    int requiredCount(Material material) {
        if (material == null) return 0;
        int required = 0;
        for (BlockStep step : plan) {
            if (step.consumeItem() && step.material() == material) required++;
        }
        return required;
    }

    int missingRequired(Material material) {
        if (actor == null || material == null) return 0;
        return Math.max(0, requiredCount(material) - count(actor, material));
    }

    /** Sum of missing ingredients by material suffix, e.g. all wood plank variants. */
    int missingRequiredSuffix(String suffix) {
        if (actor == null || suffix == null) return 0;
        Map<Material, Integer> required = new EnumMap<>(Material.class);
        for (BlockStep step : plan) {
            if (step.consumeItem() && step.material().name().endsWith(suffix)) {
                required.merge(step.material(), 1, Integer::sum);
            }
        }
        int missing = 0;
        for (Map.Entry<Material, Integer> entry : required.entrySet()) {
            missing += Math.max(0, entry.getValue() - count(actor, entry.getKey()));
        }
        return missing;
    }

    /** Full material bill for the prepared blueprint, grouped by exact Material. */
    Map<Material, Integer> requiredMaterials() {
        Map<Material, Integer> required = new EnumMap<>(Material.class);
        for (BlockStep step : plan) {
            if (step.consumeItem()) required.merge(step.material(), 1, Integer::sum);
        }
        return Map.copyOf(required);
    }

    /**
     * Exact outstanding bill of materials for the currently prepared blueprint.
     * The returned map contains only deficits, never estimates or generic reserves.
     */
    Map<Material, Integer> missingMaterials(Player player) {
        if (player == null || !player.isOnline()) return Map.of();
        actor = player;
        Map<Material, Integer> missing = new EnumMap<>(Material.class);
        for (Map.Entry<Material, Integer> entry : requiredMaterials().entrySet()) {
            int deficit = Math.max(0, entry.getValue() - count(player, entry.getKey()));
            if (deficit > 0) missing.put(entry.getKey(), deficit);
        }
        return Map.copyOf(missing);
    }

    String nextProjectType() {
        return nextProjectType(actor);
    }

    /**
     * Chooses the next settlement project from real conditions around the bot.
     * This is intentionally a short, bounded check; it never scans distant chunks.
     */
    String nextProjectType(Player bot) {
        if (bot != null && bot.isOnline()) {
            actor = bot;
            if (flowerMaterial == null || count(bot, flowerMaterial) < 4) {
                flowerMaterial = firstAvailableFlower();
            }
        }
        int skill = plugin.skills().level("building");
        boolean workshopReady = skill >= 4 && !completedProjects.contains("workshop")
                && (completedProjects.contains("watchtower") || plugin.skills().level("crafting") >= 2);
        if (workshopReady) return "workshop";
        if (skill >= 2 && !completedProjects.contains("watchtower")) return "watchtower";
        if (skill >= 4 && !completedProjects.contains("workshop")) return "workshop";

        if (skill >= 3 && !completedProjects.contains("smeltery")
                && !hasSettlementBlock(Material.FURNACE)) return "smeltery";

        if (skill >= 3 && !completedProjects.contains("storage_hut") && bot != null
                && !hasSettlementBlock(Material.CHEST)
                && (emptySlots(bot) <= 12 || count(bot, Material.CHEST) > 0)) {
            return "storage_hut";
        }

        if (skill >= 3 && !completedProjects.contains("animal_pen") && hasNearbyAnimals(bot)) {
            return "animal_pen";
        }

        if (skill >= 2 && !completedProjects.contains("flower_garden")
                && flowerMaterial != null && count(bot, flowerMaterial) >= 4) {
            return "flower_garden";
        }

        if (skill >= 5 && completedProjects.contains("workshop")
                && !completedProjects.contains("town_hall")
                && completedProjects.contains("watchtower")) return "town_hall";

        if (skill >= 6 && completedProjects.contains("town_hall")
                && !completedProjects.contains("windmill")) return "windmill";

        if (skill >= 5 && completedProjects.contains("workshop")
                && !completedProjects.contains("piston_lab")) return "piston_lab";

        if (skill >= 4 && completedProjects.contains("workshop")) {
            int maximumDecorations = Math.max(0, Math.min(MAX_DECORATIVE_PROJECTS,
                    plugin.getConfig().getInt("building.max-decorative-projects", 6)));
            for (int number = 1; number <= maximumDecorations; number++) {
                String project = "decor_" + number;
                if (!completedProjects.contains(project)) return project;
            }
        }
        return "";
    }

    /**
     * Checks only the already-loaded, compact homestead footprint. No chunk is
     * requested or generated; completed utility blocks suppress duplicate projects.
     */
    private boolean hasSettlementBlock(Material material) {
        if (material == null || homeAnchor == null || homeAnchor.getWorld() == null) return false;
        World world = homeAnchor.getWorld();
        int cx = homeAnchor.getBlockX();
        int cy = homeAnchor.getBlockY();
        int cz = homeAnchor.getBlockZ();
        for (int x = cx - 8; x <= cx + 8; x++) {
            for (int z = cz - 8; z <= cz + 8; z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
                for (int y = Math.max(world.getMinHeight(), cy - 1);
                     y <= Math.min(world.getMaxHeight() - 1, cy + 6); y++) {
                    if (world.getBlockAt(x, y, z).getType() == material) return true;
                }
            }
        }
        return false;
    }

    private int emptySlots(Player bot) {
        int empty = 0;
        for (ItemStack item : bot.getInventory().getStorageContents()) {
            if (item == null || item.getType().isAir()) empty++;
        }
        return empty;
    }

    private boolean hasNearbyAnimals(Player bot) {
        if (bot == null || !bot.isOnline()) return false;
        return bot.getNearbyEntities(24.0, 8.0, 24.0).stream()
                .anyMatch(entity -> entity instanceof org.bukkit.entity.Animals
                        && entity.isValid() && !entity.isDead());
    }

    boolean canBuildProject(Player bot) {
        if (bot == null || !bot.isOnline() || isBuilding() || !completed
                || !plugin.getConfig().getBoolean("building.enabled", true)) return false;
        String next = nextProjectType(bot);
        if (next.isBlank()) return false;
        actor = bot;
        projectType = next;
        choosePalette();
        plan.clear();
        createProjectPlan(projectType);
        return hasAllMaterials();
    }

    boolean startProject(Location anchor) {
        Player bot = plugin.controller().bukkitPlayer();
        if (anchor == null || anchor.getWorld() == null || !canBuildProject(bot)) return false;
        Location settlementAnchor = homeAnchor != null && homeAnchor.getWorld() == anchor.getWorld()
                ? homeAnchor : anchor;
        return startPreparedProject(settlementAnchor);
    }

    /** CI-only end-to-end path; only called when the explicit test JVM property is set. */
    boolean startDecorationSmokeTest(Player bot, Location anchor) {
        if (bot == null || !bot.isOnline() || anchor == null || anchor.getWorld() == null) {
            plugin.getLogger().severe("[IgrokAI] DECORATION_SMOKE_TEST_PREP_FAILED: fake player or anchor is unavailable.");
            return false;
        }
        // A previous autonomous shelter task must not make this isolated CI test
        // depend on whatever the agent happened to be doing before the test began.
        if (isBuilding()) cancel(false);
        actor = bot;
        completed = true;

        // This integration test is specifically for the decorative placement
        // controller, not for strategic project selection. Mark every functional
        // project that normally precedes decoration as already satisfied so new
        // settlement branches cannot change the deterministic test target.
        completedProjects.addAll(Set.of("watchtower", "workshop", "smeltery",
                "storage_hut", "animal_pen", "flower_garden", "piston_lab",
                "town_hall", "windmill"));
        // Always test the first decorative blueprint, even if a test fixture is
        // reused. The actual settlement progression remains unaffected outside CI.
        completedProjects.remove("decor_1");
        plugin.skills().gain("building", 1000);

        String next = nextProjectType(bot);
        if (!"decor_1".equals(next)) {
            plugin.getLogger().severe("[IgrokAI] DECORATION_SMOKE_TEST_PREP_FAILED: expected decor_1, selected="
                    + next + ", buildingLevel=" + plugin.skills().level("building")
                    + ", maxDecor=" + plugin.getConfig().getInt("building.max-decorative-projects", 6));
            return false;
        }
        if (!canBuildProject(bot)) {
            Map<Material, Integer> missing = missingMaterials(bot);
            plugin.getLogger().severe("[IgrokAI] DECORATION_SMOKE_TEST_PREP_FAILED: blueprint material bill not satisfied; "
                    + "missing=" + missing + ", cobblestone=" + count(bot, Material.COBBLESTONE)
                    + ", oakPlanks=" + count(bot, Material.OAK_PLANKS)
                    + ", torches=" + count(bot, Material.TORCH)
                    + ", completed=" + completed + ", active=" + isBuilding()
                    + ", enabled=" + plugin.getConfig().getBoolean("building.enabled", true));
            return false;
        }
        if (!"decor_1".equals(projectType)) {
            plugin.getLogger().severe("[IgrokAI] DECORATION_SMOKE_TEST_PREP_FAILED: prepared wrong project=" + projectType);
            return false;
        }
        if (!startPreparedProject(anchor)) {
            plugin.getLogger().severe("[IgrokAI] DECORATION_SMOKE_TEST_SITE_FAILED: no safe, flat, loaded site was found.");
            return false;
        }
        return true;
    }

    private boolean startPreparedProject(Location anchor) {
        if (actor == null || !actor.isOnline()) return false;
        navigator = new AgentNavigator(actor, plugin.skills());
        workStandPosition = null;
        navigationFailures = 0;
        actorUnavailableSinceMillis = 0L;
        Location site = findSite(anchor);
        if (site == null) {
            plan.clear();
            return false;
        }
        base = site;
        cursor = 0;
        placed = 0;
        int interval = Math.max(1, plugin.getConfig().getInt("building.block-interval-ticks", 2));
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::runPlacementSafely, 1L, interval);
        return true;
    }

    boolean start(Location anchor, Player ignoredPlacingPlayer) {
        if (completed) return startProject(anchor);
        if (isBuilding() || !plugin.getConfig().getBoolean("building.enabled", true)
                || anchor == null || anchor.getWorld() == null) return false;

        // The fake player is the builder and pays the materials; a command sender
        // cannot accidentally donate or duplicate blocks from their own inventory.
        Player chosenActor = plugin.controller().bukkitPlayer();
        if (chosenActor == null || !chosenActor.isOnline()) return false;
        actor = chosenActor;
        navigator = new AgentNavigator(actor, plugin.skills());
        workStandPosition = null;
        navigationFailures = 0;
        actorUnavailableSinceMillis = 0L;
        projectType = "shelter";
        choosePalette();
        plan.clear();
        createProjectPlan(projectType);
        if (!hasAllMaterials()) {
            plan.clear();
            return false;
        }

        Location site = findSite(anchor);
        if (site == null) {
            plan.clear();
            return false;
        }

        base = site;
        cursor = 0;
        placed = 0;
        int interval = Math.max(1, plugin.getConfig().getInt("building.block-interval-ticks", 2));
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::runPlacementSafely, 1L, interval);
        return true;
    }

    void cancel(boolean announce) {
        boolean wasActive = task != null || resumePending || pausedForCombat;
        // Invalidate asynchronous chunk-load callbacks so a cancelled project
        // cannot unexpectedly restart itself after the user or planner stops it.
        resumeGeneration++;
        resumePending = false;
        pausedForCombat = false;
        resumeAttempts = 0;
        if (task != null) {
            task.cancel();
            task = null;
        }
        actorUnavailableSinceMillis = 0L;
        if (!wasActive) return;
        plan.clear();
        workStandPosition = null;
        if (navigator != null) navigator.stop();
    }

    private void choosePalette() {
        wallMaterial = mostCommonSuffix("_PLANKS", Material.OAK_PLANKS);
        decorationLightMaterial = count(actor, Material.TORCH) >= 4 ? Material.TORCH : null;
        glassMaterial = count(actor, Material.GLASS_PANE) >= 3 ? Material.GLASS_PANE
                : count(actor, Material.GLASS) >= 3 ? Material.GLASS : null;
        doorMaterial = firstAvailableDoor();
        fenceMaterial = woodFamilyMaterial("_FENCE", Material.OAK_FENCE);
        gateMaterial = woodFamilyMaterial("_FENCE_GATE", Material.OAK_FENCE_GATE);
        flowerMaterial = firstAvailableFlower();
    }

    private Material woodFamilyMaterial(String suffix, Material fallback) {
        String name = wallMaterial == null ? "" : wallMaterial.name();
        if (name.endsWith("_PLANKS")) {
            Material matching = Material.matchMaterial(name.substring(0, name.length() - "_PLANKS".length()) + suffix);
            if (matching != null && matching.isBlock()) return matching;
        }
        return fallback;
    }

    private Material firstAvailableFlower() {
        Material[] flowers = {
                Material.POPPY, Material.DANDELION, Material.BLUE_ORCHID, Material.ALLIUM,
                Material.AZURE_BLUET, Material.RED_TULIP, Material.ORANGE_TULIP,
                Material.WHITE_TULIP, Material.PINK_TULIP, Material.OXEYE_DAISY,
                Material.CORNFLOWER, Material.LILY_OF_THE_VALLEY
        };
        for (Material flower : flowers) if (count(actor, flower) >= 4) return flower;
        return null;
    }

    private Material mostCommonSuffix(String suffix, Material fallback) {
        Material best = fallback;
        int bestCount = 0;
        for (Material material : Material.values()) {
            if (!material.name().endsWith(suffix)) continue;
            int amount = count(actor, material);
            if (amount > bestCount) {
                bestCount = amount;
                best = material;
            }
        }
        // Choose the same wood family as the logs when no planks exist yet.
        // Otherwise an oak fallback could make a spruce-woodcutter unable to
        // satisfy the blueprint even though it already owns the right raw wood.
        if (bestCount == 0 && "_PLANKS".equals(suffix) && actor != null) {
            Map<Material, Integer> available = new EnumMap<>(Material.class);
            for (int slot = 0; slot < 36; slot++) {
                ItemStack stack = actor.getInventory().getItem(slot);
                if (stack == null || stack.getType().isAir()) continue;
                Material planks = BlockKnowledge.planksForLog(stack.getType());
                if (planks != null) available.merge(planks, stack.getAmount(), Integer::sum);
            }
            for (Map.Entry<Material, Integer> entry : available.entrySet()) {
                if (entry.getValue() > bestCount) {
                    bestCount = entry.getValue();
                    best = entry.getKey();
                }
            }
        }
        return best;
    }

    private Material firstAvailableDoor() {
        for (Material material : Material.values()) {
            if (material.name().endsWith("_DOOR") && count(actor, material) >= 1) return material;
        }
        return null;
    }

    private void runPlacementSafely() {
        try {
            placeNextBlock();
        } catch (RuntimeException error) {
            plugin.reportRuntimeError("builder", error);
            if (task != null) {
                task.cancel();
                task = null;
            }
            actorUnavailableSinceMillis = 0L;
            resumeGeneration++;
            resumePending = false;
            resumeAttempts = 0;
            if (navigator != null) navigator.stop();
            plan.clear();
            workStandPosition = null;
        }
    }

    private void placeNextBlock() {
        if (task == null || resumePending) return;
        if (cursor >= plan.size()) {
            finish();
            return;
        }
        Player currentBot = plugin.controller().bukkitPlayer();
        if (currentBot == null || !currentBot.isOnline() || currentBot.isDead()) {
            // Preserve a project through delayed chunk loading and server lag.
            // A wall-clock timeout avoids depending on the configurable build speed.
            if (actorUnavailableSinceMillis == 0L) actorUnavailableSinceMillis = System.currentTimeMillis();
            if (System.currentTimeMillis() - actorUnavailableSinceMillis >= 60_000L) {
                stopForSafety("Строительство остановлено: бот не вернулся после возрождения в течение минуты.");
            }
            return;
        }
        if (actor == null || !actor.isOnline() || actor.isDead()
                || actor.getEntityId() != currentBot.getEntityId()) {
            // Death/respawn replaces the fake ServerPlayer. The old navigator
            // still holds the removed entity, so rebind it before placing more blocks.
            actor = currentBot;
            navigator = new AgentNavigator(actor, plugin.skills());
            workStandPosition = null;
            resetNavigationRecovery();
            navigationFailures = 0;
            beginResumeChunkLoad();
            return;
        }
        actorUnavailableSinceMillis = 0L;

        BlockStep step = plan.get(cursor);
        if (isForbiddenMaterial(step.material())) {
            stopForSafety("Строительство остановлено: этот материал запрещён моими правилами безопасности.");
            return;
        }
        if (step.consumeItem() && count(actor, step.material()) < 1) {
            stopForSafety("Строительство остановлено: в инвентаре закончился материал " + step.material() + ".");
            return;
        }

        World world = base.getWorld();
        int x = base.getBlockX() + step.x();
        int y = base.getBlockY() + step.y();
        int z = base.getBlockZ() + step.z();
        if (!world.isChunkLoaded(x >> 4, z >> 4)) {
            // Chunk tickets can disappear after long travel or a respawn. Reload
            // only this compact project's footprint asynchronously, then continue.
            beginResumeChunkLoad();
            return;
        }
        Block target = world.getBlockAt(x, y, z);
        if (!target.isEmpty()) {
            stopForSafety("Строительство остановлено: место для следующего блока занято.");
            return;
        }
        if (actor.getGameMode() != GameMode.SURVIVAL) {
            stopForSafety("Строительство остановлено: бот должен находиться в режиме выживания.");
            return;
        }

        // A normal survival player must physically reach the block and have line of sight.
        if (!withinPlacementReach(target)) {
            if (navigator == null) navigator = new AgentNavigator(actor, plugin.skills());
            if (workStandPosition == null || !isSafeStandingSpot(workStandPosition)) {
                workStandPosition = findBuildStandPosition(target);
                resetNavigationAttempt();
            }
            if (workStandPosition == null) {
                stopForSafety("Не нашёл безопасное место, откуда можно поставить следующий блок.");
                return;
            }
            double distanceSquared = actor.getLocation().distanceSquared(workStandPosition);
            if (!reachedBuildStand(workStandPosition)) {
                // moveTo can keep returning true while a geometrically valid route
                // is physically blocked by the structure just built. Track real
                // displacement rather than trusting the navigator's return value.
                observeNavigationProgress(distanceSquared);
                if (stalledNavigationChecks >= 40) {
                    rejectedStandPositions.add(standKey(workStandPosition));
                    navigationFailures++;
                    if (navigator != null) navigator.stop();
                    workStandPosition = null;
                    resetNavigationAttempt();
                    if (navigationFailures > 16) {
                        stopForSafety("Не удалось найти достижимую точку подхода к блоку после нескольких безопасных обходов.");
                    }
                    return;
                }

                boolean moving = navigator.moveTo(workStandPosition);
                if (!moving && actor.getLocation().distanceSquared(workStandPosition) > 0.64) {
                    navigationFailures++;
                    if (navigationFailures > 16) {
                        rejectedStandPositions.add(standKey(workStandPosition));
                        if (navigator != null) navigator.stop();
                        workStandPosition = null;
                        resetNavigationAttempt();
                    }
                }
                return;
            }
            resetNavigationAttempt();
            if (!withinPlacementReach(target)) {
                // Navigator arrival uses a smaller horizontal tolerance than the
                // former 0.8-block builder threshold. A nearby candidate may be
                // geometrically valid but the actual player's eye ray can still be
                // blocked from the edge of that cell. Reject this exact viewpoint
                // and try another side instead of repeatedly selecting it.
                rejectedStandPositions.add(standKey(workStandPosition));
                navigationFailures++;
                workStandPosition = null;
                if (navigationFailures > 64) {
                    stopForSafety("Не удалось подобрать точку подхода после перебора доступных сторон.");
                }
                return;
            }
        }

        BlockPlaceEvent event = new BlockPlaceEvent(target, target.getState(),
                target.getRelative(BlockFace.DOWN), new ItemStack(step.material()),
                actor, true, EquipmentSlot.HAND);
        Bukkit.getPluginManager().callEvent(event);
        if (event.isCancelled() || !event.canBuild()) {
            stopForSafety("Строительство остановлено: сервер или другой плагин запретил ставить блоки здесь.");
            return;
        }

        BlockData data = step.data() == null ? step.material().createBlockData() : step.data().clone();
        // Keep ordinary building physics throttled, but let the power block
        // notify its adjacent piston when the redstone test rig is completed.
        boolean activateMechanism = "piston_lab".equals(projectType)
                && step.material() == Material.REDSTONE_BLOCK;
        target.setBlockData(data, activateMechanism);
        if (step.consumeItem()) consumeOne(actor, step.material());
        cursor++;
        placed++;
        workStandPosition = null;
        resetNavigationRecovery();
        navigationFailures = 0;
        if (cursor >= plan.size()) finish();
    }

    private boolean hasAllMaterials() {
        Map<Material, Integer> required = new EnumMap<>(Material.class);
        for (BlockStep step : plan) {
            if (step.consumeItem()) required.merge(step.material(), 1, Integer::sum);
        }
        for (Map.Entry<Material, Integer> entry : required.entrySet()) {
            if (count(actor, entry.getKey()) < entry.getValue()) return false;
        }
        return true;
    }

    private int count(Player player, Material material) {
        if (player == null || material == null) return 0;
        int total = 0;
        for (int slot = 0; slot < 36; slot++) {
            ItemStack item = player.getInventory().getItem(slot);
            if (item != null && item.getType() == material) total += item.getAmount();
        }
        return total;
    }

    private void consumeOne(Player player, Material material) {
        for (int slot = 0; slot < 36; slot++) {
            ItemStack item = player.getInventory().getItem(slot);
            if (item == null || item.getType() != material) continue;
            if (item.getAmount() <= 1) player.getInventory().setItem(slot, null);
            else {
                item.setAmount(item.getAmount() - 1);
                player.getInventory().setItem(slot, item);
            }
            return;
        }
    }

    private boolean withinPlacementReach(Block target) {
        // Survival players click a visible supporting block face to place into
        // the adjacent air cell. A high torch or roof block can be placeable even
        // when the empty target cell's centre is hidden by its support block.
        return BlockPerception.canPlaceAt(actor.getEyeLocation(), target, 4.5);
    }

    /**
     * Matches AgentNavigator's actual arrival tolerance: horizontal distance
     * only, plus the same vertical allowance. Using a 3-D 0.8-block radius here
     * could declare arrival before the navigator had reached its target cell.
     */
    private boolean reachedBuildStand(Location destination) {
        if (actor == null || destination == null || destination.getWorld() != actor.getWorld()) return false;
        Location current = actor.getLocation();
        double dx = current.getX() - destination.getX();
        double dz = current.getZ() - destination.getZ();
        return dx * dx + dz * dz < 0.28
                && Math.abs(current.getY() - destination.getY()) < 1.1;
    }

    private void resetNavigationAttempt() {
        lastNavigationPosition = null;
        lastNavigationDistanceSquared = Double.POSITIVE_INFINITY;
        stalledNavigationChecks = 0;
    }

    private void resetNavigationRecovery() {
        resetNavigationAttempt();
        rejectedStandPositions.clear();
    }

    private void observeNavigationProgress(double distanceSquared) {
        Location current = actor == null ? null : actor.getLocation();
        boolean moved = current != null && lastNavigationPosition != null
                && current.distanceSquared(lastNavigationPosition) >= 0.0256;
        boolean closer = distanceSquared < lastNavigationDistanceSquared - 0.0256;
        if (moved || closer) stalledNavigationChecks = 0;
        else stalledNavigationChecks++;
        lastNavigationDistanceSquared = distanceSquared;
        lastNavigationPosition = current == null ? null : current.clone();
    }

    private String standKey(Location location) {
        return location.getBlockX() + ":" + location.getBlockY() + ":" + location.getBlockZ();
    }

    private Location findBuildStandPosition(Block target) {
        if (navigator == null) navigator = new AgentNavigator(actor, plugin.skills());
        World world = target.getWorld();
        Location center = target.getLocation().add(0.5, 0.5, 0.5);
        Location current = actor.getLocation();
        Location best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (int radius = 1; radius <= 6; radius++) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != radius) continue;
                    // Include ground-level footholds for roof and upper-wall blocks.
                    // Restricting this to targetY-1..targetY+3 made elevated blocks
                    // impossible to reach once the bot had finished the lower walls.
                    for (int dy = -8; dy <= 5; dy++) {
                        Location candidate = new Location(world, target.getX() + dx + 0.5,
                                target.getY() + dy, target.getZ() + dz + 0.5,
                                current.getYaw(), 0.0F);
                        if (!isSafeStandingSpot(candidate)
                                || rejectedStandPositions.contains(standKey(candidate))) continue;
                        Location eye = candidate.clone().add(0.0, 1.62, 0.0);
                        Vector direction = center.toVector().subtract(eye.toVector());
                        double distance = direction.length();
                        // The target may be a high air cell whose supporting
                        // block is still within normal player reach. The actual
                        // support-face ray check below enforces the 4.5-block limit.
                        if (distance < 0.1 || distance > 6.5) continue;
                        if (!BlockPerception.canPlaceAt(eye, target, 4.5)) continue;
                        double score = current.distanceSquared(candidate) + Math.min(distance, 4.5) * 0.15;
                        if (score < bestScore) {
                            bestScore = score;
                            best = candidate;
                        }
                    }
                }
            }
        }
        return best;
    }

    private boolean isSafeStandingSpot(Location location) {
        if (location == null || location.getWorld() == null) return false;
        World world = location.getWorld();
        int x = location.getBlockX();
        int y = location.getBlockY();
        int z = location.getBlockZ();
        if (y <= world.getMinHeight() || y + 1 >= world.getMaxHeight()
                || !world.isChunkLoaded(x >> 4, z >> 4)
                || !world.getWorldBorder().isInside(location)) return false;
        if (navigator != null && !navigator.canStandAt(location)) return false;
        Block feet = world.getBlockAt(x, y, z);
        Block head = world.getBlockAt(x, y + 1, z);
        Block floor = world.getBlockAt(x, y - 1, z);
        return feet.isPassable() && head.isPassable() && !feet.isLiquid() && !head.isLiquid()
                && !isHazard(feet.getType()) && !isHazard(head.getType())
                && floor.getType().isSolid() && !floor.isLiquid() && !isHazard(floor.getType());
    }

    private boolean isHazard(Material material) {
        return switch (material) {
            case FIRE, SOUL_FIRE, MAGMA_BLOCK, CACTUS, CAMPFIRE, SOUL_CAMPFIRE,
                    WITHER_ROSE, SWEET_BERRY_BUSH, POWDER_SNOW, POINTED_DRIPSTONE -> true;
            default -> false;
        };
    }

    private void stopForSafety(String message) {
        cancel(false);
        if (message != null && !message.isBlank()) {
            plugin.getLogger().warning("[Igrok] Construction stopped for safety: " + message);
        }
    }

    private void finish() {
        if (task != null) task.cancel();
        task = null;
        resumeGeneration++;
        resumePending = false;
        pausedForCombat = false;
        resumeAttempts = 0;
        actorUnavailableSinceMillis = 0L;
        if ("shelter".equals(projectType)) {
            completed = true;
            homeAnchor = base == null ? homeAnchor : base.clone();
        } else completedProjects.add(projectType);
        plan.clear();
        workStandPosition = null;
        if (navigator != null) navigator.stop();
        plugin.skills().gain("building", 4);
        if (isDecorationProject(projectType)) {
            plugin.skills().gain("decoration", 12);
            plugin.skills().gain("architecture", 6);
            plugin.skills().gain("creativity", 4);
        }
    }

    static boolean decorationBlueprintSelfTest() {
        HouseBuilder test = new HouseBuilder(null);
        test.wallMaterial = Material.OAK_PLANKS;
        test.flowerMaterial = Material.POPPY;
        for (Material lighting : new Material[]{null, Material.TORCH}) {
            test.decorationLightMaterial = lighting;
            Set<String> distinctBlueprints = new HashSet<>();
            for (int number = 1; number <= 16; number++) {
                test.plan.clear();
                test.createDecorationPlan(number);
                if (test.plan.size() < 8 || test.plan.size() > 48) return false;
                Set<String> coordinates = new HashSet<>();
                List<String> signatureParts = new ArrayList<>();
                for (BlockStep step : test.plan) {
                    String key = step.x() + ":" + step.y() + ":" + step.z();
                    if (!coordinates.add(key) || step.material() == null
                            || test.isForbiddenMaterial(step.material())
                            || Math.abs(step.x()) > 4 || Math.abs(step.z()) > 4
                            || step.y() < 0 || step.y() > 4) return false;
                    signatureParts.add(key + ":" + step.material().name());
                    if (step.material() == Material.TORCH) {
                        String support = step.x() + ":" + (step.y() - 1) + ":" + step.z();
                        if (!coordinates.contains(support)) return false;
                    }
                }
                signatureParts.sort(String::compareTo);
                if (!distinctBlueprints.add(String.join("|", signatureParts))) return false;
            }
            if (distinctBlueprints.size() != 16) return false;
        }
        return true;
    }

    static boolean settlementBlueprintSelfTest() {
        HouseBuilder test = new HouseBuilder(null);
        test.wallMaterial = Material.OAK_PLANKS;
        test.glassMaterial = Material.GLASS_PANE;
        test.doorMaterial = Material.OAK_DOOR;
        test.fenceMaterial = Material.OAK_FENCE;
        test.gateMaterial = Material.OAK_FENCE_GATE;
        test.flowerMaterial = Material.POPPY;
        for (String type : List.of("shelter", "watchtower", "workshop", "storage_hut",
                "animal_pen", "smeltery", "flower_garden", "piston_lab",
                "town_hall", "windmill",
                "decor_1", "decor_2", "decor_3", "decor_4",
                "decor_5", "decor_6", "decor_7", "decor_8", "decor_9", "decor_10",
                "decor_11", "decor_12", "decor_13", "decor_14", "decor_15", "decor_16")) {
            test.plan.clear();
            test.createProjectPlan(type);
            if (test.plan.isEmpty() || test.plan.size() > 120) return false;
            Set<String> coordinates = new HashSet<>();
            for (BlockStep step : test.plan) {
                String key = step.x() + ":" + step.y() + ":" + step.z();
                if (!coordinates.add(key) || step.material() == null
                        || test.isForbiddenMaterial(step.material())
                        || Math.abs(step.x()) > 4 || Math.abs(step.z()) > 4
                        || step.y() < 0 || step.y() > 4) return false;
                if (step.consumeItem() && !step.material().isItem()) return false;
            }
        }
        return true;
    }

    private Location findSite(Location anchor) {
        World world = anchor.getWorld();
        int radius = Math.max(12, Math.min(20, plugin.getConfig().getInt("building.search-radius", 16)));
        int originX = anchor.getBlockX();
        int originZ = anchor.getBlockZ();
        List<int[]> offsets = new ArrayList<>();
        for (int dx = -radius; dx <= radius; dx += 2) {
            for (int dz = -radius; dz <= radius; dz += 2) {
                int distanceSquared = dx * dx + dz * dz;
                if (distanceSquared >= 36 && distanceSquared <= radius * radius) {
                    offsets.add(new int[]{dx, dz, distanceSquared});
                }
            }
        }
        offsets.sort(Comparator.comparingInt(offset -> offset[2]));

        Location best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        int suitableCandidates = 0;
        // Examine a small, distance-ordered shortlist. The first open patch is
        // not automatically the best place for a long-term home.
        for (int[] offset : offsets) {
            int centerX = originX + offset[0];
            int centerZ = originZ + offset[1];
            if (!isAreaLoaded(world, centerX, centerZ)) continue;
            int groundY = world.getHighestBlockYAt(centerX, centerZ);
            if (!isSuitableSite(world, centerX, centerZ, groundY)) continue;

            double distance = Math.sqrt(offset[2]);
            double roughness = nearbyTerrainRoughness(world, centerX, centerZ, groundY);
            int nearbyTrees = nearbyTreeColumns(world, centerX, centerZ);
            double waterDistance = nearestWaterDistance(world, centerX, centerZ);
            double score = homeSiteScore(distance, Math.abs(groundY - anchor.getBlockY()),
                    roughness, nearbyTrees, waterDistance);
            if (score < bestScore) {
                bestScore = score;
                best = new Location(world, centerX, groundY + 1, centerZ);
            }
            suitableCandidates++;
            if (suitableCandidates >= 8) break;
        }
        if (best != null) {
            plugin.getLogger().fine("[IgrokAI] HOME_SITE_SELECTED at="
                    + best.getBlockX() + "," + best.getBlockY() + "," + best.getBlockZ()
                    + " score=" + String.format(java.util.Locale.ROOT, "%.2f", bestScore));
        }
        return best;
    }

    /** Lower score prefers accessible, level sites with useful surroundings. */
    static double homeSiteScore(double distance, double heightDelta, double roughness,
                                int nearbyTrees, double waterDistance) {
        double waterPenalty;
        if (!Double.isFinite(waterDistance)) {
            waterPenalty = 2.0;
        } else {
            waterPenalty = Math.abs(waterDistance - 7.0) * 0.22;
            if (waterDistance < 4.0) waterPenalty += 2.5;
        }
        return Math.max(0.0, distance) * 0.22
                + Math.max(0.0, heightDelta) * 0.65
                + Math.max(0.0, roughness) * 0.55
                - Math.min(8, Math.max(0, nearbyTrees)) * 0.45
                + waterPenalty;
    }

    static boolean homeSiteSelectionSelfTest() {
        double nearBare = homeSiteScore(6.0, 0.0, 0.0, 0, Double.POSITIVE_INFINITY);
        double resourceReady = homeSiteScore(10.0, 0.0, 0.5, 6, 8.0);
        double steep = homeSiteScore(8.0, 5.0, 6.0, 6, 8.0);
        double flooded = homeSiteScore(8.0, 0.0, 0.0, 4, 1.0);
        return resourceReady < nearBare && resourceReady < steep && resourceReady < flooded;
    }

    static boolean shelterBlueprintSelfTest() {
        HouseBuilder test = new HouseBuilder(null);
        test.wallMaterial = Material.OAK_PLANKS;
        test.glassMaterial = Material.GLASS_PANE;
        test.doorMaterial = Material.OAK_DOOR;
        test.plan.clear();
        test.createProjectPlan("shelter");
        if (test.plan.size() < 60 || test.plan.size() > 100) return false;

        boolean floor = false;
        boolean roofLower = false;
        boolean roofUpper = false;
        boolean window = false;
        boolean porch = false;
        boolean lowerDoor = false;
        boolean upperDoor = false;
        Set<String> occupied = new HashSet<>();
        for (BlockStep step : test.plan) {
            String key = step.x() + ":" + step.y() + ":" + step.z();
            if (!occupied.add(key) || test.isForbiddenMaterial(step.material())) return false;
            if (step.y() == 0 && step.x() == -2 && step.z() == -2
                    && step.material() == Material.COBBLESTONE) floor = true;
            if (step.y() == 3 && step.x() == 0 && step.z() == 0) roofLower = true;
            if (step.y() == 4 && step.x() == 0 && step.z() == 0) roofUpper = true;
            if (step.material() == Material.GLASS_PANE) window = true;
            if (step.z() == 4 && step.y() == 1 && Math.abs(step.x()) == 1) porch = true;
            if (step.x() == 0 && step.z() == 2 && step.material() == Material.OAK_DOOR
                    && step.data() instanceof Door door && door.getHalf() == Bisected.Half.BOTTOM) lowerDoor = true;
            if (step.x() == 0 && step.z() == 2 && step.material() == Material.OAK_DOOR
                    && step.data() instanceof Door door && door.getHalf() == Bisected.Half.TOP) upperDoor = true;
        }
        return floor && roofLower && roofUpper && window && porch && lowerDoor && upperDoor;
    }

    private double nearbyTerrainRoughness(World world, int centerX, int centerZ, int groundY) {
        int[][] samples = {{-6, 0}, {6, 0}, {0, -6}, {0, 6},
                {-5, -5}, {-5, 5}, {5, -5}, {5, 5}};
        double total = 0.0;
        int measured = 0;
        for (int[] sample : samples) {
            int x = centerX + sample[0];
            int z = centerZ + sample[1];
            if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                total += 4.0;
                measured++;
                continue;
            }
            int y = world.getHighestBlockYAt(x, z);
            total += Math.min(8, Math.abs(y - groundY));
            measured++;
        }
        return measured == 0 ? 8.0 : total / measured;
    }

    private int nearbyTreeColumns(World world, int centerX, int centerZ) {
        int trees = 0;
        for (int dx = -9; dx <= 9; dx += 2) {
            for (int dz = -9; dz <= 9; dz += 2) {
                if (Math.max(Math.abs(dx), Math.abs(dz)) < 5) continue;
                int x = centerX + dx;
                int z = centerZ + dz;
                if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
                int y = world.getHighestBlockYAt(x, z);
                for (int offset = 0; offset <= 4; offset++) {
                    if (y - offset <= world.getMinHeight()) break;
                    String name = world.getBlockAt(x, y - offset, z).getType().name();
                    if (name.endsWith("_LOG") || name.endsWith("_WOOD")
                            || name.endsWith("_STEM") || name.endsWith("_HYPHAE")) {
                        trees++;
                        break;
                    }
                }
                if (trees >= 12) return trees;
            }
        }
        return trees;
    }

    private double nearestWaterDistance(World world, int centerX, int centerZ) {
        double best = Double.POSITIVE_INFINITY;
        for (int dx = -12; dx <= 12; dx += 2) {
            for (int dz = -12; dz <= 12; dz += 2) {
                int distanceSquared = dx * dx + dz * dz;
                if (distanceSquared < 16 || distanceSquared > 144) continue;
                int x = centerX + dx;
                int z = centerZ + dz;
                if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
                int y = world.getHighestBlockYAt(x, z);
                boolean water = world.getBlockAt(x, y, z).getType() == Material.WATER
                        || world.getBlockAt(x, y - 1, z).getType() == Material.WATER
                        || world.getBlockAt(x, y + 1, z).getType() == Material.WATER;
                if (water) best = Math.min(best, Math.sqrt(distanceSquared));
            }
        }
        return best;
    }

    private boolean isAreaLoaded(World world, int centerX, int centerZ) {
        for (int x = centerX - 4; x <= centerX + 4; x++) {
            for (int z = centerZ - 4; z <= centerZ + 4; z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) return false;
            }
        }
        return true;
    }

    private boolean isSuitableSite(World world, int centerX, int centerZ, int groundY) {
        if (groundY <= world.getMinHeight() || groundY + 6 >= world.getMaxHeight()) return false;
        for (int x = centerX - 4; x <= centerX + 4; x++) {
            for (int z = centerZ - 4; z <= centerZ + 4; z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) return false;
                Location borderCheck = new Location(world, x + 0.5, groundY, z + 0.5);
                if (!world.getWorldBorder().isInside(borderCheck)) return false;
                if (world.getHighestBlockYAt(x, z) != groundY) return false;
                Block ground = world.getBlockAt(x, groundY, z);
                Material groundType = ground.getType();
                if (!groundType.isSolid() || ground.isLiquid() || groundType.hasGravity()
                        || groundType.name().contains("LEAVES")) return false;
                for (int y = groundY + 1; y <= groundY + 5; y++) {
                    if (!world.getBlockAt(x, y, z).isEmpty()) return false;
                }
            }
        }
        return true;
    }

    private boolean isForbiddenMaterial(Material material) {
        String name = material.name();
        return name.equals("TNT") || name.equals("FIRE") || name.equals("SOUL_FIRE")
                || name.equals("CAMPFIRE") || name.equals("SOUL_CAMPFIRE")
                || name.equals("FIRE_CHARGE");
    }

    private void createProjectPlan(String type) {
        plan.clear();
        if (isDecorationProject(type)) {
            int number = Integer.parseInt(type.substring("decor_".length()));
            createDecorationPlan(number);
            return;
        }
        switch (type) {
            case "watchtower" -> createWatchtowerPlan();
            case "workshop" -> createWorkshopPlan();
            case "piston_lab" -> createPistonLabPlan();
            case "town_hall" -> createTownHallPlan();
            case "windmill" -> createWindmillPlan();
            case "storage_hut" -> createStorageHutPlan();
            case "animal_pen" -> createAnimalPenPlan();
            case "smeltery" -> createSmelteryPlan();
            case "flower_garden" -> createFlowerGardenPlan();
            default -> createCabinPlan();
        }
    }

    private void createStorageHutPlan() {
        // A compact store: stone footing, door-sized entrance, optional window,
        // timber roof and a real chest the inventory manager can use.
        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) add(x, 0, z, Material.COBBLESTONE);
        }
        for (int y = 1; y <= 2; y++) {
            for (int x = -1; x <= 1; x++) {
                for (int z = -1; z <= 1; z++) {
                    if (Math.abs(x) != 1 && Math.abs(z) != 1) continue;
                    if (z == 1 && x == 0) continue;
                    if (glassMaterial != null && y == 2 && x == 0 && z == -1) continue;
                    add(x, y, z, wallMaterial);
                }
            }
        }
        if (doorMaterial != null) {
            Door lower = (Door) doorMaterial.createBlockData();
            lower.setFacing(BlockFace.SOUTH);
            lower.setHalf(Bisected.Half.BOTTOM);
            Door upper = (Door) lower.clone();
            upper.setHalf(Bisected.Half.TOP);
            addData(0, 1, 1, doorMaterial, lower, true);
            addData(0, 2, 1, doorMaterial, upper, false);
        }
        if (glassMaterial != null) add(0, 2, -1, glassMaterial);
        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) add(x, 3, z, wallMaterial);
        }
        add(0, 1, 0, Material.CHEST);
    }

    private void createAnimalPenPlan() {
        // A fenced 5x5 paddock with a real gate and a small stone feed pad.
        for (int x = -2; x <= 2; x++) {
            for (int z = -2; z <= 2; z++) {
                if (Math.abs(x) != 2 && Math.abs(z) != 2) continue;
                if (x == 0 && z == 2) continue;
                add(x, 0, z, fenceMaterial == null ? Material.OAK_FENCE : fenceMaterial);
            }
        }
        Material gate = gateMaterial == null ? Material.OAK_FENCE_GATE : gateMaterial;
        addData(0, 0, 2, gate, gate.createBlockData(), true);
        add(-1, 0, 0, Material.COBBLESTONE);
        add(1, 0, 0, Material.COBBLESTONE);
    }

    private void createSmelteryPlan() {
        // Open-sided covered furnace station with a nonflammable base.
        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) add(x, 0, z, Material.COBBLESTONE);
        }
        for (int x : new int[]{-1, 1}) {
            for (int z : new int[]{-1, 1}) {
                add(x, 1, z, wallMaterial);
                add(x, 2, z, wallMaterial);
            }
        }
        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) {
                if (Math.abs(x) == 1 || Math.abs(z) == 1) add(x, 3, z, wallMaterial);
            }
        }
        add(0, 1, 0, Material.FURNACE);
    }

    private void createFlowerGardenPlan() {
        // Cross-shaped stone paths and four real flowers on the natural soil.
        for (int x = -2; x <= 2; x++) {
            for (int z = -2; z <= 2; z++) {
                if (Math.abs(x) == 2 || Math.abs(z) == 2 || x == 0 || z == 0) {
                    add(x, 0, z, Material.COBBLESTONE);
                }
            }
        }
        if (flowerMaterial != null) {
            add(-1, 0, -1, flowerMaterial);
            add(1, 0, -1, flowerMaterial);
            add(-1, 0, 1, flowerMaterial);
            add(1, 0, 1, flowerMaterial);
        }
    }

    private static boolean isDecorationProject(String type) {
        if (type == null || !type.startsWith("decor_")) return false;
        try {
            int number = Integer.parseInt(type.substring("decor_".length()));
            return number >= 1 && number <= MAX_DECORATIVE_PROJECTS;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    /**
     * A small, resource-paid decoration project. Designs use only common blocks
     * already collected by the survival loop; no generated blocks, commands,
     * chunk force-loading, or unsafe light/fire sources are involved.
     */
    private void createDecorationPlan(int number) {
        switch (Math.floorMod(number - 1, 16)) {
            case 0 -> {
                // Open courtyard: a one-block gate, diamond paving and four lantern pillars.
                for (int x = -2; x <= 2; x++) {
                    for (int z = -2; z <= 2; z++) {
                        if (Math.abs(x) == 2 || Math.abs(z) == 2) {
                            // Keep the middle of the south side open so the builder can enter.
                            if (z == 2 && x == 0) continue;
                            add(x, 0, z, Material.COBBLESTONE);
                        } else if ((x == 0 && z == 0)
                                || (Math.abs(x) == 1 && Math.abs(z) == 1)) {
                            add(x, 0, z, Material.COBBLESTONE);
                        }
                    }
                }
                for (int x : new int[]{-2, 2}) {
                    for (int z : new int[]{-2, 2}) {
                        add(x, 1, z, wallMaterial);
                        add(x, 2, z, wallMaterial);
                        if (decorationLightMaterial != null) add(x, 3, z, decorationLightMaterial);
                    }
                }
            }
            case 1 -> {
                // Short paved walk with paired entrance markers.
                for (int z = -3; z <= 3; z++) add(0, 0, z, Material.COBBLESTONE);
                for (int z : new int[]{-3, -1, 1, 3}) {
                    add(-1, 0, z, wallMaterial);
                    add(1, 0, z, wallMaterial);
                }
                for (int z : new int[]{-3, 3}) {
                    add(-1, 1, z, wallMaterial);
                    add(1, 1, z, wallMaterial);
                    if (decorationLightMaterial != null) {
                        add(-1, 2, z, decorationLightMaterial);
                        add(1, 2, z, decorationLightMaterial);
                    }
                }
            }
            case 2 -> {
                // Compact open pavilion: stone floor, timber posts and a roof ring.
                for (int x = -1; x <= 1; x++) {
                    for (int z = -1; z <= 1; z++) add(x, 0, z, Material.COBBLESTONE);
                }
                for (int x : new int[]{-1, 1}) {
                    for (int z : new int[]{-1, 1}) {
                        for (int y = 1; y <= 3; y++) add(x, y, z, wallMaterial);
                    }
                }
                for (int x = -1; x <= 1; x++) {
                    for (int z = -1; z <= 1; z++) {
                        if (Math.abs(x) == 1 || Math.abs(z) == 1) add(x, 4, z, wallMaterial);
                    }
                }
            }
            case 3 -> {
                // Diamond mosaic and four short timber corner columns.
                for (int x = -2; x <= 2; x++) {
                    for (int z = -2; z <= 2; z++) {
                        if (Math.abs(x) + Math.abs(z) <= 2) {
                            if (Math.abs(x) == 1 && z == 0 || Math.abs(z) == 1 && x == 0) {
                                add(x, 0, z, wallMaterial);
                            } else {
                                add(x, 0, z, Material.COBBLESTONE);
                            }
                        }
                    }
                }
                for (int[] column : new int[][]{{-2, 0}, {2, 0}, {0, -2}, {0, 2}}) {
                    add(column[0], 1, column[1], wallMaterial);
                    add(column[0], 2, column[1], wallMaterial);
                    if (decorationLightMaterial != null) {
                        add(column[0], 3, column[1], decorationLightMaterial);
                    }
                }
            }
            case 4 -> {
                // A small civic monument with a stepped plinth and central column.
                for (int x = -2; x <= 2; x++) {
                    for (int z = -2; z <= 2; z++) {
                        if (Math.abs(x) == 2 || Math.abs(z) == 2) {
                            add(x, 0, z, Material.COBBLESTONE);
                        } else if (Math.abs(x) == 1 || Math.abs(z) == 1) {
                            add(x, 0, z, wallMaterial);
                        }
                    }
                }
                add(0, 0, 0, Material.COBBLESTONE);
                add(0, 1, 0, wallMaterial);
                add(0, 2, 0, wallMaterial);
                add(0, 3, 0, wallMaterial);
                if (decorationLightMaterial != null) add(0, 4, 0, decorationLightMaterial);
            }
            case 5 -> {
                // Four flower beds around a cross-shaped stone path and corner trellises.
                for (int x = -2; x <= 2; x++) {
                    for (int z = -2; z <= 2; z++) {
                        if (x == 0 || z == 0) {
                            add(x, 0, z, Material.COBBLESTONE);
                        } else if (Math.abs(x) == 2 || Math.abs(z) == 2) {
                            add(x, 0, z, wallMaterial);
                        }
                    }
                }
                for (int x : new int[]{-2, 2}) {
                    for (int z : new int[]{-2, 2}) {
                        add(x, 1, z, wallMaterial);
                        add(x, 2, z, wallMaterial);
                        if (decorationLightMaterial != null) {
                            add(x, 3, z, decorationLightMaterial);
                        }
                    }
                }
                if (flowerMaterial != null) {
                    add(-1, 0, -1, flowerMaterial);
                    add(-1, 0, 1, flowerMaterial);
                    add(1, 0, -1, flowerMaterial);
                    add(1, 0, 1, flowerMaterial);
                }
            }
            case 6 -> {
                // Entrance arch and a short stone approach.
                for (int z = -3; z <= 3; z++) add(0, 0, z, Material.COBBLESTONE);
                for (int z : new int[]{-3, 3}) {
                    add(-1, 0, z, Material.COBBLESTONE);
                    add(1, 0, z, Material.COBBLESTONE);
                    add(-1, 1, z, wallMaterial);
                    add(-1, 2, z, wallMaterial);
                    add(1, 1, z, wallMaterial);
                    add(1, 2, z, wallMaterial);
                }
                for (int x = -1; x <= 1; x++) add(x, 3, 3, wallMaterial);
            }
            case 7 -> {
                // Market stall with a stone pad, counter, timber frame and roof.
                for (int x = -1; x <= 1; x++) {
                    for (int z = -1; z <= 1; z++) add(x, 0, z, Material.COBBLESTONE);
                }
                for (int x : new int[]{-1, 1}) {
                    for (int z : new int[]{-1, 1}) {
                        add(x, 1, z, wallMaterial);
                        add(x, 2, z, wallMaterial);
                    }
                }
                // A low timber counter across the front of the stall.
                for (int x = -1; x <= 1; x++) add(x, 1, 0, wallMaterial);
                for (int x = -1; x <= 1; x++) {
                    for (int z = -1; z <= 1; z++) {
                        if (Math.abs(x) == 1 || Math.abs(z) == 1) add(x, 3, z, wallMaterial);
                    }
                }
            }
            case 8 -> {
                // Compact well: stone ring, four timber supports and a raised canopy.
                for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) add(x, 0, z, Material.COBBLESTONE);
                for (int x : new int[]{-1, 1}) for (int z : new int[]{-1, 1}) {
                    add(x, 1, z, wallMaterial); add(x, 2, z, wallMaterial);
                }
                for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++)
                    if (Math.abs(x) == 1 || Math.abs(z) == 1) add(x, 3, z, wallMaterial);
            }
            case 9 -> {
                // Stable frame with stone floor, open front and a timber lintel.
                for (int x = -2; x <= 2; x++) for (int z = -1; z <= 1; z++) add(x, 0, z, Material.COBBLESTONE);
                for (int x : new int[]{-2, 2}) for (int z : new int[]{-1, 1}) {
                    add(x, 1, z, wallMaterial); add(x, 2, z, wallMaterial);
                }
                for (int x = -2; x <= 2; x++) add(x, 3, 0, wallMaterial);
            }
            case 10 -> {
                // Double-post entrance arch over a short paved approach.
                for (int z = -3; z <= 3; z++) add(0, 0, z, Material.COBBLESTONE);
                for (int z : new int[]{-2, 2}) for (int y = 1; y <= 3; y++) {
                    add(-1, y, z, wallMaterial); add(1, y, z, wallMaterial);
                }
                for (int x = -1; x <= 1; x++) add(x, 4, 2, wallMaterial);
            }
            case 11 -> {
                // Raised four-corner monument with a broad stone plinth.
                for (int x = -2; x <= 2; x++) for (int z = -2; z <= 2; z++)
                    if (Math.abs(x) + Math.abs(z) <= 3) add(x, 0, z, Material.COBBLESTONE);
                for (int[] p : new int[][]{{-2, -2}, {-2, 2}, {2, -2}, {2, 2}}) {
                    add(p[0], 1, p[1], wallMaterial); add(p[0], 2, p[1], wallMaterial);
                    add(p[0], 3, p[1], wallMaterial);
                }
                add(0, 1, 0, wallMaterial); add(0, 2, 0, wallMaterial);
            }
            case 12 -> {
                // Four raised flower beds around a stone cross, with separate corner plinths.
                for (int x = -2; x <= 2; x++) for (int z = -2; z <= 2; z++) {
                    if (x == 0 || z == 0) {
                        add(x, 0, z, Material.COBBLESTONE);
                    } else if (Math.abs(x) == 2 && Math.abs(z) == 2) {
                        add(x, 0, z, Material.COBBLESTONE);
                    } else if (Math.abs(x) == 1 && Math.abs(z) == 1) {
                        add(x, 0, z, wallMaterial);
                    }
                }
                for (int x : new int[]{-2, 2}) for (int z : new int[]{-2, 2}) {
                    add(x, 1, z, wallMaterial);
                    add(x, 2, z, wallMaterial);
                }
                // Place flowers one block above their paid wooden planter bases.
                if (flowerMaterial != null) {
                    add(-1, 1, -1, flowerMaterial); add(1, 1, -1, flowerMaterial);
                    add(-1, 1, 1, flowerMaterial); add(1, 1, 1, flowerMaterial);
                }
            }
            case 13 -> {
                // Seven-block pedestrian bridge with low timber guard rails.
                for (int z = -3; z <= 3; z++) for (int x = -1; x <= 1; x++)
                    add(x, 0, z, Material.COBBLESTONE);
                for (int z = -2; z <= 2; z++) {
                    add(-1, 1, z, wallMaterial); add(1, 1, z, wallMaterial);
                }
            }
            case 14 -> {
                // Long covered walkway: a 3x5 stone path, four timber posts and a roof frame.
                for (int x = -1; x <= 1; x++) {
                    for (int z = -2; z <= 2; z++) add(x, 0, z, Material.COBBLESTONE);
                }
                for (int x : new int[]{-1, 1}) for (int z : new int[]{-2, 2}) {
                    add(x, 1, z, wallMaterial);
                    add(x, 2, z, wallMaterial);
                }
                for (int x = -1; x <= 1; x++) {
                    add(x, 3, -2, wallMaterial);
                    add(x, 3, 0, wallMaterial);
                    add(x, 3, 2, wallMaterial);
                }
                add(-1, 3, -1, wallMaterial);
                add(1, 3, -1, wallMaterial);
                add(-1, 3, 1, wallMaterial);
                add(1, 3, 1, wallMaterial);
            }
            default -> {
                // Nine-block road with a timber gateway at its far end.
                for (int z = -4; z <= 4; z++) add(0, 0, z, Material.COBBLESTONE);
                for (int x : new int[]{-1, 1}) {
                    add(x, 0, 4, Material.COBBLESTONE);
                    add(x, 1, 4, wallMaterial); add(x, 2, 4, wallMaterial);
                }
                for (int x = -1; x <= 1; x++) add(x, 3, 4, wallMaterial);
            }
        }
    }

    private void createWatchtowerPlan() {
        // Compact lookout: a stone base, four timber supports and a raised roof deck.
        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) add(x, 0, z, Material.COBBLESTONE);
        }
        for (int y = 1; y <= 3; y++) {
            add(-1, y, -1, wallMaterial);
            add(1, y, -1, wallMaterial);
            add(-1, y, 1, wallMaterial);
            add(1, y, 1, wallMaterial);
        }
        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) {
                if (x == 0 && z == 0) continue; // Leave a hatch onto the lookout deck.
                add(x, 4, z, wallMaterial);
            }
        }
        // Open rails and a short block staircase let the agent climb onto the deck.
        add(0, 3, -1, wallMaterial);
        add(0, 3, 1, wallMaterial);
        add(-1, 3, 0, wallMaterial);
        add(1, 3, 0, wallMaterial);
        add(0, 0, 2, wallMaterial);
        add(0, 1, 1, wallMaterial);
        add(0, 2, 0, wallMaterial);
        add(0, 3, 0, wallMaterial);
    }

    private void createWorkshopPlan() {
        // A compact 3x3 workroom: inexpensive enough to be a second project,
        // but with a real door, light from windows and a roof.
        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) add(x, 0, z, Material.COBBLESTONE);
        }
        for (int y = 1; y <= 2; y++) {
            for (int x = -1; x <= 1; x++) {
                for (int z = -1; z <= 1; z++) {
                    if (Math.abs(x) != 1 && Math.abs(z) != 1) continue;
                    boolean doorway = z == 1 && x == 0 && y <= 2;
                    boolean window = glassMaterial != null && y == 2
                            && ((z == -1 && x == 0) || (x == -1 && z == 0));
                    if (doorway || window) continue;
                    add(x, y, z, wallMaterial);
                }
            }
        }
        if (doorMaterial != null) {
            Door lower = (Door) doorMaterial.createBlockData();
            lower.setFacing(BlockFace.SOUTH);
            lower.setHalf(Bisected.Half.BOTTOM);
            Door upper = (Door) lower.clone();
            upper.setHalf(Bisected.Half.TOP);
            addData(0, 1, 1, doorMaterial, lower, true);
            addData(0, 2, 1, doorMaterial, upper, false);
        }
        if (glassMaterial != null) {
            add(0, 2, -1, glassMaterial);
            add(-1, 2, 0, glassMaterial);
        }
        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) add(x, 3, z, wallMaterial);
        }
    }

    private void createPistonLabPlan() {
        // A compact powered piston demonstration. The redstone block is placed
        // last, after the piston and pushable test block, so it activates the rig.
        for (int x = -2; x <= 2; x++) {
            for (int z = -1; z <= 1; z++) add(x, 0, z, Material.COBBLESTONE);
        }
        BlockData piston = Material.PISTON.createBlockData();
        if (piston instanceof org.bukkit.block.data.Directional directional) {
            directional.setFacing(BlockFace.EAST);
        }
        addData(0, 1, 0, Material.PISTON, piston, true);
        add(1, 1, 0, Material.COBBLESTONE);
        add(-1, 1, 0, Material.REDSTONE_BLOCK);
    }

    private void createTownHallPlan() {
        // A compact 5x5 civic hall with a raised roof, windows and a covered porch.
        for (int x = -2; x <= 2; x++) {
            for (int z = -2; z <= 2; z++) {
                add(x, 0, z, Math.abs(x) == 2 || Math.abs(z) == 2
                        ? Material.COBBLESTONE : wallMaterial);
            }
        }
        for (int y = 1; y <= 2; y++) {
            for (int x = -2; x <= 2; x++) {
                for (int z = -2; z <= 2; z++) {
                    if (Math.abs(x) != 2 && Math.abs(z) != 2) continue;
                    if (z == 2 && x == 0) continue;
                    boolean window = glassMaterial != null && y == 2
                            && ((z == -2 && x == 0) || (x == -2 && z == 0)
                                || (x == 2 && z == 0));
                    if (window) continue;
                    add(x, y, z, wallMaterial);
                }
            }
        }
        if (doorMaterial != null) {
            Door lower = (Door) doorMaterial.createBlockData();
            lower.setFacing(BlockFace.SOUTH);
            lower.setHalf(Bisected.Half.BOTTOM);
            Door upper = (Door) lower.clone();
            upper.setHalf(Bisected.Half.TOP);
            addData(0, 1, 2, doorMaterial, lower, true);
            addData(0, 2, 2, doorMaterial, upper, false);
        }
        if (glassMaterial != null) {
            add(0, 2, -2, glassMaterial);
            add(-2, 2, 0, glassMaterial);
            add(2, 2, 0, glassMaterial);
        }
        for (int x = -2; x <= 2; x++) {
            for (int z = -2; z <= 2; z++) add(x, 3, z, wallMaterial);
        }
        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) add(x, 4, z, wallMaterial);
        }
        for (int x = -1; x <= 1; x++) add(x, 0, 3, Material.COBBLESTONE);
        add(-1, 1, 3, wallMaterial);
        add(1, 1, 3, wallMaterial);
        for (int x = -1; x <= 1; x++) add(x, 2, 3, wallMaterial);
    }

    private void createWindmillPlan() {
        // A five-block-wide timber windmill with a clearly visible four-blade rotor.
        for (int x = -2; x <= 2; x++) {
            for (int z = -2; z <= 2; z++) add(x, 0, z, Material.COBBLESTONE);
        }
        for (int y = 1; y <= 2; y++) {
            for (int x = -2; x <= 2; x++) {
                for (int z = -2; z <= 2; z++) {
                    if (Math.abs(x) != 2 && Math.abs(z) != 2) continue;
                    if (z == 2 && x == 0) continue;
                    boolean window = glassMaterial != null && y == 2
                            && ((z == -2 && x == 0) || (x == -2 && z == 0)
                                || (x == 2 && z == 0));
                    if (window) continue;
                    add(x, y, z, wallMaterial);
                }
            }
        }
        if (doorMaterial != null) {
            Door lower = (Door) doorMaterial.createBlockData();
            lower.setFacing(BlockFace.SOUTH);
            lower.setHalf(Bisected.Half.BOTTOM);
            Door upper = (Door) lower.clone();
            upper.setHalf(Bisected.Half.TOP);
            addData(0, 1, 2, doorMaterial, lower, true);
            addData(0, 2, 2, doorMaterial, upper, false);
        }
        if (glassMaterial != null) {
            add(0, 2, -2, glassMaterial);
            add(-2, 2, 0, glassMaterial);
            add(2, 2, 0, glassMaterial);
        }
        for (int x = -2; x <= 2; x++) {
            for (int z = -2; z <= 2; z++) add(x, 3, z, wallMaterial);
        }
        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) add(x, 4, z, wallMaterial);
        }
        // The blades are static timber arms; each coordinate is a real paid block.
        add(0, 2, 3, wallMaterial);
        add(0, 1, 3, wallMaterial);
        add(0, 3, 3, wallMaterial);
        add(-1, 2, 3, wallMaterial);
        add(1, 2, 3, wallMaterial);
    }

    private void createCabinPlan() {
        // Compact 5x5 shelter. Its palette comes from materials Igrok actually owns.
        for (int x = -2; x <= 2; x++) {
            for (int z = -2; z <= 2; z++) {
                Material floor = Math.abs(x) == 2 || Math.abs(z) == 2
                        ? Material.COBBLESTONE : wallMaterial;
                add(x, 0, z, floor);
            }
        }

        for (int y = 1; y <= 2; y++) {
            for (int x = -2; x <= 2; x++) {
                for (int z = -2; z <= 2; z++) {
                    if (Math.abs(x) != 2 && Math.abs(z) != 2) continue;
                    boolean doorway = z == 2 && x == 0 && y <= 2;
                    boolean window = glassMaterial != null && y == 2
                            && ((z == -2 && x == 0) || (x == -2 && z == 0) || (x == 2 && z == 0));
                    if (doorway || window) continue;
                    add(x, y, z, wallMaterial);
                }
            }
        }

        if (doorMaterial != null) {
            Door lower = (Door) doorMaterial.createBlockData();
            lower.setFacing(BlockFace.SOUTH);
            lower.setHalf(Bisected.Half.BOTTOM);
            Door upper = (Door) lower.clone();
            upper.setHalf(Bisected.Half.TOP);
            addData(0, 1, 2, doorMaterial, lower, true);
            addData(0, 2, 2, doorMaterial, upper, false);
        }
        if (glassMaterial != null) {
            add(-2, 2, 0, glassMaterial);
            add(2, 2, 0, glassMaterial);
            add(0, 2, -2, glassMaterial);
        }

        // Terraced roof is more house-like than a flat lid while staying
        // inside the compact site clearance envelope.
        for (int x = -2; x <= 2; x++) {
            for (int z = -2; z <= 2; z++) add(x, 3, z, wallMaterial);
        }
        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) add(x, 4, z, wallMaterial);
        }

        // Covered front porch with stone steps, timber posts and a lintel.
        for (int x = -1; x <= 1; x++) add(x, 0, 3, Material.COBBLESTONE);
        add(-1, 1, 4, wallMaterial);
        add(1, 1, 4, wallMaterial);
        for (int x = -1; x <= 1; x++) add(x, 2, 4, wallMaterial);
    }

    private void add(int x, int y, int z, Material material) {
        plan.add(new BlockStep(x, y, z, material, null, true));
    }

    private void addData(int x, int y, int z, Material material, BlockData data, boolean consumeItem) {
        plan.add(new BlockStep(x, y, z, material, data, consumeItem));
    }

    private Material materialOr(String name, Material fallback) {
        Material value = optionalMaterial(name);
        return value == null ? fallback : value;
    }

    private Material optionalMaterial(String name) {
        if (name == null || name.isBlank()) return null;
        return Material.matchMaterial(name);
    }

}
