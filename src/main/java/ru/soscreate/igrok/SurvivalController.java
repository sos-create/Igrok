package ru.soscreate.igrok;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.Furnace;
import org.bukkit.block.Chest;
import org.bukkit.block.data.Ageable;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Bed;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Animals;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ExperienceOrb;
import org.bukkit.entity.Item;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Monster;
import org.bukkit.entity.Player;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.Recipe;
import org.bukkit.inventory.RecipeChoice;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.inventory.ShapelessRecipe;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Server-side survival loop for the fake ServerPlayer.
 *
 * It uses the server's own recipe registry and real Bukkit inventory/entity
 * operations. Decisions are made periodically; item pickup and urgent food
 * handling are throttled and bounded to nearby loaded chunks.
 */
final class SurvivalController {
    record AutonomyDecision(GoalPlanner.Goal goal, double confidence,
                            String reason, String miningMode) { }

    private final IgrokPlugin plugin;
    private final AutonomousPlanner autonomousPlanner = new AutonomousPlanner();
    private final RecipeKnowledge recipeKnowledge = new RecipeKnowledge();
    private final Map<String, Long> miningCooldownUntilMillis = new HashMap<>();
    private static final long MAX_PERSISTED_MINING_COOLDOWN_MILLIS = 15 * 60 * 1000L;
    private int nextRecipeRefreshTick;
    private boolean requestedPlankCrafting;
    private boolean requestedWoodCollectionFinished;
    private int nextRedstoneGoalTick;
    private int nextCraftTick;
    private int nextBedScanTick;
    private int nextHuntDecisionTick;
    private int nextWoodGoalTick;
    private int nextStoneGoalTick;
    private int nextCoalGoalTick;
    private int nextIronGoalTick;
    private int nextFurnaceTick;
    private int nextChestScanTick;
    private int nextFarmTick;
    private int nextTorchTick;
    private Location knownBed;
    private Location knownChest;
    // Keep one known workstation for the whole session; wandering away must not make Igrok place another.
    private Location knownCraftingTable;
    private int nextCraftingTableScanTick;
    private boolean learnedFoodCaution;
    // Inventory/blueprint scans are more expensive than the actual decision.
    // Reuse the last strategic choice for two seconds unless survival is urgent.
    private AutonomyDecision cachedAutonomyDecision;
    private GoalPlanner.Goal cachedAutonomyCurrent;
    private int cachedAutonomyTick = Integer.MIN_VALUE;

    SurvivalController(IgrokPlugin plugin) {
        this.plugin = plugin;
    }

    void saveState(YamlConfiguration data) {
        autonomousPlanner.saveState(data);
        if (knownCraftingTable == null || knownCraftingTable.getWorld() == null) {
            data.set("survival.crafting-table.world", null);
        } else {
            data.set("survival.crafting-table.world", knownCraftingTable.getWorld().getName());
            data.set("survival.crafting-table.x", knownCraftingTable.getBlockX());
            data.set("survival.crafting-table.y", knownCraftingTable.getBlockY());
            data.set("survival.crafting-table.z", knownCraftingTable.getBlockZ());
        }
        for (String resource : List.of("wood", "stone", "coal", "iron", "redstone")) {
            data.set("survival.mining-cooldowns." + resource, miningCooldownUntilMillis.getOrDefault(resource, 0L));
        }
    }

    void loadState(YamlConfiguration data) {
        autonomousPlanner.loadState(data);
        long now = System.currentTimeMillis();
        for (String resource : List.of("wood", "stone", "coal", "iron", "redstone")) {
            long expiresAt = data.getLong("survival.mining-cooldowns." + resource, 0L);
            long remaining = expiresAt - now;
            if (remaining > 0 && remaining <= MAX_PERSISTED_MINING_COOLDOWN_MILLIS) {
                miningCooldownUntilMillis.put(resource, expiresAt);
            }
        }
        String worldName = data.getString("survival.crafting-table.world", "");
        if (worldName.isBlank()) return;
        World world = Bukkit.getWorld(worldName);
        if (world == null) return;
        int y = data.getInt("survival.crafting-table.y", world.getMinHeight());
        if (y < world.getMinHeight() || y >= world.getMaxHeight()) return;
        knownCraftingTable = new Location(world, data.getInt("survival.crafting-table.x"), y,
                data.getInt("survival.crafting-table.z"));
        nextCraftingTableScanTick = 0;
    }

    void rewardAutonomousDecision(double reward){autonomousPlanner.rewardLastDecision(reward);}
    void setLearnedFoodCaution(boolean enabled) {
        learnedFoodCaution = enabled;
    }

    void beginRequestedPlanks() {
        requestedPlankCrafting = true;
        requestedWoodCollectionFinished = false;
    }

    void finishRequestedWood() {
        if (!requestedWoodCollectionFinished && requestedPlankCrafting) {
            plugin.getLogger().info("[IgrokAI] WOOD_COLLECTION_FINISHED; switching to planks.");
        }
        requestedWoodCollectionFinished = true;
    }

    void cancelRequestedPlanks() {
        requestedPlankCrafting = false;
        requestedWoodCollectionFinished = false;
    }

    String recipeKnowledgeSummary() {
        return recipeKnowledge.knowledgeSummary();
    }

    String recipeKnowledgeContext(String question, int maxChars) {
        return recipeKnowledge.knowledgeContext(question, maxChars);
    }

    /**
     * Explains the exact outstanding materials for the active or next blueprint.
     * This is also used in chat so the player's question is answered from the same
     * resource bill that the autonomous crafting and gathering planner uses.
     */
    String craftingPlanSummary(Player bot) {
        if (bot == null || !bot.isOnline()) return "Сейчас я не могу проверить свой инвентарь.";
        HouseBuilder builder = plugin.houseBuilder();
        if (builder.isBuilding()) return "Сейчас я уже строю проект и не буду отвлекать материалы на случайный крафт.";

        String project;
        if (!builder.hasCompleted()) {
            builder.canBuild(bot);
            project = builder.projectDisplayName("shelter");
        } else {
            String next = builder.nextProjectType(bot);
            if (next.isBlank()) {
                return "Сейчас все доступные проекты завершены или нет подходящих условий. Я продолжаю выживать, пополнять ресурсы и изучать новые места.";
            }
            builder.canBuildProject(bot);
            project = builder.projectDisplayName(next);
        }

        Map<Material, Integer> required = builder.requiredMaterials();
        Map<Material, Integer> missing = builder.missingMaterials(bot);
        if (required.isEmpty()) {
            return "Сейчас у меня не подготовлен чертёж " + project
                    + ". Сначала проверю условия строительства и подходящее место.";
        }
        if (missing.isEmpty()) {
            return "Для " + project + " все материалы уже собраны. Я могу перейти к строительству, если найду безопасное место.";
        }

        StringBuilder result = new StringBuilder("Для ").append(project).append(" не хватает: ");
        boolean first = true;
        for (Map.Entry<Material, Integer> entry : missing.entrySet()) {
            if (!first) result.append(", ");
            first = false;
            result.append(entry.getValue()).append(" × ")
                    .append(BlockPerception.russianName(entry.getKey()));
        }
        result.append(". Я буду добывать и перерабатывать именно эти материалы, не заменяя их случайными вариантами.");

        if (missing.getOrDefault(Material.PISTON, 0) > 0) {
            result.append(" Для поршня по рецепту нужны 3 доски, 4 булыжника, 1 железный слиток и 1 редстоун.");
        }
        if (missing.getOrDefault(Material.REDSTONE_BLOCK, 0) > 0) {
            result.append(" Для блока питания нужны ещё 9 единиц редстоуна.");
        }
        return result.toString();
    }

    String recipeExplanation(Material output) {
        return recipeKnowledge.recipeExplanation(output);
    }

    void tick(Player bot, int tick) {
        if (!recipeKnowledge.isLoaded() || tick >= nextRecipeRefreshTick) {
            recipeKnowledge.refresh();
            nextRecipeRefreshTick = tick + 1200;
        }
        int learnedSurvival = plugin.skills().level("survival");
        int foodReserve = Math.min(19, (learnedFoodCaution ? 19 : 17) + learnedSurvival / 3);
        int recoveryReserve = Math.min(20, (learnedFoodCaution ? 20 : 19) + learnedSurvival / 3);
        if (tick % 20 == 0 && (bot.getFoodLevel() <= foodReserve
                || (bot.getHealth() < bot.getMaxHealth() - 2.0 && bot.getFoodLevel() <= recoveryReserve))) {
            eatFromInventory(bot);
        }
        // During an actual nearby fight, stop all nonessential inventory work.
        // Crafting/storage used to run while a zombie was hitting Igrok, which could
        // rearrange slots and spill recipe overflow at the worst possible moment.
        boolean combatThreat = bot.getNearbyEntities(8.0, 5.0, 8.0).stream()
                .filter(Monster.class::isInstance)
                .map(Monster.class::cast)
                .anyMatch(monster -> monster.isValid() && !monster.isDead()
                        && (monster.getTarget() == bot
                            || monster.getLocation().distanceSquared(bot.getLocation()) <= 16.0));
        if (combatThreat) {
            equipBestWeapon(bot);
            equipBestArmor(bot);
            nextCraftTick = Math.max(nextCraftTick, tick + 20);
            return;
        }
        if (tick >= nextCraftTick) {
            craftUsefulItems(bot, tick);
            equipBestArmor(bot);
            nextCraftTick = tick + 40;
        }
        if (tick >= nextFurnaceTick) {
            maintainFurnace(bot);
            nextFurnaceTick = tick + 200;
        }
        if (tick >= nextFarmTick) {
            if (plugin.getConfig().getBoolean("life.farming.enabled", true)) {
                int farmInterval = Math.max(40, plugin.getConfig().getInt(
                        "life.farming.scan-interval-ticks", 200));
                int farmRadius = Math.max(2, Math.min(10,
                        plugin.getConfig().getInt("life.farming.radius", 6)));
                if (!harvestNearbyCrops(bot, farmRadius)) {
                    plantNearbyCrops(bot, farmRadius);
                }
                nextFarmTick = tick + farmInterval;
            } else {
                nextFarmTick = tick + 200;
            }
        }
        if (tick >= nextTorchTick) {
            placeTorchInDarkArea(bot);
            nextTorchTick = tick + 60;
        }
        if (tick % 200 == 0) manageStorage(bot, tick);
        if (tick % 200 == 0) {
            // A crafting table is placed only by the crafting queue when it is actually needed.
            // Do not place one merely because Igrok has walked away from the existing table.
            if (!hasProcessingBlock(bot, 4) && count(bot, Material.FURNACE) > 0) {
                placeFurnace(bot);
            }
            if (isNight(bot) && !hasNearbyBed(bot, tick) && hasBedItem(bot)) placeBed(bot);
        }
        if (bot.isSleeping() && !isNight(bot)) {
            try { bot.wakeup(false); } catch (IllegalStateException ignored) { }
        }
    }

