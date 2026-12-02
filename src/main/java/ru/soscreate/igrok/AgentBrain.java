package ru.soscreate.igrok;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Monster;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.Vector;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Main autonomous decision loop. Perception and planning run at a low frequency;
 * movement and ongoing mining are updated every tick.
 */
final class AgentBrain {
    private record TreeCluster(int connectedLogs, int lowestY) { }

    private final IgrokPlugin plugin;
    private final AgentPersonality personality;
    private final AgentMemory memory;
    private final GoalPlanner planner;
    private final Map<UUID, Long> lastInteractionReplyAt = new HashMap<>();
    private final Map<UUID, Long> lastAttackReplyAt = new HashMap<>();
    private final Map<UUID, Long> lastAttackPenaltyAt = new HashMap<>();
    private AgentNavigator navigator;
    private WaterRescueController waterRescue;
    private int navigatorEntityId = Integer.MIN_VALUE;

    private GoalPlanner.Goal goal = GoalPlanner.Goal.IDLE;
    private BehaviorVariantEngine.Variant activeBehaviorVariant;
    private UUID followTarget;
    private Monster threat;
    private UUID defensivePlayerId;
    private int defensiveUntilTick;
    private int nextDefensiveMoveTick;
    private Location defensiveDestination;
    private boolean miningRequested;
    private boolean attackRequested;
    private boolean explorationRequested;
    private int nextExploreSearchTick;
    private String miningMode = "wood";
    private Block miningTarget;
    private int miningTicks;
    private int minedThisTask;
    private boolean miningTargetProspecting;
    private boolean prospectingActive;
    private int prospectingX;
    private int prospectingY;
    private int prospectingZ;
    private int prospectingDx;
    private int prospectingDz;
    private int prospectingStage;
    private int prospectingSteps;
    private int prospectingBlocks;
    private int prospectingAttempts;
    private int prospectingTotalBlocks;
    private int nextAttackTick;
    private int nextSearchTick;
    private int nextExploreTick;
    private int tickCounter;
    private Location exploreTarget;
    private String state = "Наблюдаю за миром";
    private String decisionReason = "Пока нет достаточных наблюдений.";
    private double decisionConfidence;
    private final SurvivalController survival;
    private final WeatherShelterRoutine weatherShelter;
    private volatile boolean manualOrderActive;
    /** Explicit player pause: keep position while the owner transfers items. */
    private volatile boolean pausedByPlayer;
    private org.bukkit.entity.Animals foodTarget;
    private int nextHuntAttackTick;
    private boolean rewardedSleepSession;
    private int nextBuildAttemptTick;
    private int nextIdleLookTick;
    private float idleLookTargetYaw;
    private float idleLookTargetPitch;
    private boolean idleLookTargetSet;
    private int nextIdleWanderTick;
    private int idlePauseUntilTick;
    private Location idleWanderTarget;
    private final List<String> learnedDangerZones = new ArrayList<>();
    // Failed exploration waypoints are remembered across restarts so random
    // waypoint selection cannot repeatedly send the bot into the same dead end.
    private final List<String> learnedFailedRoutes = new ArrayList<>();
    // Compact, durable lessons let the language model see recurring mistakes,
    // not only the most recent death. Categories are merged instead of growing forever.
    private final List<String> learnedLessons = new ArrayList<>();
    private boolean learnedCombatCaution;
    private boolean learnedFoodCaution;
    private int combatDeaths;
    private int starvationDeaths;
    private int combatRetreatUntilTick;
    private int pauseAfterFailureUntilTick;
    private boolean builderWasActive;
    private GoalPlanner.Goal monitoredGoal;
    private Location lastTaskPosition;
    private int lastTaskProgressTick;
    private int lastTaskMinedCount;
    private int lastTaskMiningTicks;
    private int taskRecoveryAttempts;
    private String lastLesson = "Пока не было смертельных ошибок.";
    private Location failedMiningTarget;
    private int failedMiningTargetUntilTick;
    // Mining perception is limited to blocks the bot can actually see.
    private boolean manualWoodWideSearchRequired;
    private boolean manualWoodLastSearchWasWide;
    private boolean shelterBuildOrderActive;
    private boolean persistentResourceSearchOrder;
    private String persistentResourceMode = "wood";
    private int nextPersistentResourceSearchTick;
    private GoalPlanner.Goal aiSuggestedGoal = GoalPlanner.Goal.IDLE;
    private String aiSuggestedResource = "NONE";
    private String aiSuggestedReason = "";
    private String aiSuggestedCombo = "AUTO";
    private String preferredAlgorithmCombo = "AUTO";
    private AlgorithmOrchestrator.Plan activeAlgorithmPlan;
    /** Whether the cached mining plan was composed with a live target already selected. */
    private boolean activePlanTargetKnown;
    private int aiSuggestionExpiresTick;
    private int nextAiDecisionTick;
    private boolean aiDecisionPending;
    private boolean segmentedRouteSmokeTestActive;
    private String completedRouteSmokeDiagnostics = "";

    AgentBrain(IgrokPlugin plugin, AgentMemory memory) {
        this.plugin = plugin;
        this.memory = memory;
        this.planner = new GoalPlanner(new File(new File(plugin.getDataFolder(), "neural"), "brain.bin"));
        this.survival = new SurvivalController(plugin);
        this.weatherShelter = new WeatherShelterRoutine(plugin);
        String name = plugin.getConfig().getString("bot-name", "Igrok");
        UUID id = UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        this.personality = new AgentPersonality(id);
    }

    AgentPersonality personality() { return personality; }
    AgentMemory memory() { return memory; }
    String state() { return state; }
    int miningProgressForSmokeTest() { return minedThisTask; }
    boolean hasManualMiningOrderForSmokeTest(String mode) {
        return mode != null && mode.equals(miningMode)
                && goal == GoalPlanner.Goal.MINE && miningRequested
                && manualOrderActive && persistentResourceSearchOrder;
    }
    String behaviorSummary() {
        return activeBehaviorVariant == null ? "Тактический вариант ещё не выбран."
                : "Вариант #" + activeBehaviorVariant.id() + ": "
                + activeBehaviorVariant.goal().name() + ", маршрут "
                + activeBehaviorVariant.routeStyle().name() + ", риск "
                + activeBehaviorVariant.riskStyle().name() + ".";
    }

    /**
     * Deterministic survival planning has priority over the compact language model.
     * The model may suggest an activity when there is no concrete plan, but it must
     * never cancel a verified task by returning IDLE (or a lower-priority option).
     */
    static GoalPlanner.Goal arbitrateNeuralGoal(GoalPlanner.Goal planned, GoalPlanner.Goal suggested) {
        // Unproductive mining must yield when the agent chooses to scout another
        // area. A verified target/progress is protected earlier in chooseGoal().
        if (planned == GoalPlanner.Goal.MINE && suggested == GoalPlanner.Goal.EXPLORE) {
            return GoalPlanner.Goal.EXPLORE;
        }
        if (planned != null && planned != GoalPlanner.Goal.IDLE) return planned;
        return suggested == null ? GoalPlanner.Goal.IDLE : suggested;
    }

    static boolean hasVerifiedMiningProgress(boolean miningRequested, boolean targetSelected,
                                             boolean miningAdvanced, int ticksSinceProgress) {
        return miningRequested && (targetSelected || miningAdvanced)
                && ticksSinceProgress >= 0 && ticksSinceProgress < 160;
    }

    static boolean hasVerifiedHuntProgress(boolean targetSelected, int ticksSinceProgress) {
        return targetSelected && ticksSinceProgress >= 0 && ticksSinceProgress < 160;
    }

    static GoalPlanner.Goal gateNeuralMiningAfterFailure(GoalPlanner.Goal suggested,
                                                               boolean manualOrderActive,
                                                               boolean resourceSearchReady) {
        if (suggested == GoalPlanner.Goal.MINE && !manualOrderActive && !resourceSearchReady) {
            return GoalPlanner.Goal.EXPLORE;
        }
        return suggested;
    }

    /**
     * IDLE is not allowed to cancel a concrete task that is still active.
     * AutonomousPlanner uses IDLE as a "craft from inventory" work signal, but
     * crafting may fail because a recipe/station/protection condition is missing.
     * In that case the current route must keep running instead of becoming a
     * permanent stand-still. Only an explicit pause or a higher-priority safety
     * action may stop it.
     */
    static GoalPlanner.Goal preserveActiveTaskFromIdle(GoalPlanner.Goal candidate,
                                                       boolean miningProgress,
                                                       boolean explorationActive,
                                                       boolean huntingActive,
                                                       boolean sleeping) {
        if (candidate != GoalPlanner.Goal.IDLE) return candidate;
        if (sleeping) return GoalPlanner.Goal.SLEEP;
        if (huntingActive) return GoalPlanner.Goal.HUNT;
        if (miningProgress) return GoalPlanner.Goal.MINE;
        if (explorationActive) return GoalPlanner.Goal.EXPLORE;
        return candidate;
    }

    static boolean autonomyArbitrationSelfTest() {
        return arbitrateNeuralGoal(GoalPlanner.Goal.MINE, GoalPlanner.Goal.IDLE) == GoalPlanner.Goal.MINE
                && arbitrateNeuralGoal(GoalPlanner.Goal.MINE, GoalPlanner.Goal.EXPLORE) == GoalPlanner.Goal.EXPLORE
                && arbitrateNeuralGoal(GoalPlanner.Goal.EXPLORE, GoalPlanner.Goal.IDLE) == GoalPlanner.Goal.EXPLORE
                && arbitrateNeuralGoal(GoalPlanner.Goal.IDLE, GoalPlanner.Goal.EXPLORE) == GoalPlanner.Goal.EXPLORE
                && arbitrateNeuralGoal(GoalPlanner.Goal.IDLE, GoalPlanner.Goal.IDLE) == GoalPlanner.Goal.IDLE
                && gateNeuralMiningAfterFailure(GoalPlanner.Goal.MINE, false, false) == GoalPlanner.Goal.EXPLORE
                && gateNeuralMiningAfterFailure(GoalPlanner.Goal.MINE, false, true) == GoalPlanner.Goal.MINE
                && gateNeuralMiningAfterFailure(GoalPlanner.Goal.MINE, true, false) == GoalPlanner.Goal.MINE
                && gateNeuralMiningAfterFailure(GoalPlanner.Goal.EXPLORE, false, false) == GoalPlanner.Goal.EXPLORE
                && preserveActiveTaskFromIdle(GoalPlanner.Goal.IDLE, false, true, false, false)
                    == GoalPlanner.Goal.EXPLORE
                && preserveActiveTaskFromIdle(GoalPlanner.Goal.IDLE, true, false, false, false)
                    == GoalPlanner.Goal.MINE
                && preserveActiveTaskFromIdle(GoalPlanner.Goal.IDLE, false, false, true, false)
                    == GoalPlanner.Goal.HUNT
                && preserveActiveTaskFromIdle(GoalPlanner.Goal.IDLE, false, false, false, true)
                    == GoalPlanner.Goal.SLEEP
                && preserveActiveTaskFromIdle(GoalPlanner.Goal.IDLE, false, false, false, false)
                    == GoalPlanner.Goal.IDLE
                && preserveActiveTaskFromIdle(GoalPlanner.Goal.FLEE, false, true, false, false)
                    == GoalPlanner.Goal.FLEE
                && hasVerifiedHuntProgress(true, 40)
                && !hasVerifiedHuntProgress(true, 160)
                && !hasVerifiedHuntProgress(false, 40)
                && !hasVerifiedMiningProgress(true, false, false, 0)
                && !hasVerifiedMiningProgress(true, false, false, 80)
                && !hasVerifiedMiningProgress(true, true, false, 160)
                && hasVerifiedMiningProgress(true, true, false, 40)
                && hasVerifiedMiningProgress(true, false, true, 40);
    }

    /** Social speech may accompany independent idle or self-chosen exploration, never urgent work. */
    boolean isSociallyAvailable() {
        return !pausedByPlayer && !manualOrderActive
                && (goal == GoalPlanner.Goal.IDLE || goal == GoalPlanner.Goal.EXPLORE)
                && !plugin.houseBuilder().isBuilding();
    }

    String worldObservation() {
        Player bot = plugin.controller().bukkitPlayer();
        if (bot == null || !bot.isOnline()) return "Сейчас я не нахожусь в мире и не могу осмотреться.";
        Location position = bot.getLocation();
        String[] directions = {"юг", "юго-запад", "запад", "северо-запад",
                "север", "северо-восток", "восток", "юго-восток"};
        int directionIndex = Math.floorMod(Math.round(position.getYaw() / 45.0F), 8);
        StringBuilder report = new StringBuilder("Я нахожусь в ")
                .append(position.getBlockX()).append(", ")
                .append(position.getBlockY()).append(", ")
                .append(position.getBlockZ()).append(" и смотрю на ")
                .append(directions[directionIndex]).append(". ");
        org.bukkit.block.Block underfoot = bot.getWorld().getBlockAt(
                position.getBlockX(), position.getBlockY() - 1, position.getBlockZ());
        report.append("Под ногами — ").append(BlockPerception.russianName(underfoot.getType()))
                .append(". ");
        org.bukkit.block.Block feet = position.getBlock();
        org.bukkit.block.Block head = feet.getRelative(org.bukkit.block.BlockFace.UP);
        org.bukkit.block.Block aboveHead = head.getRelative(org.bukkit.block.BlockFace.UP);
        boolean supported = underfoot.getType().isSolid() && !underfoot.isLiquid();
        boolean headroom = feet.isPassable() && head.isPassable() && aboveHead.isPassable();
        report.append("Положение тела: ")
                .append(supported ? "есть опора" : "нет надёжной опоры")
                .append(", ")
                .append(headroom ? "над головой достаточно места" : "сверху или на уровне тела есть препятствие")
                .append(". ");
        report.append(BlockPerception.visibleBlockSummary(bot, 8, 18)).append(". ");
        List<BlockPerception.Observation> visible = BlockPerception.nearbyVisible(
                bot, 10 + Math.min(4, plugin.skills().level("awareness")), 5);
        if (visible.isEmpty()) {
            report.append("Пока не вижу рядом заметных ресурсов или объектов.");
        } else {
            report.append("Вижу: ");
            for (int i = 0; i < visible.size(); i++) {
                BlockPerception.Observation item = visible.get(i);
                if (i > 0) report.append("; ");
                report.append(BlockKnowledge.describe(
                                bot.getWorld().getBlockAt(item.location())))
                        .append(" Примерно в ")
                        .append(String.format(Locale.ROOT, "%.1f", item.distance()))
                        .append(" блока от меня (")
                        .append(item.location().getBlockX()).append(", ")
                        .append(item.location().getBlockY()).append(", ")
                        .append(item.location().getBlockZ()).append(") — ")
                        .append(BlockKnowledge.quickAction(item.material()));
            }
            report.append('.');
        }

        List<org.bukkit.entity.LivingEntity> entities = bot.getNearbyEntities(12.0, 6.0, 12.0).stream()
                .filter(entity -> entity instanceof org.bukkit.entity.LivingEntity)
                .map(entity -> (org.bukkit.entity.LivingEntity) entity)
                .filter(entity -> entity != bot && entity.isValid() && !entity.isDead())
                .filter(bot::hasLineOfSight)
                .sorted(Comparator.comparingDouble(entity -> entity.getLocation().distanceSquared(position)))
                .limit(2).toList();
        for (org.bukkit.entity.LivingEntity entity : entities) {
            report.append(" Также вижу ")
                    .append(entity instanceof Player other ? "игрока " + other.getName()
                            : entity.getType().name().toLowerCase(Locale.ROOT).replace('_', ' '))
                    .append(" примерно в ")
                    .append(String.format(Locale.ROOT, "%.1f",
                            Math.sqrt(entity.getLocation().distanceSquared(position))))
                    .append(" блока.");
        }
        report.append(" Активный план алгоритмов: ").append(algorithmPlanSummary()).append(". ");
        report.append(" За сплошными стенами блоки не распознаю; стекло и деревянные заборы не закрывают обзор.");
        return report.toString();
    }

    String skillSummary() {
        return plugin.skills().summary() + " " + survival.recipeKnowledgeSummary()
                + " Назначение ближайших блоков и безопасный способ работы с ними я определяю отдельно.";
    }

    String recipeExplanation(Material output) {
        return survival.recipeExplanation(output);
    }

    /**
     * Build a bounded, main-thread snapshot for the local language model.
     * No Bukkit object is passed to the background worker.
     */
    String localMindContext(UUID playerId, String question) {
        StringBuilder context = new StringBuilder(7800);
        Player bot = plugin.controller().bukkitPlayer();

        // The language model receives the full knowledge tree, not just a tiny
        // one-topic excerpt: progression, tool tiers, crafting dependencies,
        // stations, block affordances, risks and the server's actual recipe data.
        appendMindContext(context, "ДЕРЕВО ЗНАНИЙ MINECRAFT: ",
                MinecraftKnowledgeBase.contextFor(question), 1900);
        String normalizedQuestion = question == null ? ""
                : question.toLowerCase(Locale.ROOT).replace('ё', 'е');
        boolean recipeCatalogQuestion = normalizedQuestion.contains("крафт")
                || normalizedQuestion.contains("рецепт") || normalizedQuestion.contains("каталог")
                || normalizedQuestion.contains("что можно сделать")
                || normalizedQuestion.contains("что скрафтить");
        int recipeContextLimit = recipeCatalogQuestion ? 3400 : 1700;
        appendMindContext(context, "ЖИВОЙ КАТАЛОГ РЕЦЕПТОВ PAPER: ",
                survival.recipeKnowledgeContext(question, recipeContextLimit), recipeContextLimit);
        appendMindContext(context, "КАК Я УМЕЮ ВЗАИМОДЕЙСТВОВАТЬ С БЛОКАМИ: ",
                BlockKnowledge.interactionGuide(), 1050);

        Material mentioned = BlockKnowledge.findMaterialMention(question == null ? "" : question);
        if (mentioned != null) {
            appendMindContext(context, "КОНКРЕТНЫЙ МАТЕРИАЛ: ",
                    MinecraftKnowledgeBase.materialFacts(mentioned), 260);
            appendMindContext(context, "ТОЧНЫЙ РЕЦЕПТ/ОБРАБОТКА: ",
                    recipeExplanation(mentioned), 780);
        }

        if (bot != null && bot.isOnline()) {
            appendMindContext(context, "РЕАЛЬНОЕ ОКРУЖЕНИЕ, ЧТО ВИЖУ: ", worldObservation(), 900);
            context.append("ЗДОРОВЬЕ ").append(String.format(Locale.ROOT, "%.0f", bot.getHealth()))
                    .append("/").append(String.format(Locale.ROOT, "%.0f", bot.getMaxHealth()))
                    .append("; голод ").append(bot.getFoodLevel()).append("/20; опыт ")
                    .append(bot.getLevel()).append(".\n");
            context.append("ИНВЕНТАРЬ И СНАРЯЖЕНИЕ: ");
            boolean first = true;
            int shown = 0;
            for (org.bukkit.inventory.ItemStack stack : bot.getInventory().getStorageContents()) {
                if (stack == null || stack.getType().isAir()) continue;
                if (!first) context.append(", ");
                first = false;
                context.append(BlockPerception.russianName(stack.getType())).append(" x").append(stack.getAmount());
                shown++;
                if (shown >= 20) break;
            }
            for (org.bukkit.inventory.ItemStack stack : bot.getInventory().getArmorContents()) {
                if (stack == null || stack.getType().isAir()) continue;
                context.append("; броня: ").append(BlockPerception.russianName(stack.getType()));
            }
            if (first) context.append("пуст");
            context.append(".\n");
        }

        appendMindContext(context, "МОЯ ТЕКУЩАЯ ЦЕЛЬ И ЕЁ ПРОГРЕСС: ",
                goal.name() + "; " + state + ". " + decisionReason
                        + "; добыто в текущей задаче: " + minedThisTask
                        + "; цель добычи: " + miningMode, 420);
        appendMindContext(context, "ТАКТИЧЕСКАЯ СТРАТЕГИЯ ИЗ 512 ВАРИАНТОВ: ",
                behaviorSummary(), 220);
        appendMindContext(context, "МОЙ ХАРАКТЕР: ", personalityDescription(), 180);
        appendMindContext(context, "НАВЫКИ И РЕЦЕПТНЫЙ ОПЫТ: ", skillSummary(), 360);
        appendMindContext(context, "МОЙ ЧЕРТЁЖ И НЕДОСТАЮЩИЕ МАТЕРИАЛЫ: ",
                craftingPlanSummary(), 420);
        String lessons = lastLesson + "; долговременный опыт: " + learnedLessonsSummary()
                + "; смертей в бою=" + combatDeaths + ", от голода=" + starvationDeaths
                + "; повышенная осторожность в бою=" + learnedCombatCaution
                + ", запас еды=" + learnedFoodCaution;
        if (!learnedDangerZones.isEmpty()) {
            lessons += "; опасные зоны: " + String.join("; ", learnedDangerZones.subList(
                    Math.max(0, learnedDangerZones.size() - 2), learnedDangerZones.size()));
        }
        if (!learnedFailedRoutes.isEmpty()) {
            lessons += "; не повторять вслепую неудачные маршруты: "
                    + String.join("; ", learnedFailedRoutes.subList(
                            Math.max(0, learnedFailedRoutes.size() - 3), learnedFailedRoutes.size()));
        }
        appendMindContext(context, "МОИ УРОКИ И НАКОПЛЕННЫЙ ОПЫТ: ", lessons, 720);

        if (playerId != null) {
            appendMindContext(context, "ОТНОШЕНИЕ К ИГРОКУ: ", memory.playerSummary(playerId), 180);
            appendMindContext(context, "НАША ПОСЛЕДНЯЯ БЕСЕДА: ",
                    memory.conversationSummary(playerId, 3), 360);
            appendMindContext(context, "ЧТО ЗНАЮ О ЕГО СТИЛЕ ИГРЫ: ",
                    memory.learnedBehavior(playerId), 180);
        }
        String result = context.toString();
        return result.length() <= 7600 ? result : result.substring(0, 7600);
    }

