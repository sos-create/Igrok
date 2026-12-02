package ru.soscreate.igrok;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Converts a strategic intention into a checked sequence of small, deterministic
 * Minecraft algorithms. The language model may choose a compatible combo, but
 * this class validates it and the existing Paper executors perform every action.
 */
final class AlgorithmOrchestrator {
    enum Combo {
        AUTO,
        SAFE_EXPLORE,
        TREE_HARVEST,
        ORE_STAIRCASE,
        STONE_TUNNEL,
        SMART_RESOURCE_SEARCH,
        HOUSE_BUILD,
        HUNT_AND_COOK,
        NIGHT_REST,
        SURVIVAL_RECOVERY
    }

    enum Algorithm {
        OBSERVE_WORLD,
        ASSESS_SURVIVAL_NEEDS,
        SCORE_RESOURCE_VALUE,
        SELECT_VISIBLE_TREE_CLUSTER,
        SELECT_VISIBLE_ORE_BY_TOOL,
        SELECT_SAFE_FRONTIER,
        SELECT_SAFE_HOME_SITE,
        VALIDATE_BLUEPRINT_MATERIALS,
        SELECT_BLUEPRINT_VARIANT,
        CHECK_FOUNDATION,
        PLACE_FOUNDATION_BLOCKS,
        RAISE_WALLS_AND_SUPPORTS,
        INSTALL_DOORS_AND_WINDOWS,
        BUILD_ROOF,
        ADD_LIGHTING_AND_DECOR,
        VERIFY_STRUCTURE,
        PLAN_ASTAR_ROUTE,
        WALK_WITH_COLLISION_CHECKS,
        PREFER_SAFE_DETOUR,
        OPEN_NON_IRON_DOOR,
        BREAK_SAFE_NATURAL_OBSTACLE,
        REMEMBER_BLOCKED_ROUTE,
        RECOVER_AFTER_STUCK,
        JUMP_SINGLE_SAFE_GAP,
        REPLAN_AFTER_OBSTACLE,
        EQUIP_MATCHING_TOOL,
        BREAK_VISIBLE_BLOCK,
        DIG_SUPPORTED_STAIRCASE,
        DIG_LEVEL_PASSAGE,
        SEARCH_FOOD,
        APPROACH_TARGET,
        CONTROLLED_ATTACK,
        FIND_BED,
        SLEEP_AND_RECOVER,
        CRAFT_AVAILABLE_RECIPES,
        PLACE_BLUEPRINT_BLOCKS,
        RETREAT_FROM_THREAT,
        SHORT_SAFE_WANDER
    }

    record Plan(GoalPlanner.Goal goal, String resource, Combo combo,
                List<Algorithm> algorithms, boolean neuralComboAccepted,
                String explanation) {
        Plan {
            algorithms = List.copyOf(algorithms);
        }

        boolean contains(Algorithm algorithm) {
            return algorithms.contains(algorithm);
        }

        String compact() {
            return combo.name() + "[" + algorithms.stream()
                    .map(Enum::name)
                    .collect(java.util.stream.Collectors.joining(",")) + "]";
        }
    }

    private AlgorithmOrchestrator() { }