    AutonomyDecision chooseAutonomousGoal(Player bot, AgentPersonality personality,
                                           GoalPlanner.Goal current, int tick) {
        boolean urgentFood = bot.getFoodLevel() <= 8 && !hasFood(bot);
        if (!urgentFood && cachedAutonomyDecision != null
                && cachedAutonomyCurrent == current
                && tick >= cachedAutonomyTick && tick - cachedAutonomyTick < 40) {
            return cachedAutonomyDecision;
        }

        // Count every vanilla wood family, including Nether stems and bamboo blocks.
        int logs = countBySuffix(bot, "_LOG") + countBySuffix(bot, "_WOOD")
                + countBySuffix(bot, "_STEM") + countBySuffix(bot, "_HYPHAE")
                + count(bot, Material.BAMBOO_BLOCK);
        int planks = countBySuffix(bot, "_PLANKS");
        int coal = count(bot, Material.COAL);
        int charcoal = count(bot, Material.CHARCOAL);
        int torches = count(bot, Material.TORCH);
        boolean hasTable = hasNearbyCraftingTable(bot) || count(bot, Material.CRAFTING_TABLE) > 0;
        boolean hasFurnace = hasProcessingBlock(bot, 4)
                || count(bot, Material.FURNACE) + count(bot, Material.BLAST_FURNACE)
                    + count(bot, Material.SMOKER) > 0;
        HouseBuilder builder = plugin.houseBuilder();
        boolean shelterComplete = builder.hasCompleted();
        boolean shelterReady = !shelterComplete && builder.canBuild(bot);
        int shelterMissingPlanks = shelterComplete ? 0 : builder.missingRequiredSuffix("_PLANKS");
        int shelterMissingCobblestone = shelterComplete ? 0 : builder.missingRequired(Material.COBBLESTONE);
        boolean projectUnlocked = !builder.nextProjectType(bot).isBlank();
        boolean projectReady = projectUnlocked && builder.canBuildProject(bot);
        int projectMissingCobblestone = projectUnlocked ? builder.missingRequired(Material.COBBLESTONE) : 0;
        int projectMissingPiston = projectUnlocked ? builder.missingRequired(Material.PISTON) : 0;
        int projectMissingRedstoneBlock = projectUnlocked ? builder.missingRequired(Material.REDSTONE_BLOCK) : 0;
        int nearbyAnimals=0,nearbyMonsters=0;
        for(Entity entity:bot.getNearbyEntities(12.0,6.0,12.0)){
            if(!entity.isValid()||entity.isDead())continue;
            if(entity instanceof Monster)nearbyMonsters++;else if(entity instanceof Animals)nearbyAnimals++;
        }
        int occupiedSlots=0;for(ItemStack item:bot.getInventory().getStorageContents())if(item!=null&&!item.getType().isAir())occupiedSlots++;
        int environment=switch(bot.getWorld().getEnvironment()){case NORMAL->0;case NETHER->1;case THE_END->2;default->0;};
        int biomeGroup=MinecraftPolicyNetwork.biomeGroup(bot.getLocation().getBlock().getBiome().name());
        long worldTime=bot.getWorld().getTime();
        AutonomousPlanner.Snapshot snapshot = new AutonomousPlanner.Snapshot(
                bot.getFoodLevel(),
                hasFood(bot),
                isNight(bot),
                (hasNearbyBed(bot, tick) || hasBedItem(bot)),
                tick >= nextHuntDecisionTick,
                logs,
                planks,
                count(bot, Material.COBBLESTONE),
                coal,
                charcoal,
                torches,
                count(bot, Material.RAW_IRON),
                count(bot, Material.IRON_INGOT),
                bestToolTier(bot, "PICKAXE"),
                bestToolTier(bot, "AXE"),
                hasTable,
                hasFurnace,
                shelterComplete,
                shelterReady,
                plugin.skills().level("building"),
                plugin.houseBuilder().hasCompletedProject("watchtower"),
                plugin.houseBuilder().hasCompletedProject("workshop"),
                isMiningSearchReady("wood", tick),
                isMiningSearchReady("stone", tick),
                isMiningSearchReady("coal", tick),
                isMiningSearchReady("iron", tick),
                personality.curiosity(),
                personality.creativity(),
                DevelopmentTree.stage(plugin.skills()),
                DevelopmentTree.preferredBranch(plugin.skills()),
                plugin.skills().level("building") >= 4
                        && (plugin.houseBuilder().hasCompletedProject("watchtower")
                            || plugin.skills().level("crafting") >= 2),
                count(bot, Material.REDSTONE),
                isMiningSearchReady("redstone", tick),
                count(bot, Material.PISTON),
                count(bot, Material.REDSTONE_BLOCK),
                "piston_lab".equals(builder.nextProjectType(bot)),
                builder.hasCompletedProject("piston_lab"),
                shelterMissingPlanks,
                shelterMissingCobblestone,
                projectMissingCobblestone,
                projectMissingPiston,
                projectMissingRedstoneBlock,
                projectReady,
                bot.getHealth()/Math.max(1.0,bot.getMaxHealth()),occupiedSlots/36.0,nearbyAnimals,nearbyMonsters,
                bot.getLocation().getBlock().getLightLevel(),
                bot.getWorld().getTemperature(bot.getLocation().getBlockX(),bot.getLocation().getBlockZ())/2.0,
                environment,biomeGroup,bot.isInWater(),bot.getWorld().hasStorm(),bot.getWorld().isThundering(),worldTime<12000,
                (bot.getLocation().getBlockY()-bot.getWorld().getMinHeight())
                    /(double)Math.max(1,bot.getWorld().getMaxHeight()-bot.getWorld().getMinHeight()));

        AutonomousPlanner.Decision decision = autonomousPlanner.choose(snapshot);
        if (decision == null) {
            cachedAutonomyDecision = null;
            return null;
        }

        // A chosen settlement project has an exact material bill. When immediate
        // survival is safe, direct the miner toward that bill instead of generic
        // resource hoarding. Recipe-able items are handled by craftProjectMaterials.
        AutonomyDecision constructionNeed = constructionPreparationDecision(
                bot, builder, projectReady, bot.getFoodLevel(), bot.getHealth() / Math.max(1.0, bot.getMaxHealth()),
                nearbyMonsters, tick);
        if (constructionNeed != null && decision.utility() < constructionNeed.confidence()) {
            cachedAutonomyDecision = constructionNeed;
        } else {
            cachedAutonomyDecision = new AutonomyDecision(decision.goal(), decision.utility(),
                    "[" + decision.phase() + "] " + decision.reason(), decision.miningMode());
        }
        cachedAutonomyCurrent = current;
        cachedAutonomyTick = tick;
        return cachedAutonomyDecision;
    }

    private AutonomyDecision constructionPreparationDecision(Player bot, HouseBuilder builder,
                                                                  boolean projectReady, int food,
                                                                  double healthRatio, int nearbyMonsters,
                                                                  int tick) {
        if (bot == null || !bot.isOnline() || !builder.hasCompleted() || builder.isBuilding()
                || projectReady || food <= 10 || healthRatio < 0.55 || nearbyMonsters > 0
                || bot.isInWater() || bot.isSleeping()) return null;

        Map<Material, Integer> missing = builder.missingMaterials(bot);
        if (missing.isEmpty()) return null;
        int missingWood = 0;
        int missingStone = 0;
        for (Map.Entry<Material, Integer> entry : missing.entrySet()) {
            Material material = entry.getKey();
            String name = material.name();
            if (name.endsWith("_PLANKS") || name.endsWith("_FENCE")
                    || name.endsWith("_FENCE_GATE") || name.endsWith("_DOOR")
                    || name.endsWith("_TRAPDOOR") || name.endsWith("_STAIRS")
                    || name.endsWith("_SLAB") || name.endsWith("_BUTTON")
                    || material == Material.CHEST || material == Material.BARREL
                    || material == Material.STICK) {
                missingWood += entry.getValue();
            } else if (material == Material.COBBLESTONE
                    || material == Material.STONE
                    || material == Material.STONE_BRICKS) {
                missingStone += entry.getValue();
            } else if (material == Material.FURNACE) {
                // A furnace is a functional project component, not a mined block.
                // Feed the real recipe dependencies back into the resource planner.
                missingStone += Math.max(0, 8 - count(bot, Material.COBBLESTONE));
                if (!hasNearbyCraftingTable(bot) && count(bot, Material.CRAFTING_TABLE) == 0) {
                    missingWood += Math.max(0, 4 - countBySuffix(bot, "_PLANKS"));
                }
            } else if (material == Material.CRAFTING_TABLE) {
                missingWood += Math.max(0, 4 - countBySuffix(bot, "_PLANKS"));
            }
        }
        if (missingWood == 0 && missingStone == 0
                && !hasNearbyCraftingTable(bot)
                && count(bot, Material.CRAFTING_TABLE) == 0) {
            // Several settlement components need a real crafting table. Build
            // one from planks rather than leaving the project on an IDLE loop.
            missingWood = Math.max(0, 4 - countBySuffix(bot, "_PLANKS"));
        }

        if (missingWood > 0 && isMiningSearchReady("wood", tick)) {
            return new AutonomyDecision(GoalPlanner.Goal.MINE, 0.82,
                    "[SETTLEMENT_BUILD] Для проекта " + builder.currentProjectType()
                            + " не хватает " + missingWood
                            + " деревянных деталей. Собираю подходящую древесину для точного рецепта.",
                    "wood");
        }
        if (missingStone > 0 && isMiningSearchReady("stone", tick)) {
            return new AutonomyDecision(GoalPlanner.Goal.MINE, 0.81,
                    "[SETTLEMENT_BUILD] Для проекта " + builder.currentProjectType()
                            + " не хватает " + missingStone
                            + " каменных блоков. Добываю камень, нужный именно этому чертежу.",
                    "stone");
        }
        return null;
    }

    boolean hasFood(Player bot) {
        for (int slot = 0; slot < 36; slot++) {
            ItemStack item = bot.getInventory().getItem(slot);
            if (item != null && !item.getType().isAir() && foodValue(item.getType()) > 0) return true;
        }
        return false;
    }

    boolean isNight(Player bot) {
        if (bot.getWorld().getEnvironment() != World.Environment.NORMAL) return false;
        long time = bot.getWorld().getTime();
        return time >= 12500L && time < 23000L;
    }

    boolean sleepTick(Player bot, AgentNavigator navigator, int tick) {
        if (bot.isSleeping()) return true;
        if (!isNight(bot)) {
            knownBed = null;
            return false;
        }
        boolean bedLoaded = knownBed != null && knownBed.getWorld() == bot.getWorld()
                && bot.getWorld().isChunkLoaded(knownBed.getBlockX() >> 4, knownBed.getBlockZ() >> 4);
        if (!bedLoaded || !knownBed.getBlock().getType().name().endsWith("_BED")) {
            knownBed = null;
            if (hasBedItem(bot)) {
                placeBed(bot);
                knownBed = findNearbyBed(bot, 5);
            }
            if (knownBed == null) {
                if (tick < nextBedScanTick) return false;
                knownBed = findNearbyBed(bot, 16);
                nextBedScanTick = tick + 200;
            }
        }
        if (knownBed == null) return false;
        if (knownBed.getWorld() != bot.getWorld()) {
            knownBed = null;
            return false;
        }
        double distance = bot.getLocation().distanceSquared(knownBed.clone().add(0.5, 0.0, 0.5));
        if (distance <= 6.25) {
            navigator.stop();
            if (bot.sleep(knownBed, false)) return true;
            knownBed = null;
            nextBedScanTick = tick + 200;
            return false;
        }
        // Do not keep the SLEEP goal forever when a bed is behind an
        // unreachable wall or the bounded path search cannot reach it.
        if (!navigator.moveTo(knownBed)) {
            // A* reports completion and path failure through the same boolean.
            // Reaching a nearby standable block can still leave the bed slightly
            // farther than the early distance threshold, so make one final
            // legitimate sleep attempt before discarding this bed as unreachable.
            double finalDistance = bot.getLocation()
                    .distanceSquared(knownBed.clone().add(0.5, 0.0, 0.5));
            if (finalDistance <= 12.25) {
                navigator.stop();
                if (bot.sleep(knownBed, false)) return true;
            }
            knownBed = null;
            nextBedScanTick = tick + 200;
            return false;
        }
        return true;
    }