    private static void appendMindContext(StringBuilder target, String label, String value, int maxChars) {
        if (value == null || value.isBlank() || target.length() >= 7600) return;
        String clean = value.replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", " ")
                .replaceAll("\\s+", " ").trim();
        if (clean.length() > maxChars) clean = clean.substring(0, maxChars);
        target.append(label).append(clean).append("\n");
    }

    String craftingPlanSummary() {
        return survival.craftingPlanSummary(plugin.controller().bukkitPlayer());
    }

    String selfModelSummary() {
        return DevelopmentTree.selfModel(plugin.skills());
    }
    String decisionReason() { return decisionReason; }
    double decisionConfidence() { return decisionConfidence; }
    String personalityDescription() { return personality.describe(); }


    void saveState(YamlConfiguration data) {
        data.set("brain.goal", goal.name());
        data.set("brain.follow-target", followTarget == null ? null : followTarget.toString());
        data.set("brain.mining-requested", miningRequested);
        data.set("brain.mining-mode", miningMode);
        data.set("brain.mined-this-task", minedThisTask);
        data.set("brain.attack-requested", attackRequested);
        data.set("brain.exploration-requested", explorationRequested);
        if (exploreTarget != null && exploreTarget.getWorld() != null) {
            data.set("brain.explore-world", exploreTarget.getWorld().getName());
            data.set("brain.explore-x", exploreTarget.getX());
            data.set("brain.explore-y", exploreTarget.getY());
            data.set("brain.explore-z", exploreTarget.getZ());
        }
        data.set("learning.danger-zones", new ArrayList<>(learnedDangerZones));
        data.set("learning.failed-routes", new ArrayList<>(learnedFailedRoutes));
        data.set("learning.combat-caution", learnedCombatCaution);
        data.set("learning.food-caution", learnedFoodCaution);
        data.set("learning.combat-deaths", combatDeaths);
        data.set("learning.starvation-deaths", starvationDeaths);
        data.set("learning.last-lesson", lastLesson);
        data.set("learning.lessons", new ArrayList<>(learnedLessons));
        survival.saveState(data);
        planner.saveState(data);
    }

    void loadState(YamlConfiguration data) {
        // Player-issued tasks are temporary. On restart the bot chooses a new
        // goal from its current needs instead of replaying stale FOLLOW/MINE orders.
        goal = GoalPlanner.Goal.IDLE;
        followTarget = null;
        miningRequested = false;
        miningMode = data.getString("brain.mining-mode", "wood");
        if (!java.util.Set.of("wood", "stone", "coal", "iron", "redstone").contains(miningMode)) {
            miningMode = "wood";
        }
        minedThisTask = 0;
        miningTarget = null;
        clearMiningSearch();
        attackRequested = false;
        explorationRequested = false;
        exploreTarget = null;
        manualOrderActive = false;
        learnedDangerZones.clear();
        long now = System.currentTimeMillis();
        for (String entry : data.getStringList("learning.danger-zones")) {
            String[] parts = entry.split("\\|", 4);
            if (parts.length != 4) continue;
            try {
                long learnedAt = Long.parseLong(parts[3]);
                if (now - learnedAt <= 7L * 24L * 60L * 60L * 1000L) learnedDangerZones.add(entry);
            } catch (NumberFormatException ignored) { }
        }
        while (learnedDangerZones.size() > 12) learnedDangerZones.remove(0);
        learnedFailedRoutes.clear();
        for (String entry : data.getStringList("learning.failed-routes")) {
            String[] parts = entry.split("\\|", 4);
            if (parts.length != 4) continue;
            try {
                long failedAt = Long.parseLong(parts[3]);
                if (now - failedAt <= 60L * 60L * 1000L) learnedFailedRoutes.add(entry);
            } catch (NumberFormatException ignored) { }
        }
        while (learnedFailedRoutes.size() > 24) learnedFailedRoutes.remove(0);
        learnedCombatCaution = data.getBoolean("learning.combat-caution", false);
        learnedFoodCaution = data.getBoolean("learning.food-caution", false);
        combatDeaths = Math.max(0, data.getInt("learning.combat-deaths", 0));
        starvationDeaths = Math.max(0, data.getInt("learning.starvation-deaths", 0));
        lastLesson = data.getString("learning.last-lesson", "Пока не было смертельных ошибок.");
        learnedLessons.clear();
        for (String lesson : data.getStringList("learning.lessons")) {
            if (lesson == null || lesson.isBlank()) continue;
            learnedLessons.add(lesson.length() <= 280 ? lesson : lesson.substring(0, 280));
        }
        while (learnedLessons.size() > 12) learnedLessons.remove(0);
        survival.setLearnedFoodCaution(learnedFoodCaution);
        survival.loadState(data);
        planner.loadState(data);
        state = "Накопленный опыт загружен; выбираю самостоятельную цель";
    }

    /**
     * The fake player is replaced with a new ServerPlayer after death. A navigator
     * keeps a hard reference to its original Bukkit Player, so it must be rebuilt
     * whenever Minecraft assigns a new entity id.
     */
    private void ensureNavigator(Player bot) {
        if (bot == null) return;
        int currentEntityId = bot.getEntityId();
        if (navigator != null && navigatorEntityId == currentEntityId) return;

        boolean respawned = navigatorEntityId != Integer.MIN_VALUE;
        navigator = new AgentNavigator(bot, plugin.skills(), survival, plugin);
        waterRescue = new WaterRescueController(bot);
        navigatorEntityId = currentEntityId;
        if (respawned) resetTransientStateAfterRespawn();
    }

    /**
     * Clear only temporary orders and combat/navigation state. Skills, personality,
     * memories and learned danger/caution rules intentionally survive death.
     */
    private void resetTransientStateAfterRespawn() {
        threat = null;
        defensivePlayerId = null;
        defensiveDestination = null;
        defensiveUntilTick = 0;
        nextDefensiveMoveTick = tickCounter;
        followTarget = null;
        foodTarget = null;
        miningRequested = false;
        miningTarget = null;
        clearMiningSearch();
        miningTicks = 0;
        minedThisTask = 0;
        resetProspectingForNewOrder();
        attackRequested = false;
        explorationRequested = false;
        exploreTarget = null;
        manualOrderActive = false;
        pausedByPlayer = false;
        idleWanderTarget = null;
        idlePauseUntilTick = 0;
        nextIdleWanderTick = tickCounter + 40;
        combatRetreatUntilTick = tickCounter;
        nextAttackTick = tickCounter;
        nextCombatMoveTick = tickCounter;
        combatMoveUntilTick = tickCounter;
        nextSearchTick = tickCounter + 20;
        nextExploreTick = tickCounter + 40;
        monitoredGoal = null;
        lastTaskPosition = null;
        lastTaskProgressTick = tickCounter;
        lastTaskMinedCount = 0;
        taskRecoveryAttempts = 0;
        builderWasActive = false;
        pauseAfterFailureUntilTick = tickCounter;
        goal = GoalPlanner.Goal.IDLE;
        state = "Вернулся после смерти и заново оцениваю обстановку";
        decisionReason = "После возрождения старые маршруты и задания сброшены; выбираю новую безопасную цель.";
        decisionConfidence = 0.85;
        plugin.getLogger().info("Igrok получил новый объект игрока после возрождения; навигация и временные цели восстановлены.");
    }

    void tick() {
        tickCounter += 2;
        if (tickCounter < pauseAfterFailureUntilTick) return;
        try {
            tickInternal();
        } catch (RuntimeException error) {
            pauseAfterFailureUntilTick = tickCounter + 100;
            if (navigator != null) {
                try {
                    navigator.stop();
                } catch (RuntimeException stopError) {
                    plugin.reportRuntimeError("navigator-stop", stopError);
                }
            }
            state = "Временно приостановил действие после внутренней ошибки";
            decisionReason = "Остановил текущее действие для защиты мира и повторю попытку через несколько секунд.";
            plugin.reportRuntimeError("brain", error);
        }
    }

    private void tickInternal() {
        if (!plugin.getConfig().getBoolean("brain.enabled", true) || !plugin.controller().isSpawned()) return;
        Player bot = plugin.controller().bukkitPlayer();
        if (bot == null || !bot.isOnline() || bot.isDead()) return;
        ensureNavigator(bot);
        if (waterRescue != null && waterRescue.tick()) {
            state = "Плыву к берегу и держусь на поверхности";
            decisionReason = "Вода временно важнее обычных задач: всплываю, ищу безопасный берег и не продолжаю маршрут под водой.";
            decisionConfidence = 1.0;
            return;
        }
        survival.tick(bot, tickCounter);
        requestAiStrategicAdvice();

        // A recent player attack temporarily overrides every voluntary activity.
        // This keeps an attack from behind from being overwritten by IDLE/MINE/FOLLOW.
        if (handlePlayerDefense(bot)) return;
        // An explicit stop is a persistent hold, not a one-tick navigator stop.
        // Chat is handled separately and never redirects autonomous movement.
        if (pausedByPlayer) {
            if (navigator != null) navigator.stop();
            state = "Жду на месте";
            return;
        }

        HouseBuilder builder = plugin.houseBuilder();
        if (builder.isBuilding()) {
            activeAlgorithmPlan = AlgorithmOrchestrator.compose(goal, "NONE", "HOUSE_BUILD",
                    shelterBuildOrderActive, true, false);
            if (builder.isPausedForCombat()) {
                boolean nearbyMonsterThreat = threat != null && threat.isValid() && !threat.isDead()
                        && threat.getWorld() == bot.getWorld()
                        && threat.getLocation().distanceSquared(bot.getLocation()) <= 14.0 * 14.0;
                boolean combatStillActive = defensivePlayerId != null || nearbyMonsterThreat;
                if (combatStillActive) {
                    // The builder is suspended with its blueprint/cursor intact.
                    // Let the normal combat controller move and defend the avatar.
                    builderWasActive = true;
                } else {
                    builder.resumeAfterCombat(bot);
                    if (builder.isBuilding()) {
                        builderWasActive = true;
                        state = "Возобновляю строительство";
                        return;
                    }
                }
            } else {
                // HouseBuilder controls movement with its own navigator. Do not
                // let the regular brain overwrite the builder's velocity.
                if (!builderWasActive) navigator.stop();
                builderWasActive = true;
                state = "Строю дом";
                return;
            }
        }
        if (builderWasActive && !builder.isBuilding()) {
            builderWasActive = false;
            navigator.stop();
        }

        // Rain shelter is a temporary life routine, but it must not steal control
        // from an active combat response or player-defense retreat.
        boolean activeMonsterThreat = threat != null && threat.isValid() && !threat.isDead()
                && threat.getWorld() == bot.getWorld()
                && threat.getLocation().distanceSquared(bot.getLocation()) <= 14.0 * 14.0;
        if (!activeMonsterThreat && defensivePlayerId == null
                && weatherShelter.tick(bot, navigator, tickCounter)) {
            lastTaskPosition = bot.getLocation().clone();
            lastTaskProgressTick = tickCounter;
            lastTaskMinedCount = minedThisTask;
            state = "Пережидаю дождь под укрытием";
            return;
        }

        monitorTaskProgress(bot);
        int thinkInterval = Math.max(10, plugin.getConfig().getInt("brain.think-interval-ticks", 20));
        if (tickCounter % thinkInterval == 0) chooseGoal(bot);
        if (navigator != null) navigator.setBehaviorProfile(activeBehaviorVariant);

        switch (goal) {
            case FLEE -> flee(bot);
            case DEFEND -> defend(bot);
            case FOLLOW -> followTarget(bot);
            case MINE -> mine(bot);
            case HUNT -> hunt(bot);
            case SLEEP -> sleep(bot);
            case EXPLORE -> explore(bot);
            case IDLE -> idle(bot);
        }

        int socialInterval = Math.max(10, plugin.getConfig().getInt("chat.social.scan-interval-ticks", 20));
        if (tickCounter % socialInterval == 0) {
            socialize(bot);
            SocialLife socialLife = plugin.socialLife();
            if (socialLife != null) socialLife.tick(bot);
        }
    }
    private void monitorTaskProgress(Player bot) {
        if (goal != monitoredGoal) {
            monitoredGoal = goal;
            lastTaskPosition = bot.getLocation().clone();
            lastTaskProgressTick = tickCounter;
            lastTaskMinedCount = minedThisTask;
            lastTaskMiningTicks = miningTicks;
            taskRecoveryAttempts = 0;
            return;
        }
        if (goal != GoalPlanner.Goal.MINE && goal != GoalPlanner.Goal.EXPLORE
                && goal != GoalPlanner.Goal.HUNT && goal != GoalPlanner.Goal.FOLLOW
                && !(goal == GoalPlanner.Goal.IDLE && idleWanderTarget != null)) return;

        if (tickCounter - lastTaskProgressTick < 100) return;

        boolean minedSomething = goal == GoalPlanner.Goal.MINE
                && (minedThisTask != lastTaskMinedCount || miningTicks > lastTaskMiningTicks);
        boolean changedPosition = lastTaskPosition == null
                || lastTaskPosition.getWorld() != bot.getWorld()
                || lastTaskPosition.distanceSquared(bot.getLocation()) >= 1.0;
        if (minedSomething || changedPosition) {
            rewardDecision(0.10);
            if (changedPosition && lastTaskPosition != null
                    && lastTaskPosition.getWorld() == bot.getWorld()
                    && lastTaskPosition.distanceSquared(bot.getLocation()) >= 1.0) {
                plugin.skills().gain("navigation", 1);
                plugin.skills().gain("awareness", 1);
            }
            lastTaskPosition = bot.getLocation().clone();
            lastTaskProgressTick = tickCounter;
            lastTaskMinedCount = minedThisTask;
            lastTaskMiningTicks = miningTicks;
            taskRecoveryAttempts = 0;
            return;
        }

        // A route that reports "moving" but produces no position or inventory
        // change must not pin the agent to one task forever.
        // No movement and no mined blocks for 8 seconds is a real stall, not a long task.
        if (tickCounter - lastTaskProgressTick < 160) return;
        taskRecoveryAttempts++;
        rewardDecision(-0.30);
        navigator.stop();
        if (goal == GoalPlanner.Goal.IDLE && idleWanderTarget != null) {
            rememberFailedRoute(idleWanderTarget);
            idleWanderTarget = null;
            nextIdleWanderTick = tickCounter + 80;
            state = "Прогулка упёрлась в препятствие; запомнил это место и выберу другой путь";
            decisionReason = "Маршрут не дал продвижения. Исключаю эту точку из ближайших прогулок.";
            return;
        }
        if (goal == GoalPlanner.Goal.EXPLORE && exploreTarget != null) {
            rememberFailedRoute(exploreTarget);
        }
        if (goal == GoalPlanner.Goal.MINE) {
            if (miningTarget != null) {
                failedMiningTarget = miningTarget.getLocation().clone();
                failedMiningTargetUntilTick = tickCounter + 20 * 60;
            }
            if (miningMode.equals("wood")) survival.finishRequestedWood();
            survival.deferMining(miningMode, tickCounter);
            miningRequested = false;
            miningTarget = null;
            miningTicks = 0;
            nextSearchTick = tickCounter + 20;
            minedThisTask = 0;
            manualOrderActive = false;
            goal = GoalPlanner.Goal.EXPLORE;
            explorationRequested = true;
            exploreTarget = null;
            decisionReason = "Добыча не давала результата минуту: прекращаю повторять маршрут и меняю место поиска.";
            state = "Меняю место добычи после отсутствия прогресса";
        } else {
            boolean failedHunt = goal == GoalPlanner.Goal.HUNT;
            if (failedHunt) {
                foodTarget = null;
                survival.deferHunt(tickCounter);
                goal = GoalPlanner.Goal.EXPLORE;
                explorationRequested = taskRecoveryAttempts < 3;
                nextExploreSearchTick = tickCounter + 20;
            } else {
                exploreTarget = null;
                explorationRequested = taskRecoveryAttempts < 3;
            }
            nextExploreTick = tickCounter + 40;
            if (taskRecoveryAttempts >= 3) {
                goal = GoalPlanner.Goal.IDLE;
                state = "Не нашёл безопасный маршрут; временно осматриваюсь";
                decisionReason = "Несколько маршрутов подряд не дали прогресса; прекращаю зацикливание и попробую позже.";
            } else {
                state = failedHunt
                        ? "Не смог добраться до животного; меняю район охоты"
                        : "Маршрут не дал прогресса; выбираю другую точку";
                decisionReason = "Путь не продвинулся; исключаю неудачную цель и пробую другой участок.";
            }
        }
        lastTaskPosition = bot.getLocation().clone();
        lastTaskProgressTick = tickCounter;
        lastTaskMinedCount = minedThisTask;
    }

    private void idle(Player bot) {
        if (idleWanderTarget != null) {
            if (bot.getFoodLevel() <= 10 || bot.getHealth() < bot.getMaxHealth() * 0.60) {
                idleWanderTarget = null;
                navigator.stop();
                nextIdleWanderTick = tickCounter + 100;
                state = "Отдыхаю и берегу силы";
                return;
            }
            if (bot.getLocation().distanceSquared(idleWanderTarget) <= 2.25) {
                idleWanderTarget = null;
                idlePauseUntilTick = tickCounter + ThreadLocalRandom.current().nextInt(25, 56);
                nextIdleWanderTick = tickCounter + ThreadLocalRandom.current().nextInt(80, 141);
                navigator.stop();
                state = "Остановился осмотреться";
                return;
            }
            state = "Неспешно прогуливаюсь";
            if (!moveTowardSafely(bot, idleWanderTarget, 0.12)) {
                rememberFailedRoute(idleWanderTarget);
                idleWanderTarget = null;
                nextIdleWanderTick = tickCounter + 80;
            }
            return;
        }

        navigator.stop();
        if (tickCounter < idlePauseUntilTick) {
            state = "Немного отдыхаю";
            return;
        }

        Player nearby = bot.getNearbyEntities(6.0, 3.0, 6.0).stream()
                .filter(entity -> entity instanceof Player)
                .map(entity -> (Player) entity)
                .filter(player -> player.isOnline() && !player.getUniqueId().equals(bot.getUniqueId()))
                .min(Comparator.comparingDouble(player ->
                        player.getLocation().distanceSquared(bot.getLocation())))
                .orElse(null);
        if (nearby != null && tickCounter >= nextIdleLookTick) {
            face(bot, nearby.getEyeLocation());
            nextIdleLookTick = tickCounter + ThreadLocalRandom.current().nextInt(35, 81);
            state = "Наблюдаю за " + nearby.getName();
        } else if (tickCounter >= nextIdleLookTick) {
            // Observe nearby landmarks instead of turning aimlessly when the area is quiet.
            List<BlockPerception.Observation> sights = BlockPerception.nearbyVisible(bot, 10, 6);
            BlockPerception.Observation landmark = sights.stream()
                    .filter(sight -> {
                        String name = sight.material().name();
                        return name.endsWith("_ORE") || name.endsWith("_LOG")
                                || name.endsWith("_WOOD") || name.equals("CRAFTING_TABLE")
                                || name.equals("CHEST") || name.endsWith("_BED")
                                || name.equals("FURNACE") || name.equals("BARREL");
                    })
                    .min(Comparator.comparingDouble(BlockPerception.Observation::distance))
                    .orElse(null);
            if (landmark != null) {
                // Keep turning toward the landmark over subsequent ticks. A one-shot
                // face() call only rotates a fraction of the required angle and then
                // the idle loop would stop looking at the target.
                Location lookAt = landmark.location().add(0.5, 0.5, 0.5);
                double dx = lookAt.getX() - bot.getEyeLocation().getX();
                double dy = lookAt.getY() - bot.getEyeLocation().getY();
                double dz = lookAt.getZ() - bot.getEyeLocation().getZ();
                double horizontal = Math.sqrt(dx * dx + dz * dz);
                idleLookTargetYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
                idleLookTargetPitch = (float) -Math.toDegrees(Math.atan2(dy, horizontal));
                idleLookTargetPitch = Math.max(-75.0F, Math.min(75.0F, idleLookTargetPitch));
                idleLookTargetSet = true;
                nextIdleLookTick = tickCounter + ThreadLocalRandom.current().nextInt(90, 161);
            } else {
                idleLookTargetYaw = bot.getLocation().getYaw()
                        + ThreadLocalRandom.current().nextInt(-75, 76);
                idleLookTargetPitch = ThreadLocalRandom.current().nextInt(-12, 13);
                idleLookTargetSet = true;
                nextIdleLookTick = tickCounter + ThreadLocalRandom.current().nextInt(70, 141);
            }
        }
        if (idleLookTargetSet) {
            rotateToward(bot, idleLookTargetYaw, idleLookTargetPitch, 7.0F, 4.0F);
            if (Math.abs(wrapDegrees(idleLookTargetYaw - bot.getLocation().getYaw())) < 2.0F
                    && Math.abs(idleLookTargetPitch - bot.getLocation().getPitch()) < 2.0F) {
                idleLookTargetSet = false;
            }
        }

        // Do not rely on a 0.25% random roll every AI pulse: that could leave
        // Igrok stationary for several minutes. Take a short, safe walk every
        // 12-24 seconds while otherwise idle.
        if ((bot.getFoodLevel() <= 10 || bot.getHealth() < bot.getMaxHealth() * 0.60)
                && tickCounter >= nextIdleWanderTick) {
            nextIdleWanderTick = tickCounter + 100;
            state = "Не трачу силы на прогулку, пока не восстановлюсь";
        }
        if (plugin.getConfig().getBoolean("brain.idle-wander.enabled", true)
                && bot.getFoodLevel() > 10 && bot.getHealth() >= bot.getMaxHealth() * 0.60
                && tickCounter >= nextIdleWanderTick) {
            World world = bot.getWorld();
            for (int attempt = 0; attempt < 32 && idleWanderTarget == null; attempt++) {
                // First try a nearby stroll. If those positions are inside a learned
                // danger zone, try a wider radius so one old death cannot immobilize
                // Igrok around the respawn point forever.
                int radius = attempt < 24 ? 7 + (attempt / 8) : 12 + (int) (personality.curiosity() * 4);
                int dx = ThreadLocalRandom.current().nextInt(-radius, radius + 1);
                int dz = ThreadLocalRandom.current().nextInt(-radius, radius + 1);
                if (dx * dx + dz * dz < 9) continue;

                int x = bot.getLocation().getBlockX() + dx;
                int z = bot.getLocation().getBlockZ() + dz;
                if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;

                int y = world.getHighestBlockYAt(x, z) + 1;
                Location candidate = new Location(world, x + 0.5, y, z + 0.5);
                if (navigator.canStandAt(candidate) && !isLearnedDanger(candidate)
                        && !isLearnedFailedRoute(candidate)) {
                    idleWanderTarget = candidate;
                    lastTaskPosition = bot.getLocation().clone();
                    lastTaskProgressTick = tickCounter;
                    lastTaskMinedCount = minedThisTask;
                    lastTaskMiningTicks = miningTicks;
                    taskRecoveryAttempts = 0;
                    state = "Решил немного прогуляться";
                }
            }
            if (idleWanderTarget == null) {
                nextIdleWanderTick = tickCounter + 80;
            }
        }
        if (idleWanderTarget == null) state = "Отдыхаю и наблюдаю";
    }


