package ru.soscreate.igrok;

import java.util.HashMap;
import java.util.Map;

/**
 * Multi-project survival planner.
 *
 * There is no mandatory linear progression. Each planning pass scores several
 * independent projects (equipment, food, shelter, fuel, iron, exploration) and
 * chooses the best currently useful one. Missing resources lower a project's
 * score or redirect it to exploration instead of pinning the agent to a dead end.
 *
 * Actual crafting, mining, building and movement remain in the controllers;
 * this class only chooses the next verified intention.
 */
final class AutonomousPlanner {
    /*
     * A compact novelty memory. Recently selected strategic phases receive a
     * temporary score penalty, so the agent does not grind the same activity
     * forever when several useful alternatives are available.
     */
    private final Map<String, Integer> phaseCooldowns = new HashMap<>();
    private String lastChosenPhase = "";

    record Snapshot(
            int foodLevel,
            boolean hasFood,
            boolean night,
            boolean bedAvailable,
            boolean huntReady,
            int logs,
            int planks,
            int cobblestone,
            int coal,
            int charcoal,
            int torches,
            int rawIron,
            int ironIngots,
            int pickaxeTier,
            int axeTier,
            boolean craftingTableAvailable,
            boolean furnaceAvailable,
            boolean shelterCompleted,
            boolean shelterReady,
            int buildingSkill,
            boolean watchtowerCompleted,
            boolean workshopCompleted,
            boolean woodSearchReady,
            boolean stoneSearchReady,
            boolean coalSearchReady,
            boolean ironSearchReady,
            double curiosity,
            double creativity,
            int developmentStage,
            String preferredBranch,
            boolean workshopUnlocked,
            int redstoneDust,
            boolean redstoneSearchReady,
            int pistons,
            int redstoneBlocks,
            boolean pistonLabUnlocked,
            boolean pistonLabCompleted,
            int shelterMissingPlanks,
            int shelterMissingCobblestone,
            int projectMissingCobblestone,
            int projectMissingPiston,
            int projectMissingRedstoneBlock,
            boolean projectReady) { }

    record Decision(GoalPlanner.Goal goal, String miningMode, double utility,
                    String phase, String reason) { }