    void deferHunt(int tick) {
        nextHuntDecisionTick = tick + 200;
    }

    void deferMining(String mode, int tick) {
        String resource = mode == null ? "stone" : mode.toLowerCase(java.util.Locale.ROOT);
        long cooldownMillis;
        switch (resource) {
            case "wood" -> { nextWoodGoalTick = Math.max(nextWoodGoalTick, tick + 2400); cooldownMillis = 120_000L; }
            case "coal" -> { nextCoalGoalTick = Math.max(nextCoalGoalTick, tick + 1800); cooldownMillis = 90_000L; }
            case "iron" -> { nextIronGoalTick = Math.max(nextIronGoalTick, tick + 2400); cooldownMillis = 120_000L; }
            case "redstone" -> { nextRedstoneGoalTick = Math.max(nextRedstoneGoalTick, tick + 2400); cooldownMillis = 120_000L; }
            case "best" -> { resource = "stone"; nextStoneGoalTick = Math.max(nextStoneGoalTick, tick + 1800); cooldownMillis = 100_000L; }
            default -> { resource = "stone"; nextStoneGoalTick = Math.max(nextStoneGoalTick, tick + 1600); cooldownMillis = 80_000L; }
        }
        miningCooldownUntilMillis.put(resource, System.currentTimeMillis() + cooldownMillis);
        cachedAutonomyDecision = null;
        cachedAutonomyCurrent = null;
        cachedAutonomyTick = Integer.MIN_VALUE;
    }

    private static boolean miningSearchReady(int tick, int nextSearchTick, long nowMillis, long cooldownUntilMillis) {
        return tick >= nextSearchTick && nowMillis >= cooldownUntilMillis;
    }

    boolean isMiningSearchReady(String mode, int tick) {
        String resource = mode == null ? "wood" : mode.toLowerCase(java.util.Locale.ROOT);
        int nextTick = switch (resource) {
            case "wood" -> nextWoodGoalTick;
            case "coal" -> nextCoalGoalTick;
            case "iron" -> nextIronGoalTick;
            case "redstone" -> nextRedstoneGoalTick;
            case "stone", "best" -> nextStoneGoalTick;
            default -> 0;
        };
        if (!List.of("wood", "stone", "coal", "iron", "redstone", "best").contains(resource)) return true;
        String cooldownKey = resource.equals("best") ? "stone" : resource;
        long until = miningCooldownUntilMillis.getOrDefault(cooldownKey, 0L);
        boolean ready = miningSearchReady(tick, nextTick, System.currentTimeMillis(), until);
        if (ready && until > 0L) miningCooldownUntilMillis.remove(cooldownKey);
        return ready;
    }

    static boolean miningCooldownPersistenceSelfTest() {
        long now = 1_000_000L;
        long until = now + 120_000L;
        return !miningSearchReady(0, 0, now, until)
                && !miningSearchReady(2400, 2400, now + 119_999L, until)
                && miningSearchReady(2400, 2400, until, until)
                && !miningSearchReady(0, 0, now, until);
    }

    Animals findFoodAnimal(Player bot, double radius) {
        List<Animals> candidates = bot.getNearbyEntities(radius, 8.0, radius).stream()
                .filter(entity -> entity instanceof Animals)
                .map(entity -> (Animals) entity)
                .filter(animal -> animal.isValid() && !animal.isDead())
                .filter(animal -> animal.getCustomName() == null)
                .filter(animal -> !animal.isLeashed())
                .filter(animal -> {
                    String type = animal.getType().name();
                    return type.equals("COW") || type.equals("MOOSHROOM")
                            || type.equals("PIG") || type.equals("CHICKEN")
                            || type.equals("SHEEP") || type.equals("RABBIT");
                })
                .filter(animal -> animal.getLocation().getWorld() == bot.getWorld())
                .toList();

        // Preserve small herds while food is not yet critical. A lone animal is
        // treated as emergency food only when hunger has become genuinely dangerous.
        Map<String, Integer> herdSizes = new HashMap<>();
        for (Animals animal : candidates) {
            herdSizes.merge(animal.getType().name(), 1, Integer::sum);
        }
        boolean emergencyHunger = bot.getFoodLevel() <= 7;
        return candidates.stream()
                .filter(animal -> emergencyHunger
                        || herdSizes.getOrDefault(animal.getType().name(), 0) >= 3)
                .min((a, b) -> Double.compare(
                        a.getLocation().distanceSquared(bot.getLocation()),
                        b.getLocation().distanceSquared(bot.getLocation())))
                .orElse(null);
    }

    void equipBestWeapon(Player bot) {
        equipBest(bot, "SWORD", "AXE");
    }

    void equipBestTool(Player bot, String toolKind) {
        equipBest(bot, toolKind);
    }

    private void equipBest(Player bot, String... kinds) {
        PlayerInventory inventory = bot.getInventory();
        int bestSlot = -1;
        int bestScore = Integer.MIN_VALUE;
        for (int slot = 0; slot < 36; slot++) {
            ItemStack item = inventory.getItem(slot);
            if (item == null || item.getType().isAir()) continue;
            String name = item.getType().name();
            boolean accepted = false;
            for (String kind : kinds) if (name.endsWith("_" + kind)) accepted = true;
            if (!accepted) continue;
            int score = tier(name) * 1000 + durabilityScore(item);
            if (score > bestScore) {
                bestScore = score;
                bestSlot = slot;
            }
        }
        if (bestSlot < 0) return;
        if (bestSlot >= 9) {
            int hotbarSlot = inventory.getHeldItemSlot();
            ItemStack selected = inventory.getItem(hotbarSlot);
            inventory.setItem(hotbarSlot, inventory.getItem(bestSlot));
            inventory.setItem(bestSlot, selected);
            bestSlot = hotbarSlot;
        }
        inventory.setHeldItemSlot(bestSlot);
    }

    private int durabilityScore(ItemStack item) {
        int maximum = item.getType().getMaxDurability();
        if (maximum <= 0 || !(item.getItemMeta() instanceof org.bukkit.inventory.meta.Damageable damageable)) {
            return 0;
        }
        int remaining = Math.max(0, maximum - damageable.getDamage());
        if (remaining <= 1) return -100_000;
        return (int) (remaining * 100.0 / maximum);
    }

    private int tier(String materialName) {
        if (materialName.startsWith("NETHERITE_")) return 6;
        if (materialName.startsWith("DIAMOND_")) return 5;
        if (materialName.startsWith("IRON_")) return 4;
        if (materialName.startsWith("STONE_")) return 3;
        if (materialName.startsWith("GOLDEN_")) return 2;
        if (materialName.startsWith("CHAINMAIL_")) return 2;
        if (materialName.startsWith("LEATHER_")) return 1;
        if (materialName.startsWith("WOODEN_")) return 1;
        return 0;
    }

    private boolean hasTool(Player bot, String suffix) {
        for (int slot = 0; slot < 36; slot++) {
            ItemStack item = bot.getInventory().getItem(slot);
            if (item == null || !item.getType().name().endsWith("_" + suffix)
                    || item.getType().getMaxDurability() <= 0) continue;
            if (item.getItemMeta() instanceof org.bukkit.inventory.meta.Damageable damageable
                    && item.getType().getMaxDurability() - damageable.getDamage() <= 1) continue;
            return true;
        }
        return false;
    }

    private void equipBestArmor(Player bot) {
        PlayerInventory inventory = bot.getInventory();
        equipArmorPiece(bot, inventory, "_HELMET", 0);
        equipArmorPiece(bot, inventory, "_CHESTPLATE", 1);
        equipArmorPiece(bot, inventory, "_LEGGINGS", 2);
        equipArmorPiece(bot, inventory, "_BOOTS", 3);
    }

    private void equipArmorPiece(Player bot, PlayerInventory inventory, String suffix, int slot) {
        ItemStack current = switch (slot) {
            case 0 -> inventory.getHelmet();
            case 1 -> inventory.getChestplate();
            case 2 -> inventory.getLeggings();
            default -> inventory.getBoots();
        };
        int currentScore = current == null || current.getType().isAir() ? -1
                : tier(current.getType().name()) * 1000 + durabilityScore(current);
        int bestSlot = -1;
        int bestScore = currentScore;
        for (int i = 0; i < 36; i++) {
            ItemStack item = inventory.getItem(i);
            if (item == null || !item.getType().name().endsWith(suffix)) continue;
            int score = tier(item.getType().name()) * 1000 + durabilityScore(item);
            if (score > bestScore) {
                bestScore = score;
                bestSlot = i;
            }
        }
        if (bestSlot < 0) return;
        ItemStack replacement = inventory.getItem(bestSlot);
        switch (slot) {
            case 0 -> inventory.setHelmet(replacement);
            case 1 -> inventory.setChestplate(replacement);
            case 2 -> inventory.setLeggings(replacement);
            default -> inventory.setBoots(replacement);
        }
        inventory.setItem(bestSlot, current == null || current.getType().isAir() ? null : current);
    }

    private void eatFromInventory(Player bot) {
        if (bot.getFoodLevel() >= 20) return;
        PlayerInventory inventory = bot.getInventory();
        int bestSlot = -1;
        int bestScore = Integer.MIN_VALUE;
        for (int slot = 0; slot < 36; slot++) {
            ItemStack item = inventory.getItem(slot);
            if (item == null || item.getType().isAir()) continue;
            int nutrition = foodValue(item.getType());
            if (nutrition <= 0) continue;
            String name = item.getType().name();
            int score = nutrition * 100;
            if (name.startsWith("COOKED_") || name.equals("BREAD")
                    || name.equals("BAKED_POTATO") || name.equals("GOLDEN_CARROT")) score += 30;
            if (isRawFood(name)) score -= bot.getFoodLevel() > 7 ? 60 : 10;
            if (name.equals("ROTTEN_FLESH") || name.equals("POISONOUS_POTATO")
                    || name.equals("PUFFERFISH") || name.equals("SPIDER_EYE")) continue;
            if (score > bestScore) {
                bestScore = score;
                bestSlot = slot;
            }
        }
        if (bestSlot < 0) return;
        ItemStack item = inventory.getItem(bestSlot);
        int nutrition = foodValue(item.getType());
        int amount = item.getAmount() - 1;
        if (amount <= 0) inventory.setItem(bestSlot, null);
        else {
            item.setAmount(amount);
            inventory.setItem(bestSlot, item);
        }
        int newFoodLevel = Math.min(20, bot.getFoodLevel() + nutrition);
        bot.setFoodLevel(newFoodLevel);
        // Vanilla saturation gain is foodPoints * saturationModifier * 2.
        // Clamp to the resulting food level just like Minecraft's FoodData does.
        float saturationGain = nutrition * foodSaturation(item.getType()) * 2.0F;
        bot.setSaturation(Math.min(newFoodLevel, bot.getSaturation() + saturationGain));
        plugin.skills().gain("survival", 1);
    }

    private boolean isRawFood(String name) {
        return name.equals("BEEF") || name.equals("PORKCHOP") || name.equals("CHICKEN")
                || name.equals("MUTTON") || name.equals("RABBIT")
                || name.equals("COD") || name.equals("SALMON");
    }