    static Plan compose(GoalPlanner.Goal goal, String resource, String requestedCombo,
                        boolean shelterOrder, boolean builderActive, boolean targetKnown) {
        GoalPlanner.Goal safeGoal = goal == null ? GoalPlanner.Goal.IDLE : goal;
        String mode = resource == null ? "NONE" : resource.toUpperCase(Locale.ROOT);
        Combo requested = parseCombo(requestedCombo);
        boolean housePlanAuthorized = shelterOrder || builderActive;
        boolean requestedIsCompatible = compatible(safeGoal, mode, requested)
                && (requested != Combo.HOUSE_BUILD || housePlanAuthorized);
        Combo selected = requestedIsCompatible ? requested : defaultCombo(safeGoal, mode);
        boolean accepted = requested == selected && requested != Combo.AUTO;
        List<Algorithm> steps = new ArrayList<>();

        if (selected == Combo.HOUSE_BUILD) {
            steps.add(Algorithm.OBSERVE_WORLD);
            steps.add(Algorithm.VALIDATE_BLUEPRINT_MATERIALS);
            steps.add(Algorithm.SELECT_BLUEPRINT_VARIANT);
            steps.add(Algorithm.CHECK_FOUNDATION);
            steps.add(Algorithm.SELECT_SAFE_HOME_SITE);
            steps.add(Algorithm.PLAN_ASTAR_ROUTE);
            steps.add(Algorithm.WALK_WITH_COLLISION_CHECKS);
            addObstacleRecovery(steps);
            steps.add(Algorithm.PLACE_FOUNDATION_BLOCKS);
            steps.add(Algorithm.RAISE_WALLS_AND_SUPPORTS);
            steps.add(Algorithm.INSTALL_DOORS_AND_WINDOWS);
            steps.add(Algorithm.BUILD_ROOF);
            steps.add(Algorithm.ADD_LIGHTING_AND_DECOR);
            steps.add(Algorithm.VERIFY_STRUCTURE);
            steps.add(Algorithm.PLACE_BLUEPRINT_BLOCKS);
            return new Plan(safeGoal, mode, Combo.HOUSE_BUILD, steps, accepted,
                    "проверить точный чертёж и материалы, выбрать безопасную площадку, подойти и строить блок за блоком");
        }

        if (builderActive) {
            steps.add(Algorithm.SELECT_SAFE_HOME_SITE);
            steps.add(Algorithm.VALIDATE_BLUEPRINT_MATERIALS);
            steps.add(Algorithm.SELECT_BLUEPRINT_VARIANT);
            steps.add(Algorithm.CHECK_FOUNDATION);
            steps.add(Algorithm.PLAN_ASTAR_ROUTE);
            steps.add(Algorithm.WALK_WITH_COLLISION_CHECKS);
            addObstacleRecovery(steps);
            steps.add(Algorithm.PLACE_BLUEPRINT_BLOCKS);
            return new Plan(safeGoal, mode, Combo.HOUSE_BUILD, steps, accepted,
                    "Продолжаю строительный исполнитель: проверить площадку, подойти и оплачивать каждый блок из инвентаря");
        }

        switch (safeGoal) {
            case FLEE -> {
                steps.add(Algorithm.OBSERVE_WORLD);
                steps.add(Algorithm.RETREAT_FROM_THREAT);
                steps.add(Algorithm.PLAN_ASTAR_ROUTE);
                steps.add(Algorithm.WALK_WITH_COLLISION_CHECKS);
                addObstacleRecovery(steps);
                steps.add(Algorithm.JUMP_SINGLE_SAFE_GAP);
                steps.add(Algorithm.REPLAN_AFTER_OBSTACLE);
            }
            case DEFEND -> {
                steps.add(Algorithm.OBSERVE_WORLD);
                steps.add(Algorithm.ASSESS_SURVIVAL_NEEDS);
                steps.add(Algorithm.EQUIP_MATCHING_TOOL);
                steps.add(Algorithm.APPROACH_TARGET);
                steps.add(Algorithm.CONTROLLED_ATTACK);
            }
            case FOLLOW -> {
                steps.add(Algorithm.OBSERVE_WORLD);
                steps.add(Algorithm.PLAN_ASTAR_ROUTE);
                steps.add(Algorithm.WALK_WITH_COLLISION_CHECKS);
                addObstacleRecovery(steps);
                steps.add(Algorithm.JUMP_SINGLE_SAFE_GAP);
                steps.add(Algorithm.REPLAN_AFTER_OBSTACLE);
            }
            case MINE -> {
                steps.add(Algorithm.OBSERVE_WORLD);
                steps.add(Algorithm.ASSESS_SURVIVAL_NEEDS);
                if ("WOOD".equals(mode)) {
                    steps.add(Algorithm.SCORE_RESOURCE_VALUE);
                    steps.add(Algorithm.SELECT_VISIBLE_TREE_CLUSTER);
                    steps.add(Algorithm.EQUIP_MATCHING_TOOL);
                    steps.add(Algorithm.PLAN_ASTAR_ROUTE);
                    steps.add(Algorithm.WALK_WITH_COLLISION_CHECKS);
                    addObstacleRecovery(steps);
                    steps.add(Algorithm.BREAK_VISIBLE_BLOCK);
                } else if ("STONE".equals(mode)) {
                    steps.add(Algorithm.SCORE_RESOURCE_VALUE);
                    steps.add(Algorithm.DIG_LEVEL_PASSAGE);
                    steps.add(Algorithm.EQUIP_MATCHING_TOOL);
                    steps.add(Algorithm.PLAN_ASTAR_ROUTE);
                    steps.add(Algorithm.WALK_WITH_COLLISION_CHECKS);
                    addObstacleRecovery(steps);
                    steps.add(Algorithm.BREAK_VISIBLE_BLOCK);
                } else if ("BEST".equals(mode)) {
                    steps.add(Algorithm.SCORE_RESOURCE_VALUE);
                    steps.add(Algorithm.SELECT_VISIBLE_TREE_CLUSTER);
                    steps.add(Algorithm.SELECT_VISIBLE_ORE_BY_TOOL);
                    if (!targetKnown) steps.add(Algorithm.DIG_SUPPORTED_STAIRCASE);
                    steps.add(Algorithm.EQUIP_MATCHING_TOOL);
                    steps.add(Algorithm.PLAN_ASTAR_ROUTE);
                    steps.add(Algorithm.WALK_WITH_COLLISION_CHECKS);
                    addObstacleRecovery(steps);
                    steps.add(Algorithm.JUMP_SINGLE_SAFE_GAP);
                    steps.add(Algorithm.BREAK_VISIBLE_BLOCK);
                } else {
                    steps.add(Algorithm.SCORE_RESOURCE_VALUE);
                    steps.add(Algorithm.SELECT_VISIBLE_ORE_BY_TOOL);
                    if (!targetKnown) steps.add(Algorithm.DIG_SUPPORTED_STAIRCASE);
                    steps.add(Algorithm.EQUIP_MATCHING_TOOL);
                    steps.add(Algorithm.PLAN_ASTAR_ROUTE);
                    steps.add(Algorithm.WALK_WITH_COLLISION_CHECKS);
                    addObstacleRecovery(steps);
                    steps.add(Algorithm.JUMP_SINGLE_SAFE_GAP);
                    steps.add(Algorithm.BREAK_VISIBLE_BLOCK);
                }
                steps.add(Algorithm.REPLAN_AFTER_OBSTACLE);
            }
            case EXPLORE -> {
                steps.add(Algorithm.OBSERVE_WORLD);
                steps.add(Algorithm.SELECT_SAFE_FRONTIER);
                steps.add(Algorithm.PLAN_ASTAR_ROUTE);
                steps.add(Algorithm.WALK_WITH_COLLISION_CHECKS);
                addObstacleRecovery(steps);
                steps.add(Algorithm.JUMP_SINGLE_SAFE_GAP);
                steps.add(Algorithm.REPLAN_AFTER_OBSTACLE);
                if (shelterOrder) {
                    steps.add(Algorithm.ASSESS_SURVIVAL_NEEDS);
                    steps.add(Algorithm.SCORE_RESOURCE_VALUE);
                }
            }
            case HUNT -> {
                steps.add(Algorithm.OBSERVE_WORLD);
                steps.add(Algorithm.SEARCH_FOOD);
                steps.add(Algorithm.PLAN_ASTAR_ROUTE);
                steps.add(Algorithm.APPROACH_TARGET);
                steps.add(Algorithm.EQUIP_MATCHING_TOOL);
                steps.add(Algorithm.CONTROLLED_ATTACK);
            }
            case SLEEP -> {
                steps.add(Algorithm.OBSERVE_WORLD);
                steps.add(Algorithm.FIND_BED);
                steps.add(Algorithm.PLAN_ASTAR_ROUTE);
                steps.add(Algorithm.WALK_WITH_COLLISION_CHECKS);
                addObstacleRecovery(steps);
                steps.add(Algorithm.SLEEP_AND_RECOVER);
            }
            case IDLE -> {
                steps.add(Algorithm.OBSERVE_WORLD);
                steps.add(Algorithm.ASSESS_SURVIVAL_NEEDS);
                steps.add(Algorithm.CRAFT_AVAILABLE_RECIPES);
                steps.add(Algorithm.SHORT_SAFE_WANDER);
            }
        }
        if (shelterOrder && safeGoal != GoalPlanner.Goal.FLEE
                && safeGoal != GoalPlanner.Goal.DEFEND) {
            steps.add(Algorithm.VALIDATE_BLUEPRINT_MATERIALS);
        }
        return new Plan(safeGoal, mode, selected, steps, accepted,
                explanationFor(safeGoal, mode, selected));
    }