    Decision choose(Snapshot s) {
        phaseCooldowns.replaceAll((phase, remaining) -> remaining - 1);
        phaseCooldowns.values().removeIf(remaining -> remaining <= 0);
        double curiosity = clamp(s.curiosity());
        double creativity = clamp(s.creativity());
        int stage = Math.max(0, Math.min(4, s.developmentStage()));
        double independentBias = stage >= 3 ? 0.08 + (stage - 3) * 0.05 : 0.0;
        double explorerBias = "exploration".equals(s.preferredBranch()) ? 0.06 : 0.0;
        double survivalBias = "survival".equals(s.preferredBranch()) ? 0.07 : 0.0;
        double craftBias = "craft".equals(s.preferredBranch()) ? 0.07 : 0.0;
        boolean socialFocus = "social".equals(s.preferredBranch());
        Decision best = decision(GoalPlanner.Goal.EXPLORE, "",
                Math.min(0.60, 0.20 + curiosity * 0.18 + independentBias * 0.65 + explorerBias * 0.5),
                stage >= 3 ? "INDEPENDENT_LIFE" : "DISCOVERY",
                stage >= 3
                        ? "Основы освоены. Я сам выбираю занятия: могу отправиться в путь, осмотреть окрестности или заняться новым делом."
                        : "Ищу новые места и возможности; дальнейший выбор зависит от того, что найду.");

        // Immediate survival is a hard constraint, not just another optional project.
        if (s.foodLevel() <= 8 && !s.hasFood() && s.huntReady()) {
            return remember(decision(GoalPlanner.Goal.HUNT, "", 1.0, "SURVIVAL",
                    "Еда стала срочной задачей: сначала найду пищу, а затем вернусь к другим проектам."));
        }
        if (s.foodLevel() <= 12 && !s.hasFood()) {
            Decision foodDecision = s.huntReady()
                    ? decision(GoalPlanner.Goal.HUNT, "", 0.91 + survivalBias * 0.5, "SURVIVAL",
                        "Голод: ищу животное, но не трачу последние силы на дальний поход.")
                    : decision(GoalPlanner.Goal.EXPLORE, "", 0.82, "SURVIVAL",
                        "Рядом пищи не нашлось недавно; меняю район поиска.");
            best = better(best, foodDecision);
        }
        if (s.night() && s.bedAvailable()) {
            best = better(best, decision(GoalPlanner.Goal.SLEEP, "", 0.97, "REST",
                    "Наступила ночь, рядом есть кровать: безопаснее восстановиться."));
        }

        int usableWood = s.logs() * 4 + s.planks();

        // Equipment is a project with a short dependency chain, not a fixed stage.
        // If the wooden pick is missing, wood is useful only until a real tool can be crafted.
        if (s.pickaxeTier() < 1) {
            if (usableWood < 10) {
                best = better(best, collect(s.woodSearchReady(), "wood", 0.92,
                        "BASIC_TOOLS", "Для первой кирки и рабочего места не хватает древесины.", true));
            } else {
                best = better(best, decision(GoalPlanner.Goal.IDLE, "", 0.84, "BASIC_TOOLS",
                        "Древесины уже достаточно: позволяю системе крафта изготовить верстак, палки и деревянные инструменты."));
            }
        } else if (s.pickaxeTier() < 3) {
            if (s.cobblestone() < 3) {
                best = better(best, collect(s.stoneSearchReady(), "stone", 0.86 + craftBias * 0.4,
                        "STONE_TOOLS", "Каменная кирка откроет больше рецептов и безопасную добычу руд.", false));
            } else if (s.cobblestone() < 8) {
                best = better(best, collect(s.stoneSearchReady(), "stone", 0.74 + craftBias,
                        "STONE_TOOLS", "Добираю камень для кирки, печи или другого полезного снаряжения.", false));
            } else if (s.cobblestone() < 12) {
                best = better(best, collect(s.stoneSearchReady(), "stone", 0.61,
                        "STONE_TOOLS", "Есть смысл сделать небольшой запас камня, но можно заняться и другими делами.", false));
            } else {
                best = better(best, decision(GoalPlanner.Goal.IDLE, "", 0.72, "STONE_TOOLS",
                        "Камня достаточно: крафтую улучшенные инструменты и не добываю лишнее."));
            }
        }

        // An axe is an independent quality-of-life upgrade. It need not wait for a house.
        if (s.axeTier() < 1 && usableWood < 14) {
            best = better(best, collect(s.woodSearchReady(), "wood", 0.57,
                    "WOODCUTTING", "Топор ускорит сбор древесины; пополню запас, если дерево доступно.", false));
        } else if (s.axeTier() < 3 && s.pickaxeTier() >= 1 && s.cobblestone() >= 3) {
            best = better(best, decision(GoalPlanner.Goal.IDLE, "", 0.49, "WOODCUTTING",
                    "Материалы для каменного топора уже есть: проверяю возможность его изготовить."));
        }

        // Fuel has two interchangeable routes: mine coal, or turn logs into charcoal.
        int fuel = s.coal() + s.charcoal();
        if (s.torches() < 12 && fuel < 4) {
            if (s.furnaceAvailable() && s.logs() > 0) {
                best = better(best, decision(GoalPlanner.Goal.IDLE, "", 0.68, "CHARCOAL",
                        "Уголь искать необязательно: использую печь и древесину, чтобы получать древесный уголь."));
            } else if (s.pickaxeTier() >= 1) {
                best = better(best, collect(s.coalSearchReady(), "coal", 0.63 + craftBias * 0.8,
                        "FUEL", "Нужен свет и топливо: проверяю уголь, если путь к нему сейчас доступен.", false));
            } else if (s.cobblestone() >= 8 && s.craftingTableAvailable()) {
                best = better(best, decision(GoalPlanner.Goal.IDLE, "", 0.57, "FURNACE",
                        "Сначала изготовлю печь из уже имеющегося камня; дальше можно получать древесный уголь."));
            }
        }

        // Iron is optional until the agent has a stone pick. No pointless digging without it.
        int iron = s.rawIron() + s.ironIngots();
        if (s.pickaxeTier() >= 3 && iron < 6) {
            best = better(best, collect(s.ironSearchReady(), "iron", 0.93 + craftBias * 0.3,
                    "IRON", "Железо — обязательная следующая ступень: ищу жилы в большем радиусе, не бросая полезные предметы.", false));
        }

        // Furnace is a utility project, not a requirement for every other action.
        if (!s.furnaceAvailable() && s.cobblestone() >= 8 && s.craftingTableAvailable()) {
            best = better(best, decision(GoalPlanner.Goal.IDLE, "", 0.59, "FURNACE",
                    "Материалы для печи собраны: создаю возможность готовить еду и получать древесный уголь."));
        }

        // A home is an attractive project when affordable, but never blocks exploration
        // or equipment development just because the builder has not completed it.
        if (!s.shelterCompleted()) {
            if (s.shelterReady()) {
                best = better(best, decision(GoalPlanner.Goal.IDLE, "", 0.98, "SHELTER_READY",
                        "Все материалы для убежища собраны. Перехожу к строительству."));
            } else if (s.shelterMissingPlanks() > 0) {
                best = better(best, collect(s.woodSearchReady(), "wood", 0.96,
                        "SHELTER_WOOD", "Дом — активный проект. Проверил план и собираю недостающую древесину: " + s.shelterMissingPlanks()
                                + " блоков древесины. Иду рубить деревья.", true));
            } else if (s.shelterMissingCobblestone() > 0 && s.pickaxeTier() >= 1) {
                best = better(best, collect(s.stoneSearchReady(), "stone", 0.95,
                        "SHELTER_STONE", "Дом — активный проект. Проверил план и собираю недостающий камень: " + s.shelterMissingCobblestone()
                                + " булыжника для основания. Иду добывать камень.", true));
            }
        }

        // Learned construction projects become new goals only after the shelter
        // and enough hands-on building experience. Each project competes with
        // upgrades, fuel and discovery instead of blocking them.
        // Construction branches are optional. A craft-oriented agent may choose
        // a workshop without first completing a watchtower; neither project
        // blocks exploration or the other development branches.
        if (s.shelterCompleted() && s.workshopUnlocked() && !s.workshopCompleted()) {
            if (usableWood < 24) {
                best = better(best, collect(s.woodSearchReady(), "wood", 0.64,
                        "WORKSHOP", "Я выбрал необязательный проект мастерской. Собираю материалы, но могу переключиться на другое занятие.", false));
            } else if (s.cobblestone() < 9) {
                best = better(best, collect(s.stoneSearchReady(), "stone", 0.62,
                        "WORKSHOP", "Для мастерской нужно каменное основание; поищу камень в доступной местности.", false));
            } else {
                best = better(best, decision(GoalPlanner.Goal.IDLE, "", 0.75, "WORKSHOP",
                        "Материалы для мастерской собраны. Можно оборудовать ещё одно полезное место."));
            }
        }
        if (s.shelterCompleted() && s.buildingSkill() >= 2 && !s.watchtowerCompleted()) {
            if (usableWood < 29) {
                best = better(best, collect(s.woodSearchReady(), "wood", 0.67,
                        "LOOKOUT", "Смотровая башня — ещё один необязательный проект. Постепенно собираю доски.", false));
            } else if (s.cobblestone() < 9) {
                best = better(best, collect(s.stoneSearchReady(), "stone", 0.65,
                        "LOOKOUT", "Для основания смотровой башни не хватает камня; сначала найду безопасный участок.", false));
            } else {
                best = better(best, decision(GoalPlanner.Goal.IDLE, "", 0.76, "LOOKOUT",
                        "Ресурсы для смотровой башни уже есть. Хочу построить точку обзора и потренировать высотную постройку."));
            }
        }
        if (s.pistonLabUnlocked() && !s.pistonLabCompleted()) {
            if (s.projectMissingCobblestone() > 0 && s.stoneSearchReady()
                    && s.pickaxeTier() >= 1) {
                best = better(best, collect(true, "stone", 0.90,
                        "PISTON_LAB_STONE", "Для стенда не хватает "
                                + s.projectMissingCobblestone() + " блоков булыжника.", false));
            }
            // The blueprint needs 16 cobblestone blocks; the piston recipe
            // additionally consumes four. Keep that dependency in the plan.
            if (s.projectMissingPiston() > 0 && s.cobblestone() < 20
                    && s.stoneSearchReady() && s.pickaxeTier() >= 1) {
                best = better(best, collect(true, "stone", 0.89,
                        "PISTON_RECIPE_STONE", "Собираю ещё камень для рецепта поршня.", false));
            }
            if (s.projectMissingPiston() > 0 && s.planks() < 3) {
                if (s.logs() > 0) {
                    best = better(best, decision(GoalPlanner.Goal.IDLE, "", 0.87, "PISTON_PLANKS",
                            "Древесина уже есть: перерабатываю её в доски для поршня."));
                } else {
                    best = better(best, collect(s.woodSearchReady(), "wood", 0.86,
                            "PISTON_WOOD", "Для поршня не хватает трёх досок; ищу дерево.", false));
                }
            }
            int redstoneNeeded = s.projectMissingPiston() > 0 ? 10 : 9;
            if (s.redstoneDust() < redstoneNeeded && s.pickaxeTier() >= 4) {
                best = better(best, collect(s.redstoneSearchReady(), "redstone", 0.88,
                        "REDSTONE", "Готовлю редстоун для поршня и блока питания.", false));
            }
            if (s.projectMissingPiston() > 0 && s.ironIngots() + s.rawIron() < 1
                    && s.pickaxeTier() >= 3) {
                best = better(best, collect(s.ironSearchReady(), "iron", 0.88,
                        "PISTON_IRON", "Для поршня нужно железо. Ищу железную руду.", false));
            } else if (s.projectMissingPiston() > 0) {
                best = better(best, decision(GoalPlanner.Goal.IDLE, "", 0.85, "PISTON_CRAFT",
                        "Проверяю ингредиенты и собираю поршень из своего инвентаря."));
            }
            if (s.projectMissingRedstoneBlock() > 0 && s.redstoneDust() >= redstoneNeeded) {
                best = better(best, decision(GoalPlanner.Goal.IDLE, "", 0.90, "REDSTONE_BLOCK",
                        "Поршень готов. Изготавливаю блок редстоуна для питания механизма."));
            }
            if (s.projectReady()) {
                best = better(best, decision(GoalPlanner.Goal.IDLE, "", 0.97, "PISTON_LAB_READY",
                        "Все детали готовы. Можно собрать и испытать поршневой механизм."));
            }
        }
        if (stage >= 4 && !s.night() && s.foodLevel() >= 14) {
            best = better(best, decision(GoalPlanner.Goal.IDLE, "",
                    Math.min(0.90, 0.58 + creativity * 0.18 + (socialFocus ? 0.08 : 0.0)),
                    "PERSONAL_TIME", "Мне не обязательно постоянно добывать ресурсы: иногда полезно осмотреться, передохнуть и пожить обычной жизнью."));
        }

        // A lack of a nearby resource must never become a permanent wait state.
        // The caller moves to a new area and cooldowns prevent immediate retry loops.
        return remember(best);
    }