    private static int foodValue(Material material) {
        String name = material.name();
        // Values match vanilla hunger points (not item stack size or saturation).
        return switch (name) {
            case "COOKED_BEEF", "COOKED_PORKCHOP" -> 8;
            case "RABBIT_STEW" -> 10;
            case "PUMPKIN_PIE" -> 8;
            case "COOKED_MUTTON", "COOKED_CHICKEN", "COOKED_SALMON",
                    "MUSHROOM_STEW", "BEETROOT_SOUP", "SUSPICIOUS_STEW",
                    "HONEY_BOTTLE" -> 6;
            case "COOKED_COD", "COOKED_RABBIT", "BREAD", "BAKED_POTATO",
                    "GOLDEN_CARROT" -> 5;
            case "GOLDEN_APPLE", "ENCHANTED_GOLDEN_APPLE", "CHORUS_FRUIT" -> 4;
            case "BEEF", "PORKCHOP", "RABBIT" -> 3;
            case "APPLE" -> 4;
            case "CARROT" -> 3;
            case "CHICKEN", "MUTTON", "COD", "SALMON", "MELON_SLICE",
                    "COOKIE", "SWEET_BERRIES", "GLOW_BERRIES" -> 2;
            case "POTATO", "BEETROOT", "DRIED_KELP" -> 1;
            default -> 0;
        };
    }

    /** Vanilla saturation modifier for the foods supported by foodValue(). */
    private static float foodSaturation(Material material) {
        return switch (material.name()) {
            case "COOKED_BEEF", "COOKED_PORKCHOP", "COOKED_MUTTON",
                    "COOKED_SALMON" -> 0.8F;
            case "COOKED_CHICKEN", "COOKED_COD", "COOKED_RABBIT",
                    "BREAD", "BAKED_POTATO", "RABBIT_STEW",
                    "MUSHROOM_STEW", "BEETROOT_SOUP", "SUSPICIOUS_STEW" -> 0.6F;
            case "GOLDEN_CARROT", "GOLDEN_APPLE", "ENCHANTED_GOLDEN_APPLE" -> 1.2F;
            case "APPLE", "CARROT", "PUMPKIN_PIE", "CHORUS_FRUIT",
                    "BEEF", "PORKCHOP", "CHICKEN", "MUTTON", "RABBIT",
                    "COD", "SALMON", "POTATO", "MELON_SLICE" -> 0.3F;
            default -> 0.1F;
        };
    }

    static boolean foodNutritionSelfTest() {
        return foodValue(Material.APPLE) == 4
                && foodValue(Material.COOKED_BEEF) == 8
                && foodValue(Material.COOKED_COD) == 5
                && foodValue(Material.RABBIT_STEW) == 10
                && foodValue(Material.GOLDEN_CARROT) == 5
                && foodValue(Material.HONEY_BOTTLE) == 6
                && foodValue(Material.DRIED_KELP) == 1
                && foodValue(Material.ROTTEN_FLESH) == 0
                && Math.abs(foodSaturation(Material.GOLDEN_CARROT) - 1.2F) < 0.001F
                && Math.abs(foodSaturation(Material.SWEET_BERRIES) - 0.1F) < 0.001F;
    }

    private void craftUsefulItems(Player bot, int tick) {
        // Do not spend materials while a hostile is actively targeting Igrok.
        boolean underAttack = bot.getNearbyEntities(6.0, 4.0, 6.0).stream()
                .filter(Monster.class::isInstance)
                .map(Monster.class::cast)
                .anyMatch(monster -> monster.isValid() && !monster.isDead()
                        && monster.getTarget() != null
                        && monster.getTarget().getUniqueId().equals(bot.getUniqueId()));
        if (underAttack) return;

        HouseBuilder builder = plugin.houseBuilder();
        if (builder.isBuilding()) return;

        // An explicit owner request "wood, then planks" takes precedence over
        // generic blueprint crafting. Craft via the real Paper recipe registry.
        if (requestedPlankCrafting) {
            int planksBefore = countBySuffix(bot, "_PLANKS");
            if (craftAnyPlanksFromLogs(bot)) {
                int crafted = Math.max(0, countBySuffix(bot, "_PLANKS") - planksBefore);
                plugin.getLogger().info("[IgrokAI] WOOD_PLANKS_CRAFTED gained=" + crafted);
                return;
            }
            if (!requestedWoodCollectionFinished) return;
            plugin.getLogger().info("[IgrokAI] WOOD_PLANKS_STAGE_COMPLETE no_logs_available=true");
            requestedPlankCrafting = false;
            requestedWoodCollectionFinished = false;
        }

        String nextProject = builder.hasCompleted() ? builder.nextProjectType(bot) : "shelter";
        if (!builder.isBuilding()) {
            if (!builder.hasCompleted()) {
                builder.canBuild(bot); // prepares the exact shelter blueprint, even when materials are missing
            } else if (!nextProject.isBlank()) {
                builder.canBuildProject(bot); // prepares the next optional project's exact bill of materials
            }
        }
        boolean pistonProject = "piston_lab".equals(nextProject);
        Map<Material, Integer> projectRequirements = builder.requiredMaterials();
        Map<Material, Integer> projectNeeds = builder.missingMaterials(bot);

        // The blueprint is the first customer of the crafting queue. Do not craft
        // generic variants: a spruce-plank deficit must never be "solved" with oak.
        if (craftProjectMaterials(bot, projectNeeds, pistonProject)) return;

        int planks = countBySuffix(bot, "_PLANKS");
        int logs = countBySuffix(bot, "_LOG") + countBySuffix(bot, "_WOOD")
                + countBySuffix(bot, "_STEM") + countBySuffix(bot, "_HYPHAE")
                + count(bot, Material.BAMBOO_BLOCK);
        int pickTier = bestToolTier(bot, "PICKAXE");
        int axeTier = bestToolTier(bot, "AXE");
        boolean hasTable = hasNearbyCraftingTable(bot);
        boolean hasTableItem = count(bot, Material.CRAFTING_TABLE) > 0;
        int pistonPlankReserve = pistonProject
                && projectNeeds.getOrDefault(Material.PISTON, 0) > 0 ? 3 : 0;
        int projectCobbleReserve = projectRequirements.getOrDefault(Material.COBBLESTONE, 0)
                + (pistonProject && projectNeeds.getOrDefault(Material.PISTON, 0) > 0 ? 4 : 0);
        boolean projectStillNeedsPlanks = projectNeeds.keySet().stream()
                .anyMatch(material -> material.name().endsWith("_PLANKS"));
        int planksBeyondProject = Math.max(0,
                planksBeyondProjectReserve(bot, projectRequirements) - pistonPlankReserve);

        // Only prepare the minimum wood needed for a workbench and first tools.
        // Blueprint deficits above take precedence; no 32/64-plank stockpiling.
        int basicPlankNeed = Math.max(!hasTable && !hasTableItem ? 4 : 0,
                Math.max(pickTier < 1 ? 3 : 0, axeTier < 1 ? 3 : 0));
        if (!projectStillNeedsPlanks && planksBeyondProject < basicPlankNeed && logs > 0
                && craftAnyPlanksFromLogs(bot)) return;

        if (!hasTable && hasTableItem) {
            placeCraftingTable(bot);
            return;
        }
        if (!hasTable && !hasTableItem && planks >= 4) {
            // A workbench is a prerequisite for tools and project mechanisms.
            // Borrowing four reserved planks is allowed here: the blueprint's
            // material deficit is recalculated on the next planner pass.
            if (craftResult(bot, Material.CRAFTING_TABLE)) return;
        }
        if (!hasTable) return;

        boolean pistonNeedsPlanks = pistonPlankReserve > 0
                && planksBeyondProjectReserve(bot, projectRequirements) < pistonPlankReserve;
        if (pistonNeedsPlanks && logs > 0 && craftAnyPlanksFromLogs(bot)) return;

        boolean projectNeedsMinedStone = projectNeeds.keySet().stream().anyMatch(material ->
                material == Material.COBBLESTONE || material == Material.STONE
                        || material == Material.COBBLED_DEEPSLATE || material == Material.DEEPSLATE
                        || material == Material.STONE_BRICKS || material == Material.DEEPSLATE_BRICKS);
        // A house blueprint may reserve every plank for walls and roof. The bot
        // still needs a wooden pickaxe to gather its stone foundation. Borrow the
        // minimum planks for this prerequisite; the exact blueprint deficit is
        // recalculated on the next pass and the missing planks are gathered later.
        boolean needsProjectPickaxe = projectNeedsMinedStone && pickTier < 1;
        if (needsProjectPickaxe && count(bot, Material.STICK) < 2 && planks >= 2
                && craftResult(bot, Material.STICK)) return;
        if (needsProjectPickaxe && count(bot, Material.STICK) >= 2 && planks >= 3
                && craftResult(bot, Material.WOODEN_PICKAXE)) return;

        boolean needsSticks = pickTier < 1 || axeTier < 1;
        if (needsSticks && count(bot, Material.STICK) < 2
                && planksBeyondProject >= 2) {
            if (craftResult(bot, Material.STICK)) return;
        }

        // Upgrade only a missing or genuinely lower-tier tool; do not manufacture
        // duplicates that occupy inventory slots or consume project ingredients.
        if (pickTier < 1 && planksBeyondProject >= 3
                && count(bot, Material.STICK) >= 2) {
            if (craftResult(bot, Material.WOODEN_PICKAXE)) return;
        }
        if (pickTier < 3 && count(bot, Material.COBBLESTONE) >= 3 + projectCobbleReserve
                && count(bot, Material.STICK) >= 2) {
            if (craftResult(bot, Material.STONE_PICKAXE)) return;
        }
        int protectedProjectIron = pistonProject
                && projectNeeds.getOrDefault(Material.PISTON, 0) > 0 ? 1 : 0;
        if (pickTier < 4 && count(bot, Material.IRON_INGOT) >= 3 + protectedProjectIron) {
            if (craftResult(bot, Material.IRON_PICKAXE)) return;
        }

        if (axeTier < 1 && planksBeyondProject >= 3
                && count(bot, Material.STICK) >= 2) {
            if (craftResult(bot, Material.WOODEN_AXE)) return;
        }
        if (axeTier < 3 && count(bot, Material.COBBLESTONE) >= 3 + projectCobbleReserve
                && count(bot, Material.STICK) >= 2) {
            if (craftResult(bot, Material.STONE_AXE)) return;
        }
        if (axeTier < 4 && count(bot, Material.IRON_INGOT) >= 3 + protectedProjectIron
                && logs > 0) {
            if (craftResult(bot, Material.IRON_AXE)) return;
        }

        // Build a real combat kit instead of entering fights with only a pickaxe.
        // Upgrade the weapon after the iron pickaxe and blueprint iron are reserved.
        int swordTier = bestToolTier(bot, "SWORD");
        if (swordTier < 3 && count(bot, Material.COBBLESTONE) >= 2 + projectCobbleReserve
                && count(bot, Material.STICK) >= 1) {
            if (craftResult(bot, Material.STONE_SWORD)) return;
        }
        if (swordTier < 4 && pickTier >= 4
                && count(bot, Material.IRON_INGOT) >= 2 + protectedProjectIron) {
            if (craftResult(bot, Material.IRON_SWORD)) return;
        }
        if (!hasInventoryItem(bot, Material.SHIELD)
                && count(bot, Material.IRON_INGOT) >= 1 + protectedProjectIron
                && planksBeyondProject >= 6) {
            if (craftResult(bot, Material.SHIELD)) return;
        }
        // Spend surplus iron on protection only after the iron pickaxe is secured.
        if (pickTier >= 4 && count(bot, Material.IRON_INGOT) >= 8 + protectedProjectIron
                && !hasInventoryItem(bot, Material.IRON_CHESTPLATE)
                && bot.getInventory().getChestplate() == null) {
            if (craftResult(bot, Material.IRON_CHESTPLATE)) return;
        }
        if (pickTier >= 4 && count(bot, Material.IRON_INGOT) >= 7 + protectedProjectIron
                && !hasInventoryItem(bot, Material.IRON_LEGGINGS)
                && bot.getInventory().getLeggings() == null) {
            if (craftResult(bot, Material.IRON_LEGGINGS)) return;
        }
        if (pickTier >= 4 && count(bot, Material.IRON_INGOT) >= 5 + protectedProjectIron
                && !hasInventoryItem(bot, Material.IRON_HELMET)
                && bot.getInventory().getHelmet() == null) {
            if (craftResult(bot, Material.IRON_HELMET)) return;
        }
        if (pickTier >= 4 && count(bot, Material.IRON_INGOT) >= 4 + protectedProjectIron
                && !hasInventoryItem(bot, Material.IRON_BOOTS)
                && bot.getInventory().getBoots() == null) {
            if (craftResult(bot, Material.IRON_BOOTS)) return;
        }

        // Food is crafted only when hunger is low and there is no edible inventory.
        if (bot.getFoodLevel() <= 10 && !hasFood(bot)
                && count(bot, Material.WHEAT) >= 3) {
            if (craftResult(bot, Material.BREAD)) return;
        }

        // Workstations are built only when an actual input can be processed.
        if (!hasProcessingBlock(bot, 4)
                && count(bot, Material.COBBLESTONE) >= 8 + projectCobbleReserve
                && findSmeltable(bot) != null) {
            if (craftResult(bot, Material.FURNACE)) return;
        }

        boolean darkArea = bot.getWorld().getEnvironment() != World.Environment.NORMAL
                || bot.getWorld().getTime() >= 12000L
                || bot.getLocation().getBlock().getLightFromSky() < 10;
        if (darkArea && count(bot, Material.TORCH) < 4 && count(bot, Material.STICK) > 0
                && (count(bot, Material.COAL) > 0 || count(bot, Material.CHARCOAL) > 0)) {
            if (craftResult(bot, Material.TORCH)) return;
        }

        if (isNight(bot) && !hasNearbyBed(bot, tick) && !hasBedItem(bot)
                && countBySuffix(bot, "_WOOL") >= 3
                && planksBeyondProject >= 3) {
            if (craftMatching(bot, type -> type.name().endsWith("_BED"))) return;
        }

        // Storage is useful only when the inventory is nearly full and there is
        // no accessible chest/barrel nearby. A chest is not an automatic craft goal.
        if (emptyStorageSlots(bot) <= 2 && findNearbyStorage(bot, 4) == null
                && count(bot, Material.CHEST) == 0
                && planksBeyondProject >= 8) {
            if (craftResult(bot, Material.CHEST)) return;
        }

        // Redstone parts are project components, not general-purpose stock.
        // Do not make levers, repeaters, droppers or hoppers unless a future
        // blueprint explicitly asks for them.
        if (pistonProject) {
            int missingPiston = projectNeeds.getOrDefault(Material.PISTON, 0);
            int missingPower = projectNeeds.getOrDefault(Material.REDSTONE_BLOCK, 0);
            if (missingPiston > 0) {
                if (craftResult(bot, Material.PISTON)) return;
            } else if (missingPower > 0) {
                if (craftResult(bot, Material.REDSTONE_BLOCK)) return;
            }
        }
    }