    /** Remembers nearby players without interrupting them with unsolicited speech. */
    private void socialize(Player bot) {
        if (!plugin.getConfig().getBoolean("chat.social.enabled", true)
                || goal != GoalPlanner.Goal.IDLE) return;
        double radius = Math.max(2.0, plugin.getConfig().getDouble("chat.social.radius", 7.0));
        Player nearest = bot.getNearbyEntities(radius, 3.0, radius).stream()
                .filter(entity -> entity instanceof Player)
                .map(entity -> (Player) entity)
                .filter(player -> !player.getUniqueId().equals(bot.getUniqueId()))
                .filter(Player::isOnline)
                .min(Comparator.comparingDouble(player -> player.getLocation().distanceSquared(bot.getLocation())))
                .orElse(null);
        if (nearest != null) {
            memory.rememberPlayerName(nearest.getUniqueId(), nearest.getName());
        }
    }

    /** Records who addressed Igrok. Chat never interrupts an autonomous task. */
    void onPlayerAddressed(Player player) {
        if (player == null || !player.isOnline()) return;
        Player bot = plugin.controller().bukkitPlayer();
        if (bot == null || !bot.isOnline() || player.getWorld() != bot.getWorld()) return;
        memory.rememberPlayerName(player.getUniqueId(), player.getName());
    }

    private boolean moveTowardSafely(Player bot, Location destination, double speed) {
        return moveTowardSafely(bot, destination, speed, false);
    }

    private boolean moveTowardSafely(Player bot, Location destination, double speed, boolean allowSprint) {
        if (destination == null || destination.getWorld() != bot.getWorld()) return false;
        if (bot.getLocation().distanceSquared(destination) <= 2.0) {
            navigator.stop();
            return true;
        }
        boolean moving = navigator.moveTo(destination, allowSprint);
        if (bot.getLocation().distanceSquared(destination) <= 2.0) return true;
        Vector velocity = bot.getVelocity().clone();
        velocity.setY(0.0);
        if (velocity.lengthSquared() < 0.0004) {
            Vector direction = destination.toVector().subtract(bot.getLocation().toVector());
            direction.setY(0.0);
            // A short collision-checked step may recover from a temporary A* retry,
            // but only while the actual destination is still outside arrival range.
            if (tryCombatMove(direction, speed)) return true;
        }
        return moving;
    }

    private boolean performVanillaMeleeAttack(Player bot, LivingEntity target) {
        if (bot == null || target == null || target.isDead() || !target.isValid()
                || target.getWorld() != bot.getWorld()
                || bot.getLocation().distanceSquared(target.getLocation()) > 9.0
                || !bot.hasLineOfSight(target)) return false;
        Location origin = bot.getLocation();
        Location targetLocation = target.getLocation();
        double dx = targetLocation.getX() - origin.getX();
        double dz = targetLocation.getZ() - origin.getZ();
        float targetYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        if (Math.abs(wrapDegrees(targetYaw - origin.getYaw())) > 35.0F) return false;
        if (bot.getAttackCooldown() < 0.95F) return false;

        bot.swingMainHand();
        bot.attack(target);
        return true;
    }

    void onPlayerMessage(Player player, String message) {
        if (player == null || message == null) return;
        memory.rememberPlayerName(player.getUniqueId(), player.getName());
        memory.rememberMessage(player.getUniqueId(), message);
        memory.recordConversation(player.getUniqueId(), message, false);
        plugin.skills().gain("social", 1);
        Player bot = plugin.controller().bukkitPlayer();
        if (bot != null && player.getWorld() == bot.getWorld()
                && player.getLocation().distanceSquared(bot.getLocation()) <= 24.0 * 24.0) {
            face(bot, player.getEyeLocation());
        }
    }

    void rememberBotMessage(UUID player, String message) {
        memory.recordConversation(player, message, true);
        if (plugin.dialogue() != null) plugin.dialogue().recordBotReply(player, message);
    }

    void onPlayerInteraction(Player player) {
        if (player == null || !player.isOnline()) return;
        UUID playerId = player.getUniqueId();
        long now = System.currentTimeMillis();
        if (now - lastInteractionReplyAt.getOrDefault(playerId, 0L) < 2_500L) return;
        lastInteractionReplyAt.put(playerId, now);
        trimInteractionCooldowns(now);

        memory.rememberPlayerName(playerId, player.getName());
        memory.recordConversation(playerId, "[подошёл и взаимодействовал со мной]", false);
        memory.observeAction(playerId, "social");
        plugin.cognition().observeBehavior("social");
        plugin.skills().gain("social", 1);

        Player bot = plugin.controller().bukkitPlayer();
        if (bot != null) {
            face(bot, player.getEyeLocation());
            bot.swingMainHand();
        }
        String reply = memory.trust(playerId) >= 3
                ? "Привет, " + player.getName() + "! Рад, что заглянул."
                : "Привет, " + player.getName() + ". Что хотел?";
        rememberBotMessage(playerId, reply);
        replyToPlayer(player, reply);
    }
    void onPlayerAttack(Player player) {
        if (player == null || !player.isOnline()) return;
        UUID playerId = player.getUniqueId();
        long now = System.currentTimeMillis();

        Player bot = plugin.controller().bukkitPlayer();
        if (bot != null && bot.isOnline() && player.getWorld() == bot.getWorld()) {
            face(bot, player.getEyeLocation());
            if (player.getLocation().distanceSquared(bot.getLocation()) <= 256.0) {
                ensureNavigator(bot);
                defensivePlayerId = playerId;
                defensiveUntilTick = tickCounter + 40;
                defensiveDestination = findRetreatDestination(bot, player);
                nextDefensiveMoveTick = tickCounter + 1;
            }
        }

        // Turning and movement happen on every hit; chat and reputation are throttled.
        if (now - lastAttackPenaltyAt.getOrDefault(playerId, 0L) >= 5_000L) {
            memory.adjustReputation(playerId, -1);
            lastAttackPenaltyAt.put(playerId, now);
        }
        if (now - lastAttackReplyAt.getOrDefault(playerId, 0L) < 2_500L) return;
        lastAttackReplyAt.put(playerId, now);
        trimInteractionCooldowns(now);

        memory.rememberPlayerName(playerId, player.getName());
        memory.recordConversation(playerId, "[ударил меня]", false);
        memory.observeAction(playerId, "combat");
        plugin.cognition().observeBehavior("combat");

        String reply = memory.trust(playerId) <= -3
                ? "Не надо меня бить, " + player.getName() + ". Я отхожу и больше тебе не доверяю."
                : "Эй, " + player.getName() + "! Не бей меня. Я пытаюсь отойти!";
        rememberBotMessage(playerId, reply);
        replyToPlayer(player, reply);
    }

    /** Positive feedback is recorded only for a kill made by Igrok itself. */
    void onMobKilled(LivingEntity killed) {
        if (killed == null) return;
        if (goal == GoalPlanner.Goal.HUNT && foodTarget != null
                && foodTarget.getUniqueId().equals(killed.getUniqueId())
                && killed instanceof org.bukkit.entity.Animals) {
            rewardDecision(0.30);
            survival.deferHunt(tickCounter);
            foodTarget = null;
            goal = GoalPlanner.Goal.IDLE;
            if (navigator != null) navigator.stop();
            state = "Пища добыта; возвращаюсь к обычным делам";
            decisionReason = "Охота завершилась успешно. Запомнил, что выбранный способ добычи еды сработал.";
        } else if (goal == GoalPlanner.Goal.DEFEND && threat != null
                && threat.getUniqueId().equals(killed.getUniqueId())) {
            rewardDecision(0.24);
            threat = null;
            attackRequested = false;
            goal = GoalPlanner.Goal.IDLE;
            if (navigator != null) navigator.stop();
            state = "Угроза устранена";
            decisionReason = "Защита сработала: противник побеждён, возвращаюсь к самостоятельным делам.";
        }
    }

    void onMonsterAttack(Monster attacker) {
        if (attacker == null || attacker.isDead() || !attacker.isValid()) return;
        Player bot = plugin.controller().bukkitPlayer();
        if (bot == null || !bot.isOnline() || attacker.getWorld() != bot.getWorld()) return;
        ensureNavigator(bot);

        // Construction yields to immediate danger, but its blueprint and cursor
        // remain saved so the bot can continue after the fight.
        if (plugin.houseBuilder().isBuilding()) plugin.houseBuilder().pauseForCombat();
        threat = attacker;
        defensivePlayerId = null;
        defensiveDestination = null;
        attackRequested = false;
        // Keep a player-requested task queued; resume it after this attacker is gone.
        nextAttackTick = tickCounter;
        goal = "CREEPER".equals(attacker.getType().name())
                ? GoalPlanner.Goal.FLEE : GoalPlanner.Goal.DEFEND;
        faceCombatTarget(bot, attacker.getEyeLocation());
        state = "Отвечаю на атаку " + attacker.getName();

    }

    private boolean handlePlayerDefense(Player bot) {
        if (defensivePlayerId == null) return false;
        Player attacker = Bukkit.getPlayer(defensivePlayerId);
        if (attacker == null || !attacker.isOnline() || attacker.getWorld() != bot.getWorld()
                || tickCounter > defensiveUntilTick) {
            defensivePlayerId = null;
            defensiveDestination = null;
            defensiveUntilTick = 0;
            if (navigator != null) navigator.stop();
            return false;
        }

        if (plugin.houseBuilder().isBuilding()) plugin.houseBuilder().pauseForCombat();
        ensureNavigator(bot);

        if (defensiveDestination == null && tickCounter >= nextDefensiveMoveTick) {
            defensiveDestination = findRetreatDestination(bot, attacker);
            nextDefensiveMoveTick = tickCounter + 8;
        }

        if (defensiveDestination != null) {
            boolean canSprint = bot.getFoodLevel() >= 9 && bot.getHealth() >= 7.0;
            boolean travelling = navigator.moveTo(defensiveDestination, canSprint);
            if (!travelling || bot.getLocation().distanceSquared(defensiveDestination) <= 2.0) {
                defensiveDestination = null;
            }
        } else if (tickCounter >= nextDefensiveMoveTick) {
            Vector away = bot.getLocation().toVector().subtract(attacker.getLocation().toVector());
            away.setY(0.0);
            if (away.lengthSquared() < 0.0001) {
                away = bot.getLocation().getDirection().multiply(-1.0);
                away.setY(0.0);
            }
            if (!tryCombatMove(away, 0.17)) {
                defensiveDestination = findRetreatDestination(bot, attacker);
            }
            nextDefensiveMoveTick = tickCounter + 8;
        }

        face(bot, attacker.getEyeLocation());
        state = "Отступаю от атакующего игрока " + attacker.getName();
        decisionReason = "Получил удар от игрока — повернулся к нему и ищу безопасное направление для отхода.";
        decisionConfidence = 1.0;
        return true;
    }

    private Location findRetreatDestination(Player bot, LivingEntity attacker) {
        if (bot == null || attacker == null || bot.getWorld() != attacker.getWorld()) return null;
        ensureNavigator(bot);
        Vector away = bot.getLocation().toVector().subtract(attacker.getLocation().toVector());
        away.setY(0.0);
        if (away.lengthSquared() < 0.0001) away = new Vector(1.0, 0.0, 0.0);
        away.normalize();

        Location best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        double currentThreatDistance = bot.getLocation().distanceSquared(attacker.getLocation());
        for (int direction = 0; direction < 8; direction++) {
            Vector offset = away.clone().rotateAroundY(direction * Math.PI / 4.0);
            for (double distance : new double[]{4.0, 6.0, 8.0, 10.0}) {
                double x = Math.floor(bot.getLocation().getX() + offset.getX() * distance) + 0.5;
                double z = Math.floor(bot.getLocation().getZ() + offset.getZ() * distance) + 0.5;
                Location candidate = new Location(bot.getWorld(), x, bot.getLocation().getY(), z);
                if (!navigator.canStandAt(candidate) || isLearnedDanger(candidate)) continue;
                double distanceGain = candidate.distanceSquared(attacker.getLocation()) - currentThreatDistance;
                if (distanceGain < 4.0) continue;
                double travelCost = candidate.distanceSquared(bot.getLocation());
                double score = distanceGain - travelCost * 0.07;
                if (score > bestScore) {
                    bestScore = score;
                    best = candidate;
                }
            }
        }
        return best;
    }

    private boolean tryCombatMove(Vector preferred, double speed) {
        if (preferred == null) return false;
        Vector direction = preferred.clone();
        direction.setY(0.0);
        if (direction.lengthSquared() < 0.0001) return false;
        if (navigator.moveVector(direction, speed)) return true;
        Vector side = new Vector(-direction.getZ(), 0.0, direction.getX());
        if (navigator.moveVector(side, speed)) return true;
        return navigator.moveVector(side.multiply(-1.0), speed);
    }


    private void trimInteractionCooldowns(long now) {
        if (lastInteractionReplyAt.size() > 512) {
            lastInteractionReplyAt.entrySet().removeIf(entry -> now - entry.getValue() > 300_000L);
        }
        if (lastAttackReplyAt.size() > 512) {
            lastAttackReplyAt.entrySet().removeIf(entry -> now - entry.getValue() > 300_000L);
        }
        if (lastAttackPenaltyAt.size() > 512) {
            lastAttackPenaltyAt.entrySet().removeIf(entry -> now - entry.getValue() > 300_000L);
        }
    }

    /** The player may suggest an action, but the bot makes the final decision. */
    boolean considerRequest(UUID playerId, String action, boolean directOrder) {
        if (playerId == null || action == null) return false;
        String normalized = action.toLowerCase(Locale.ROOT);
        // Permanent safety rules cannot be overridden by trust, permissions or personality.
        if (normalized.contains("tnt") || normalized.contains("динамит")
                || normalized.contains("подж") || normalized.contains("взорв")) return false;
        if ("stop".equals(normalized) || "escape".equals(normalized)) return true;
        // A player can release an explicit pause, but ordinary requests remain optional.
        if (pausedByPlayer && "follow".equals(normalized)) return true;
        if (plugin.getConfig().getBoolean("autonomy.refuse-all-player-orders", false)) return false;

        // Never abandon immediate danger or a construction already in progress.
        if (goal == GoalPlanner.Goal.FLEE || goal == GoalPlanner.Goal.DEFEND
                || plugin.houseBuilder().isBuilding()) return false;

        Player requester = Bukkit.getPlayer(playerId);
        boolean authorizedOrder = requester != null && (requester.hasPermission("igrok.control")
                || ("build".equals(normalized) && requester.hasPermission("igrok.build")));
        if (directOrder && authorizedOrder) return true;

        int trust = memory.trust(playerId);
        // Every request is evaluated, including gathering wood and stone. Personality,
        // relationship, urgency and the current independent goal affect willingness.
        double willingness = 0.30 + personality.sociability() * 0.16
                + personality.patience() * 0.12
                + Math.max(-5, Math.min(5, trust)) * 0.05;
        if (directOrder) willingness -= 0.18;
        if (goal != GoalPlanner.Goal.IDLE) willingness -= 0.24;
        if (manualOrderActive) willingness -= 0.12;
        if (normalized.contains("атак") || normalized.contains("напад")) willingness -= 0.15;
        if (normalized.contains("след") || normalized.contains("иди")) willingness -= 0.05;
        if (trust <= -4) willingness -= 0.12;
        willingness = Math.max(0.05, Math.min(0.82, willingness));
        return ThreadLocalRandom.current().nextDouble() < willingness;
    }

    String refusalReason(UUID playerId, boolean directOrder) {
        if (goal == GoalPlanner.Goal.FLEE || goal == GoalPlanner.Goal.DEFEND) {
            return "Сейчас рядом опасность. Сначала я должен разобраться с ней и сохранить себе жизнь.";
        }
        if (plugin.houseBuilder().isBuilding()) {
            return "Я уже строю и не хочу бросать начатую работу.";
        }
        if (goal != GoalPlanner.Goal.IDLE) {
            return "Сейчас я занят своим делом. Закончу его и продолжу свои планы.";
        }
        if (memory.trust(playerId) < 0) return "Нет. Пока я тебе недостаточно доверяю.";
        if (directOrder) return "Я услышал приказ, но сам решаю, соглашаться ли. Сейчас я откажусь.";
        return switch (ThreadLocalRandom.current().nextInt(4)) {
            case 0 -> "Нет, сейчас я не хочу этим заниматься.";
            case 1 -> "Я подумал и решил отказаться. У меня есть свои планы.";
            case 2 -> "Не сейчас. Я предпочитаю продолжить своё дело.";
            default -> "Я понимаю просьбу, но в этот раз решил не помогать.";
        };
    }

    void memoryStats(Player viewer) {
        if (viewer == null) return;
        viewer.sendMessage("§6Память: §f" + memory.rememberedPlayers() + " игроков, "
                + memory.rememberedMessages() + " сохранённых реплик, " + memory.totalMined()
                + " добытых блоков, файл " + memory.storedBytes() + " байт.");
    }
    private void rewardDecision(double reward) {
        planner.rewardLastDecision(reward);
        survival.rewardAutonomousDecision(reward);
    }

    private void rememberLesson(String category, String lesson) {
        if (category == null || category.isBlank() || lesson == null || lesson.isBlank()) return;
        String key = category.toUpperCase(Locale.ROOT).replace('|', '/');
        String cleanLesson = lesson.replace('|', '/').replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", " ").trim();
        int repetitions = 1;
        for (int i = learnedLessons.size() - 1; i >= 0; i--) {
            String[] parts = learnedLessons.get(i).split("\\|", 3);
            if (parts.length < 3 || !parts[0].equals(key)) continue;
            try { repetitions = Math.min(1000, Integer.parseInt(parts[1]) + 1); }
            catch (NumberFormatException ignored) { repetitions = 2; }
            learnedLessons.remove(i);
            break;
        }
        learnedLessons.add(key + "|" + repetitions + "|" + cleanLesson);
        while (learnedLessons.size() > 12) learnedLessons.remove(0);
        lastLesson = cleanLesson;
    }

    private String learnedLessonsSummary() {
        if (learnedLessons.isEmpty()) return "Пока нет накопленных повторяющихся уроков.";
        StringBuilder summary = new StringBuilder();
        int start = Math.max(0, learnedLessons.size() - 5);
        for (int i = start; i < learnedLessons.size(); i++) {
            String[] parts = learnedLessons.get(i).split("\\|", 3);
            if (parts.length < 3) continue;
            if (summary.length() > 0) summary.append("; ");
            summary.append(parts[2]);
            try {
                int repetitions = Integer.parseInt(parts[1]);
                if (repetitions > 1) summary.append(" (ошибка повторялась ").append(repetitions).append(" раз)");
            } catch (NumberFormatException ignored) { }
        }
        return summary.toString();
    }