    private Decision collect(boolean searchReady, String mode, double utility,
                             String phase, String reason, boolean fallbackToExplore) {
        if (searchReady) {
            return decision(GoalPlanner.Goal.MINE, mode, utility, phase, reason);
        }
        double exploreUtility = Math.min(0.62, utility * (fallbackToExplore ? 0.68 : 0.72));
        return decision(GoalPlanner.Goal.EXPLORE, "", exploreUtility, phase,
                "В доступном районе этого ресурса сейчас недостаточно; меняю местность. " + reason);
    }

    private Decision better(Decision current, Decision candidate) {
        return adjustedUtility(candidate) > adjustedUtility(current) ? candidate : current;
    }

    private double adjustedUtility(Decision decision) {
        int cooldown = phaseCooldowns.getOrDefault(decision.phase(), 0);
        // Maximum penalty is 0.16: novelty can change a close decision, never
        // override a genuinely urgent or substantially more useful task.
        return decision.utility() - Math.min(0.16, cooldown * 0.0032);
    }

    private Decision remember(Decision decision) {
        if (decision == null) return null;
        String phase = decision.phase();
        if (!lastChosenPhase.isBlank() && !lastChosenPhase.equals(phase)) {
            // Keep the previous activity out of the immediate next choice for
            // about 50 planning passes (normally ~50 seconds).
            phaseCooldowns.put(lastChosenPhase, 50);
        }
        lastChosenPhase = phase;
        return decision;
    }

    private Decision decision(GoalPlanner.Goal goal, String mode, double utility,
                              String phase, String reason) {
        return new Decision(goal, mode, utility, phase, reason);
    }

    private double clamp(double value) {
        if (!Double.isFinite(value)) return 0.5;
        return Math.max(0.0, Math.min(1.0, value));
    }
}