    private int planksBeyondProjectReserve(Player bot, Map<Material, Integer> requirements) {
        int totalPlanks = countBySuffix(bot, "_PLANKS");
        int reservedInInventory = 0;
        for (Map.Entry<Material, Integer> entry : requirements.entrySet()) {
            if (!entry.getKey().name().endsWith("_PLANKS")) continue;
            reservedInInventory += Math.min(entry.getValue(), count(bot, entry.getKey()));
        }
        return Math.max(0, totalPlanks - reservedInInventory);
    }

    private boolean craftProjectMaterials(Player bot, Map<Material, Integer> missing,
                                          boolean pistonProject) {
        if (missing == null || missing.isEmpty()) return false;

        boolean fenceRecipeNeeded = missing.keySet().stream().anyMatch(material ->
                material.name().endsWith("_FENCE") || material.name().endsWith("_FENCE_GATE"));
        boolean plankRecipeNeeded = missing.keySet().stream().anyMatch(material -> {
            String name = material.name();
            return name.endsWith("_FENCE") || name.endsWith("_FENCE_GATE")
                    || name.endsWith("_DOOR") || name.endsWith("_TRAPDOOR")
                    || material == Material.CHEST || material == Material.BARREL;
        });
        if (plankRecipeNeeded && countBySuffix(bot, "_PLANKS") < 2
                && countBySuffix(bot, "_LOG") + countBySuffix(bot, "_WOOD")
                    + countBySuffix(bot, "_STEM") + countBySuffix(bot, "_HYPHAE") > 0
                && craftAnyPlanksFromLogs(bot)) return true;
        if (fenceRecipeNeeded && count(bot, Material.STICK) < 2
                && countBySuffix(bot, "_PLANKS") >= 2 && craftResult(bot, Material.STICK)) return true;

        for (Map.Entry<Material, Integer> entry : missing.entrySet()) {
            Material required = entry.getKey();
            if (entry.getValue() <= 0 || !required.name().endsWith("_PLANKS")) continue;
            if (craftPlanksFromMatchingLog(bot, required)) return true;
        }

        if (pistonProject && missing.getOrDefault(Material.PISTON, 0) > 0
                && craftResult(bot, Material.PISTON)) return true;
        if (pistonProject && missing.getOrDefault(Material.PISTON, 0) == 0
                && missing.getOrDefault(Material.REDSTONE_BLOCK, 0) > 0
                && craftResult(bot, Material.REDSTONE_BLOCK)) return true;

        // All other project items use Paper's real recipe registry too:
        // fences, gates, chests, furnaces, doors and slabs are not special cases.
        // Craft at most one recipe batch per pass, then recalculate the exact bill.
        for (Map.Entry<Material, Integer> entry : missing.entrySet()) {
            Material required = entry.getKey();
            if (entry.getValue() <= 0 || required.name().endsWith("_PLANKS")) continue;
            if (required == Material.COBBLESTONE || required == Material.STONE
                    || required == Material.DIRT || required == Material.GRASS_BLOCK) continue;
            if (recipeKnowledge.knowsRecipeFor(required) && craftResult(bot, required)) return true;
        }
        return false;
    }

    private boolean craftAnyPlanksFromLogs(Player bot) {
        for (int slot = 0; slot < 36; slot++) {
            ItemStack stack = bot.getInventory().getItem(slot);
            if (stack == null || stack.getType().isAir() || stack.getAmount() <= 0) continue;
            Material planks = BlockKnowledge.planksForLog(stack.getType());
            if (planks != null && recipeKnowledge.knowsRecipeFor(planks)
                    && craftResult(bot, planks)) return true;
        }
        return false;
    }

    private boolean craftPlanksFromMatchingLog(Player bot, Material requiredPlanks) {
        for (int slot = 0; slot < 36; slot++) {
            ItemStack stack = bot.getInventory().getItem(slot);
            if (stack == null || stack.getType().isAir() || stack.getAmount() <= 0) continue;
            if (BlockKnowledge.planksForLog(stack.getType()) == requiredPlanks) {
                return craftResult(bot, requiredPlanks);
            }
        }
        return false;
    }

    private boolean hasInventoryItem(Player bot, Material material) {
        for (ItemStack item : bot.getInventory().getStorageContents())
            if (item != null && item.getType() == material) return true;
        for (ItemStack item : bot.getInventory().getArmorContents())
            if (item != null && item.getType() == material) return true;
        ItemStack offhand = bot.getInventory().getItemInOffHand();
        return offhand != null && offhand.getType() == material;
    }

    private int emptyStorageSlots(Player bot) {
        int empty = 0;
        for (int slot = 0; slot < 36; slot++) {
            ItemStack item = bot.getInventory().getItem(slot);
            if (item == null || item.getType().isAir()) empty++;
        }
        return empty;
    }

    private int bestToolTier(Player bot, String suffix) {
        int best = -1;
        for (int slot = 0; slot < 36; slot++) {
            ItemStack item = bot.getInventory().getItem(slot);
            if (item == null || !item.getType().name().endsWith("_" + suffix)) continue;
            if (durabilityScore(item) <= -100_000) continue;
            best = Math.max(best, tier(item.getType().name()));
        }
        return best;
    }

    int breakTicks(Player bot, Material block, int baseTicks) {
        String blockName = block.name();
        String tool = blockName.endsWith("_LOG") || blockName.endsWith("_WOOD")
                || blockName.endsWith("_STEM") || blockName.endsWith("_HYPHAE")
                || blockName.equals("BAMBOO_BLOCK") ? "AXE" : "PICKAXE";
        int level = bestToolTier(bot, tool);
        int learnedMining = plugin.skills().level("mining");
        double speed = 1.0 + Math.max(0, level) * 0.32 + learnedMining * 0.035;
        if (block.name().endsWith("_ORE") && level < 3) speed *= 0.72;
        return Math.max(6, (int) Math.ceil(baseTicks / speed));
    }

    private boolean craftResult(Player bot, Material output) {
        return craftRecipes(bot, recipeKnowledge.recipesFor(output), type -> type == output);
    }

    private boolean craftMatching(Player bot, java.util.function.Predicate<Material> wanted) {
        return craftRecipes(bot, recipeKnowledge.craftingRecipes(), wanted);
    }

    private boolean craftRecipes(Player bot, Iterable<Recipe> recipes,
                                 java.util.function.Predicate<Material> wanted) {
        for (Recipe recipe : recipes) {
            ItemStack result = recipe.getResult();
            if (result == null || result.getType().isAir() || !wanted.test(result.getType())) continue;
            List<RecipeChoice> ingredients = ingredientChoices(recipe);
            if (ingredients == null || ingredients.isEmpty()) continue;
            if (requiresCraftingTable(recipe, ingredients.size()) && !hasNearbyCraftingTable(bot)) continue;
            if (consumeAndCraft(bot, recipe, ingredients)) return true;
        }
        return false;
    }

    private void manageStorage(Player bot, int tick) {
        if (knownChest == null || knownChest.getWorld() != bot.getWorld()
                || !bot.getWorld().isChunkLoaded(knownChest.getBlockX() >> 4, knownChest.getBlockZ() >> 4)
                || !isStorageBlock(knownChest.getBlock().getType())
                || !withinContainerReach(bot, knownChest)) {
            knownChest = null;
            if (tick < nextChestScanTick) return;
            knownChest = findNearbyStorage(bot, 4);
            nextChestScanTick = tick + 200;
        }
        if (knownChest == null && count(bot, Material.CHEST) > 0) {
            placeChest(bot);
            knownChest = findNearbyStorage(bot, 4);
        }
        if (knownChest == null) return;

        Block block = knownChest.getBlock();
        if (!bot.getWorld().isChunkLoaded(block.getX() >> 4, block.getZ() >> 4)) return;
        BlockState state = block.getState();
        if (!(state instanceof InventoryHolder holder)) return;
        Inventory storage = holder.getInventory();
        if (!canOpenInventory(bot, storage)) return;
        PlayerInventory inventory = bot.getInventory();

        for (int slot = 0; slot < 36; slot++) {
            ItemStack item = inventory.getItem(slot);
            if (item == null || item.getType().isAir()) continue;
            int keep = keepInPersonalInventory(item.getType());
            if (keep < 0 || item.getAmount() <= keep) continue;
            int surplus = item.getAmount() - keep;
            ItemStack deposit = item.clone();
            deposit.setAmount(surplus);
            Map<Integer, ItemStack> leftovers = storage.addItem(deposit);
            int remaining = leftovers.values().stream().mapToInt(ItemStack::getAmount).sum();
            int moved = surplus - remaining;
            if (moved <= 0) continue;
            int leftInSlot = item.getAmount() - moved;
            if (leftInSlot <= 0) inventory.setItem(slot, null);
            else {
                item.setAmount(leftInSlot);
                inventory.setItem(slot, item);
            }
        }
        state.update(true, false);
    }