    private static void addObstacleRecovery(List<Algorithm> steps) {
        // Mirrors the navigator's actual fallback order: try a safe detour,
        // interact with an ordinary door, then clear only whitelisted natural
        // terrain and re-plan while remembering failed cells.
        steps.add(Algorithm.PREFER_SAFE_DETOUR);
        steps.add(Algorithm.OPEN_NON_IRON_DOOR);
        steps.add(Algorithm.BREAK_SAFE_NATURAL_OBSTACLE);
        steps.add(Algorithm.REMEMBER_BLOCKED_ROUTE);
        steps.add(Algorithm.RECOVER_AFTER_STUCK);
    }

    static Combo parseCombo(String value) {
        if (value == null || value.isBlank()) return Combo.AUTO;
        try {
            return Combo.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return Combo.AUTO;
        }
    }

    private static Combo defaultCombo(GoalPlanner.Goal goal, String resource) {
        if (goal == GoalPlanner.Goal.MINE) {
            if ("WOOD".equals(resource)) return Combo.TREE_HARVEST;
            if ("STONE".equals(resource)) return Combo.STONE_TUNNEL;
            if ("BEST".equals(resource)) return Combo.SMART_RESOURCE_SEARCH;
            return Combo.ORE_STAIRCASE;
        }
        return switch (goal) {
            case EXPLORE, FOLLOW -> Combo.SAFE_EXPLORE;
            case HUNT -> Combo.HUNT_AND_COOK;
            case FLEE, DEFEND -> Combo.SURVIVAL_RECOVERY;
            case IDLE -> Combo.AUTO;
            case SLEEP -> Combo.NIGHT_REST;
            case MINE -> Combo.AUTO;
        };
    }

