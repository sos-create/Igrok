package ru.soscreate.igrok;

import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import java.util.EnumMap;
import java.util.Map;

/**
 * Lightweight hybrid reasoner.
 *
 * 1) Hard IF/THEN rules protect survival and override voluntary goals.
 * 2) A small utility layer compares possible actions instead of relying on
 *    one long priority list.
 * 3) Goal inertia avoids changing plans every few ticks without a good reason.
 *
 * Language associations and learned dialogue remain in CognitiveNetwork;
 * this class reasons over facts perceived in the Minecraft world.
 */
final class GoalPlanner {
    enum Goal { IDLE, FLEE, DEFEND, FOLLOW, MINE, HUNT, SLEEP, EXPLORE }

    private final MiniBrainNetwork neural;
    private final BehaviorVariantEngine behaviorVariants = new BehaviorVariantEngine();

    GoalPlanner(java.io.File modelFile) {
        this.neural = new MiniBrainNetwork(modelFile);
    }
    private double[] lastFeatures;
    private Goal lastExecutedGoal = Goal.IDLE;

    /** Called after all survival/autonomy overrides, so feedback matches the action actually run. */
    void recordExecutedDecision(Goal goal) {
        if (goal != null && lastFeatures != null) lastExecutedGoal = goal;
    }

    /** Feed success/failure observed in the world back into the policy network. */
    void rewardLastDecision(double reward) {
        if (lastFeatures != null && lastExecutedGoal != null) {
            neural.learnFromReward(lastFeatures, lastExecutedGoal.ordinal(), reward);
        }
        behaviorVariants.rewardLastDecision(reward);
    }
    void saveState(org.bukkit.configuration.file.YamlConfiguration data) {
        neural.saveState(data);
        behaviorVariants.saveState(data);
    }
    void loadState(org.bukkit.configuration.file.YamlConfiguration data) {
        neural.loadState(data);
        behaviorVariants.loadState(data);
    }

    record Situation(double health, double maxHealth, double threatDistance,
                     boolean threatVisible, boolean followRequested,
                     boolean miningRequested, boolean explorationRequested,
                     boolean attackRequested, double bravery, double curiosity,
                     Goal currentGoal) { }

    record Decision(Goal goal, double confidence, String reason,
                    BehaviorVariantEngine.Variant behavior) {
        Decision(Goal goal, double confidence, String reason) {
            this(goal, confidence, reason, null);
        }
    }

    BehaviorVariantEngine.Selection chooseBehaviorVariant(Goal goal, Situation situation, Player bot) {
        return behaviorVariants.selectForGoal(goal, features(situation, bot), situation.currentGoal());
    }

    int behaviorVariantCount() { return behaviorVariants.variantCount(); }