    private int keepInPersonalInventory(Material material) {
        String name = material.name();
        int keep = -1;
        if (name.endsWith("_LOG") || name.endsWith("_WOOD")) keep = 16;
        else if (name.endsWith("_PLANKS")) keep = 32;
        else if (material == Material.COBBLESTONE || material == Material.STONE) keep = 32;
        else if (name.endsWith("_ORE") || name.equals("RAW_IRON") || name.equals("RAW_GOLD")
                || name.equals("RAW_COPPER")) keep = 16;
        else if (material == Material.WHEAT || material == Material.WHEAT_SEEDS
                || material == Material.CARROT || material == Material.POTATO
                || material == Material.BEETROOT_SEEDS || material == Material.NETHER_WART) keep = 16;

        // Never store ingredients that the active blueprint still needs.
        // A cabin can require more than the generic 32-plank reserve.
        int projectReserve = plugin.houseBuilder().requiredCount(material);
        return projectReserve > 0 ? Math.max(keep, projectReserve) : keep;
    }

    private boolean withinContainerReach(Player bot, Location container) {
        if (container == null || container.getWorld() != bot.getWorld()) return false;
        Location center = container.clone().add(0.5, 0.5, 0.5);
        return bot.getEyeLocation().distanceSquared(center) <= 4.5 * 4.5
                && BlockPerception.canSee(bot.getEyeLocation(), bot.getWorld().getBlockAt(container), 4.5);
    }

    private boolean canOpenInventory(Player bot, Inventory inventory) {
        // Use the player's own open-inventory path. Paper fires InventoryOpenEvent
        // and permission/protection plugins can cancel it in the same way as for a human.
        org.bukkit.inventory.InventoryView view = bot.openInventory(inventory);
        if (view == null) return false;
        bot.closeInventory();
        return true;
    }

    private boolean isStorageBlock(Material material) {
        return material == Material.CHEST || material == Material.TRAPPED_CHEST
                || material == Material.BARREL;
    }

    private Location findNearbyStorage(Player bot, int radius) {
        Location origin = bot.getLocation();
        World world = bot.getWorld();
        Location best = null;
        double bestDistance = Double.POSITIVE_INFINITY;
        for (int x = origin.getBlockX() - radius; x <= origin.getBlockX() + radius; x++) {
            for (int z = origin.getBlockZ() - radius; z <= origin.getBlockZ() + radius; z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
                for (int y = origin.getBlockY() - 3; y <= origin.getBlockY() + 4; y++) {
                    if (y <= world.getMinHeight() || y >= world.getMaxHeight()) continue;
                    Block block = world.getBlockAt(x, y, z);
                    if (!isStorageBlock(block.getType())) continue;
                    Location center = block.getLocation().add(0.5, 0.5, 0.5);
                    double distance = bot.getEyeLocation().distanceSquared(center);
                    if (distance > 4.5 * 4.5
                            || !BlockPerception.canSee(bot.getEyeLocation(), block, 4.5)) continue;
                    if (distance < bestDistance) {
                        bestDistance = distance;
                        best = block.getLocation();
                    }
                }
            }
        }
        return best;
    }

    private boolean placeChest(Player bot) {
        if (count(bot, Material.CHEST) <= 0 || findNearbyStorage(bot, 4) != null) return false;
        Block target = findPlacementSpot(bot, 2);
        if (target == null) return false;
        ItemStack item = firstItem(bot, Material.CHEST);
        if (item == null) return false;
        BlockPlaceEvent event = new BlockPlaceEvent(target, target.getState(),
                target.getRelative(BlockFace.DOWN), item.clone(), bot, true, EquipmentSlot.HAND);
        Bukkit.getPluginManager().callEvent(event);
        if (event.isCancelled() || !event.canBuild()) return false;
        target.setType(Material.CHEST);
        consumeOne(bot, Material.CHEST);
        knownChest = target.getLocation();
        return true;
    }