    private static boolean compatible(GoalPlanner.Goal goal, String resource, Combo combo) {
        return switch (combo) {
            case AUTO -> true;
            case SAFE_EXPLORE -> goal == GoalPlanner.Goal.EXPLORE || goal == GoalPlanner.Goal.FOLLOW;
            case TREE_HARVEST -> goal == GoalPlanner.Goal.MINE && "WOOD".equals(resource);
            case ORE_STAIRCASE -> goal == GoalPlanner.Goal.MINE
                    && ("IRON".equals(resource) || "COAL".equals(resource)
                        || "REDSTONE".equals(resource) || "BEST".equals(resource));
            case STONE_TUNNEL -> goal == GoalPlanner.Goal.MINE && "STONE".equals(resource);
            case SMART_RESOURCE_SEARCH -> goal == GoalPlanner.Goal.MINE && "BEST".equals(resource);
            case HOUSE_BUILD -> goal == GoalPlanner.Goal.IDLE || goal == GoalPlanner.Goal.EXPLORE
                    || goal == GoalPlanner.Goal.MINE;
            case HUNT_AND_COOK -> goal == GoalPlanner.Goal.HUNT;
            case NIGHT_REST -> goal == GoalPlanner.Goal.SLEEP;
            case SURVIVAL_RECOVERY -> goal == GoalPlanner.Goal.FLEE || goal == GoalPlanner.Goal.DEFEND;
        };
    }

    private static String explanationFor(GoalPlanner.Goal goal, String resource, Combo combo) {
        return switch (combo) {
            case TREE_HARVEST -> "оценить пользу деревьев, выбрать связанный ствол, подойти и рубить топором";
            case ORE_STAIRCASE -> "проверить кирку и видимые жилы, при необходимости копать поддерживаемой лестницей";
            case STONE_TUNNEL -> "проверить опору и прорезать короткий двухблочный проход на одном уровне";
            case SMART_RESOURCE_SEARCH -> "сравнить видимые деревья и руды по ценности, инструментам и запасам";
            case SAFE_EXPLORE -> "найти безопасную точку, построить A* маршрут, идти и перепланировать после препятствий";
            case HOUSE_BUILD -> "собрать точные материалы, подобрать ровную площадку и строить по проверенному чертежу";
            case HUNT_AND_COOK -> "найти пищу, безопасно приблизиться и добыть её";
            case NIGHT_REST -> "оценить ночь, найти кровать и восстановить здоровье и голод";
            case SURVIVAL_RECOVERY -> "оценить угрозу и выполнять безопасное отступление/защиту";
            case AUTO -> "алгоритмический план для цели " + goal + ", ресурс " + resource;
        };
    }