    Decision evaluate(Situation s, Player bot) {
        double maxHealth = Math.max(1.0, s.maxHealth());
        double healthRatio = clamp(s.health() / maxHealth, 0.0, 1.0);
        double distance = Double.isFinite(s.threatDistance())
                ? Math.max(0.0, s.threatDistance()) : Double.POSITIVE_INFINITY;
        double danger = s.threatVisible()
                ? clamp(1.0 - distance / 14.0, 0.0, 1.0) : 0.0;

        // Absolute truth-table rule: immediate survival outranks every order.
        if (s.threatVisible()
                && (s.health() <= 7.0 || healthRatio <= 0.40
                    || (healthRatio <= 0.52 && distance <= 8.0))) {
            lastFeatures = features(s, bot);
            BehaviorVariantEngine.Selection behavior = behaviorVariants.selectForGoal(
                    Goal.FLEE, lastFeatures, s.currentGoal());
            return new Decision(Goal.FLEE, 1.0,
                    "ПРАВИЛО: здоровье уже опасно низкое относительно угрозы — сначала отступить и восстановиться.",
                    behavior == null ? null : behavior.variant());
        }

        // A close threat or deliberate defense request can trigger combat,
        // but never bypasses the critical-health rule above.
        if (s.threatVisible()
                && (s.attackRequested() || distance <= 7.0 || s.bravery() > 0.78)) {
            lastFeatures = features(s, bot);
            BehaviorVariantEngine.Selection behavior = behaviorVariants.selectForGoal(
                    Goal.DEFEND, lastFeatures, s.currentGoal());
            return new Decision(Goal.DEFEND, 0.94,
                    "ПРАВИЛО: угроза обнаружена И (она близко ИЛИ включена защита ИЛИ смелость высока) — защищаться.",
                    behavior == null ? null : behavior.variant());
        }

        Map<Goal, Double> scores = new EnumMap<>(Goal.class);
        scores.put(Goal.IDLE, 0.14);

        double fleeScore = s.threatVisible()
                ? 0.18 + danger * 0.28 + (1.0 - healthRatio) * 0.56
                    + (healthRatio < 0.58 ? 0.18 : 0.0)
                : 0.0;
        scores.put(Goal.FLEE, fleeScore);

        double defendScore = s.threatVisible()
                ? 0.14 + clamp(s.bravery(), 0.0, 1.0) * 0.27
                    + danger * 0.20 + healthRatio * 0.13
                : 0.0;
        scores.put(Goal.DEFEND, defendScore);

        scores.put(Goal.FOLLOW, s.followRequested() ? 0.78 : 0.0);
        scores.put(Goal.MINE, s.miningRequested() ? 0.78 : 0.0);

        double curiosity = clamp(s.curiosity(), 0.0, 1.0);
        double exploreScore = s.explorationRequested()
                ? 0.52 + curiosity * 0.24
                : Math.max(0.0, curiosity - 0.72) * 0.45;
        scores.put(Goal.EXPLORE, exploreScore);

        // HUNT and SLEEP are real policy outputs too. Previously the autonomous
        // planner selected them, but their supervised targets stayed at zero,
        // teaching the neural policy that these useful survival actions were wrong.
        boolean carryingFood = hasFoodInInventory(bot);
        if (bot != null && !carryingFood && bot.getFoodLevel() <= 8) {
            scores.put(Goal.HUNT, 0.96);
        } else if (bot != null && !carryingFood && bot.getFoodLevel() <= 12) {
            scores.put(Goal.HUNT, 0.78);
        } else {
            scores.put(Goal.HUNT, 0.0);
        }

        boolean night = bot != null && bot.getWorld().getTime() >= 12500
                && bot.getWorld().getTime() <= 23500;
        if (bot != null && bot.isSleeping()) {
            scores.put(Goal.SLEEP, 0.98);
        } else if (night && hasBedInInventory(bot)) {
            scores.put(Goal.SLEEP, 0.82);
        } else {
            scores.put(Goal.SLEEP, 0.0);
        }

        // Keep a valid ongoing plan unless a new option is meaningfully better.
        Goal previous = s.currentGoal() == null ? Goal.IDLE : s.currentGoal();
        if (previous != Goal.FLEE && scores.getOrDefault(previous, 0.0) > 0.0) {
            scores.put(previous, scores.get(previous) + 0.10);
        }

        double[] features = features(s, bot);
        // Keep the exact sensory snapshot associated with this chosen action.
        // Reward/failure feedback previously had no feature snapshot and was
        // silently ignored because lastFeatures was never assigned.
        lastFeatures = features.clone();
        double[] teacherScores = new double[Goal.values().length];
        for (Goal candidate : Goal.values()) teacherScores[candidate.ordinal()] = clamp(scores.getOrDefault(candidate, 0.0), 0.0, 1.0);
        double[] learnedScores = neural.predict(features);
        if (neural.isTrained()) {
            for (Goal candidate : Goal.values()) {
                int index = candidate.ordinal();
                double influence = neural.influence();
                scores.put(candidate, clamp(teacherScores[index] * (1.0 - influence)
                        + learnedScores[index] * influence, 0.0, 1.0));
            }
        }
        neural.learn(features, teacherScores);

        double[] goalScores = new double[Goal.values().length];
        for (Goal candidate : Goal.values()) {
            goalScores[candidate.ordinal()] = clamp(scores.getOrDefault(candidate, 0.0), 0.0, 1.0);
        }
        BehaviorVariantEngine.Selection tactical = behaviorVariants.select(
                goalScores, features, s.currentGoal());
        Goal bestGoal = tactical == null ? Goal.IDLE : tactical.variant().goal();

        String reason = switch (bestGoal) {
            case IDLE -> "Нет срочной угрозы и ни одна добровольная цель не набрала достаточный приоритет — наблюдать.";
            case FLEE -> "Оценка риска выше пользы остальных действий — отступить.";
            case DEFEND -> "Оценка угрозы и готовности к бою выше остальных вариантов — защищаться.";
            case FOLLOW -> "Есть активная цель сопровождения — идти за игроком.";
            case MINE -> "Запрошена добыча, а более важной угрозы или цели нет — добывать.";
            case HUNT -> "Нужна пища, поэтому следует добыть её охотой.";
            case SLEEP -> "Наступила ночь и есть доступная кровать — восстановить силы.";
            case EXPLORE -> "Любопытство и интерес к исследованию перевесили другие варианты — исследовать.";
        };
        double confidence = tactical == null ? 0.0 : tactical.confidence();
        if (neural.isTrained()) reason += " Компактная нейросеть уточнила стратегическую цель.";
        if (tactical != null) reason += " Тактическая сеть сравнила 512 вариантов маршрута и риска.";
        return new Decision(bestGoal, confidence, reason,
                tactical == null ? null : tactical.variant());
    }