    private boolean harvestNearbyCrops(Player bot, int radius) {
        World world = bot.getWorld();
        Location origin = bot.getLocation();
        for (int x = origin.getBlockX() - radius; x <= origin.getBlockX() + radius; x++) {
            for (int z = origin.getBlockZ() - radius; z <= origin.getBlockZ() + radius; z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
                for (int y = origin.getBlockY() - 2; y <= origin.getBlockY() + 2; y++) {
                    if (y <= world.getMinHeight() || y >= world.getMaxHeight()) continue;
                    Block crop = world.getBlockAt(x, y, z);
                    if (!(crop.getBlockData() instanceof Ageable age)
                            || age.getAge() < age.getMaximumAge()) continue;
                    Material seed = replantItem(crop.getType());
                    if (seed == null || count(bot, seed) <= 0) continue;
                    Block soil = crop.getRelative(BlockFace.DOWN);
                    if (soil.getType() != Material.FARMLAND && soil.getType() != Material.SOUL_SAND) continue;
                    Material cropType = crop.getType();
                    Location cropCenter = crop.getLocation().add(0.5, 0.5, 0.5);
                    if (bot.getEyeLocation().distanceSquared(cropCenter) > 4.5 * 4.5
                            || !BlockPerception.canSee(bot.getEyeLocation(), crop, 4.5)) continue;
                    if (!bot.breakBlock(crop)) continue;

                    // Replant only with an item the bot already owns; dropped crop yield is picked up
                    // during the next inventory pass, so this never creates free seeds.
                    BlockPlaceEvent event = new BlockPlaceEvent(crop, crop.getState(), soil,
                            new ItemStack(seed), bot, true, EquipmentSlot.HAND);
                    Bukkit.getPluginManager().callEvent(event);
                    if (!event.isCancelled() && event.canBuild()) {
                        BlockData newData = cropType.createBlockData();
                        if (newData instanceof Ageable replanted) replanted.setAge(0);
                        crop.setBlockData(newData, false);
                        consumeOne(bot, seed);
                    }
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Tends an existing farm without terraforming: only empty crop spaces directly
     * above farmland or soul sand may be planted, and only with seeds already owned.
     * One plant per scan keeps the routine bounded and lets normal Minecraft growth run.
     */
    private boolean plantNearbyCrops(Player bot, int radius) {
        World world = bot.getWorld();
        Location origin = bot.getLocation();
        for (int x = origin.getBlockX() - radius; x <= origin.getBlockX() + radius; x++) {
            for (int z = origin.getBlockZ() - radius; z <= origin.getBlockZ() + radius; z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
                for (int y = origin.getBlockY() - 2; y <= origin.getBlockY() + 2; y++) {
                    if (y <= world.getMinHeight() || y >= world.getMaxHeight() - 1) continue;
                    Block soil = world.getBlockAt(x, y, z);
                    Material soilType = soil.getType();
                    if (soilType != Material.FARMLAND && soilType != Material.SOUL_SAND) continue;
                    Block crop = soil.getRelative(BlockFace.UP);
                    if (!crop.getType().isAir()) continue;

                    Material cropType = soilType == Material.SOUL_SAND
                            ? (count(bot, Material.NETHER_WART) > 0 ? Material.NETHER_WART : null)
                            : chooseCropToPlant(bot);
                    if (cropType == null) continue;
                    Material seed = plantingItem(cropType);
                    ItemStack seedStack = firstItem(bot, seed);
                    if (seedStack == null) continue;
                    Location center = crop.getLocation().add(0.5, 0.5, 0.5);
                    if (bot.getEyeLocation().distanceSquared(center) > 4.5 * 4.5
                            || !BlockPerception.canSee(bot.getEyeLocation(), crop, 4.5)) continue;

                    BlockPlaceEvent event = new BlockPlaceEvent(crop, crop.getState(), soil,
                            seedStack.clone(), bot, true, EquipmentSlot.HAND);
                    Bukkit.getPluginManager().callEvent(event);
                    if (event.isCancelled() || !event.canBuild()) continue;

                    BlockData data = cropType.createBlockData();
                    if (data instanceof Ageable age) age.setAge(0);
                    crop.setBlockData(data, false);
                    consumeOne(bot, seed);
                    return true;
                }
            }
        }
        return false;
    }

    private Material chooseCropToPlant(Player bot) {
        // Prefer a sustainable seed crop first, then the food plants the bot carries.
        if (count(bot, Material.WHEAT_SEEDS) > 0) return Material.WHEAT;
        if (count(bot, Material.CARROT) > 0) return Material.CARROTS;
        if (count(bot, Material.POTATO) > 0) return Material.POTATOES;
        if (count(bot, Material.BEETROOT_SEEDS) > 0) return Material.BEETROOTS;
        return null;
    }

    private Material plantingItem(Material crop) {
        return switch (crop) {
            case WHEAT -> Material.WHEAT_SEEDS;
            case CARROTS -> Material.CARROT;
            case POTATOES -> Material.POTATO;
            case BEETROOTS -> Material.BEETROOT_SEEDS;
            case NETHER_WART -> Material.NETHER_WART;
            default -> null;
        };
    }

    private Material replantItem(Material crop) {
        return plantingItem(crop);
    }

    private boolean placeFurnace(Player bot) {
        if (count(bot, Material.FURNACE) <= 0 || hasProcessingBlock(bot, 4)) return false;
        Block target = findPlacementSpot(bot, 2);
        if (target == null) return false;
        ItemStack item = firstItem(bot, Material.FURNACE);
        if (item == null) return false;
        BlockPlaceEvent event = new BlockPlaceEvent(target, target.getState(),
                target.getRelative(BlockFace.DOWN), item.clone(), bot, true, EquipmentSlot.HAND);
        Bukkit.getPluginManager().callEvent(event);
        if (event.isCancelled() || !event.canBuild()) return false;
        target.setType(Material.FURNACE);
        consumeOne(bot, Material.FURNACE);
        return true;
    }

    private boolean hasProcessingBlock(Player bot, int radius) {
        return findNearbyProcessor(bot, radius) != null;
    }

    private Block findNearbyProcessor(Player bot, int radius) {
        boolean foodReady = hasRawFood(bot);
        boolean oreReady = hasRawOre(bot);

        // Finish work already started in a station before choosing another one.
        // An empty but still-burning smoker must not be selected for iron ore (and
        // an empty blast furnace must not be selected to cook meat).
        for (Material type : new Material[]{Material.FURNACE, Material.BLAST_FURNACE, Material.SMOKER}) {
            Block candidate = findNearbyBlock(bot, type, radius);
            if (candidate == null) continue;
            BlockState state = candidate.getState();
            if (!(state instanceof Furnace furnace)) continue;
            org.bukkit.inventory.FurnaceInventory inventory = furnace.getInventory();
            if (hasItem(inventory.getResult())) return candidate;
            ItemStack input = inventory.getSmelting();
            if (hasItem(input) && canStationSmelt(candidate.getType(), input.getType())) return candidate;
            if (!hasItem(input) && furnace.getBurnTime() > 0
                    && processorCanHandle(candidate.getType(), foodReady, oreReady)) {
                return candidate;
            }
        }

        Material[] preference = foodReady
                ? new Material[]{Material.SMOKER, Material.FURNACE}
                : oreReady
                    ? new Material[]{Material.BLAST_FURNACE, Material.FURNACE}
                    : new Material[]{Material.FURNACE};
        for (Material type : preference) {
            Block result = findNearbyBlock(bot, type, radius);
            if (result != null) return result;
        }
        return null;
    }

    private boolean processorCanHandle(Material station, boolean foodReady, boolean oreReady) {
        if (station == Material.FURNACE) return foodReady || oreReady;
        if (station == Material.SMOKER) return foodReady;
        if (station == Material.BLAST_FURNACE) return oreReady;
        return false;
    }

    private boolean hasRawFood(Player bot) {
        Material[] foods = {
                Material.BEEF, Material.PORKCHOP, Material.MUTTON, Material.CHICKEN,
                Material.RABBIT, Material.COD, Material.SALMON, Material.POTATO
        };
        for (Material food : foods) if (count(bot, food) > 0) return true;
        return false;
    }

    private boolean hasRawOre(Player bot) {
        for (int slot = 0; slot < 36; slot++) {
            ItemStack item = bot.getInventory().getItem(slot);
            if (item == null || item.getType().isAir()) continue;
            String name = item.getType().name();
            if (name.equals("RAW_IRON") || name.equals("RAW_GOLD") || name.equals("RAW_COPPER")
                    || name.equals("ANCIENT_DEBRIS") || name.endsWith("_IRON_ORE")
                    || name.endsWith("_GOLD_ORE") || name.endsWith("_COPPER_ORE")
                    || name.equals("NETHER_GOLD_ORE")) return true;
        }
        return false;
    }

    private boolean hasItem(ItemStack item) {
        return item != null && !item.getType().isAir() && item.getAmount() > 0;
    }

    private void maintainFurnace(Player bot) {
        Block block = findNearbyProcessor(bot, 4);
        if (block == null) return;
        BlockState state = block.getState();
        if (!(state instanceof Furnace furnace)) return;
        org.bukkit.inventory.FurnaceInventory inventory = furnace.getInventory();
        if (!canOpenInventory(bot, inventory)) return;

        ItemStack result = inventory.getResult();
        if (result != null && !result.getType().isAir()) {
            Map<Integer, ItemStack> leftovers = bot.getInventory().addItem(result.clone());
            if (leftovers.isEmpty()) {
                inventory.setResult(null);
            } else {
                ItemStack left = leftovers.values().iterator().next();
                inventory.setResult(left);
            }
        }

        ItemStack input = inventory.getSmelting();
        if (input == null || input.getType().isAir()) {
            Material smeltable = findSmeltable(bot);
            if (smeltable != null && canStationSmelt(block.getType(), smeltable)) {
                ItemStack one = new ItemStack(smeltable, 1);
                if (removeOne(bot, smeltable)) inventory.setSmelting(one);
            }
        }

        ItemStack fuel = inventory.getFuel();
        if ((fuel == null || fuel.getType().isAir()) && inventory.getSmelting() != null
                && !inventory.getSmelting().getType().isAir()) {
            Material fuelType = count(bot, Material.COAL) > 0 ? Material.COAL
                    : count(bot, Material.CHARCOAL) > 0 ? Material.CHARCOAL : null;
            if (fuelType == null && !woodReservedForProject(bot)) {
                fuelType = firstMaterialBySuffix(bot, "_LOG");
                if (fuelType == null) fuelType = firstMaterialBySuffix(bot, "_WOOD");
                if (fuelType == null) fuelType = firstMaterialBySuffix(bot, "_STEM");
                if (fuelType == null) fuelType = firstMaterialBySuffix(bot, "_HYPHAE");
                if (fuelType == null && planksBeyondProjectReserve(
                        bot, plugin.houseBuilder().requiredMaterials()) >= 8) {
                    fuelType = firstMaterialBySuffix(bot, "_PLANKS");
                }
            }
            if (fuelType != null && removeOne(bot, fuelType)) inventory.setFuel(new ItemStack(fuelType, 1));
        }
        furnace.update(true, false);
    }

    private boolean canStationSmelt(Material station, Material input) {
        if (station == Material.FURNACE) return true;
        String name = input.name();
        boolean food = isRawFood(name) || name.equals("POTATO");
        boolean ore = name.equals("RAW_IRON") || name.equals("RAW_GOLD") || name.equals("RAW_COPPER")
                || name.equals("ANCIENT_DEBRIS") || name.endsWith("_IRON_ORE")
                || name.endsWith("_GOLD_ORE") || name.endsWith("_COPPER_ORE")
                || name.equals("NETHER_GOLD_ORE");
        if (station == Material.SMOKER) return food;
        if (station == Material.BLAST_FURNACE) return ore;
        return false;
    }

    private boolean woodReservedForProject(Player bot) {
        HouseBuilder builder = plugin.houseBuilder();
        if (builder.isBuilding()) return true;
        if (builder.missingRequiredSuffix("_PLANKS") > 0) return true;
        return "piston_lab".equals(builder.nextProjectType(bot))
                && builder.missingRequired(Material.PISTON) > 0;
    }

    private Material findSmeltable(Player bot) {
        Material[] foodPriority = {
                Material.BEEF, Material.PORKCHOP, Material.MUTTON,
                Material.CHICKEN, Material.RABBIT, Material.COD,
                Material.SALMON, Material.POTATO
        };
        for (Material material : foodPriority) {
            if (count(bot, material) > 0) return material;
        }

        // Cover every vanilla ore variant exposed by the running server version,
        // including raw gold/copper/iron and future deepslate variants.
        for (Material material : Material.values()) {
            if (count(bot, material) <= 0) continue;
            String name = material.name();
            if (name.equals("RAW_IRON") || name.equals("RAW_GOLD") || name.equals("RAW_COPPER")
                    || name.equals("ANCIENT_DEBRIS") || name.endsWith("_IRON_ORE")
                    || name.endsWith("_GOLD_ORE") || name.endsWith("_COPPER_ORE")
                    || name.equals("NETHER_GOLD_ORE")) {
                return material;
            }
        }

        // Logs can become charcoal, but project wood has priority over fuel.
        if (!woodReservedForProject(bot)) {
            for (int slot = 0; slot < 36; slot++) {
                ItemStack item = bot.getInventory().getItem(slot);
                if (item == null || item.getType().isAir()) continue;
                String name = item.getType().name();
                if ((name.endsWith("_LOG") || name.endsWith("_WOOD")
                        || name.endsWith("_STEM") || name.endsWith("_HYPHAE")
                        || name.equals("BAMBOO_BLOCK")) && item.getAmount() > 0) {
                    return item.getType();
                }
            }
        }
        return null;
    }

    private boolean removeOne(Player bot, Material material) {
        for (int slot = 0; slot < 36; slot++) {
            ItemStack item = bot.getInventory().getItem(slot);
            if (item == null || item.getType() != material) continue;
            if (item.getAmount() <= 1) bot.getInventory().setItem(slot, null);
            else {
                item.setAmount(item.getAmount() - 1);
                bot.getInventory().setItem(slot, item);
            }
            return true;
        }
        return false;
    }

    private List<RecipeChoice> ingredientChoices(Recipe recipe) {
        List<RecipeChoice> ingredients = new ArrayList<>();
        if (recipe instanceof ShapelessRecipe shapeless) {
            ingredients.addAll(shapeless.getChoiceList());
            return ingredients;
        }
        if (recipe instanceof ShapedRecipe shaped) {
            Map<Character, RecipeChoice> map = shaped.getChoiceMap();
            for (String row : shaped.getShape()) {
                for (int i = 0; i < row.length(); i++) {
                    char key = row.charAt(i);
                    if (key == ' ') continue;
                    RecipeChoice choice = map.get(key);
                    if (choice == null) return null;
                    ingredients.add(choice);
                }
            }
            return ingredients;
        }
        return null;
    }

    private boolean requiresCraftingTable(Recipe recipe, int ingredientCount) {
        if (recipe instanceof ShapelessRecipe) return ingredientCount > 4;
        if (recipe instanceof ShapedRecipe shaped) {
            String[] shape = shaped.getShape();
            int maxWidth = 0;
            for (String row : shape) maxWidth = Math.max(maxWidth, row.length());
            return shape.length > 2 || maxWidth > 2;
        }
        return true;
    }

    private boolean consumeAndCraft(Player bot, Recipe recipe, List<RecipeChoice> ingredients) {
        PlayerInventory inventory = bot.getInventory();
        // Keep an exact rollback copy. A recipe is never allowed to consume
        // ingredients and then throw the crafted result onto the ground.
        ItemStack[] originalContents = inventory.getStorageContents();
        for (int i = 0; i < originalContents.length; i++)
            if (originalContents[i] != null) originalContents[i] = originalContents[i].clone();
        int[] reserved = new int[36];
        for (RecipeChoice choice : ingredients) {
            boolean found = false;
            for (int slot = 0; slot < 36; slot++) {
                ItemStack stack = inventory.getItem(slot);
                if (stack == null || stack.getType().isAir()
                        || reserved[slot] >= stack.getAmount()) continue;
                boolean matches;
                try { matches = choice.test(stack); }
                catch (RuntimeException ignored) { matches = false; }
                if (!matches) continue;
                reserved[slot]++;
                found = true;
                break;
            }
            if (!found) return false;
        }

        for (int slot = 0; slot < 36; slot++) {
            if (reserved[slot] <= 0) continue;
            ItemStack stack = inventory.getItem(slot);
            if (stack == null) return false;
            int remaining = stack.getAmount() - reserved[slot];
            if (remaining <= 0) inventory.setItem(slot, null);
            else {
                stack.setAmount(remaining);
                inventory.setItem(slot, stack);
            }
        }

        ItemStack output = recipe.getResult().clone();
        Map<Integer, ItemStack> overflow = inventory.addItem(output);
        if (!overflow.isEmpty()) {
            // Full inventory: restore every consumed ingredient and postpone craft.
            // Igrok never discards tools, ore, food or project materials to make room.
            inventory.setStorageContents(originalContents);
            bot.updateInventory();
            return false;
        }
        bot.updateInventory();
        plugin.skills().gain("crafting", 2);
        return true;
    }

    private int count(Player bot, Material material) {
        int total = 0;
        for (int slot = 0; slot < 36; slot++) {
            ItemStack stack = bot.getInventory().getItem(slot);
            if (stack != null && stack.getType() == material) total += stack.getAmount();
        }
        return total;
    }

    private int countBySuffix(Player bot, String suffix) {
        int total = 0;
        for (int slot = 0; slot < 36; slot++) {
            ItemStack stack = bot.getInventory().getItem(slot);
            if (stack != null && stack.getType().name().endsWith(suffix)) total += stack.getAmount();
        }
        return total;
    }

    private boolean hasNearbyCraftingTable(Player bot) {
        if (bot == null || !bot.isOnline()) return false;
        World world = bot.getWorld();

        // A remembered table remains the agent's workstation even when it is outside
        // immediate interaction range or its chunk is temporarily unloaded.
        if (knownCraftingTable != null) {
            if (knownCraftingTable.getWorld() != world) {
                knownCraftingTable = null;
            } else {
                int knownX = knownCraftingTable.getBlockX();
                int knownZ = knownCraftingTable.getBlockZ();
                if (!world.isChunkLoaded(knownX >> 4, knownZ >> 4)) return true;
                if (world.getBlockAt(knownX, knownCraftingTable.getBlockY(), knownZ).getType()
                        == Material.CRAFTING_TABLE) return true;
                knownCraftingTable = null;
            }
        }

        int tick = bot.getTicksLived();
        if (tick < nextCraftingTableScanTick) return false;
        nextCraftingTableScanTick = tick + 200;

        // Search only loaded chunks. A 24-block horizontal radius is enough to
        // rediscover the same base/work area without loading or generating chunks.
        Location origin = bot.getLocation();
        int radius = 24;
        int minY = Math.max(world.getMinHeight(), origin.getBlockY() - 8);
        int maxY = Math.min(world.getMaxHeight() - 1, origin.getBlockY() + 8);
        for (int x = origin.getBlockX() - radius; x <= origin.getBlockX() + radius; x++) {
            for (int z = origin.getBlockZ() - radius; z <= origin.getBlockZ() + radius; z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
                for (int y = minY; y <= maxY; y++) {
                    if (world.getBlockAt(x, y, z).getType() == Material.CRAFTING_TABLE) {
                        knownCraftingTable = new Location(world, x, y, z);
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private boolean hasNearbyBed(Player bot, int tick) {
        if (knownBed != null && knownBed.getWorld() == bot.getWorld()
                && bot.getWorld().isChunkLoaded(knownBed.getBlockX() >> 4, knownBed.getBlockZ() >> 4)
                && knownBed.getBlock().getType().name().endsWith("_BED")) return true;
        if (!isNight(bot) || tick < nextBedScanTick) return false;
        knownBed = findNearbyBed(bot, 16);
        nextBedScanTick = tick + 200;
        return knownBed != null;
    }

    private boolean hasBedItem(Player bot) {
        return countBySuffix(bot, "_BED") > 0;
    }

    /**
     * Use torches like a survival player: only in dark, locally reachable,
     * supported spots, and never by bypassing block-place protection.
     */
    private boolean placeTorchInDarkArea(Player bot) {
        if (count(bot, Material.TORCH) <= 0) return false;
        if (bot.getWorld().getEnvironment() == World.Environment.NORMAL
                && bot.getWorld().getTime() < 12000L
                && bot.getLocation().getBlock().getLightFromSky() >= 10) return false;

        Location origin = bot.getLocation();
        World world = bot.getWorld();
        int ox = origin.getBlockX();
        int oy = origin.getBlockY();
        int oz = origin.getBlockZ();

        // Avoid spending several torches in the same small area.
        for (int x = ox - 5; x <= ox + 5; x++) {
            for (int z = oz - 5; z <= oz + 5; z++) {
                for (int y = oy - 1; y <= oy + 2; y++) {
                    if (y <= world.getMinHeight() || y >= world.getMaxHeight()
                            || !world.isChunkLoaded(x >> 4, z >> 4)) continue;
                    Material type = world.getBlockAt(x, y, z).getType();
                    if (type == Material.TORCH || type == Material.WALL_TORCH
                            || type == Material.SOUL_TORCH || type == Material.SOUL_WALL_TORCH) {
                        if (x != ox || z != oz || Math.abs(y - oy) > 1) {
                            if (origin.distanceSquared(new Location(world, x + 0.5, y + 0.5, z + 0.5)) < 25.0) {
                                return false;
                            }
                        }
                    }
                }
            }
        }

        Block best = null;
        double bestDistance = Double.POSITIVE_INFINITY;
        for (int radius = 1; radius <= 2; radius++) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != radius) continue;
                    for (int dy = -1; dy <= 1; dy++) {
                        int x = ox + dx;
                        int y = oy + dy;
                        int z = oz + dz;
                        if (y <= world.getMinHeight() || y + 1 >= world.getMaxHeight()
                                || !world.isChunkLoaded(x >> 4, z >> 4)) continue;
                        Block target = world.getBlockAt(x, y, z);
                        Block floor = target.getRelative(BlockFace.DOWN);
                        Block above = target.getRelative(BlockFace.UP);
                        if (!target.isEmpty() || !above.isPassable()
                                || !floor.getType().isSolid() || floor.isLiquid()
                                || target.isLiquid() || isForbiddenPlacement(floor.getType())) continue;
                        Location center = target.getLocation().add(0.5, 0.5, 0.5);
                        double distance = center.distanceSquared(origin);
                        if (distance < 1.0 || distance > 4.5 * 4.5
                                || !BlockPerception.canSee(bot.getEyeLocation(), target, 4.5)
                                || target.getLightLevel() > 7) continue;
                        if (distance < bestDistance) {
                            bestDistance = distance;
                            best = target;
                        }
                    }
                }
            }
            if (best != null) break;
        }
        if (best == null) return false;
        ItemStack torch = firstItem(bot, Material.TORCH);
        if (torch == null) return false;
        BlockPlaceEvent event = new BlockPlaceEvent(best, best.getState(),
                best.getRelative(BlockFace.DOWN), torch.clone(), bot, true, EquipmentSlot.HAND);
        Bukkit.getPluginManager().callEvent(event);
        if (event.isCancelled() || !event.canBuild()) return false;
        best.setType(Material.TORCH, true);
        consumeOne(bot, Material.TORCH);
        return true;
    }

    private boolean isForbiddenPlacement(Material material) {
        return material == Material.BEDROCK || material == Material.BARRIER
                || material == Material.FIRE || material == Material.SOUL_FIRE
                || material == Material.LAVA || material == Material.WATER;
    }

    private boolean placeCraftingTable(Player bot) {
        if (hasNearbyCraftingTable(bot) || count(bot, Material.CRAFTING_TABLE) <= 0) return false;
        Block target = findPlacementSpot(bot, 2);
        if (target == null) return false;
        ItemStack item = firstItem(bot, Material.CRAFTING_TABLE);
        if (item == null) return false;
        BlockPlaceEvent event = new BlockPlaceEvent(target, target.getState(),
                target.getRelative(BlockFace.DOWN), item.clone(), bot, true, EquipmentSlot.HAND);
        Bukkit.getPluginManager().callEvent(event);
        if (event.isCancelled() || !event.canBuild()) return false;
        target.setType(Material.CRAFTING_TABLE);
        knownCraftingTable = target.getLocation();
        consumeOne(bot, Material.CRAFTING_TABLE);
        return true;
    }

    private boolean placeBed(Player bot) {
        Material bedMaterial = firstMaterialBySuffix(bot, "_BED");
        if (bedMaterial == null) return false;
        for (BlockFace facing : new BlockFace[]{BlockFace.SOUTH, BlockFace.NORTH, BlockFace.EAST, BlockFace.WEST}) {
            int fx = bot.getLocation().getBlockX() + facing.getModX();
            int fz = bot.getLocation().getBlockZ() + facing.getModZ();
            int hx = fx + facing.getModX();
            int hz = fz + facing.getModZ();
            int y = bot.getLocation().getBlockY();
            if (!bot.getWorld().isChunkLoaded(fx >> 4, fz >> 4)
                    || !bot.getWorld().isChunkLoaded(hx >> 4, hz >> 4)) continue;
            Block foot = bot.getWorld().getBlockAt(fx, y, fz);
            Block head = bot.getWorld().getBlockAt(hx, y, hz);
            if (!foot.isEmpty() || !head.isEmpty()
                    || !foot.getRelative(BlockFace.UP).isPassable()
                    || !head.getRelative(BlockFace.UP).isPassable()
                    || !foot.getRelative(BlockFace.DOWN).getType().isSolid()
                    || !head.getRelative(BlockFace.DOWN).getType().isSolid()) continue;
            ItemStack hand = firstItem(bot, bedMaterial);
            if (hand == null) return false;
            BlockPlaceEvent footEvent = new BlockPlaceEvent(foot, foot.getState(),
                    foot.getRelative(BlockFace.DOWN), hand.clone(), bot, true, EquipmentSlot.HAND);
            Bukkit.getPluginManager().callEvent(footEvent);
            if (footEvent.isCancelled() || !footEvent.canBuild()) continue;
            BlockPlaceEvent headEvent = new BlockPlaceEvent(head, head.getState(),
                    head.getRelative(BlockFace.DOWN), hand.clone(), bot, true, EquipmentSlot.HAND);
            Bukkit.getPluginManager().callEvent(headEvent);
            if (headEvent.isCancelled() || !headEvent.canBuild()) continue;

            Bed footData = (Bed) bedMaterial.createBlockData();
            footData.setFacing(facing);
            footData.setPart(Bed.Part.FOOT);
            Bed headData = (Bed) footData.clone();
            headData.setPart(Bed.Part.HEAD);
            foot.setBlockData(footData, false);
            head.setBlockData(headData, false);
            consumeOne(bot, bedMaterial);
            knownBed = foot.getLocation();
            return true;
        }
        return false;
    }

    private Block findPlacementSpot(Player bot, int radius) {
        Location origin = bot.getLocation();
        for (int r = 1; r <= radius; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    int x = origin.getBlockX() + dx, z = origin.getBlockZ() + dz, y = origin.getBlockY();
                    if (!bot.getWorld().isChunkLoaded(x >> 4, z >> 4)) continue;
                    Block target = bot.getWorld().getBlockAt(x, y, z);
                    if (target.isEmpty() && target.getRelative(BlockFace.UP).isPassable()
                            && target.getRelative(BlockFace.DOWN).getType().isSolid()) return target;
                }
            }
        }
        return null;
    }

    private Location findNearbyBed(Player bot, int radius) {
        Location origin = bot.getLocation();
        World world = bot.getWorld();
        Location best = null;
        double bestDistance = Double.POSITIVE_INFINITY;
        int yMin = Math.max(world.getMinHeight(), origin.getBlockY() - 5);
        int yMax = Math.min(world.getMaxHeight() - 2, origin.getBlockY() + 5);
        for (int x = origin.getBlockX() - radius; x <= origin.getBlockX() + radius; x++) {
            for (int z = origin.getBlockZ() - radius; z <= origin.getBlockZ() + radius; z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
                for (int y = yMin; y <= yMax; y++) {
                    Block block = world.getBlockAt(x, y, z);
                    if (!block.getType().name().endsWith("_BED")) continue;
                    if (block.getBlockData() instanceof Bed data && data.getPart() == Bed.Part.HEAD) continue;
                    double distance = block.getLocation().distanceSquared(origin);
                    if (distance < bestDistance) {
                        bestDistance = distance;
                        best = block.getLocation();
                    }
                }
            }
        }
        return best;
    }

    private Block findNearbyBlock(Player bot, Material material, int radius) {
        Location origin = bot.getLocation();
        World world = bot.getWorld();
        Block best = null;
        double bestDistance = Double.POSITIVE_INFINITY;
        for (int x = origin.getBlockX() - radius; x <= origin.getBlockX() + radius; x++) {
            for (int z = origin.getBlockZ() - radius; z <= origin.getBlockZ() + radius; z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
                for (int y = origin.getBlockY() - 2; y <= origin.getBlockY() + 3; y++) {
                    if (y <= world.getMinHeight() || y >= world.getMaxHeight()) continue;
                    Block block = world.getBlockAt(x, y, z);
                    if (block.getType() != material) continue;
                    Location center = block.getLocation().add(0.5, 0.5, 0.5);
                    if (bot.getEyeLocation().distanceSquared(center) > 4.5 * 4.5
                            || !BlockPerception.canSee(bot.getEyeLocation(), block, 4.5)) continue;
                    double distance = center.distanceSquared(origin);
                    if (distance < bestDistance) {
                        bestDistance = distance;
                        best = block;
                    }
                }
            }
        }
        return best;
    }

    private ItemStack firstItem(Player bot, Material material) {
        for (int slot = 0; slot < 36; slot++) {
            ItemStack item = bot.getInventory().getItem(slot);
            if (item != null && item.getType() == material && item.getAmount() > 0) return item;
        }
        return null;
    }

    private Material firstMaterialBySuffix(Player bot, String suffix) {
        for (int slot = 0; slot < 36; slot++) {
            ItemStack item = bot.getInventory().getItem(slot);
            if (item != null && item.getType().name().endsWith(suffix)) return item.getType();
        }
        return null;
    }

    private void consumeOne(Player bot, Material material) {
        ItemStack item = firstItem(bot, material);
        if (item == null) return;
        if (item.getAmount() <= 1) bot.getInventory().removeItem(item);
        else item.setAmount(item.getAmount() - 1);
    }
}