    void learnFromDeath(Location deathLocation, String damageCause, String killerType) {
        rewardDecision(-0.80);
        String cause = damageCause == null ? "UNKNOWN" : damageCause.toUpperCase(Locale.ROOT);
        String killer = killerType == null ? "" : killerType.toUpperCase(Locale.ROOT);
        boolean locationWasDangerous = cause.equals("FALL") || cause.equals("LAVA")
                || cause.equals("FIRE") || cause.equals("FIRE_TICK") || cause.equals("HOT_FLOOR")
                || cause.equals("VOID") || cause.equals("DROWNING") || cause.equals("SUFFOCATION")
                || cause.startsWith("ENTITY_") || cause.equals("PROJECTILE")
                || cause.equals("MAGIC") || cause.equals("POISON") || cause.equals("WITHER");
        if (deathLocation != null && deathLocation.getWorld() != null && locationWasDangerous) {
            String zone = deathLocation.getWorld().getName() + "|" + deathLocation.getBlockX()
                    + "|" + deathLocation.getBlockZ() + "|" + System.currentTimeMillis();
            learnedDangerZones.add(zone);
            while (learnedDangerZones.size() > 12) learnedDangerZones.remove(0);
            String terrainLesson = switch (cause) {
                case "FALL" -> "Погиб от падения: избегать опасных высот, проверять перепады высоты и обходить место гибели.";
                case "LAVA", "FIRE", "FIRE_TICK", "HOT_FLOOR" -> "Погиб от огня или лавы: не идти напрямик, искать обход и не пересекать опасный участок.";
                case "VOID" -> "Погиб в пустоте: держаться дальше от краёв, мостов без ограждений и опасных обрывов.";
                case "DROWNING" -> "Погиб под водой: не нырять надолго без запаса воздуха, искать берег и выходить на поверхность.";
                case "SUFFOCATION" -> "Погиб от удушья: не прокладывать путь через плотные блоки и проверять свободное пространство.";
                default -> "Погиб из-за опасного окружения: обходить место гибели и выбирать проверенный путь.";
            };
            rememberLesson("TERRAIN:" + cause, terrainLesson);
        }
        if (cause.startsWith("ENTITY_") || cause.equals("PROJECTILE") || cause.equals("MAGIC")
                || cause.equals("POISON") || cause.equals("WITHER") || !killer.isBlank()) {
            learnedCombatCaution = true;
            learnedFoodCaution = true;
            combatDeaths++;
            survival.setLearnedFoodCaution(true);
            String combatLesson = "Погиб в бою" + (killer.isBlank() ? "" : " от " + killer.toLowerCase(Locale.ROOT))
                    + ": заранее восстанавливать здоровье, есть при снижении здоровья, не окружать себя мобами, "
                    + "использовать подходящее оружие и отступать, если бой становится невыгодным.";
            rememberLesson("COMBAT:" + (killer.isBlank() ? cause : killer), combatLesson);
        } else if (cause.equals("STARVATION")) {
            learnedFoodCaution = true;
            starvationDeaths++;
            survival.setLearnedFoodCaution(true);
            rememberLesson("SURVIVAL:STARVATION",
                    "Погиб от голода: поддерживать запас еды, не уходить далеко с пустым инвентарём "
                            + "и пополнять пищу до длительной добычи или исследования.");
        }
        plugin.getLogger().fine("Igrok запомнил ошибку: " + lastLesson);
    }

    private void rememberFailedRoute(Location target) {
        if (target == null || target.getWorld() == null) return;
        String world = target.getWorld().getName();
        int x = target.getBlockX();
        int z = target.getBlockZ();
        // Merge nearby failures instead of growing an unbounded list.
        learnedFailedRoutes.removeIf(entry -> {
            String[] parts = entry.split("\\|", 4);
            if (parts.length != 4 || !parts[0].equals(world)) return false;
            try {
                int oldX = Integer.parseInt(parts[1]);
                int oldZ = Integer.parseInt(parts[2]);
                long dx = (long) oldX - x;
                long dz = (long) oldZ - z;
                return dx * dx + dz * dz <= 64L;
            } catch (NumberFormatException ignored) {
                return true;
            }
        });
        learnedFailedRoutes.add(world + "|" + x + "|" + z + "|" + System.currentTimeMillis());
        while (learnedFailedRoutes.size() > 24) learnedFailedRoutes.remove(0);
    }

    private boolean isLearnedFailedRoute(Location candidate) {
        if (candidate == null || candidate.getWorld() == null) return false;
        long now = System.currentTimeMillis();
        String world = candidate.getWorld().getName();
        for (String entry : learnedFailedRoutes) {
            String[] parts = entry.split("\\|", 4);
            if (parts.length != 4 || !parts[0].equals(world)) continue;
            try {
                long failedAt = Long.parseLong(parts[3]);
                if (now - failedAt > 60L * 60L * 1000L) continue;
                double dx = candidate.getBlockX() - Integer.parseInt(parts[1]);
                double dz = candidate.getBlockZ() - Integer.parseInt(parts[2]);
                if (dx * dx + dz * dz <= 12.0 * 12.0) return true;
            } catch (NumberFormatException ignored) { }
        }
        return false;
    }

    private boolean isLearnedDanger(Location candidate) {
        if (candidate == null || candidate.getWorld() == null) return false;
        long now = System.currentTimeMillis();
        for (String entry : learnedDangerZones) {
            String[] parts = entry.split("\\|", 4);
            if (parts.length != 4 || !parts[0].equals(candidate.getWorld().getName())) continue;
            try {
                long learnedAt = Long.parseLong(parts[3]);
                if (now - learnedAt > 7L * 24L * 60L * 60L * 1000L) continue;
                double dx = candidate.getBlockX() - Integer.parseInt(parts[1]);
                double dz = candidate.getBlockZ() - Integer.parseInt(parts[2]);
                if (dx * dx + dz * dz <= 28.0 * 28.0) return true;
            } catch (NumberFormatException ignored) { }
        }
        return false;
    }

    private void chooseGoal(Player bot) {
        double health = bot.getHealth();
        double maxHealth = bot.getMaxHealth();
        double threatDistance = Double.POSITIVE_INFINITY;
        threat = findThreat(bot);
        if (threat != null) threatDistance = threat.getLocation().distance(bot.getLocation());

        Player followed = followTarget == null ? null : Bukkit.getPlayer(followTarget);
        if (followTarget != null && (followed == null || !followed.isOnline()
                || followed.getWorld() != bot.getWorld())) {
            followTarget = null;
            followed = null;
            if (!miningRequested && !attackRequested && !explorationRequested) {
                manualOrderActive = false;
            }
        }

        // Keep an exploration route active until its destination is reached.
        // Previously the request flag was cleared as soon as a destination was
        // selected, so the next planning pulse cancelled the trip halfway.
        boolean explore = explorationRequested || exploreTarget != null;
        if (!explore && plugin.getConfig().getBoolean("brain.exploration.enabled", true)
                && tickCounter >= nextExploreTick && personality.curiosity() > 0.48) {
            explore = true;
        }

        GoalPlanner.Decision decision = planner.evaluate(new GoalPlanner.Situation(
                health, maxHealth, threatDistance, threat != null,
                followed != null, miningRequested, explore, attackRequested,
                personality.bravery(), personality.curiosity(), goal), bot);
        GoalPlanner.Goal chosen = decision.goal();
        activeBehaviorVariant = decision.behavior();
        decisionReason = decision.reason();
        decisionConfidence = decision.confidence();

        // Creepers are handled as a spacing threat: do not close into melee range.
        if (threat != null && threat.getType().name().equals("CREEPER")
                && threat.getLocation().distanceSquared(bot.getLocation()) <= 64.0) {
            chosen = GoalPlanner.Goal.FLEE;
            decisionReason = "Обнаружен крипер на опасном расстоянии — отойти, не вступая в ближний бой.";
            decisionConfidence = 0.98;
        }
        if (threat != null && learnedCombatCaution
                && bot.getHealth() <= bot.getMaxHealth() * 0.68) {
            combatRetreatUntilTick = Math.max(combatRetreatUntilTick, tickCounter + 100);
        }
        if (threat != null && learnedCombatCaution && tickCounter < combatRetreatUntilTick) {
            chosen = GoalPlanner.Goal.FLEE;
            decisionReason = "Учитываю прошлую гибель в бою: отступаю, пока не восстановлюсь.";
            decisionConfidence = 0.97;
        }

        // A requested first home is a multi-stage task: gather its exact materials,
        // craft its components, and only then hand the blueprint to HouseBuilder.
        if ((shelterBuildOrderActive || persistentResourceSearchOrder)
                && chosen != GoalPlanner.Goal.FLEE && chosen != GoalPlanner.Goal.DEFEND) {
            manualOrderActive = true;
            if (persistentResourceSearchOrder) {
                chosen = miningRequested ? GoalPlanner.Goal.MINE : GoalPlanner.Goal.EXPLORE;
                decisionReason = miningRequested
                        ? "Продолжаю собирать материалы для заказанного дома."
                        : "Ищу новый участок с нужным ресурсом для заказанного дома.";
                decisionConfidence = 0.98;
            } else if (miningRequested) {
                chosen = GoalPlanner.Goal.MINE;
                decisionReason = "Продолжаю добывать недостающий материал для дома.";
                decisionConfidence = 0.98;
            } else {
                GoalPlanner.Goal buildGoal = advanceShelterBuildOrder(bot);
                if (buildGoal == null) return; // HouseBuilder has started the blueprint.
                chosen = buildGoal;
                decisionReason = state;
                decisionConfidence = 0.96;
            }
        }

        // Resource-driven exploration is a real work task, not optional wandering.
        // It must be allowed to run even while the casual exploration cooldown is active.
        boolean autonomousResourceExploration = false;
        boolean preserveCurrentMiningPlan = false;

        // Autonomous survival goals are considered only when no player directive is active.
        // Immediate combat and fleeing from a critical threat always retain priority.
        boolean urgentFoodInterrupt = bot.getFoodLevel() <= 8 && !survival.hasFood(bot);
        if ((!manualOrderActive || urgentFoodInterrupt) && chosen != GoalPlanner.Goal.FLEE
                && chosen != GoalPlanner.Goal.DEFEND) {
            SurvivalController.AutonomyDecision autonomous =
                    survival.chooseAutonomousGoal(bot, personality, goal, tickCounter);
            if (autonomous != null) {
                chosen = autonomous.goal();
                decisionReason = autonomous.reason();
                decisionConfidence = autonomous.confidence();
                if (chosen == GoalPlanner.Goal.EXPLORE) {
                    int phaseEnd = autonomous.reason().indexOf(']');
                    String phase = phaseEnd > 1
                            ? autonomous.reason().substring(1, phaseEnd) : "";
                    autonomousResourceExploration = !java.util.Set.of(
                            "DISCOVERY", "INDEPENDENT_LIFE", "PERSONAL_TIME").contains(phase);
                }

                // Do not immediately restart the same autonomous exploration after
                // a failed route/empty scan. The combat and survival checks above still
                // run on every planning pulse; only low-priority wandering is backed off.
                if (chosen == GoalPlanner.Goal.EXPLORE && !autonomousResourceExploration
                        && exploreTarget == null && !explorationRequested
                        && tickCounter < nextExploreTick) {
                    chosen = GoalPlanner.Goal.IDLE;
                    decisionReason = "Недавняя разведка не дала подходящего пути; выдерживаю паузу перед новой попыткой.";
                    decisionConfidence = 0.60;
                }

                // Protect a verified mining target BEFORE the branch below can
                // clear miningRequested/miningTarget for an IDLE crafting proposal.
                // The later arbitration guard is intentionally too late to restore
                // those flags once the old task has been released.
                if (chosen == GoalPlanner.Goal.IDLE && goal == GoalPlanner.Goal.MINE
                        && hasVerifiedMiningProgress(miningRequested, miningTarget != null || prospectingActive,
                                minedThisTask != lastTaskMinedCount || miningTicks > lastTaskMiningTicks,
                                tickCounter - lastTaskProgressTick)) {
                    chosen = GoalPlanner.Goal.MINE;
                    preserveCurrentMiningPlan = true;
                    decisionReason = "Продолжаю добычу: у текущей задачи есть выбранная цель или недавний фактический прогресс.";
                    decisionConfidence = Math.max(decisionConfidence, 0.86);
                }

                if (chosen == GoalPlanner.Goal.MINE) {
                    String plannedMode = preserveCurrentMiningPlan
                            ? miningMode : autonomous.miningMode();
                    boolean newMiningPlan = !miningRequested || !miningMode.equals(plannedMode);
                    if (newMiningPlan) {
                        miningMode = plannedMode;
                        miningRequested = true;
                        minedThisTask = 0;
                        miningTarget = null;
                        miningTicks = 0;
                        resetProspectingForNewOrder();
                        nextSearchTick = 0;
                        explorationRequested = false;
                        exploreTarget = null;
                    }
                } else {
                    // A new strategic phase (crafting, building, sleeping or
                    // exploring) must release the previous mining subtask. Otherwise
                    // GoalPlanner keeps resurrecting an obsolete resource request.
                    miningRequested = false;
                    miningTarget = null;
                    miningTicks = 0;
                    miningTargetProspecting = false;
                    resetProspectingForNewOrder();
                    nextSearchTick = 0;
                }
            }
        }

        // Enforce the exploration cooldown for every planner path, not only the
        // autonomous-survival branch. Otherwise GoalPlanner can immediately select
        // EXPLORE again after a failed scan and produce IDLE <-> EXPLORE oscillation.
        if (chosen == GoalPlanner.Goal.EXPLORE && !autonomousResourceExploration
                && exploreTarget == null && !explorationRequested
                && tickCounter < nextExploreTick) {
            chosen = GoalPlanner.Goal.IDLE;
            decisionReason = "Разведка недавно не нашла безопасный путь; жду перед следующей попыткой.";
            decisionConfidence = 0.65;
        }

        // Do not let an inventory-crafting proposal cancel a route or other
        // concrete action that is still in progress. This guard runs AFTER the
        // autonomous policy has proposed its goal and BEFORE the neural model sees
        // the arbitration baseline, so neither policy can turn an active task into
        // IDLE while its executor is still working.
        boolean verifiedMiningTask = goal == GoalPlanner.Goal.MINE && hasVerifiedMiningProgress(
                miningRequested, miningTarget != null || prospectingActive,
                minedThisTask != lastTaskMinedCount || miningTicks > lastTaskMiningTicks,
                tickCounter - lastTaskProgressTick);
        boolean verifiedHuntTask = goal == GoalPlanner.Goal.HUNT && foodTarget != null
                && foodTarget.isValid() && !foodTarget.isDead()
                && hasVerifiedHuntProgress(true, tickCounter - lastTaskProgressTick);
        GoalPlanner.Goal idleGuardedGoal = preserveActiveTaskFromIdle(chosen,
                verifiedMiningTask, explorationRequested || exploreTarget != null,
                verifiedHuntTask, bot.isSleeping());
        if (idleGuardedGoal != chosen) {
            plugin.getLogger().fine("[IgrokAI] AUTONOMY_IDLE_GUARD preserved="
                    + idleGuardedGoal.name() + " rejected=IDLE");
            chosen = idleGuardedGoal;
            decisionReason = "Продолжаю незавершённую задачу: предложение заняться крафтом не должно останавливать уже начатое действие.";
            decisionConfidence = Math.max(decisionConfidence, 0.86);
        }

        // A critical survival rule is stronger than follow/attack requests.
        if (chosen != GoalPlanner.Goal.FLEE && followed != null) {
            chosen = GoalPlanner.Goal.FOLLOW;
            decisionReason = "Есть активная цель сопровождения; угрозы сейчас не требуют отступления.";
        }
        if (chosen != GoalPlanner.Goal.FLEE && attackRequested && threat != null) {
            chosen = GoalPlanner.Goal.DEFEND;
            decisionReason = "Запрошена защита, а противник обнаружен; риск проверен правилом безопасности.";
        }

        // The verified in-process survival planner is authoritative. It compares real
        // needs and available resources; no language model can replace its selected task.

        // Construction evolves into new projects only after the first shelter
        // and enough building practice. Each project still requires real materials,
        // a clear site, loaded chunks and ordinary placement permissions.
        if (!manualOrderActive && chosen != GoalPlanner.Goal.FLEE
                && chosen != GoalPlanner.Goal.DEFEND && !plugin.houseBuilder().isBuilding()
                && tickCounter >= nextBuildAttemptTick) {
            nextBuildAttemptTick = tickCounter + 200;
            if (!plugin.houseBuilder().hasCompleted()) {
                if (plugin.houseBuilder().canBuild(bot)
                        && plugin.houseBuilder().start(bot.getLocation(), bot)) {
                    navigator.stop();
                    goal = GoalPlanner.Goal.IDLE;
                    state = "Строю собственное убежище";
                    updateAlgorithmPlan(GoalPlanner.Goal.IDLE, true);
                    decisionReason = "Материалы собраны, место проверено: начинаю строить своё первое убежище.";
                    decisionConfidence = 0.96;
                    return;
                }
            } else if (plugin.skills().level("building") >= 2) {
                String project = plugin.houseBuilder().nextProjectType(bot);
                if (!project.isBlank() && plugin.houseBuilder().startProject(bot.getLocation())) {
                    navigator.stop();
                    goal = GoalPlanner.Goal.IDLE;
                    state = "Строю новый проект: " + project;
                    updateAlgorithmPlan(GoalPlanner.Goal.IDLE, true);
                    decisionReason = "Первое убежище готово, а строительный опыт вырос. Теперь пробую новый проект из собственных материалов.";
                    decisionConfidence = 0.94;
                    return;
                }
            }
        }

        chosen = applyAiStrategicAdvice(chosen, followed, threatDistance);
        updateAlgorithmPlan(chosen, false);
        if (chosen != goal) {
            plugin.getLogger().fine("[Igrok AI] " + goal + " -> " + chosen
                    + " | " + decisionReason);
            navigator.stop();
            goal = chosen;
        }
        if (activeBehaviorVariant == null || activeBehaviorVariant.goal() != chosen) {
            GoalPlanner.Situation finalSituation = new GoalPlanner.Situation(
                    health, maxHealth, threatDistance, threat != null,
                    followed != null, miningRequested, explore, attackRequested,
                    personality.bravery(), personality.curiosity(), goal);
            BehaviorVariantEngine.Selection tactical =
                    planner.chooseBehaviorVariant(chosen, finalSituation, bot);
            activeBehaviorVariant = tactical == null ? null : tactical.variant();
        }
        planner.recordExecutedDecision(chosen);

        if (chosen == GoalPlanner.Goal.EXPLORE && exploreTarget == null && !explorationRequested) {
            explorationRequested = true;
            nextExploreTick = tickCounter + 20 * (18 + (int) (personality.patience() * 25));
        }
    }


    private void updateAlgorithmPlan(GoalPlanner.Goal selectedGoal, boolean builderActive) {
        String resource = selectedGoal == GoalPlanner.Goal.MINE ? miningMode : "NONE";
        boolean housePlanReady = selectedGoal == GoalPlanner.Goal.IDLE
                && "HOUSE_BUILD".equals(preferredAlgorithmCombo)
                && hasReadyConstructionProject(plugin.controller().bukkitPlayer());
        boolean authorizedBuild = shelterBuildOrderActive || persistentResourceSearchOrder
                || builderActive || housePlanReady;
        AlgorithmOrchestrator.Plan next = AlgorithmOrchestrator.compose(selectedGoal, resource,
                preferredAlgorithmCombo, authorizedBuild, builderActive, miningTarget != null);
        boolean changed = activeAlgorithmPlan == null
                || activeAlgorithmPlan.goal() != next.goal()
                || activeAlgorithmPlan.combo() != next.combo()
                || !activeAlgorithmPlan.algorithms().equals(next.algorithms());
        activeAlgorithmPlan = next;
        activePlanTargetKnown = miningTarget != null;
        if (changed) {
            plugin.getLogger().info("[IgrokAI] ALGORITHM_PLAN_SELECTED source="
                    + (next.neuralComboAccepted() ? "QWEN" : "RULES")
                    + " goal=" + next.goal() + " resource=" + next.resource()
                    + " combo=" + next.combo() + " steps=" + next.algorithms().size()
                    + " plan=" + next.compact());
        }
        // A model proposal is one-shot. The next planner pulse starts from AUTO
        // unless another complete response has arrived.
        preferredAlgorithmCombo = "AUTO";
    }

    AlgorithmOrchestrator.Plan activeAlgorithmPlan() {
        return activeAlgorithmPlan;
    }

    private boolean hasReadyConstructionProject(Player bot) {
        if (bot == null || !bot.isOnline() || plugin.houseBuilder().isBuilding()) return false;
        HouseBuilder builder = plugin.houseBuilder();
        return builder.hasCompleted() ? builder.canBuildProject(bot) : builder.canBuild(bot);
    }

    private void ensureAlgorithmPlanFor(GoalPlanner.Goal selectedGoal, boolean builderActive) {
        String resource = selectedGoal == GoalPlanner.Goal.MINE ? miningMode : "NONE";
        boolean targetKnown = miningTarget != null;
        if (activeAlgorithmPlan == null || activeAlgorithmPlan.goal() != selectedGoal
                || !activeAlgorithmPlan.resource().equalsIgnoreCase(resource)
                || (selectedGoal == GoalPlanner.Goal.MINE && activePlanTargetKnown != targetKnown)
                || (builderActive && activeAlgorithmPlan.combo() != AlgorithmOrchestrator.Combo.HOUSE_BUILD)) {
            // Preserve a still-compatible neural combo while refreshing only
            // the target-dependent steps (for example, stop staircase prospecting
            // as soon as a visible ore vein has been selected).
            String requestedCombo = activeAlgorithmPlan == null
                    ? "AUTO" : activeAlgorithmPlan.combo().name();
            activeAlgorithmPlan = AlgorithmOrchestrator.compose(selectedGoal, resource, requestedCombo,
                    shelterBuildOrderActive || persistentResourceSearchOrder,
                    builderActive, targetKnown);
            activePlanTargetKnown = targetKnown;
        }
    }

    String algorithmPlanSummary() {
        return activeAlgorithmPlan == null ? "Алгоритмический план ещё не выбран."
                : activeAlgorithmPlan.compact();
    }