    static boolean selfTest() {
        Plan tree = compose(GoalPlanner.Goal.MINE, "WOOD", "TREE_HARVEST", false, false, false);
        Plan ore = compose(GoalPlanner.Goal.MINE, "IRON", "ORE_STAIRCASE", false, false, false);
        Plan oreTargetKnown = compose(GoalPlanner.Goal.MINE, "IRON", "ORE_STAIRCASE", false, false, true);
        Plan broadOre = compose(GoalPlanner.Goal.MINE, "BEST", "ORE_STAIRCASE", false, false, false);
        Plan stone = compose(GoalPlanner.Goal.MINE, "STONE", "STONE_TUNNEL", false, false, false);
        Plan smart = compose(GoalPlanner.Goal.MINE, "BEST", "SMART_RESOURCE_SEARCH", false, false, false);
        Plan explore = compose(GoalPlanner.Goal.EXPLORE, "NONE", "SAFE_EXPLORE", false, false, false);
        Plan invalid = compose(GoalPlanner.Goal.MINE, "WOOD", "ORE_STAIRCASE", false, false, false);
        Plan build = compose(GoalPlanner.Goal.IDLE, "NONE", "HOUSE_BUILD", true, true, false);
        Plan readyBuild = compose(GoalPlanner.Goal.IDLE, "NONE", "HOUSE_BUILD", true, false, false);
        Plan unsolicitedBuild = compose(GoalPlanner.Goal.EXPLORE, "NONE", "HOUSE_BUILD", false, false, false);
        Plan rest = compose(GoalPlanner.Goal.SLEEP, "NONE", "NIGHT_REST", false, false, false);
        Plan flee = compose(GoalPlanner.Goal.FLEE, "NONE", "TREE_HARVEST", false, false, false);
        return tree.combo() == Combo.TREE_HARVEST
                && tree.contains(Algorithm.SELECT_VISIBLE_TREE_CLUSTER)
                && tree.contains(Algorithm.EQUIP_MATCHING_TOOL)
                && ore.combo() == Combo.ORE_STAIRCASE
                && ore.contains(Algorithm.DIG_SUPPORTED_STAIRCASE)
                && !oreTargetKnown.contains(Algorithm.DIG_SUPPORTED_STAIRCASE)
                && oreTargetKnown.contains(Algorithm.SELECT_VISIBLE_ORE_BY_TOOL)
                && broadOre.combo() == Combo.ORE_STAIRCASE
                && broadOre.contains(Algorithm.SELECT_VISIBLE_ORE_BY_TOOL)
                && stone.combo() == Combo.STONE_TUNNEL
                && stone.contains(Algorithm.DIG_LEVEL_PASSAGE)
                && !stone.contains(Algorithm.DIG_SUPPORTED_STAIRCASE)
                && smart.contains(Algorithm.SELECT_VISIBLE_TREE_CLUSTER)
                && smart.contains(Algorithm.SELECT_VISIBLE_ORE_BY_TOOL)
                && explore.contains(Algorithm.PLAN_ASTAR_ROUTE)
                && explore.contains(Algorithm.JUMP_SINGLE_SAFE_GAP)
                && explore.contains(Algorithm.PREFER_SAFE_DETOUR)
                && explore.contains(Algorithm.OPEN_NON_IRON_DOOR)
                && explore.contains(Algorithm.BREAK_SAFE_NATURAL_OBSTACLE)
                && explore.contains(Algorithm.REMEMBER_BLOCKED_ROUTE)
                && explore.contains(Algorithm.RECOVER_AFTER_STUCK)
                && invalid.combo() == Combo.TREE_HARVEST && !invalid.neuralComboAccepted()
                && build.contains(Algorithm.SELECT_BLUEPRINT_VARIANT)
                && build.contains(Algorithm.PLACE_FOUNDATION_BLOCKS)
                && build.contains(Algorithm.RAISE_WALLS_AND_SUPPORTS)
                && build.contains(Algorithm.INSTALL_DOORS_AND_WINDOWS)
                && build.contains(Algorithm.BUILD_ROOF)
                && build.contains(Algorithm.ADD_LIGHTING_AND_DECOR)
                && build.contains(Algorithm.VERIFY_STRUCTURE)
                && build.contains(Algorithm.PLACE_BLUEPRINT_BLOCKS)
                && readyBuild.contains(Algorithm.PLACE_BLUEPRINT_BLOCKS)
                && unsolicitedBuild.combo() == Combo.SAFE_EXPLORE
                && !unsolicitedBuild.neuralComboAccepted()
                && rest.combo() == Combo.NIGHT_REST
                && rest.contains(Algorithm.FIND_BED)
                && rest.contains(Algorithm.SLEEP_AND_RECOVER)
                && flee.combo() == Combo.SURVIVAL_RECOVERY
                && flee.contains(Algorithm.RETREAT_FROM_THREAT)
                && parseCombo("not-a-real-algorithm") == Combo.AUTO;
    }
}