    private static double[] features(Situation s, Player bot) {
        double health = clamp(s.health() / Math.max(1.0, s.maxHealth()), 0.0, 1.0);
        double lowHealth = 1.0 - health;
        double distance = Double.isFinite(s.threatDistance()) ? Math.max(0.0, s.threatDistance()) : 14.0;
        double danger = s.threatVisible() ? clamp(1.0 - distance / 14.0, 0.0, 1.0) : 0.0;
        double bravery = clamp(s.bravery(), 0, 1), curiosity = clamp(s.curiosity(), 0, 1);
        double[] v = new double[MiniBrainNetwork.INPUTS];
        v[0]=health; v[1]=s.threatVisible()?1:0; v[2]=danger;
        v[3]=s.followRequested()?1:0; v[4]=s.miningRequested()?1:0;
        v[5]=s.explorationRequested()?1:0; v[6]=s.attackRequested()?1:0;
        v[7]=bravery; v[8]=curiosity;
        Goal current=s.currentGoal()==null?Goal.IDLE:s.currentGoal();
        for(Goal g:Goal.values()) v[9+g.ordinal()]=(current==g?1:0);
        for(Goal g:Goal.values()) {
            double active=current==g?1.0:0.0;
            int n=g.ordinal();
            v[17+n]=active*health; v[25+n]=active*danger;
            v[33+n]=active*curiosity; v[41+n]=active*(s.threatVisible()?1.0:0.0);
        }
        v[49]=health*bravery; v[50]=health*curiosity;
        v[51]=danger*bravery; v[52]=danger*curiosity;
        v[53]=lowHealth*(s.threatVisible()?1:0); v[54]=lowHealth*danger;
        v[55]=v[3]*danger; v[56]=v[4]*danger; v[57]=v[5]*danger;
        v[58]=v[6]*health; v[59]=v[6]*lowHealth;
        v[60]=v[5]*curiosity; v[61]=v[4]*curiosity;
        v[62]=v[3]*curiosity;
        v[63]=(v[3]+v[4]+v[5]+v[6]==0)?1.0:0.0;

        if (bot == null || !bot.isValid()) return v;
        World world = bot.getWorld();
        Material feet = bot.getLocation().getBlock().getType();
        Material eyes = bot.getEyeLocation().getBlock().getType();
        Material below = bot.getLocation().clone().subtract(0, 1, 0).getBlock().getType();
        v[64] = bot.getFoodLevel() / 20.0;
        v[65] = bot.getSaturation() / 20.0;
        v[66] = clamp((double) bot.getRemainingAir() / Math.max(1, bot.getMaximumAir()), 0, 1);
        v[67] = bot.isInWater() ? 1 : 0;
        v[68] = eyes == Material.WATER || eyes == Material.BUBBLE_COLUMN ? 1 : 0;
        v[69] = bot.isOnGround() ? 1 : 0;
        v[70] = bot.isSprinting() ? 1 : 0;
        long time = world.getTime();
        v[71] = time >= 12500 && time <= 23500 ? 1 : 0;
        v[72] = world.hasStorm() ? 1 : 0;
        v[73] = world.isThundering() ? 1 : 0;
        v[74] = clamp(world.getTemperature(bot.getLocation().getBlockX(), bot.getLocation().getBlockZ()), 0, 1);
        v[75] = bot.getFireTicks() > 0 ? 1 : 0;
        v[76] = feet == Material.LAVA ? 1 : 0;
        v[77] = feet == Material.POWDER_SNOW ? 1 : 0;
        ItemStack[] storage = bot.getInventory().getStorageContents();
        int occupied = 0, foodCount = 0, solidBlockCount = 0;
        int bestPickaxeTier = 0, bestAxeTier = 0, bestSwordTier = 0;
        boolean food=false, sword=false, shield=false, pickaxe=false, axe=false, shovel=false,
                hoe=false, torch=false, blocks=false, bed=false, table=false, furnace=false,
                bucket=false, boat=false, rod=false, bow=false, arrows=false;
        Map<Material, Integer> inventoryCounts = new EnumMap<>(Material.class);
        ItemStack[] armorContents = bot.getInventory().getArmorContents();
        int armorPieces = 0;
        for (ItemStack armor : armorContents)
            if (armor != null && !armor.getType().isAir()) armorPieces++;
        for (ItemStack item : storage) {
            if (item == null || item.getType().isAir()) continue;
            occupied++;
            inventoryCounts.merge(item.getType(), item.getAmount(), Integer::sum);
            String name = item.getType().name();
            if (isFood(name)) { food = true; foodCount += item.getAmount(); }
            if (item.getType().isBlock() && item.getType().isSolid()) {
                blocks = true;
                solidBlockCount += item.getAmount();
            }
            int bucketIndex = 128 + (item.getType().ordinal() & 63);
            v[bucketIndex] = clamp(v[bucketIndex] + item.getAmount() / 64.0, 0, 1);
            if (name.endsWith("_PICKAXE")) bestPickaxeTier = Math.max(bestPickaxeTier, toolTier(name));
            if (name.endsWith("_AXE")) bestAxeTier = Math.max(bestAxeTier, toolTier(name));
            if (name.endsWith("_SWORD")) bestSwordTier = Math.max(bestSwordTier, toolTier(name));
            sword |= name.endsWith("_SWORD");
            shield |= name.equals("SHIELD");
            pickaxe |= name.endsWith("_PICKAXE");
            axe |= name.endsWith("_AXE");
            shovel |= name.endsWith("_SHOVEL");
            hoe |= name.endsWith("_HOE");
            torch |= name.endsWith("_TORCH") || name.equals("LANTERN");
            bed |= name.endsWith("_BED");
            table |= name.equals("CRAFTING_TABLE");
            furnace |= name.equals("FURNACE") || name.equals("BLAST_FURNACE") || name.equals("SMOKER");
            bucket |= name.endsWith("_BUCKET");
            boat |= name.endsWith("_BOAT");
            rod |= name.equals("FISHING_ROD");
            bow |= name.equals("BOW") || name.equals("CROSSBOW");
            arrows |= name.equals("ARROW") || name.equals("SPECTRAL_ARROW") || name.equals("TIPPED_ARROW");
        }
        v[78] = occupied / (double) Math.max(1, storage.length);
        v[79]=food?1:0; v[80]=sword?1:0; v[81]=shield?1:0; v[82]=pickaxe?1:0;
        v[83]=axe?1:0; v[84]=shovel?1:0; v[85]=hoe?1:0; v[86]=torch?1:0;
        v[87]=blocks?1:0; v[88]=bed?1:0; v[89]=table?1:0; v[90]=furnace?1:0;
        v[91]=bucket?1:0; v[92]=boat?1:0; v[93]=rod?1:0; v[94]=bow?1:0; v[95]=arrows?1:0;
        v[96] = clamp(armorPieces / 4.0, 0, 1);
        v[97] = clamp(bot.getLevel() / 30.0, 0, 1);
        v[98] = world.getEnvironment() == World.Environment.NETHER ? 1 : 0;
        v[99] = world.getEnvironment() == World.Environment.THE_END ? 1 : 0;
        v[100] = world.getEnvironment() == World.Environment.NORMAL ? 1 : 0;
        v[101] = bot.getLocation().getBlock().getLightFromSky() / 15.0;
        v[102] = below.isSolid() ? 1 : 0;
        v[103] = below == Material.LAVA || below == Material.MAGMA_BLOCK ? 1 : 0;
        v[104] = food && bot.getFoodLevel() < 12 ? 1 : 0;
        v[105] = bot.getRemainingAir() < bot.getMaximumAir() * 0.45 && bot.isInWater() ? 1 : 0;
        v[106] = health < 0.4 && bot.getFoodLevel() < 8 ? 1 : 0;
        v[107] = health * bot.getFoodLevel() / 20.0;
        v[108] = clamp(bot.getVelocity().getY() / 0.6, -1, 1);
        v[109] = clamp(bot.getVelocity().setY(0).length() / 0.4, 0, 1);
        v[110] = eyes == Material.WATER || eyes == Material.BUBBLE_COLUMN ? 1 : 0;
        v[111] = bot.getInventory().getHelmet() != null
                && bot.getInventory().getHelmet().containsEnchantment(org.bukkit.enchantments.Enchantment.RESPIRATION) ? 1 : 0;
        double dayAngle = time / 24000.0 * Math.PI * 2.0;
        v[112] = (Math.sin(dayAngle) + 1.0) * 0.5;
        v[113] = (Math.cos(dayAngle) + 1.0) * 0.5;
        String biome = bot.getLocation().getBlock().getBiome().name().toLowerCase(java.util.Locale.ROOT);
        String[] biomeGroups = {"ocean","forest","plains","desert","taiga","swamp","mountain","jungle",
                "savanna","snow","river","beach","nether","end"};
        for (int i=0;i<biomeGroups.length;i++) {
            boolean matches = i == 6 ? isMountainBiomeName(biome) : biome.contains(biomeGroups[i]);
            v[114+i] = matches ? 1 : 0;
        }

        // 128-191: hashed inventory vocabulary is accumulated in the same inventory pass.

        // 192-223: explicit project and progression resources.
        Material[] keyMaterials = {
                Material.OAK_LOG, Material.SPRUCE_LOG, Material.BIRCH_LOG, Material.JUNGLE_LOG,
                Material.ACACIA_LOG, Material.DARK_OAK_LOG, Material.MANGROVE_LOG, Material.CHERRY_LOG,
                Material.OAK_PLANKS, Material.COBBLESTONE, Material.STONE, Material.COAL,
                Material.CHARCOAL, Material.RAW_IRON, Material.IRON_INGOT, Material.IRON_ORE,
                Material.DEEPSLATE_IRON_ORE, Material.REDSTONE, Material.REDSTONE_ORE, Material.DIAMOND,
                Material.DIAMOND_ORE, Material.GOLD_INGOT, Material.RAW_GOLD, Material.COPPER_INGOT,
                Material.RAW_COPPER, Material.STICK, Material.TORCH, Material.BREAD,
                Material.COOKED_BEEF, Material.WHEAT, Material.WHEAT_SEEDS, Material.SHIELD
        };
        for (int i = 0; i < keyMaterials.length; i++)
            v[192 + i] = clamp(inventoryCounts.getOrDefault(keyMaterials[i], 0) / 32.0, 0, 1);

        // 224-255: equipment, inventory pressure and local world context.
        v[224] = bestPickaxeTier / 6.0;
        v[225] = bestAxeTier / 6.0;
        v[226] = bestSwordTier / 6.0;
        v[227] = armorPieces / 4.0;
        v[228] = occupied / (double) Math.max(1, storage.length);
        v[229] = 1.0 - v[228];
        v[230] = clamp(foodCount / 32.0, 0, 1);
        v[231] = clamp(solidBlockCount / 64.0, 0, 1);
        v[232] = clamp(inventoryCounts.getOrDefault(Material.TORCH, 0) / 32.0, 0, 1);
        v[233] = table ? 1 : 0; v[234] = furnace ? 1 : 0; v[235] = bed ? 1 : 0;
        v[236] = bucket ? 1 : 0; v[237] = boat ? 1 : 0; v[238] = rod ? 1 : 0;
        v[239] = bow ? 1 : 0; v[240] = arrows ? 1 : 0;
        v[241] = bot.isInWater() ? 1 : 0;
        v[242] = clamp(bot.getHealth() / Math.max(1.0, bot.getMaxHealth()), 0, 1);
        v[243] = bot.getFoodLevel() / 20.0;
        v[244] = clamp((double) bot.getRemainingAir() / Math.max(1, bot.getMaximumAir()), 0, 1);
        v[245] = time >= 12500 && time <= 23500 ? 1 : 0;
        v[246] = world.hasStorm() ? 1 : 0;
        v[247] = world.isThundering() ? 1 : 0;
        v[248] = world.getEnvironment() == World.Environment.NETHER ? 1 : 0;
        v[249] = world.getEnvironment() == World.Environment.THE_END ? 1 : 0;
        v[250] = clamp(bot.getVelocity().setY(0).length() / 0.4, 0, 1);
        v[251] = clamp(bot.getVelocity().getY() / 0.6, -1, 1);
        v[252] = bot.getLocation().getBlock().getLightLevel() / 15.0;
        v[253] = clamp(world.getTemperature(bot.getLocation().getBlockX(), bot.getLocation().getBlockZ()), 0, 1);
        int nearbyMonsters = 0;
        int nearbyAnimals = 0;
        for (org.bukkit.entity.Entity entity : bot.getNearbyEntities(12, 6, 12)) {
            if (!entity.isValid() || entity.isDead()) continue;
            if (entity instanceof org.bukkit.entity.Monster) nearbyMonsters++;
            else if (entity instanceof org.bukkit.entity.Animals) nearbyAnimals++;
        }
        v[254] = clamp(nearbyMonsters / 8.0, 0, 1);
        v[255] = clamp(nearbyAnimals / 8.0, 0, 1);
        return v;
    }