    /**
     * Ask the local language model for a strategic proposal at a low frequency.
     * The observation is assembled on the Paper thread; inference runs on the
     * dedicated bounded worker. The model cannot override threats or player orders.
     */
    private void requestAiStrategicAdvice() {
        LocalMinecraftMind mind = plugin.localMind();
        if (mind == null || !mind.enabled() || aiDecisionPending) return;
        // Let deterministic survival/bootstrap actions run before spending CPU on
        // the first strategic inference. After that, ask the model infrequently.
        if (nextAiDecisionTick == 0) {
            // Start the first strategic proposal shortly after deterministic
            // controllers are already moving; never wait for the model to act.
            nextAiDecisionTick = tickCounter + 800;
            return;
        }
        if (tickCounter < nextAiDecisionTick) return;
        aiDecisionPending = true;
        int planningInterval = Math.max(1200,
                plugin.getConfig().getInt("ai.strategic-planning-interval-ticks", 2400));
        nextAiDecisionTick = tickCounter + planningInterval;
        String observation = localMindStrategicContext();
        mind.chooseGameAction(observation).whenComplete((decision, error) -> {
            if (!plugin.isEnabled()) return;
            try {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    aiDecisionPending = false;
                    nextAiDecisionTick = tickCounter + planningInterval;
                    if (error != null || decision == null) {
                        // A malformed or incompatible model reply is not a five-minute
                        // dead end. Retry soon while the deterministic executor keeps acting.
                        nextAiDecisionTick = tickCounter + 400;
                        plugin.getLogger().warning("[IgrokAI] STRATEGIC_MODEL_DECISION_FAILED: "
                                + (error == null ? "invalid model response" : error.getClass().getSimpleName())
                                + "; retryTicks=400");
                        return;
                    }
                    try {
                        aiSuggestedGoal = GoalPlanner.Goal.valueOf(decision.goal());
                        aiSuggestedResource = decision.resource();
                        aiSuggestedCombo = decision.combo();
                        aiSuggestedReason = decision.reason();
                        aiSuggestionExpiresTick = tickCounter + 1200;
                        plugin.getLogger().info("[IgrokAI] STRATEGIC_MODEL_DECISION_OK goal="
                                + aiSuggestedGoal + " resource=" + aiSuggestedResource
                                + " combo=" + aiSuggestedCombo);
                    } catch (IllegalArgumentException ignored) {
                        aiSuggestedGoal = GoalPlanner.Goal.IDLE;
                    }
                });
            } catch (org.bukkit.plugin.IllegalPluginAccessException ignored) {
                // Server is stopping.
            }
        });
    }


    /**
     * Compact observation for slow LLM planning. Keep only high-value facts so
     * CPU inference does not repeatedly prefill thousands of low-priority tokens.
     * This method is called on the Paper thread; only the resulting String leaves it.
     */
    String localMindStrategicContext() {
        Player bot = plugin.controller().bukkitPlayer();
        StringBuilder context = new StringBuilder(2400);

        // Highest-value state comes first so prompt compaction never loses the goal.
        if (bot != null && bot.isOnline()) {
            org.bukkit.World world = bot.getWorld();
            long worldTime = world.getTime();
            context.append("ЗДОРОВЬЕ ").append(String.format(Locale.ROOT, "%.0f", bot.getHealth()))
                    .append("/").append(String.format(Locale.ROOT, "%.0f", bot.getMaxHealth()))
                    .append("; ГОЛОД ").append(bot.getFoodLevel()).append("/20; ОПЫТ ")
                    .append(bot.getLevel()).append(". ");
            context.append("ОКРУЖЕНИЕ: измерение=").append(world.getEnvironment().name())
                    .append("; время мира=").append(worldTime)
                    .append("; ночь=").append(worldTime >= 13000L && worldTime < 23000L)
                    .append("; дождь=").append(world.hasStorm())
                    .append("; гроза=").append(world.isThundering())
                    .append("; в воде=").append(bot.isInWater())
                    .append("; освещение=").append(bot.getLocation().getBlock().getLightLevel())
                    .append(". ");
            int edible = 0, logs = 0, planks = 0, iron = 0, torches = 0, emptySlots = 0;
            for (ItemStack stack : bot.getInventory().getStorageContents()) {
                if (stack == null || stack.getType().isAir()) {
                    emptySlots++;
                    continue;
                }
                String material = stack.getType().name();
                if (stack.getType().isEdible()) edible += stack.getAmount();
                if (material.endsWith("_LOG") || material.endsWith("_WOOD")
                        || material.endsWith("_STEM") || material.endsWith("_HYPHAE")) logs += stack.getAmount();
                if (material.endsWith("_PLANKS")) planks += stack.getAmount();
                if (material.equals("IRON_INGOT") || material.equals("RAW_IRON")) iron += stack.getAmount();
                if (material.equals("TORCH") || material.equals("SOUL_TORCH")) torches += stack.getAmount();
            }
            context.append("ЗАПАСЫ: еда=").append(edible)
                    .append("; древесина=").append(logs)
                    .append("; доски=").append(planks)
                    .append("; железо/руда=").append(iron)
                    .append("; факелы=").append(torches)
                    .append("; свободных слотов=").append(emptySlots).append("/36. ИНВЕНТАРЬ: ");
            boolean first = true;
            int shown = 0;
            for (ItemStack stack : bot.getInventory().getStorageContents()) {
                if (stack == null || stack.getType().isAir()) continue;
                if (!first) context.append(", ");
                first = false;
                context.append(BlockPerception.russianName(stack.getType())).append(" x").append(stack.getAmount());
                if (++shown >= 14) break;
            }
            if (first) context.append("пуст");
            context.append(".\n");
        }
        appendMindContext(context, "ТЕКУЩАЯ ЦЕЛЬ И ПРОГРЕСС: ",
                goal.name() + "; " + state + "; " + decisionReason
                        + "; добыто=" + minedThisTask + "; ресурс=" + miningMode, 340);
        appendMindContext(context, "ЧТО Я ВИЖУ В МИРЕ: ", worldObservation(), 500);
        appendMindContext(context, "ПРАВИЛА ВЫЖИВАНИЯ И ПРОГРЕССИИ: ",
                MinecraftKnowledgeBase.contextFor("выживание ресурсы инструменты добыча еда опасности"), 700);
        HouseBuilder builder = plugin.houseBuilder();
        if (builder != null) {
            // Prepare the actual next blueprint before describing its material bill.
            // Previously currentProjectSummary() could still describe the old shelter
            // after it was completed, so Qwen saw a stale/empty deficit and kept exploring.
            if (builder.hasCompleted() && !builder.isBuilding()) {
                builder.canBuildProject(bot);
            }
            String nextProject = builder.nextProjectType(bot);
            appendMindContext(context, "ПЛАНЫ СТРОИТЕЛЬСТВА И ДЕКОРА: ",
                    "следующий проект=" + (nextProject.isBlank() ? "пока не открыт" : nextProject)
                            + "; строительство активно=" + builder.isBuilding()
                            + "; уровень строительства=" + plugin.skills().level("building")
                            + "; уровень декора=" + plugin.skills().level("decoration"),
                    260);
            appendMindContext(context, "МОЁ ПОСЕЛЕНИЕ И ГОТОВЫЕ ОБЪЕКТЫ: ",
                    builder.settlementPortfolioSummary(), 300);
            appendMindContext(context, "СЛЕДУЮЩИЙ ЧЕРТЁЖ И ТОЧНЫЙ ДЕФИЦИТ: ",
                    builder.currentProjectSummary(bot), 360);
        }
        appendMindContext(context, "ЧЕРТЁЖ И НЕДОСТАЮЩИЕ МАТЕРИАЛЫ: ", craftingPlanSummary(), 240);
        appendMindContext(context, "РЕЦЕПТЫ, ПОДТВЕРЖДЁННЫЕ СЕРВЕРОМ: ",
                survival.recipeKnowledgeContext("полезные рецепты для текущего выживания", 400), 400);
        String lessons = lastLesson + "; долговременная память ошибок: " + learnedLessonsSummary()
                + "; смертей в бою=" + combatDeaths + ", от голода=" + starvationDeaths
                + "; осторожность в бою=" + learnedCombatCaution
                + ", запас еды повышен=" + learnedFoodCaution;
        if (!learnedDangerZones.isEmpty()) {
            lessons += "; опасные зоны, куда не стоит возвращаться: "
                    + String.join("; ", learnedDangerZones.subList(
                            Math.max(0, learnedDangerZones.size() - 3), learnedDangerZones.size()));
        }
        if (!learnedFailedRoutes.isEmpty()) {
            lessons += " Не повторять неудачные маршруты: "
                    + String.join("; ", learnedFailedRoutes.subList(
                            Math.max(0, learnedFailedRoutes.size() - 3), learnedFailedRoutes.size()));
        }
        appendMindContext(context, "УРОКИ ПОСЛЕ ОШИБОК И ДОЛГОВРЕМЕННЫЙ ОПЫТ: ", lessons, 420);
        appendMindContext(context, "АКТИВНЫЙ АЛГОРИТМИЧЕСКИЙ ПЛАН: ",
                activeAlgorithmPlan == null ? "ещё не выбран; выбери только совместимую комбинацию"
                        : activeAlgorithmPlan.compact(), 280);
        appendMindContext(context, "НАВЫКИ И ХАРАКТЕР: ",
                personalityDescription() + "; " + skillSummary(), 200);
        String result = context.toString();
        return result.length() <= 2400 ? result : result.substring(0, 2400);
    }

    /**
     * Translate the prepared settlement blueprint's exact material deficit into
     * a resource the existing survival controller can actually gather.
     */
    private String projectDeficitResource(Player bot) {
        HouseBuilder builder = plugin.houseBuilder();
        if (builder == null || bot == null || !bot.isOnline()
                || !builder.hasCompleted() || builder.isBuilding()) return "NONE";
        Map<Material, Integer> missing = builder.missingMaterials(bot);
        int wood = 0, stone = 0, coal = 0, iron = 0;
        for (Map.Entry<Material, Integer> entry : missing.entrySet()) {
            String name = entry.getKey().name();
            int amount = entry.getValue();
            if (name.endsWith("_LOG") || name.endsWith("_WOOD") || name.endsWith("_STEM")
                    || name.endsWith("_HYPHAE") || name.endsWith("_PLANKS")
                    || name.endsWith("_STAIRS") || name.endsWith("_SLAB")
                    || name.endsWith("_FENCE") || name.endsWith("_FENCE_GATE")
                    || name.endsWith("_DOOR") || name.endsWith("_TRAPDOOR")
                    || name.endsWith("_BUTTON") || name.endsWith("_PRESSURE_PLATE")
                    || name.endsWith("_SIGN") || name.endsWith("_HANGING_SIGN")) {
                wood += amount;
            } else if (name.equals("COAL") || name.equals("CHARCOAL") || name.equals("TORCH")) {
                coal += amount;
            } else if (name.equals("IRON_INGOT") || name.equals("RAW_IRON")
                    || name.equals("IRON_BLOCK") || name.equals("CHAIN")) {
                iron += amount;
            } else if (name.contains("STONE") || name.contains("COBBLESTONE")
                    || name.contains("DEEPSLATE") || name.contains("TUFF")
                    || name.contains("ANDESITE") || name.contains("DIORITE")
                    || name.contains("GRANITE") || name.endsWith("_BRICKS")
                    || name.endsWith("_WALL")) {
                stone += amount;
            }
        }
        int maximum = Math.max(Math.max(wood, stone), Math.max(coal, iron));
        if (maximum <= 0) return "NONE";
        if (wood == maximum) return "WOOD";
        if (stone == maximum) return "STONE";
        if (coal == maximum) return "COAL";
        return "IRON";
    }

    private GoalPlanner.Goal applyAiStrategicAdvice(GoalPlanner.Goal chosen,
                                                     Player followed,
                                                     double threatDistance) {
        boolean replaceableGoal = chosen == GoalPlanner.Goal.IDLE
                || (chosen == GoalPlanner.Goal.EXPLORE && exploreTarget == null && !explorationRequested)
                || (chosen == GoalPlanner.Goal.MINE && miningTarget == null && minedThisTask == 0)
                || (chosen == GoalPlanner.Goal.HUNT && foodTarget == null);
        boolean idleHousePlanReady = "HOUSE_BUILD".equals(aiSuggestedCombo)
                && hasReadyConstructionProject(plugin.controller().bukkitPlayer());
        boolean idleProposalRejected = aiSuggestedGoal == GoalPlanner.Goal.IDLE && !idleHousePlanReady;
        if (!replaceableGoal || manualOrderActive || followed != null
                || threat != null || tickCounter > aiSuggestionExpiresTick
                || aiSuggestedGoal == null || idleProposalRejected
                || aiSuggestedGoal == GoalPlanner.Goal.FLEE
                || aiSuggestedGoal == GoalPlanner.Goal.DEFEND
                || aiSuggestedGoal == GoalPlanner.Goal.FOLLOW) return chosen;
        if (threatDistance < 7.0) return chosen;
        GoalPlanner.Goal proposal = aiSuggestedGoal;
        String selectedResource = aiSuggestedResource;
        preferredAlgorithmCombo = aiSuggestedCombo == null ? "AUTO" : aiSuggestedCombo;
        String projectDeficit = projectDeficitResource(plugin.controller().bukkitPlayer());
        // Qwen chooses the plan, but an exact blueprint bill is a hard fact:
        // do not wander away while the next settlement project lacks gatherable materials.
        if (!"NONE".equals(projectDeficit) && (proposal == GoalPlanner.Goal.EXPLORE
                || (proposal == GoalPlanner.Goal.MINE && "NONE".equals(selectedResource)))) {
            proposal = GoalPlanner.Goal.MINE;
            selectedResource = projectDeficit;
            aiSuggestedReason = "сначала добываю точный дефицит материалов следующего проекта поселения";
        }
        if (proposal == GoalPlanner.Goal.MINE && "FOOD".equals(selectedResource)) {
            proposal = GoalPlanner.Goal.HUNT;
        }
        if (proposal == GoalPlanner.Goal.MINE) {
            miningMode = switch (selectedResource) {
                case "STONE" -> "stone";
                case "COAL" -> "coal";
                case "IRON" -> "iron";
                case "REDSTONE" -> "redstone";
                case "BEST" -> "best";
                default -> "wood";
            };
            miningRequested = true;
            miningTarget = null;
            miningTicks = 0;
            minedThisTask = 0;
            miningTargetProspecting = false;
            persistentResourceSearchOrder = false;
            explorationRequested = false;
            exploreTarget = null;
            nextSearchTick = tickCounter;
            resetProspectingForNewOrder();
        } else if (proposal == GoalPlanner.Goal.EXPLORE) {
            miningRequested = false;
            miningTarget = null;
            miningTicks = 0;
            miningTargetProspecting = false;
            persistentResourceSearchOrder = false;
            resetProspectingForNewOrder();
            nextSearchTick = tickCounter;
            explorationRequested = true;
            exploreTarget = null;
        }
        decisionReason = "Локальная нейросеть выбрала цель " + proposal + ": "
                + (aiSuggestedReason.isBlank() ? "оценка текущего состояния мира" : aiSuggestedReason);
        decisionConfidence = 0.72;
        aiSuggestedGoal = GoalPlanner.Goal.IDLE;
        return proposal;
    }

    private Monster findThreat(Player bot) {
        double radius = Math.max(4.0, plugin.getConfig().getDouble("brain.combat.radius", 12.0));
        // Keep the same opponent while it is still close. Without this lock the
        // planner could drop DEFEND between two hits and turn the bot back to walking.
        if (threat != null && threat.isValid() && !threat.isDead()
                && threat.getWorld() == bot.getWorld()
                && threat.getLocation().distanceSquared(bot.getLocation()) <= (radius + 2.0) * (radius + 2.0)) {
            return threat;
        }
        boolean aggressive = attackRequested || plugin.getConfig().getBoolean("brain.combat.aggressive", false);
        return bot.getNearbyEntities(radius, 6.0, radius).stream()
                .filter(entity -> entity instanceof Monster)
                .map(entity -> (Monster) entity)
                .filter(entity -> !entity.isDead() && entity.getWorld() == bot.getWorld())
                .filter(entity -> aggressive || entity.getTarget() == bot
                        || (entity.getType().name().equals("CREEPER")
                            ? entity.getLocation().distanceSquared(bot.getLocation()) <= 64.0
                            : entity.getLocation().distanceSquared(bot.getLocation()) <= 9.0))
                .min(Comparator.comparingDouble(entity -> entity.getLocation().distanceSquared(bot.getLocation())))
                .orElse(null);
    }

    private void flee(Player bot) {
        if (threat == null || threat.isDead() || !threat.isValid()
                || threat.getWorld() != bot.getWorld()) {
            goal = GoalPlanner.Goal.IDLE;
            navigator.stop();
            return;
        }
        Location destination = findRetreatDestination(bot, threat);
        if (destination == null) {
            Vector away = bot.getLocation().toVector().subtract(threat.getLocation().toVector());
            away.setY(0.0);
            if (away.lengthSquared() < 0.01) away = new Vector(1, 0, 0);
            destination = bot.getLocation().clone().add(away.normalize().multiply(8.0));
        }
        state = "Быстро отступаю и ищу безопасное место";
        decisionReason = "Опасность слишком высока: выбираю свободный участок подальше от противника и экономлю здоровье.";
        decisionConfidence = 1.0;
        navigator.moveTo(destination, true);
    }

    private int nextCombatMoveTick;
    private int combatMoveUntilTick;
    private int combatStrafeDirection = 1;
    private void defend(Player bot) {
        if (threat == null || threat.isDead() || !threat.isValid()
                || threat.getWorld() != bot.getWorld()) {
            attackRequested = false;
            goal = GoalPlanner.Goal.IDLE;
            navigator.stop();
            return;
        }
        Location target = threat.getLocation();
        double distance = bot.getLocation().distance(target);
        survival.equipBestWeapon(bot);

        double preferredEngageDistance = activeBehaviorVariant == null ? 3.2
                : switch (activeBehaviorVariant.riskStyle()) {
                    case CAUTIOUS, HEALTH_FIRST, FOOD_CONSERVING, NIGHT_SAFE -> 4.2;
                    case ADVENTUROUS, OPPORTUNISTIC -> 2.8;
                    case BALANCED, TOOL_CONSERVING -> 3.5;
                };
        if (distance > Math.max(3.6, preferredEngageDistance + 0.5)) {
            state = "Сближаюсь с противником";
            boolean canSprint = distance > 8.0 && bot.getFoodLevel() >= 12 && bot.getHealth() > 8.0;
            if (!moveTowardSafely(bot, target, 0.15, canSprint)) {
                Vector toward = target.toVector().subtract(bot.getLocation().toVector());
                toward.setY(0.0);
                tryCombatMove(toward, 0.15);
            }
        } else {
            if (tickCounter >= nextCombatMoveTick) {
                combatStrafeDirection = ThreadLocalRandom.current().nextBoolean() ? 1 : -1;
                combatMoveUntilTick = tickCounter + ThreadLocalRandom.current().nextInt(10, 19);
                nextCombatMoveTick = tickCounter + ThreadLocalRandom.current().nextInt(18, 31);
            }

            if (distance < 2.0) {
                Vector away = bot.getLocation().toVector().subtract(target.toVector());
                away.setY(0.0);
                if (!tryCombatMove(away, 0.17)) navigator.stop();
            } else if (tickCounter < combatMoveUntilTick) {
                Vector toward = target.toVector().subtract(bot.getLocation().toVector());
                toward.setY(0.0);
                if (toward.lengthSquared() > 0.001) {
                    toward.normalize();
                    Vector side = new Vector(-toward.getZ(), 0.0, toward.getX())
                            .multiply(combatStrafeDirection);
                    if (!tryCombatMove(side, 0.14)) navigator.stop();
                }
            } else if (distance > 2.7) {
                Vector toward = target.toVector().subtract(bot.getLocation().toVector());
                toward.setY(0.0);
                if (!tryCombatMove(toward, 0.09)) navigator.stop();
            } else {
                navigator.stop();
            }
            state = "Маневрирую в бою с " + threat.getName();
        }

        faceCombatTarget(bot, threat.getEyeLocation());
        // Paper's LivingEntity.attack uses the server's normal attack attributes,
        // held item and cooldown. An empty main hand still uses vanilla fist damage.
        if (distance <= 3.0 && tickCounter >= nextAttackTick
                && performVanillaMeleeAttack(bot, threat)) {
            nextAttackTick = tickCounter + 2;
        }
    }

    private void hunt(Player bot) {
        if (bot.getFoodLevel() >= 14 && survival.hasFood(bot)) {
            foodTarget = null;
            goal = GoalPlanner.Goal.IDLE;
            navigator.stop();
            return;
        }
        if (foodTarget == null || foodTarget.isDead() || !foodTarget.isValid()) {
            foodTarget = survival.findFoodAnimal(bot, 24.0);
        }
        if (foodTarget == null) {
            survival.deferHunt(tickCounter);
            state = "Ищу животных и пищу";
            goal = GoalPlanner.Goal.EXPLORE;
            explorationRequested = true;
            exploreTarget = null;
            return;
        }
        Location target = foodTarget.getLocation();
        double distanceSquared = bot.getLocation().distanceSquared(target);
        if (distanceSquared > 9.0) {
            state = "Иду на охоту за пищей";
            moveTowardSafely(bot, target, 0.12);
            return;
        }
        navigator.stop();
        survival.equipBestWeapon(bot);
        face(bot, foodTarget.getEyeLocation());
        state = "Добываю пищу";
        if (tickCounter >= nextHuntAttackTick && performVanillaMeleeAttack(bot, foodTarget)) {
            nextHuntAttackTick = tickCounter + 2;
        }
    }


    private void sleep(Player bot) {
        if (!survival.isNight(bot)) {
            rewardedSleepSession = false;
            if (bot.isSleeping()) {
                try { bot.wakeup(false); } catch (IllegalStateException ignored) { }
            }
            navigator.stop();
            state = "Проснулся; продолжаю свои дела";
            goal = GoalPlanner.Goal.IDLE;
            return;
        }
        if (survival.sleepTick(bot, navigator, tickCounter)) {
            if (bot.isSleeping() && !rewardedSleepSession) {
                rewardDecision(0.18);
                rewardedSleepSession = true;
            }
            state = bot.isSleeping() ? "Сплю и восстанавливаю силы" : "Ищу место для сна";
            return;
        }
        goal = GoalPlanner.Goal.EXPLORE;
        explorationRequested = true;
        exploreTarget = null;
    }

    private void followTarget(Player bot) {
        ensureAlgorithmPlanFor(GoalPlanner.Goal.FOLLOW, false);
        Player target = followTarget == null ? null : Bukkit.getPlayer(followTarget);
        if (target == null || !target.isOnline() || target.getWorld() != bot.getWorld()) {
            navigator.stop();
            followTarget = null;
            if (!miningRequested && !attackRequested && !explorationRequested) {
                manualOrderActive = false;
            }
            goal = GoalPlanner.Goal.IDLE;
            state = "Игрока нет рядом — возвращаюсь к своим делам";
            return;
        }
        Location behind = target.getLocation().clone();
        Vector facing = target.getLocation().getDirection();
        facing.setY(0);
        if (facing.lengthSquared() > 0.001) behind.subtract(facing.normalize().multiply(2.4));
        double distance = bot.getLocation().distance(target.getLocation());
        if (distance <= 2.8) {
            navigator.stop();
            if (tickCounter % 50 == 0) face(bot, target.getEyeLocation());
            state = "Держусь рядом с " + target.getName();
        } else {
            state = "Иду рядом с " + target.getName();
            boolean canSprint = distance > 12.0 && bot.getFoodLevel() >= 14
                    && bot.getHealth() >= bot.getMaxHealth() * 0.65;
            navigator.moveTo(behind, canSprint);
        }
    }

    private void beginExplorationAfterEmptyResourceSearch() {
        miningRequested = false;
        manualOrderActive = persistentResourceSearchOrder || shelterBuildOrderActive;
        if (!persistentResourceSearchOrder) minedThisTask = 0;
        miningTarget = null;
        miningTicks = 0;
        miningTargetProspecting = false;
        resetProspectingForNewOrder();
        goal = GoalPlanner.Goal.EXPLORE;
        explorationRequested = true;
        exploreTarget = null;
        nextExploreSearchTick = tickCounter;
        nextPersistentResourceSearchTick = tickCounter;
        navigator.stop();
        state = "Ресурс рядом не найден; ухожу исследовать новый участок";
        decisionReason = persistentResourceSearchOrder
                ? "Ресурс не найден в этой точке. Продолжаю разведку и повторю поиск в следующем безопасном месте."
                : "Пустой поиск завершён. Отхожу в другой район и не повторяю добычу до окончания паузы.";
        plugin.getLogger().fine("[IgrokAI] RESOURCE_SEARCH_RECOVERY action=EXPLORE resource=" + miningMode);
    }

    /** CI-only reproduction of a failed wood search followed by real exploration. */
    boolean beginWoodRecoverySmokeTest() {
        Player bot = plugin.controller() == null ? null : plugin.controller().bukkitPlayer();
        if (bot == null || !bot.isOnline() || bot.isDead()) return false;
        ensureNavigator(bot);
        miningMode = "wood";
        miningRequested = true;
        manualOrderActive = true;
        shelterBuildOrderActive = false;
        persistentResourceSearchOrder = false;
        survival.deferMining("wood", tickCounter);
        beginExplorationAfterEmptyResourceSearch();
        return goal == GoalPlanner.Goal.EXPLORE && !miningRequested
                && explorationRequested && !survival.isMiningSearchReady("wood", tickCounter);
    }

    /** CI-only direct navigation task used to verify multi-leg A* on Paper. */
    boolean beginSegmentedRouteSmokeTest(Player bot, Location destination) {
        if (bot == null || !bot.isOnline() || bot.isDead() || destination == null
                || destination.getWorld() != bot.getWorld()) return false;
        ensureNavigator(bot);
        navigator.stop();
        completedRouteSmokeDiagnostics = "";
        pausedByPlayer = false;
        miningRequested = false;
        miningTarget = null;
        miningTicks = 0;
        attackRequested = false;
        followTarget = null;
        persistentResourceSearchOrder = false;
        shelterBuildOrderActive = false;
        manualOrderActive = true;
        explorationRequested = true;
        exploreTarget = destination.clone();
        segmentedRouteSmokeTestActive = true;
        goal = GoalPlanner.Goal.EXPLORE;
        state = "Проверяю дальний маршрут с промежуточными точками";
        decisionReason = "Тестирую последовательные A*-участки с обходом препятствия.";
        return true;
    }

    void finishSegmentedRouteSmokeTest() {
        segmentedRouteSmokeTestActive = false;
        if (navigator != null) navigator.stop();
        manualOrderActive = false;
        explorationRequested = false;
        exploreTarget = null;
        miningRequested = false;
        miningTarget = null;
        goal = GoalPlanner.Goal.IDLE;
        state = "Проверка маршрута завершена";
    }

    String navigationStatus() {
        if (!completedRouteSmokeDiagnostics.isBlank()) return completedRouteSmokeDiagnostics;
        return navigator == null ? "navigator=not-created" : navigator.diagnosticStatus();
    }

    private void mine(Player bot) {
        ensureAlgorithmPlanFor(GoalPlanner.Goal.MINE, false);
        if (!miningRequested) {
            goal = GoalPlanner.Goal.IDLE;
            navigator.stop();
            return;
        }
        // A cached Bukkit Block may outlive its chunk. Discard it before any
        // block-state read so the bot never touches an unloaded chunk.
        if (miningTarget != null
                && !miningTarget.getWorld().isChunkLoaded(miningTarget.getX() >> 4, miningTarget.getZ() >> 4)) {
            miningTarget = null;
            miningTicks = 0;
        }
        if (miningTarget == null || miningTarget.getType().isAir()) {
            if (tickCounter < nextSearchTick) {
                state = "Ищу ресурсы";
                return;
            }
            if (prospectingActive) {
                // Check newly exposed tunnel walls before breaking the next block
                // ahead. Only genuinely visible ores are eligible; after harvesting
                // one, the same physical tunnel route resumes.
                miningTarget = findMiningTarget(bot);
                miningTargetProspecting = false;
                if (miningTarget == null && activeAlgorithmPlan != null
                        && (activeAlgorithmPlan.contains(AlgorithmOrchestrator.Algorithm.DIG_SUPPORTED_STAIRCASE)
                            || activeAlgorithmPlan.contains(AlgorithmOrchestrator.Algorithm.DIG_LEVEL_PASSAGE))) {
                    miningTarget = findProspectingTarget(bot);
                    miningTargetProspecting = miningTarget != null;
                }
            } else {
                miningTarget = findMiningTarget(bot);
                miningTargetProspecting = false;
                if (miningTarget == null && activeAlgorithmPlan != null
                        && (activeAlgorithmPlan.contains(AlgorithmOrchestrator.Algorithm.DIG_SUPPORTED_STAIRCASE)
                            || activeAlgorithmPlan.contains(AlgorithmOrchestrator.Algorithm.DIG_LEVEL_PASSAGE))) {
                    miningTarget = findProspectingTarget(bot);
                    miningTargetProspecting = miningTarget != null;
                }
            }
            // Visible perception is cheap; retry promptly instead of standing
            // idle for five seconds when no exposed vein is in sight.
            nextSearchTick = tickCounter + (miningTarget == null
                    ? (prospectingActive ? 2 : 20) : 0);
            miningTicks = 0;
        }
        if (miningTarget == null) {
            if (prospectingActive) {
                // findProspectingTarget() has already issued the movement request.
                // Preserve its "Прокладываю..." state instead of disguising it as a wait.
                return;
            }
            if (prospectingAttempts >= maxProspectingAttempts()
                    || prospectingTotalBlocks >= maxProspectingBlocks()) {
                if (persistentResourceSearchOrder) {
                    // Bound each tunnel/scan, then move to another safe area instead of
                    // abandoning an explicit resource-gathering or house-building order.
                    endProspectingPass();
                    prospectingAttempts = 0;
                    prospectingTotalBlocks = 0;
                    beginExplorationAfterEmptyResourceSearch();
                    state = "В этом месте ресурс не найден; переношу поиск в другой район";
                    return;
                }
                survival.deferMining(miningMode, tickCounter);
                miningRequested = false;
                manualOrderActive = false;
                resetProspectingForNewOrder();
                goal = GoalPlanner.Goal.EXPLORE;
                explorationRequested = true;
                exploreTarget = null;
                state = "В этом районе не нашёл руду; ищу другое место";
                decisionReason = "Ограничил проходы, чтобы не копать бесконечно в одном направлении.";
                return;
            }
            if (manualOrderActive || tickCounter % 100 == 0) {
                if (persistentResourceSearchOrder) {
                    rewardDecision(-0.12);
                    beginExplorationAfterEmptyResourceSearch();
                    return;
                }
                if (miningMode.equals("wood") && manualOrderActive && !manualWoodLastSearchWasWide) {
                    // Local scan is empty: schedule one wider pass for the next tree
                    // instead of repeating the same 8-block search forever.
                    manualWoodWideSearchRequired = true;
                    nextSearchTick = tickCounter + 20;
                    state = "Ближайшие деревья закончились; ищу следующий участок леса";
                    return;
                }
                // An empty scan is negative feedback, not successful mining.
                rewardDecision(-0.30);
                survival.deferMining(miningMode, tickCounter);
                if (miningMode.equals("wood")) {
                    plugin.getLogger().info("[IgrokAI] WOOD_SEARCH_EMPTY no_breakable_tree_in_loaded_search=true");
                    survival.finishRequestedWood();
                }
                beginExplorationAfterEmptyResourceSearch();
            }
            if (goal != GoalPlanner.Goal.EXPLORE) state = "Ищу ресурсы";
            return;
        }

        Location blockLocation = miningTarget.getLocation().add(0.5, 0.5, 0.5);
        // Same 4.5-block eye reach and line-of-sight rule as a survival player.
        boolean canReach = BlockPerception.canSee(bot.getEyeLocation(), miningTarget, 4.5);
        if (!canReach) {
            state = "Подхожу к блоку " + miningTarget.getType().name().toLowerCase(Locale.ROOT);
            if (!navigator.moveTo(miningTarget.getLocation())) {
                failedMiningTarget = miningTarget.getLocation().clone();
                failedMiningTargetUntilTick = tickCounter + 20 * 60;
                miningTarget = null;
                miningTicks = 0;
                nextSearchTick = tickCounter + 20;
                state = "Не могу безопасно подойти к блоку; ищу другой";
            }
            return;
        }

        navigator.stop();
        boolean woodTarget = isWoodResource(miningTarget.getType());
        survival.equipBestTool(bot, woodTarget ? "AXE" : "PICKAXE");
        face(bot, blockLocation);
        int baseTicks = Math.max(12, plugin.getConfig().getInt("brain.mining.break-ticks", 28));
        int requiredTicks = survival.breakTicks(bot, miningTarget.getType(),
                woodTarget ? baseTicks : baseTicks * 2);
        miningTicks++;
        float progress = Math.min(0.95F, miningTicks / (float) requiredTicks);
        if (tickCounter % 4 == 0) {
            for (Player viewer : bot.getWorld().getPlayers()) {
                if (viewer != bot && viewer.getLocation().distanceSquared(blockLocation) <= 144.0) {
                    viewer.sendBlockDamage(blockLocation, progress, bot);
                }
            }
            bot.swingMainHand();
        }
        state = "Добываю " + miningTarget.getType().name().toLowerCase(Locale.ROOT);

        if (miningTicks >= requiredTicks) {
            Material brokenType = miningTarget.getType();
            boolean wasProspecting = miningTargetProspecting;
            if (bot.breakBlock(miningTarget)) {
                memory.recordMined(brokenType);
                boolean actualResource = isWantedResource(brokenType);
                if (!wasProspecting || actualResource || miningMode.equals("stone")) {
                    minedThisTask++;
                }
                if (woodTarget && actualResource) {
                    plugin.getLogger().info("[IgrokAI] WOOD_BLOCK_MINED block="
                            + brokenType.name() + " total=" + minedThisTask);
                }
                if (wasProspecting) {
                    prospectingBlocks++;
                    prospectingTotalBlocks++;
                    prospectingStage++;
                }
                miningTarget = null;
                miningTargetProspecting = false;
                miningTicks = 0;
                int scanInterval = Math.max(4, Math.min(100,
                        plugin.getConfig().getInt("brain.mining.scan-interval-ticks", 20)));
                nextSearchTick = tickCounter + (prospectingActive ? 2 : scanInterval);
                int limit = Math.max(1, plugin.getConfig().getInt("brain.mining.blocks-per-order", 4));
                if (minedThisTask >= limit) {
                    rewardDecision(0.25);
                    if (miningMode.equals("wood")) survival.finishRequestedWood();
                    persistentResourceSearchOrder = false;
                    miningRequested = false;
                    manualOrderActive = false;
                    minedThisTask = 0;
                    resetProspectingForNewOrder();
                    goal = GoalPlanner.Goal.IDLE;
                } else if (prospectingTotalBlocks >= maxProspectingBlocks()
                        && !miningMode.equals("stone")) {
                    survival.deferMining(miningMode, tickCounter);
                    miningRequested = false;
                    manualOrderActive = false;
                    resetProspectingForNewOrder();
                    goal = GoalPlanner.Goal.EXPLORE;
                    explorationRequested = true;
                    exploreTarget = null;
                }
            } else if (wasProspecting) {
                // Respect region protection. Abandon this tunnel direction and
                // try another one; never bypass a cancelled BlockBreakEvent.
                endProspectingPass();
                miningTarget = null;
                miningTargetProspecting = false;
                miningTicks = 0;
                nextSearchTick = tickCounter + 20;
                state = "Проход закрыт защитой; проверяю другое направление";
            } else {
                // A protected tree must not abort the whole gathering order.
                // Remember this exact block and continue searching other loaded trees.
                failedMiningTarget = miningTarget.getLocation().clone();
                failedMiningTargetUntilTick = tickCounter + 20 * 60;
                miningScanReset();
                nextSearchTick = tickCounter + 20;
                state = "Дерево защищено; ищу другое место для добычи";
            }
        }
    }

    /**
     * Opens a short, two-block-high passage through ordinary stone when an ore
     * vein is not exposed. It never digs below the bot's feet, never removes its
     * floor, and only breaks common rock blocks after checking the next cell.
     * Region protection still applies through Player.breakBlock().
     */
    private Block findProspectingTarget(Player bot) {
        if (!plugin.getConfig().getBoolean("brain.mining.prospecting.enabled", true)
                || !java.util.Set.of("stone", "coal", "iron", "redstone", "best").contains(miningMode)) return null;
        if (miningMode.equals("iron") && survivalToolTier(bot, "PICKAXE") < 3) return null;
        if (miningMode.equals("redstone") && survivalToolTier(bot, "PICKAXE") < 4) return null;
        if (!prospectingActive && !beginProspecting(bot)) return null;
        int tunnelBlockLimit = Math.max(8, Math.min(128,
                plugin.getConfig().getInt("brain.mining.prospecting.max-blocks-per-tunnel", 64)));
        if (prospectingSteps >= maxProspectingSteps() || prospectingBlocks >= tunnelBlockLimit) {
            endProspectingPass();
            return null;
        }

        while (prospectingStage < 2) {
            if (!bot.getWorld().isChunkLoaded(prospectingX >> 4, prospectingZ >> 4)) {
                endProspectingPass();
                return null;
            }
            Location cell = new Location(bot.getWorld(),
                    prospectingX + 0.5, prospectingY, prospectingZ + 0.5);
            if (!bot.getWorld().getWorldBorder().isInside(cell)) {
                endProspectingPass();
                return null;
            }
            Block floor = bot.getWorld().getBlockAt(prospectingX, prospectingY - 1, prospectingZ);
            if (!floor.getType().isSolid() || floor.isLiquid()
                    || isProspectingHazard(floor.getType())) {
                endProspectingPass();
                return null;
            }
            Block target = bot.getWorld().getBlockAt(prospectingX,
                    prospectingY + prospectingStage, prospectingZ);
            if (target.isLiquid() || isProspectingHazard(target.getType())) {
                endProspectingPass();
                return null;
            }
            if (target.isPassable()) {
                prospectingStage++;
                continue;
            }
            if (!isProspectingRock(target.getType())) {
                endProspectingPass();
                return null;
            }
            if (miningMode.equals("best") && isBestMiningMaterial(target.getType())
                    && !isWoodResource(target.getType())
                    && survivalToolTier(bot, "PICKAXE") < requiredPickaxeTier(target.getType())) {
                endProspectingPass();
                state = "Для этой руды нужна кирка лучше; выбираю другой доступный ресурс";
                return null;
            }
            if (!BlockPerception.canSee(bot.getEyeLocation(), target, 4.5)) {
                // Do not leave prospectingActive latched when the selected block
                // has no actually visible face. Abandon this direction and let the
                // persistent resource task move to another safe waypoint.
                plugin.getLogger().fine("[IgrokAI] MINING_FACE_NOT_VISIBLE block="
                        + target.getType().name() + " at=" + target.getX() + ","
                        + target.getY() + "," + target.getZ());
                endProspectingPass();
                return null;
            }
            miningTargetProspecting = true;
            return target;
        }

        // The two blocks in this cell have now been cleared. Walk into this
        // supported cell first; asking A* to path into the next, still-solid cell
        // would make it choose the current position as the nearest valid goal.
        Location clearedCell = new Location(bot.getWorld(),
                prospectingX + 0.5, prospectingY, prospectingZ + 0.5);
        double distanceSquared = bot.getLocation().distanceSquared(clearedCell);
        if (distanceSquared <= 0.55) {
            prospectingX += prospectingDx;
            prospectingZ += prospectingDz;
            // Iron/coal/redstone prospecting descends as a safe 1-block staircase.
            // Stone gathering stays level; no new chunks are loaded by this routine.
            if (miningMode.equals("iron") || miningMode.equals("coal")
                    || miningMode.equals("redstone") || miningMode.equals("best")) {
                int previousY = prospectingY;
                prospectingY = nextProspectingStairY(prospectingY, bot.getWorld().getMinHeight(), true);
                plugin.getLogger().fine("[IgrokAI] MINING_STAIR_STEP x=" + prospectingX
                        + " z=" + prospectingZ + " y=" + previousY + "->" + prospectingY);
            }
            prospectingStage = 0;
            prospectingSteps++;
            return findProspectingTarget(bot);
        }
        boolean moving = navigator.moveTo(clearedCell);
        if (!moving && distanceSquared > 0.55) {
            endProspectingPass();
            return null;
        }
        state = "Прокладываю безопасный проход и проверяю породу";
        return null;
    }

    /** One horizontal cell per one-block descent; the tunnel always retains floor depth. */
    static int nextProspectingStairY(int currentY, int minHeight, boolean descend) {
        return descend ? Math.max(minHeight + 2, currentY - 1) : currentY;
    }

    static boolean prospectingStaircaseSelfTest() {
        int y = 70;
        int previous = y;
        for (int step = 0; step < 20; step++) {
            y = nextProspectingStairY(y, -64, true);
            if (y != previous - 1) return false;
            previous = y;
        }
        int bottom = nextProspectingStairY(-65, -64, true);
        int repeated = nextProspectingStairY(bottom, -64, true);
        int levelStone = nextProspectingStairY(70, -64, false);
        return bottom == -62 && repeated == bottom && levelStone == 70;
    }

    private int maxProspectingAttempts() {
        return Math.max(1, Math.min(10,
                plugin.getConfig().getInt("brain.mining.prospecting.max-tunnels-per-order", 3)));
    }

    private int maxProspectingBlocks() {
        return Math.max(4, Math.min(128,
                plugin.getConfig().getInt("brain.mining.prospecting.max-blocks-per-order", 64)));
    }

    private int maxProspectingSteps() {
        return Math.max(2, Math.min(64,
                plugin.getConfig().getInt("brain.mining.prospecting.max-steps-per-tunnel", 24)));
    }

    private boolean beginProspecting(Player bot) {
        if (prospectingAttempts >= maxProspectingAttempts()
                || prospectingTotalBlocks >= maxProspectingBlocks()
                || survivalToolTier(bot, "PICKAXE") < 1) return false;
        Location location = bot.getLocation();
        World world = bot.getWorld();
        boolean descendingOreTunnel = miningMode.equals("iron") || miningMode.equals("coal")
                || miningMode.equals("redstone") || miningMode.equals("best");
        int y = location.getBlockY();
        int tunnelY = descendingOreTunnel ? y - 1 : y;
        int[][] directions = {{0, 1}, {-1, 0}, {0, -1}, {1, 0}};
        Vector facing = location.getDirection();
        facing.setY(0);
        if (facing.lengthSquared() < 0.001) facing = new Vector(0, 0, 1);
        facing.normalize();

        int bestDx = 0;
        int bestDz = 0;
        double bestScore = -Double.MAX_VALUE;
        for (int[] direction : directions) {
            int dx = direction[0];
            int dz = direction[1];
            int x = location.getBlockX() + dx;
            int z = location.getBlockZ() + dz;
            if (!world.isChunkLoaded(x >> 4, z >> 4)
                    || !world.getWorldBorder().isInside(new Location(world, x + 0.5, tunnelY, z + 0.5))) {
                continue;
            }
            Block lower = world.getBlockAt(x, tunnelY, z);
            Block upper = world.getBlockAt(x, tunnelY + 1, z);
            Block floor = world.getBlockAt(x, tunnelY - 1, z);
            if (lower.isLiquid() || upper.isLiquid() || !floor.getType().isSolid()
                    || floor.isLiquid() || isProspectingHazard(floor.getType())
                    || isProspectingHazard(lower.getType()) || isProspectingHazard(upper.getType())) continue;
            boolean lowerOkay = lower.isPassable() || isProspectingRock(lower.getType());
            boolean upperOkay = upper.isPassable() || isProspectingRock(upper.getType());
            if (!lowerOkay || !upperOkay
                    || (lower.isPassable() && upper.isPassable())) continue;
            double score = facing.getX() * dx + facing.getZ() * dz;
            if (score > bestScore) {
                bestScore = score;
                bestDx = dx;
                bestDz = dz;
            }
        }
        if (bestScore < -0.25) return false;
        prospectingX = location.getBlockX() + bestDx;
        prospectingY = tunnelY;
        prospectingZ = location.getBlockZ() + bestDz;
        prospectingDx = bestDx;
        prospectingDz = bestDz;
        prospectingStage = 0;
        prospectingSteps = 0;
        prospectingBlocks = 0;
        prospectingAttempts++;
        prospectingActive = true;
        return true;
    }

    private boolean isProspectingRock(Material material) {
        String name = material.name();
        return material == Material.STONE || material == Material.DEEPSLATE
                || material == Material.COBBLESTONE || material == Material.COBBLED_DEEPSLATE
                || material == Material.TUFF || material == Material.GRANITE
                || material == Material.DIORITE || material == Material.ANDESITE
                || material == Material.CALCITE || material == Material.DRIPSTONE_BLOCK
                || material == Material.DIRT || material == Material.GRASS_BLOCK
                || material == Material.COARSE_DIRT || material == Material.ROOTED_DIRT
                || material == Material.PODZOL || material == Material.MYCELIUM
                || material == Material.MOSS_BLOCK || material == Material.GRAVEL
                || material == Material.CLAY
                || name.endsWith("_COAL_ORE") || name.endsWith("_IRON_ORE")
                || name.endsWith("_REDSTONE_ORE") || name.endsWith("_COPPER_ORE")
                || name.endsWith("_GOLD_ORE") || name.endsWith("_LAPIS_ORE")
                || name.endsWith("_DIAMOND_ORE") || name.endsWith("_EMERALD_ORE")
                || name.equals("ANCIENT_DEBRIS");
    }

    private boolean isProspectingHazard(Material material) {
        return switch (material) {
            case BEDROCK, BARRIER, STRUCTURE_VOID, FIRE, SOUL_FIRE, LAVA, WATER,
                    MAGMA_BLOCK, CACTUS, POWDER_SNOW, POINTED_DRIPSTONE -> true;
            default -> false;
        };
    }

    private void endProspectingPass() {
        prospectingActive = false;
        prospectingStage = 0;
        prospectingSteps = 0;
        prospectingBlocks = 0;
        miningTargetProspecting = false;
        prospectingDx = 0;
        prospectingDz = 0;
    }

    private void resetProspecting() {
        endProspectingPass();
    }

    private void resetProspectingForNewOrder() {
        endProspectingPass();
        prospectingAttempts = 0;
        prospectingTotalBlocks = 0;
    }

    /**
     * Finds only resources that are genuinely exposed to the bot's eyes.
     * A player cannot see ore through solid stone, so the bot must not inspect
     * hidden block coordinates as a shortcut. If no exposed target is visible,
     * mine() starts a real tunnel and reveals blocks by physically breaking rock.
     */
    private Block findMiningTarget(Player bot) {
        if (miningMode.equals("stone")) return null; // Stone is gathered by the tunnel itself.

        int miningSkill = plugin.skills().level("mining");
        int awarenessSkill = plugin.skills().level("awareness");
        int configuredRadius = Math.max(6, Math.min(12,
                plugin.getConfig().getInt("brain.mining.search-radius", 10)
                        + Math.min(2, miningSkill / 4)));
        int radius = switch (miningMode) {
            case "coal", "iron", "redstone" -> Math.min(14, configuredRadius + 2 + awarenessSkill / 6);
            case "best" -> Math.min(16, configuredRadius + 4 + awarenessSkill / 5);
            default -> configuredRadius;
        };
        if (activeBehaviorVariant != null) {
            radius += switch (activeBehaviorVariant.routeStyle()) {
                case WIDE_SCOUT, UNSEEN_TERRITORY -> 3;
                case RESOURCE_EDGES, CAVE_SYSTEMS -> 2;
                case FASTEST_PATH, SAFE_GROUND -> -1;
                case HIGH_GROUND, KNOWN_CORRIDOR -> 0;
            };
            radius = Math.max(6, Math.min(miningMode.equals("wood") ? 18 : 18, radius));
        }

        if (miningMode.equals("wood") && manualOrderActive) {
            manualWoodLastSearchWasWide = manualWoodWideSearchRequired;
            radius = manualWoodWideSearchRequired
                    ? Math.min(18, configuredRadius + 6)
                    : Math.min(8, configuredRadius);
            manualWoodWideSearchRequired = false;
        } else {
            manualWoodLastSearchWasWide = false;
        }

        if (!miningMode.equals("wood") && !miningMode.equals("best")) {
            int minimumToolTier = miningMode.equals("redstone") ? 4 : miningMode.equals("iron") ? 3 : 1;
            if (survivalToolTier(bot, "PICKAXE") < minimumToolTier) return null;
        }

        // All candidates are genuinely visible; best-mode ranks several types
        // by current survival/crafting value rather than the first block in scan order.
        List<BlockPerception.Observation> visible =
                BlockPerception.nearbyVisible(bot, radius, 128, miningMode.equals("wood") || miningMode.equals("best"));
        Block best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (BlockPerception.Observation observation : visible) {
            Material material = observation.material();
            boolean wood = isWoodResource(material);
            if (miningMode.equals("best")) {
                if (!isBestMiningMaterial(material)
                        || (!wood && survivalToolTier(bot, "PICKAXE") < requiredPickaxeTier(material))) continue;
            } else if (!isWantedResource(material)) {
                continue;
            }

            Location location = observation.location();
            if (location == null || location.getWorld() != bot.getWorld()) continue;
            if (tickCounter < failedMiningTargetUntilTick && failedMiningTarget != null
                    && failedMiningTarget.getWorld() == bot.getWorld()
                    && failedMiningTarget.getBlockX() == location.getBlockX()
                    && failedMiningTarget.getBlockY() == location.getBlockY()
                    && failedMiningTarget.getBlockZ() == location.getBlockZ()) continue;

            Block candidate = bot.getWorld().getBlockAt(location);
            TreeCluster tree = new TreeCluster(0, candidate.getY());
            if (wood) {
                tree = connectedTreeCluster(candidate);
                // Lower trunk blocks can be several blocks away from the canopy.
                // A connected multi-log trunk is enough evidence of a tree even
                // when the nearest leaf is outside the short local leaf radius.
                if (tree.connectedLogs() < 2 && !hasNearbyLeaves(candidate)) continue;
            }
            double utility = miningMode.equals("best")
                    ? bestResourceValue(material, bot) : (wood ? 4.0 : 2.0);
            if (utility <= 0.0) continue;
            double aboveTreeBase = wood ? Math.max(0, candidate.getY() - tree.lowestY()) : 0.0;
            double verticalOffset = Math.abs(candidate.getY() - bot.getLocation().getBlockY());
            double score = resourceCandidateScore(observation.distance(), utility,
                    tree.connectedLogs(), aboveTreeBase, verticalOffset);
            if (score < bestScore) {
                bestScore = score;
                best = candidate;
            }
        }
        if (best != null) {
            plugin.getLogger().fine("[IgrokAI] RESOURCE_TARGET_SELECTED mode=" + miningMode
                    + " block=" + best.getType().name() + " at="
                    + best.getX() + "," + best.getY() + "," + best.getZ()
                    + " score=" + String.format(Locale.ROOT, "%.2f", bestScore));
        }
        return best;
    }

    /** Lower is better: utility and a productive tree cluster offset a longer walk. */
    static double resourceCandidateScore(double distance, double utility, int clusterSize,
                                         double heightAboveTreeBase, double verticalOffset) {
        return Math.max(0.0, distance) * 1.15
                - Math.max(0.0, utility) * 1.7
                - Math.min(20, Math.max(0, clusterSize)) * 0.75
                + Math.max(0.0, heightAboveTreeBase) * 1.35
                + Math.max(0.0, verticalOffset) * 0.12;
    }

    static boolean resourceTargetRankingSelfTest() {
        double nearbySmallTree = resourceCandidateScore(3.0, 4.0, 2, 0.0, 0.0);
        double distantLargeTreeBase = resourceCandidateScore(7.0, 4.0, 9, 0.0, 0.0);
        double distantTreeTop = resourceCandidateScore(7.0, 4.0, 9, 5.0, 0.0);
        double usefulIron = resourceCandidateScore(7.0, 14.0, 0, 0.0, 0.0);
        double lowValueStone = resourceCandidateScore(3.0, 1.0, 0, 0.0, 0.0);
        return distantLargeTreeBase < nearbySmallTree
                && distantTreeTop > distantLargeTreeBase
                && usefulIron < lowValueStone;
    }

    private TreeCluster connectedTreeCluster(Block start) {
        String family = woodFamilyId(start.getType());
        if (family == null) return new TreeCluster(1, start.getY());
        ArrayDeque<Block> queue = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        queue.add(start);
        int count = 0;
        int lowestY = start.getY();
        int[][] offsets = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
        while (!queue.isEmpty() && count < 24) {
            Block current = queue.removeFirst();
            String key = current.getX() + ":" + current.getY() + ":" + current.getZ();
            if (!visited.add(key) || !current.getWorld().isChunkLoaded(
                    current.getX() >> 4, current.getZ() >> 4)) continue;
            if (!family.equals(woodFamilyId(current.getType()))) continue;
            count++;
            lowestY = Math.min(lowestY, current.getY());
            for (int[] offset : offsets) {
                int x = current.getX() + offset[0];
                int y = current.getY() + offset[1];
                int z = current.getZ() + offset[2];
                if (y < current.getWorld().getMinHeight() || y >= current.getWorld().getMaxHeight()
                        || !current.getWorld().isChunkLoaded(x >> 4, z >> 4)) continue;
                Block neighbor = current.getWorld().getBlockAt(x, y, z);
                if (family.equals(woodFamilyId(neighbor.getType()))) queue.addLast(neighbor);
            }
        }
        return new TreeCluster(Math.max(1, count), lowestY);
    }

    private static String woodFamilyId(Material material) {
        String name = material.name();
        if (name.startsWith("STRIPPED_")) return null;
        if (name.equals("BAMBOO_BLOCK")) return "BAMBOO";
        for (String suffix : new String[]{"_LOG", "_WOOD", "_STEM", "_HYPHAE"}) {
            if (name.endsWith(suffix)) return name.substring(0, name.length() - suffix.length());
        }
        return null;
    }

    private boolean isWoodResource(Material material) {
        String name = material.name();
        return (name.endsWith("_LOG") || name.endsWith("_WOOD")
                || name.endsWith("_STEM") || name.endsWith("_HYPHAE")
                || name.equals("BAMBOO_BLOCK")) && !name.startsWith("STRIPPED_");
    }

    private boolean isBestMiningMaterial(Material material) {
        return isWoodResource(material) || material.name().endsWith("_ORE")
                || material == Material.ANCIENT_DEBRIS;
    }

    private int requiredPickaxeTier(Material material) {
        String name = material.name();
        if (name.endsWith("_COAL_ORE")) return 1;
        if (name.endsWith("_IRON_ORE") || name.endsWith("_COPPER_ORE")
                || name.endsWith("_LAPIS_ORE")) return 3;
        if (name.endsWith("_REDSTONE_ORE") || name.endsWith("_GOLD_ORE")
                || name.endsWith("_DIAMOND_ORE") || name.endsWith("_EMERALD_ORE")) return 4;
        if (name.equals("ANCIENT_DEBRIS")) return 5;
        return 99;
    }

    private double bestResourceValue(Material material, Player bot) {
        String name = material.name();
        if (isWoodResource(material)) {
            int logs = countAnyWoodInputs(bot);
            return logs < 8 ? 12.0 : logs < 20 ? 8.0 : logs < 40 ? 4.0 : 1.0;
        }
        if (name.endsWith("_COAL_ORE")) {
            int fuel = countStack(bot, Material.COAL) + countStack(bot, Material.CHARCOAL);
            int torches = countStack(bot, Material.TORCH);
            return torches < 8 || fuel < 8 ? 11.0 : fuel < 24 ? 7.0 : 2.0;
        }
        if (name.endsWith("_IRON_ORE")) {
            int iron = countStack(bot, Material.IRON_INGOT) + countStack(bot, Material.RAW_IRON);
            return survivalToolTier(bot, "PICKAXE") < 4 || iron < 12 ? 15.0 : iron < 32 ? 10.0 : 3.0;
        }
        if (name.endsWith("_DIAMOND_ORE")) return countStack(bot, Material.DIAMOND) < 8 ? 18.0 : 6.0;
        if (name.endsWith("_EMERALD_ORE")) return 7.0;
        if (name.endsWith("_GOLD_ORE")) return countStack(bot, Material.GOLD_INGOT) < 8 ? 7.0 : 3.0;
        if (name.endsWith("_LAPIS_ORE")) return countStack(bot, Material.LAPIS_LAZULI) < 32 ? 6.0 : 2.5;
        if (name.endsWith("_REDSTONE_ORE")) return countStack(bot, Material.REDSTONE) < 32 ? 6.0 : 2.5;
        if (name.endsWith("_COPPER_ORE")) return countStack(bot, Material.COPPER_INGOT) < 32 ? 5.0 : 2.0;
        if (material == Material.ANCIENT_DEBRIS) return 9.0;
        return 0.0;
    }

    /**
     * Kept as a reset hook for existing task transitions. Visible-resource
     * perception is stateless; each pass observes only what is currently exposed.
     */
    private void clearMiningSearch() {
        // Intentionally empty: there is no hidden-world or incremental ore scan.
    }

    private void miningScanReset() {
        miningTarget = null;
        miningTicks = 0;
        clearMiningSearch();
    }

    private boolean isWantedResource(Material type) {
        String name = type.name();
        return switch (miningMode) {
            case "wood" -> isWoodResource(type);
            case "best" -> isBestMiningMaterial(type);
            case "coal" -> name.endsWith("_COAL_ORE");
            case "iron" -> name.endsWith("_IRON_ORE");
            case "redstone" -> name.endsWith("_REDSTONE_ORE");
            case "stone" -> name.equals("STONE") || name.equals("COBBLESTONE")
                    || name.equals("DEEPSLATE") || name.equals("COBBLED_DEEPSLATE");
            default -> false;
        };
    }

    private int survivalToolTier(Player bot, String suffix) {
        int best = -1;
        for (int slot = 0; slot < 36; slot++) {
            ItemStack item = bot.getInventory().getItem(slot);
            if (item == null || !item.getType().name().endsWith("_" + suffix)) continue;
            if (item.getType().getMaxDurability() <= 0) continue;
            if (item.getItemMeta() instanceof org.bukkit.inventory.meta.Damageable damageable
                    && item.getType().getMaxDurability() - damageable.getDamage() <= 1) continue;
            String name = item.getType().name();
            int tier = name.startsWith("NETHERITE_") ? 6 : name.startsWith("DIAMOND_") ? 5
                    : name.startsWith("IRON_") ? 4 : name.startsWith("STONE_") ? 3
                    : name.startsWith("GOLDEN_") ? 2 : 1;
            best = Math.max(best, tier);
        }
        return best;
    }

    private boolean hasNearbyLeaves(Block log) {
        String type = log.getType().name();
        if (type.endsWith("_STEM") || type.endsWith("_HYPHAE") || type.equals("BAMBOO_BLOCK")) return true;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dy = -1; dy <= 3; dy++) {
                for (int dz = -2; dz <= 2; dz++) {
                    Block nearby = log.getRelative(dx, dy, dz);
                    if (!log.getWorld().isChunkLoaded(nearby.getX() >> 4, nearby.getZ() >> 4)) continue;
                    if (nearby.getType().name().endsWith("_LEAVES")) return true;
                }
            }
        }
        return false;
    }

    private void explore(Player bot) {
        ensureAlgorithmPlanFor(GoalPlanner.Goal.EXPLORE, false);
        if (segmentedRouteSmokeTestActive && exploreTarget != null
                && bot.getLocation().distanceSquared(exploreTarget) <= 2.0) {
            if (completedRouteSmokeDiagnostics.isBlank()) {
                completedRouteSmokeDiagnostics = navigator.diagnosticStatus();
                navigator.stop();
            }
            state = "Достиг дальней цели через промежуточные A*-участки";
            decisionReason = "Фактические координаты достигли тестовой цели; сегментированный маршрут завершён.";
            return;
        }
        if (exploreTarget == null && tickCounter < nextExploreSearchTick) {
            state = "Ищу безопасный участок для продолжения разведки";
            return;
        }
        if (tryResumePersistentResourceSearch(bot)) return;
        if (exploreTarget == null || bot.getLocation().distanceSquared(exploreTarget) < 2.0) {
            if (exploreTarget != null) {
                rewardDecision(0.18);
            }
            if (!explorationRequested && !persistentResourceSearchOrder) {
                exploreTarget = null;
                manualOrderActive = false;
                goal = GoalPlanner.Goal.IDLE;
                nextExploreTick = tickCounter + ThreadLocalRandom.current().nextInt(160, 241);
                navigator.stop();
                state = "Осмотрел окрестности; выбираю следующую цель";
                return;
            }
            // Learned danger zones are 28 blocks wide. Explore beyond that radius
            // when necessary; otherwise the bot could reject every local destination
            // after a death and remain at spawn forever.
            // Keep routine waypoints inside the navigator's normal A* horizon.
            // Only leave the wider radius when escaping a learned danger zone.
            int radius = isLearnedDanger(bot.getLocation())
                    ? 30 + (int) (personality.curiosity() * 4)
                    : 10 + (int) (personality.curiosity() * 8);
            if (!isLearnedDanger(bot.getLocation()) && activeBehaviorVariant != null) {
                radius += switch (activeBehaviorVariant.routeStyle()) {
                    case WIDE_SCOUT, UNSEEN_TERRITORY -> 5;
                    case RESOURCE_EDGES, CAVE_SYSTEMS -> 3;
                    case HIGH_GROUND -> 2;
                    case FASTEST_PATH, KNOWN_CORRIDOR -> -2;
                    case SAFE_GROUND -> -3;
                };
                radius = Math.max(8, Math.min(16, radius));
            }
            Location origin = bot.getLocation();
            double bestCandidateScore = Double.POSITIVE_INFINITY;
            // Score many candidate waypoints, preferring a safe, relatively level route
            // at a useful scouting distance rather than accepting the first random point.
            for (int attempt = 0; attempt < 48; attempt++) {
                int x = origin.getBlockX() + ThreadLocalRandom.current().nextInt(-radius, radius + 1);
                int z = origin.getBlockZ() + ThreadLocalRandom.current().nextInt(-radius, radius + 1);
                if (!bot.getWorld().isChunkLoaded(x >> 4, z >> 4)) continue;
                int groundY = bot.getWorld().getHighestBlockYAt(x, z);
                while (groundY > bot.getWorld().getMinHeight() + 2) {
                    String groundName = bot.getWorld().getBlockAt(x, groundY, z).getType().name();
                    if (!groundName.endsWith("_LEAVES") && !groundName.endsWith("_LOG")
                            && !groundName.endsWith("_WOOD")) break;
                    groundY--;
                }
                int y = groundY + 1;
                Location candidate = new Location(bot.getWorld(), x + 0.5, y, z + 0.5);
                if (!navigator.canStandAt(candidate) || isLearnedDanger(candidate)
                        || isLearnedFailedRoute(candidate)) continue;

                double distance = Math.sqrt(candidate.distanceSquared(origin));
                if (distance < 6.0) continue;
                double score = Math.abs(distance - radius * 0.68)
                        + Math.abs(y - origin.getBlockY()) * 1.4;
                if (activeBehaviorVariant != null) {
                    switch (activeBehaviorVariant.routeStyle()) {
                        case FASTEST_PATH -> score += distance * 0.22;
                        case SAFE_GROUND, KNOWN_CORRIDOR -> score += Math.abs(y - origin.getBlockY()) * 0.8;
                        case WIDE_SCOUT, UNSEEN_TERRITORY -> score -= distance * 0.16;
                        case HIGH_GROUND -> score -= Math.max(-3.0, Math.min(8.0,
                                (y - origin.getBlockY()) * 0.45));
                        case CAVE_SYSTEMS -> {
                            // Prefer sheltered entrances and cliff-side approaches over
                            // isolated flat points when scouting for cave systems.
                            int coverY = Math.min(bot.getWorld().getMaxHeight() - 1, y + 3);
                            Material cover = bot.getWorld().getBlockAt(x, coverY, z).getType();
                            if (cover.isSolid()) score -= 1.2;
                            else score += 0.4;
                        }
                        case RESOURCE_EDGES -> {
                            // Edge routes stay near varied terrain where trees, stone
                            // outcrops and exposed resource faces are more likely.
                            score -= Math.min(2.0, Math.abs(y - origin.getBlockY()) * 0.12);
                        }
                    }
                }
                int[][] sides = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
                for (int[] side : sides) {
                    int nx = x + side[0];
                    int nz = z + side[1];
                    if (!bot.getWorld().isChunkLoaded(nx >> 4, nz >> 4)) {
                        score += 2.0;
                        continue;
                    }
                    int neighborY = bot.getWorld().getHighestBlockYAt(nx, nz);
                    score += Math.min(6, Math.abs(neighborY - groundY)) * 0.45;
                    Material neighbor = bot.getWorld().getBlockAt(nx, neighborY, nz).getType();
                    if (neighbor == Material.WATER || neighbor == Material.LAVA
                            || neighbor == Material.CACTUS || neighbor == Material.MAGMA_BLOCK
                            || neighbor == Material.POWDER_SNOW) score += 3.5;
                }
                score += ThreadLocalRandom.current().nextDouble(0.0, 1.25);
                if (score < bestCandidateScore) {
                    bestCandidateScore = score;
                    exploreTarget = candidate;
                }
            }
            if (exploreTarget == null) {
                exploreTarget = findFallbackExplorationTarget(bot, origin, radius);
            }
            if (exploreTarget == null) {
                // Keep EXPLORE active and retry shortly instead of idling after
                // one unlucky batch of random waypoint candidates.
                explorationRequested = true;
                nextExploreSearchTick = tickCounter + 40;
                navigator.stop();
                state = "Нет безопасной точки в текущих загруженных чанках; повторяю поиск";
                decisionReason = "Случайные и резервные точки не подошли; повторю поиск без загрузки новых чанков.";
                decisionConfidence = 0.60;
                return;
            }
            nextExploreSearchTick = tickCounter + 40;
            explorationRequested = false;
        }
        state = "Ищу ресурсы и исследую окрестности";
        double travelDistance = bot.getLocation().distance(exploreTarget);
        boolean conserveFood = activeBehaviorVariant != null
                && (activeBehaviorVariant.riskStyle() == BehaviorVariantEngine.RiskStyle.FOOD_CONSERVING
                    || activeBehaviorVariant.riskStyle() == BehaviorVariantEngine.RiskStyle.CAUTIOUS
                    || activeBehaviorVariant.riskStyle() == BehaviorVariantEngine.RiskStyle.HEALTH_FIRST);
        boolean canSprint = travelDistance > 9.0 && bot.getFoodLevel() >= (conserveFood ? 17 : 14)
                && bot.getHealth() >= bot.getMaxHealth() * (conserveFood ? 0.78 : 0.65);
        if (!navigator.moveTo(exploreTarget, canSprint)) {
            rememberFailedRoute(exploreTarget);
            exploreTarget = null;
            explorationRequested = true;
            manualOrderActive = persistentResourceSearchOrder || shelterBuildOrderActive;
            nextExploreSearchTick = tickCounter + 20;
            navigator.stop();
            state = "Маршрут не найден; выбираю другую точку разведки";
            decisionReason = "Не удалось построить безопасный маршрут к точке; запомнил её и проверю другое направление.";
            decisionConfidence = 0.60;
        }
    }

    private Location findFallbackExplorationTarget(Player bot, Location origin, int radius) {
        int[][] offsets = {
                {8, 0}, {-8, 0}, {0, 8}, {0, -8},
                {8, 6}, {-8, 6}, {8, -6}, {-8, -6},
                {12, 0}, {-12, 0}, {0, 12}, {0, -12},
                {6, 10}, {-6, 10}, {6, -10}, {-6, -10},
                {4, 0}, {-4, 0}, {0, 4}, {0, -4}
        };
        World world = bot.getWorld();
        int maxDistance = Math.max(6, Math.min(16, radius + 2));
        int rotation = Math.floorMod(tickCounter / 40, offsets.length);
        Location best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (int attempt = 0; attempt < offsets.length; attempt++) {
            int[] offset = offsets[(attempt + rotation) % offsets.length];
            int x = origin.getBlockX() + offset[0];
            int z = origin.getBlockZ() + offset[1];
            if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
            int groundY = world.getHighestBlockYAt(x, z);
            while (groundY > world.getMinHeight() + 2) {
                String name = world.getBlockAt(x, groundY, z).getType().name();
                if (!name.endsWith("_LEAVES") && !name.endsWith("_LOG")
                        && !name.endsWith("_WOOD") && !name.endsWith("_STEM")
                        && !name.endsWith("_HYPHAE")) break;
                groundY--;
            }
            if (groundY <= world.getMinHeight() + 1) continue;
            Material support = world.getBlockAt(x, groundY, z).getType();
            if (support == Material.WATER || support == Material.LAVA
                    || support == Material.MAGMA_BLOCK || support == Material.CACTUS
                    || support == Material.POWDER_SNOW) continue;
            Location candidate = new Location(world, x + 0.5, groundY + 1, z + 0.5);
            double distance = Math.sqrt(candidate.distanceSquared(origin));
            if (distance < 3.5 || distance > maxDistance
                    || !navigator.canStandAt(candidate)
                    || isLearnedDanger(candidate) || isLearnedFailedRoute(candidate)) continue;
            double score = Math.abs(distance - Math.min(10.0, radius * 0.65))
                    + Math.abs(candidate.getBlockY() - origin.getBlockY()) * 1.2
                    + attempt * 0.01;
            if (activeBehaviorVariant != null) {
                if (activeBehaviorVariant.routeStyle() == BehaviorVariantEngine.RouteStyle.WIDE_SCOUT
                        || activeBehaviorVariant.routeStyle() == BehaviorVariantEngine.RouteStyle.UNSEEN_TERRITORY) {
                    score -= distance * 0.08;
                } else if (activeBehaviorVariant.routeStyle() == BehaviorVariantEngine.RouteStyle.SAFE_GROUND
                        || activeBehaviorVariant.routeStyle() == BehaviorVariantEngine.RouteStyle.KNOWN_CORRIDOR) {
                    score += Math.abs(candidate.getBlockY() - origin.getBlockY()) * 0.5;
                }
            }
            if (score < bestScore) {
                bestScore = score;
                best = candidate;
            }
        }
        return best;
    }

    void follow(Player player) {
        if (player == null) return;
        pausedByPlayer = false;
        shelterBuildOrderActive = false;
        persistentResourceSearchOrder = false;
        followTarget = player.getUniqueId();
        manualOrderActive = true;
        miningRequested = false;
        attackRequested = false;
        goal = GoalPlanner.Goal.FOLLOW;
        if (navigator != null) navigator.stop();
        // Confirmation is sent by the command/chat layer.
    }

    boolean requestEscape() {
        // A direct rescue request must interrupt a voluntary goal immediately.
        // Use the existing stone-mining executor as a safe fallback; it still
        // respects tool checks, block protection and the normal mining limits.
        return requestMining("stone");
    }

    boolean requestMining(String mode) {
        String value = mode == null ? "wood" : mode.toLowerCase(Locale.ROOT);
        if (!java.util.Set.of("wood", "stone", "coal", "iron", "redstone", "best").contains(value)) return false;
        survival.cancelRequestedPlanks();
        pausedByPlayer = false;
        shelterBuildOrderActive = false;
        persistentResourceSearchOrder = true;
        persistentResourceMode = value;
        nextPersistentResourceSearchTick = tickCounter;
        miningMode = value;
        manualWoodWideSearchRequired = value.equals("wood");
        manualWoodLastSearchWasWide = false;
        manualOrderActive = true;
        miningRequested = true;
        minedThisTask = 0;
        resetProspectingForNewOrder();
        miningTarget = null;
        clearMiningSearch();
        miningTicks = 0;
        followTarget = null;
        attackRequested = false;
        goal = GoalPlanner.Goal.MINE;
        nextSearchTick = 0;
        if (navigator != null) navigator.stop();
        // Confirmation is sent by the command/chat layer.
        return true;
    }

    boolean requestWoodAndPlanks() {
        if (!requestMining("wood")) return false;
        survival.beginRequestedPlanks();
        return true;
    }

    /** Queue a complete first-home task instead of failing when the inventory is empty. */
    boolean requestShelterBuild() {
        Player bot = plugin.controller() == null ? null : plugin.controller().bukkitPlayer();
        if (bot == null || !bot.isOnline()
                || !plugin.getConfig().getBoolean("building.enabled", true)) return false;
        HouseBuilder builder = plugin.houseBuilder();
        if (builder.isBuilding()) return true;
        if (builder.hasCompleted()) return builder.startProject(bot.getLocation());

        pausedByPlayer = false;
        survival.cancelRequestedPlanks();
        shelterBuildOrderActive = true;
        persistentResourceSearchOrder = false;
        manualOrderActive = true;
        miningRequested = false;
        miningTarget = null;
        miningTicks = 0;
        minedThisTask = 0;
        followTarget = null;
        attackRequested = false;
        explorationRequested = false;
        exploreTarget = null;
        goal = GoalPlanner.Goal.IDLE;
        nextBuildAttemptTick = 0;
        if (navigator != null) navigator.stop();
        state = "Подготавливаю материалы для первого дома";
        decisionReason = "Принят заказ на строительство: проверяю чертёж и собираю точный список ресурсов.";
        return true;
    }

    private GoalPlanner.Goal advanceShelterBuildOrder(Player bot) {
        HouseBuilder builder = plugin.houseBuilder();
        if (builder.hasCompleted()) {
            shelterBuildOrderActive = false;
            persistentResourceSearchOrder = false;
            manualOrderActive = false;
            return GoalPlanner.Goal.IDLE;
        }
        if (builder.isBuilding()) return GoalPlanner.Goal.IDLE;

        if (builder.canBuild(bot)) {
            if (tickCounter >= nextBuildAttemptTick) {
                nextBuildAttemptTick = tickCounter + 100;
                if (builder.start(bot.getLocation(), bot)) {
                    shelterBuildOrderActive = false;
                    persistentResourceSearchOrder = false;
                    manualOrderActive = false;
                    explorationRequested = false;
                    exploreTarget = null;
                    if (navigator != null) navigator.stop();
                    goal = GoalPlanner.Goal.IDLE;
                    state = "Строю собственное убежище";
                    updateAlgorithmPlan(GoalPlanner.Goal.IDLE, true);
                    decisionReason = "Все материалы для заказанного дома готовы; начинаю строительство по чертежу.";
                    decisionConfidence = 1.0;
                    plugin.getLogger().info("[IgrokAI] SHELTER_BUILD_ORDER_STARTED");
                    return null;
                }
                // Materials are ready, but no suitable flat footprint is loaded nearby.
                // Keep moving through safe waypoints and retry from each new position.
                explorationRequested = true;
                exploreTarget = null;
                state = "Материалы готовы; исследую местность в поисках ровной площадки";
                decisionReason = "Ресурсы собраны, но возле текущей точки нет безопасной площадки 9x9; ищу другую.";
                return GoalPlanner.Goal.EXPLORE;
            }
            return explorationRequested ? GoalPlanner.Goal.EXPLORE : GoalPlanner.Goal.IDLE;
        }

        Map<Material, Integer> missing = builder.missingMaterials(bot);
        int woodMissing = 0;
        int stoneMissing = 0;
        for (Map.Entry<Material, Integer> entry : missing.entrySet()) {
            Material material = entry.getKey();
            String name = material.name();
            int amount = entry.getValue();
            if (name.endsWith("_PLANKS")) {
                String logName = name.substring(0, name.length() - "_PLANKS".length()) + "_LOG";
                Material matchingLog = Material.matchMaterial(logName);
                int craftable = matchingLog == null ? 0 : countStack(bot, matchingLog) * 4;
                woodMissing += Math.max(0, amount - craftable);
            } else if (isBuildWoodMaterial(material)) {
                if (countAnyWoodInputs(bot) == 0) woodMissing += amount;
            } else if (material == Material.FURNACE) {
                stoneMissing += Math.max(0, 8 - countStack(bot, Material.COBBLESTONE));
            } else if (isBuildStoneMaterial(material)) {
                stoneMissing += amount;
            }
        }

        if (woodMissing > 0) return beginBuildResourceGathering("wood");
        if (stoneMissing > 0 && survivalToolTier(bot, "PICKAXE") >= 1) {
            return beginBuildResourceGathering("stone");
        }
        if (stoneMissing > 0 && countAnyWoodInputs(bot) == 0) {
            return beginBuildResourceGathering("wood");
        }

        // The normal survival queue crafts a table, tools and blueprint details
        // from the existing inventory. Keep the order alive while it catches up.
        miningRequested = false;
        miningTarget = null;
        explorationRequested = false;
        exploreTarget = null;
        manualOrderActive = true;
        if (navigator != null) navigator.stop();
        state = missing.isEmpty()
                ? "Материалы проверены; подбираю безопасную площадку для дома"
                : "Готовлю инструменты и детали для дома";
        return GoalPlanner.Goal.IDLE;
    }

    private GoalPlanner.Goal beginBuildResourceGathering(String mode) {
        if (!miningRequested || !mode.equals(miningMode)) {
            miningMode = mode;
            miningRequested = true;
            miningTarget = null;
            miningTicks = 0;
            minedThisTask = 0;
            miningTargetProspecting = false;
            resetProspectingForNewOrder();
            nextSearchTick = tickCounter;
        }
        persistentResourceSearchOrder = true;
        persistentResourceMode = mode;
        nextPersistentResourceSearchTick = tickCounter;
        manualWoodWideSearchRequired = mode.equals("wood");
        manualWoodLastSearchWasWide = false;
        explorationRequested = false;
        exploreTarget = null;
        manualOrderActive = true;
        goal = GoalPlanner.Goal.MINE;
        return GoalPlanner.Goal.MINE;
    }

    private boolean tryResumePersistentResourceSearch(Player bot) {
        if (!persistentResourceSearchOrder || miningRequested) return false;
        boolean woodSearch = "wood".equals(persistentResourceMode);
        // Scan only when a waypoint is reached, not every second while travelling.
        // This keeps persistent gathering from turning into a large main-thread
        // perception scan that competes with Paper's tick loop.
        if (exploreTarget != null && bot.getLocation().distanceSquared(exploreTarget) > 2.25) {
            return false;
        }
        if (tickCounter < nextPersistentResourceSearchTick) return false;

        nextPersistentResourceSearchTick = tickCounter + 20;
        Block visibleResource;
        boolean prospectingRouteStarted = false;
        if (woodSearch) {
            manualWoodWideSearchRequired = true;
            visibleResource = findMiningTarget(bot);
            if (visibleResource == null) return false;
        } else {
            visibleResource = findMiningTarget(bot);
            if (visibleResource == null) {
                // Ore and stone are often hidden behind terrain. Start a bounded,
                // real tunnel only when the current position has a safe supported
                // rock face. If there is no such face, return to EXPLORE so a new
                // waypoint is selected; never latch MINE with an empty target.
                visibleResource = findProspectingTarget(bot);
                prospectingRouteStarted = visibleResource != null || prospectingActive;
                if (visibleResource == null && !prospectingRouteStarted) {
                    state = "Здесь нет доступной породы; выбираю другой участок";
                    decisionReason = "Не нашёл видимую жилу или безопасную стену для прохода; продолжаю разведку.";
                    return false;
                }
            }
        }

        miningMode = persistentResourceMode;
        miningTarget = visibleResource;
        miningTargetProspecting = prospectingRouteStarted && visibleResource != null;
        miningRequested = true;
        miningTicks = 0;
        manualOrderActive = true;
        explorationRequested = false;
        exploreTarget = null;
        nextSearchTick = tickCounter;
        goal = GoalPlanner.Goal.MINE;
        if (navigator != null) navigator.stop();
        state = visibleResource == null
                ? "Прибыл на новый участок; начинаю поиск ресурса"
                : "Нашёл нужный ресурс; подхожу для добычи";
        decisionReason = "Продолжаю незавершённый запрос на добычу в новом безопасном месте.";
        return true;
    }

    private int countStack(Player bot, Material material) {
        if (bot == null || material == null) return 0;
        int total = 0;
        for (ItemStack item : bot.getInventory().getStorageContents()) {
            if (item != null && item.getType() == material) total += item.getAmount();
        }
        return total;
    }

    private int countAnyWoodInputs(Player bot) {
        if (bot == null) return 0;
        int total = countStack(bot, Material.BAMBOO_BLOCK);
        for (ItemStack item : bot.getInventory().getStorageContents()) {
            if (item == null || item.getType().isAir()) continue;
            String name = item.getType().name();
            if (name.endsWith("_LOG") || name.endsWith("_WOOD") || name.endsWith("_STEM")
                    || name.endsWith("_HYPHAE") || name.endsWith("_PLANKS")) total += item.getAmount();
        }
        return total;
    }

    private boolean isBuildWoodMaterial(Material material) {
        String name = material.name();
        return name.endsWith("_LOG") || name.endsWith("_WOOD") || name.endsWith("_STEM")
                || name.endsWith("_HYPHAE") || name.endsWith("_PLANKS")
                || name.endsWith("_STAIRS") || name.endsWith("_SLAB")
                || name.endsWith("_FENCE") || name.endsWith("_FENCE_GATE")
                || name.endsWith("_DOOR") || name.endsWith("_TRAPDOOR")
                || name.endsWith("_BUTTON") || name.endsWith("_SIGN")
                || material == Material.STICK || material == Material.CRAFTING_TABLE
                || material == Material.CHEST || material == Material.BARREL;
    }

    private boolean isBuildStoneMaterial(Material material) {
        return material == Material.COBBLESTONE || material == Material.STONE
                || material == Material.STONE_BRICKS || material == Material.COBBLED_DEEPSLATE
                || material == Material.DEEPSLATE || material == Material.DEEPSLATE_BRICKS;
    }

    boolean attackNearest() {
        pausedByPlayer = false;
        shelterBuildOrderActive = false;
        persistentResourceSearchOrder = false;
        attackRequested = true;
        manualOrderActive = true;
        followTarget = null;
        miningRequested = false;
        threat = plugin.controller().bukkitPlayer() == null ? null : findNearestMonster(plugin.controller().bukkitPlayer(), 20);
        if (threat == null) {
            attackRequested = false;
            manualOrderActive = false;
            // Caller reports the missing target.
            return false;
        }
        goal = GoalPlanner.Goal.DEFEND;
        if (navigator != null) navigator.stop();
        // Caller reports the selected target.
        return true;
    }

    private Monster findNearestMonster(Player bot, double radius) {
        return bot.getNearbyEntities(radius, radius, radius).stream()
                .filter(entity -> entity instanceof Monster)
                .map(entity -> (Monster) entity)
                .filter(entity -> !entity.isDead())
                .min(Comparator.comparingDouble(entity -> entity.getLocation().distanceSquared(bot.getLocation())))
                .orElse(null);
    }

    void exploreNow() {
        pausedByPlayer = false;
        shelterBuildOrderActive = false;
        persistentResourceSearchOrder = false;
        manualOrderActive = true;
        explorationRequested = true;
        followTarget = null;
        miningRequested = false;
        attackRequested = false;
        exploreTarget = null;
        goal = GoalPlanner.Goal.EXPLORE;
        if (navigator != null) navigator.stop();
    }
    void resumeForCommand() {
        pausedByPlayer = false;
    }

    void pauseByPlayer() {
        stop();
        // The builder has its own repeating task and navigator; pausing only the
        // brain would leave construction running in the background.
        if (plugin.houseBuilder().isBuilding()) plugin.houseBuilder().cancel(false);
        pausedByPlayer = true;
        state = "Жду на месте";
    }

    void stop() {
        pausedByPlayer = false;
        manualOrderActive = false;
        shelterBuildOrderActive = false;
        persistentResourceSearchOrder = false;
        survival.cancelRequestedPlanks();
        manualWoodWideSearchRequired = false;
        manualWoodLastSearchWasWide = false;
        foodTarget = null;
        threat = null;
        followTarget = null;
        miningRequested = false;
        resetProspectingForNewOrder();
        attackRequested = false;
        explorationRequested = false;
        idleWanderTarget = null;
        idlePauseUntilTick = 0;
        miningTarget = null;
        clearMiningSearch();
        exploreTarget = null;
        defensivePlayerId = null;
        defensiveDestination = null;
        defensiveUntilTick = 0;
        if (navigator != null) navigator.stop();
        goal = GoalPlanner.Goal.IDLE;
        state = "Остановился";
        // Confirmation is sent by the command/chat layer.
    }


    String opinion(String message, UUID player) {
        return personality.opinion(message, memory.trust(player));
    }
    /**
     * Combat orientation is intentionally immediate: movement may strafe sideways,
     * but the head and torso must still point at the enemy before a melee attack.
     */
    private void faceCombatTarget(Player bot, Location target) {
        if (bot == null || target == null || target.getWorld() != bot.getWorld()) return;
        double dx = target.getX() - bot.getLocation().getX();
        double dy = target.getY() - (bot.getLocation().getY() + 1.6);
        double dz = target.getZ() - bot.getLocation().getZ();
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float pitch = (float) -Math.toDegrees(Math.atan2(dy, horizontal));
        pitch = Math.max(-75.0F, Math.min(75.0F, pitch));

        // Keep turning over multiple AI updates; the fake player's tick preserves
        // this orientation while its velocity moves independently (including strafing).
        rotateToward(bot, yaw, pitch, 24.0F, 14.0F);
    }

    private void face(Player bot, Location target) {
        if (bot == null || target == null || target.getWorld() != bot.getWorld()) return;
        double dx = target.getX() - bot.getLocation().getX();
        double dy = target.getY() - (bot.getLocation().getY() + 1.6);
        double dz = target.getZ() - bot.getLocation().getZ();
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float pitch = (float) -Math.toDegrees(Math.atan2(dy, horizontal));
        pitch = Math.max(-75.0F, Math.min(75.0F, pitch));
        rotateToward(bot, yaw, pitch, 18.0F, 12.0F);
    }

    private void rotateToward(Player bot, float targetYaw, float targetPitch,
                              float maxYawStep, float maxPitchStep) {
        float currentYaw = bot.getLocation().getYaw();
        float currentPitch = bot.getLocation().getPitch();
        float yawDelta = wrapDegrees(targetYaw - currentYaw);
        float pitchDelta = targetPitch - currentPitch;
        float yaw = currentYaw + Math.max(-maxYawStep, Math.min(maxYawStep, yawDelta));
        float pitch = currentPitch + Math.max(-maxPitchStep, Math.min(maxPitchStep, pitchDelta));
        bot.setRotation(yaw, pitch);
        org.bukkit.craftbukkit.entity.CraftPlayer craftPlayer =
                (org.bukkit.craftbukkit.entity.CraftPlayer) bot;
        craftPlayer.getHandle().setYHeadRot(yaw);
        // Body follows the head without instantaneous 180-degree snaps.
        craftPlayer.getHandle().setYBodyRot(currentYaw
                + Math.max(-maxYawStep * 0.65F, Math.min(maxYawStep * 0.65F, yawDelta)));
    }

    private float wrapDegrees(float degrees) {
        float wrapped = degrees % 360.0F;
        if (wrapped <= -180.0F) wrapped += 360.0F;
        if (wrapped > 180.0F) wrapped -= 360.0F;
        return wrapped;
    }


    /**
     * Replies only to the player who initiated the interaction. Autonomous work
     * never broadcasts progress, mining, building or combat-status messages.
     */
    private void replyToPlayer(Player recipient, String message) {
        if (recipient == null || !recipient.isOnline() || message == null || message.isBlank()) return;
        String botName = plugin.getConfig().getString("bot-name", "Igrok");
        if (botName == null || botName.isBlank()) botName = "Igrok";
        recipient.sendMessage("§6" + botName + "§7: §f" + message);
    }
}