    /**
     * Minecraft 1.21.4 mountain terrain is named by its actual biome family:
     * peaks, windswept hills/forest and snowy slopes, not by a "mountain" token.
     */
    static boolean isMountainBiomeName(String biomeName) {
        if (biomeName == null || biomeName.isBlank()) return false;
        String biome = biomeName.toLowerCase(java.util.Locale.ROOT);
        return biome.contains("mountain")
                || biome.equals("jagged_peaks")
                || biome.equals("frozen_peaks")
                || biome.equals("stony_peaks")
                || biome.equals("windswept_hills")
                || biome.equals("windswept_gravelly_hills")
                || biome.equals("windswept_forest")
                || biome.equals("snowy_slopes")
                || biome.equals("meadow")
                || biome.equals("grove");
    }

    private static int toolTier(String name) {
        return name.startsWith("NETHERITE_") ? 6 : name.startsWith("DIAMOND_") ? 5
                : name.startsWith("IRON_") ? 4 : name.startsWith("STONE_") ? 3
                : name.startsWith("GOLDEN_") ? 2 : 1;
    }

    private static boolean hasFoodInInventory(Player bot) {
        if (bot == null) return false;
        for (ItemStack item : bot.getInventory().getStorageContents()) {
            if (item != null && !item.getType().isAir() && isFood(item.getType().name())) return true;
        }
        return false;
    }

    private static boolean hasBedInInventory(Player bot) {
        if (bot == null) return false;
        for (ItemStack item : bot.getInventory().getStorageContents()) {
            if (item != null && !item.getType().isAir()
                    && item.getType().name().endsWith("_BED")) return true;
        }
        return false;
    }

    private static boolean isFood(String name) {
        return name.equals("BREAD") || name.equals("APPLE") || name.equals("GOLDEN_APPLE")
                || name.equals("ENCHANTED_GOLDEN_APPLE") || name.equals("BAKED_POTATO")
                || name.equals("COOKED_BEEF") || name.equals("COOKED_PORKCHOP")
                || name.equals("COOKED_CHICKEN") || name.equals("COOKED_MUTTON")
                || name.equals("COOKED_RABBIT") || name.equals("COOKED_COD")
                || name.equals("COOKED_SALMON") || name.endsWith("_STEW")
                || name.endsWith("_SOUP") || name.equals("CARROT") || name.equals("GOLDEN_CARROT")
                || name.equals("POTATO") || name.equals("BEETROOT") || name.equals("MELON_SLICE")
                || name.equals("SWEET_BERRIES") || name.equals("GLOW_BERRIES") || name.equals("DRIED_KELP");
    }

    private static double clamp(double value, double min, double max) {
        if (!Double.isFinite(value)) return min;
        return Math.max(min, Math.min(max, value));
    }
}
