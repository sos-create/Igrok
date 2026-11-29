package ru.soscreate.igrok;

import org.bukkit.configuration.file.YamlConfiguration;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Context-sensitive tactical policy head.
 *
 * The existing MLP selects a high-level survival goal. This second, very small
 * neural head ranks 512 executable behavior variants: 8 goals x 8 route tactics
 * x 8 risk policies. Each candidate is scored against the same live sensory
 * snapshot, hard-coded safety facts and the learned outcome of previous choices.
 *
 * It is deliberately small (512 x 48 weights) so inference is cheap on Paper's
 * main thread. Updates are online contextual-bandit gradients from real outcomes;
 * hard survival rules remain outside this policy and can never be overridden.
 */
final class BehaviorVariantEngine {
    static final int ROUTE_COUNT = 8;
    static final int RISK_COUNT = 8;
    static final int VARIANT_COUNT = GoalPlanner.Goal.values().length * ROUTE_COUNT * RISK_COUNT;
    static final int CONTEXT_FEATURES = 48;
    static final int FORMAT_MAGIC = 0x49425631; // IBV1
    private static final int FORMAT_VERSION = 2;
    private static final String STATE_KEY = "brain.behavior-policy.v2";
    private static final String LEGACY_STATE_KEY = "brain.behavior-policy.v1";
    // First 20 positions preserve the original feature ordering for lossless weight migration.
    private static final int[] SOURCE_FEATURES = {
            0, 2, 7, 8, 64, 65, 66, 67, 69, 71,
            75, 78, 79, 80, 224, 225, 86, 96, 252, 254,
            81, 82, 83, 84, 87, 88, 89, 90, 91, 92,
            93, 94, 95, 97, 98, 99, 101, 103, 105, 106,
            109, 114, 115, 116, 118, 119, 120, 255
    };

    enum RouteStyle {
        FASTEST_PATH,
        SAFE_GROUND,
        WIDE_SCOUT,
        CAVE_SYSTEMS,
        RESOURCE_EDGES,
        HIGH_GROUND,
        KNOWN_CORRIDOR,
        UNSEEN_TERRITORY
    }

    enum RiskStyle {
        CAUTIOUS,
        BALANCED,
        ADVENTUROUS,
        HEALTH_FIRST,
        FOOD_CONSERVING,
        TOOL_CONSERVING,
        NIGHT_SAFE,
        OPPORTUNISTIC
    }

    record Variant(int id, GoalPlanner.Goal goal, RouteStyle routeStyle, RiskStyle riskStyle) {
        String description() {
            return routeStyle.name().toLowerCase(java.util.Locale.ROOT)
                    + "/" + riskStyle.name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    record Selection(Variant variant, double score, double confidence) { }

    private final Variant[] variants = new Variant[VARIANT_COUNT];
    private final float[][] weights = new float[VARIANT_COUNT][CONTEXT_FEATURES];
    private final float[] bias = new float[VARIANT_COUNT];
    private final int[] trials = new int[VARIANT_COUNT];
    private final float[] rewardBaseline = new float[GoalPlanner.Goal.values().length];
    private int totalTrials;
    private int lastSelectedId = -1;
    private float[] lastSelectedContext;
    private boolean dirty;

    BehaviorVariantEngine() {
        RouteStyle[] routes = RouteStyle.values();
        RiskStyle[] risks = RiskStyle.values();
        int id = 0;
        for (GoalPlanner.Goal goal : GoalPlanner.Goal.values()) {
            for (RouteStyle route : routes) {
                for (RiskStyle risk : risks) {
                    variants[id] = new Variant(id, goal, route, risk);
                    id++;
                }
            }
        }
    }

    int variantCount() {
        return variants.length;
    }

    Selection select(double[] goalScores, double[] sensory, GoalPlanner.Goal currentGoal) {
        if (goalScores == null || goalScores.length != GoalPlanner.Goal.values().length
                || sensory == null || sensory.length != MiniBrainNetwork.INPUTS) return null;

        float[] context = context(sensory);
        Variant best = null;
        double bestScore = -Double.MAX_VALUE;
        double secondScore = -Double.MAX_VALUE;

        for (Variant candidate : variants) {
            double base = clamp(goalScores[candidate.goal().ordinal()], 0.0, 1.0);
            if (base <= 0.0) continue;

            double routeFit = routeFit(candidate, context, currentGoal);
            double riskFit = riskFit(candidate, context);
            double learned = sigmoid(dot(weights[candidate.id()], context) + bias[candidate.id()]);
            // Learned outcomes matter only after this exact tactic has been tried;
            // a never-tested variant must not beat a proven safe one by random bias.
            double learnedMaturity = Math.min(1.0, Math.sqrt(trials[candidate.id()] / 8.0));
            double learnedAdjustment = (learned - 0.5) * 0.18 * learnedMaturity;
            double exploration = Math.min(0.04,
                    Math.sqrt(Math.log(totalTrials + 2.0) / (trials[candidate.id()] + 1.0)) * 0.012);
            double synergy = synergyFit(candidate);
            double inertia = candidate.goal() == currentGoal ? 0.035 : 0.0;
            if (candidate.id() == lastSelectedId) inertia += 0.018;

            // The strategic goal remains dominant. A context-specific compatibility
            // score prevents absurd combinations such as night-safe mining routes
            // being preferred for fleeing, while learned outcomes refine close calls.
            double score = base * 0.72 + routeFit * 0.09 + riskFit * 0.09
                    + synergy * 0.10 + learnedAdjustment + exploration + inertia;
            if (score > bestScore) {
                secondScore = bestScore;
                bestScore = score;
                best = candidate;
            } else if (score > secondScore) {
                secondScore = score;
            }
        }

        if (best == null) {
            best = variants[index(GoalPlanner.Goal.IDLE, RouteStyle.SAFE_GROUND, RiskStyle.BALANCED)];
            bestScore = 0.0;
            secondScore = 0.0;
        }

        lastSelectedId = best.id();
        lastSelectedContext = context.clone();
        double confidence = clamp(bestScore * 0.74
                + Math.max(0.0, bestScore - Math.max(0.0, secondScore)) * 0.26, 0.0, 1.0);
        return new Selection(best, bestScore, confidence);
    }

    Selection selectForGoal(GoalPlanner.Goal goal, double[] sensory, GoalPlanner.Goal currentGoal) {
        if (goal == null) goal = GoalPlanner.Goal.IDLE;
        double[] scores = new double[GoalPlanner.Goal.values().length];
        scores[goal.ordinal()] = 1.0;
        return select(scores, sensory, currentGoal);
    }

    /**
     * Compatibility between the selected goal and the actual way of carrying it
     * out. This is intentionally separate from route/risk scoring so the policy
     * compares complete tactics, not just three unrelated labels.
     */
    private double synergyFit(Variant variant) {
        double route = switch (variant.goal()) {
            case FLEE -> switch (variant.routeStyle()) {
                case SAFE_GROUND, KNOWN_CORRIDOR, HIGH_GROUND -> 1.0;
                case FASTEST_PATH -> 0.78;
                default -> 0.30;
            };
            case DEFEND -> switch (variant.routeStyle()) {
                case FASTEST_PATH, SAFE_GROUND, RESOURCE_EDGES -> 0.90;
                case KNOWN_CORRIDOR -> 0.82;
                default -> 0.42;
            };
            case MINE -> switch (variant.routeStyle()) {
                case CAVE_SYSTEMS, RESOURCE_EDGES -> 1.0;
                case KNOWN_CORRIDOR, SAFE_GROUND -> 0.76;
                default -> 0.48;
            };
            case HUNT -> switch (variant.routeStyle()) {
                case FASTEST_PATH, WIDE_SCOUT, RESOURCE_EDGES -> 1.0;
                case HIGH_GROUND -> 0.82;
                default -> 0.46;
            };
            case SLEEP -> switch (variant.routeStyle()) {
                case KNOWN_CORRIDOR, SAFE_GROUND -> 1.0;
                case HIGH_GROUND -> 0.72;
                default -> 0.36;
            };
            case EXPLORE -> switch (variant.routeStyle()) {
                case WIDE_SCOUT, UNSEEN_TERRITORY, HIGH_GROUND -> 1.0;
                case RESOURCE_EDGES, CAVE_SYSTEMS -> 0.78;
                default -> 0.48;
            };
            case FOLLOW -> switch (variant.routeStyle()) {
                case FASTEST_PATH, KNOWN_CORRIDOR -> 1.0;
                case SAFE_GROUND, HIGH_GROUND -> 0.78;
                default -> 0.44;
            };
            case IDLE -> switch (variant.routeStyle()) {
                case SAFE_GROUND, KNOWN_CORRIDOR -> 1.0;
                case HIGH_GROUND -> 0.76;
                default -> 0.50;
            };
        };
        double risk = switch (variant.goal()) {
            case FLEE -> switch (variant.riskStyle()) {
                case HEALTH_FIRST, CAUTIOUS, NIGHT_SAFE -> 1.0;
                case BALANCED -> 0.65;
                default -> 0.28;
            };
            case DEFEND -> switch (variant.riskStyle()) {
                case HEALTH_FIRST, CAUTIOUS, BALANCED -> 0.92;
                case OPPORTUNISTIC -> 0.76;
                default -> 0.42;
            };
            case MINE -> switch (variant.riskStyle()) {
                case TOOL_CONSERVING, CAUTIOUS, FOOD_CONSERVING -> 1.0;
                case BALANCED, NIGHT_SAFE -> 0.78;
                default -> 0.48;
            };
            case HUNT -> switch (variant.riskStyle()) {
                case OPPORTUNISTIC, BALANCED, CAUTIOUS -> 1.0;
                case HEALTH_FIRST -> 0.82;
                default -> 0.50;
            };
            case SLEEP -> switch (variant.riskStyle()) {
                case NIGHT_SAFE, HEALTH_FIRST, CAUTIOUS -> 1.0;
                case BALANCED -> 0.72;
                default -> 0.38;
            };
            case EXPLORE -> switch (variant.riskStyle()) {
                case BALANCED, CAUTIOUS, OPPORTUNISTIC -> 1.0;
                case NIGHT_SAFE, HEALTH_FIRST -> 0.80;
                default -> 0.54;
            };
            case FOLLOW -> switch (variant.riskStyle()) {
                case BALANCED, CAUTIOUS, HEALTH_FIRST -> 1.0;
                case FOOD_CONSERVING -> 0.78;
                default -> 0.54;
            };
            case IDLE -> switch (variant.riskStyle()) {
                case BALANCED, FOOD_CONSERVING, NIGHT_SAFE -> 1.0;
                case CAUTIOUS -> 0.84;
                default -> 0.52;
            };
        };
        return route * 0.58 + risk * 0.42;
    }

    private double routeFit(Variant variant, float[] x, GoalPlanner.Goal currentGoal) {
        double health = x[0];
        double danger = x[1];
        double curiosity = x[3];
        double food = x[4];
        double inWater = x[7];
        double night = x[9];
        double hasFood = x[12];
        double light = x[18];
        double forestBiome = x[42];
        double plainsBiome = x[43];
        double oceanBiome = x[41];
        double taigaBiome = x[45];
        double mountainBiome = x[46];
        double nether = x[34];
        double nearbyAnimals = x[47];
        boolean mining = variant.goal() == GoalPlanner.Goal.MINE;
        boolean exploring = variant.goal() == GoalPlanner.Goal.EXPLORE;

        return switch (variant.routeStyle()) {
            case FASTEST_PATH -> 0.48 + (variant.goal() == GoalPlanner.Goal.FOLLOW ? 0.28 : 0.0)
                    + (variant.goal() == GoalPlanner.Goal.FLEE ? 0.18 : 0.0)
                    + (variant.goal() == GoalPlanner.Goal.HUNT ? nearbyAnimals * 0.10 : 0.0)
                    + (currentGoal == variant.goal() ? 0.06 : 0.0);
            case SAFE_GROUND -> clamp(0.22 + (1.0 - health) * 0.26 + danger * 0.24
                    + inWater * 0.10 + night * 0.06 + x[38] * 0.08
                    + x[39] * 0.12, 0.0, 1.0);
            case WIDE_SCOUT -> clamp(0.16 + curiosity * 0.32 + (exploring ? 0.20 : 0.0)
                    + (1.0 - danger) * 0.10 + health * 0.08 + food * 0.05
                    + (1.0 - x[11]) * 0.05
                    + (forestBiome + plainsBiome + taigaBiome) * 0.02, 0.0, 1.0);
            case CAVE_SYSTEMS -> clamp(0.18 + (mining ? 0.36 : 0.0)
                    + (exploring ? 0.14 : 0.0) + (1.0 - light) * 0.10
                    + x[21] * 0.06 + x[27] * 0.04 + mountainBiome * 0.08
                    + nether * 0.03 - x[35] * 0.24 - x[37] * 0.22, 0.0, 1.0);
            case RESOURCE_EDGES -> clamp(0.20 + (mining ? 0.30 : 0.0)
                    + (exploring ? 0.22 : 0.0) + hasFood * 0.05
                    + (1.0 - x[11]) * 0.08 + x[24] * 0.06
                    + x[21] * 0.04 + oceanBiome * 0.06, 0.0, 1.0);
            case HIGH_GROUND -> clamp(0.30 + (exploring ? 0.32 : 0.0)
                    + (1.0 - danger) * 0.14 + (1.0 - inWater) * 0.18
                    + mountainBiome * 0.10, 0.0, 1.0);
            case KNOWN_CORRIDOR -> clamp(0.36 + (currentGoal == variant.goal() ? 0.28 : 0.0)
                    + (1.0 - danger) * 0.20 + health * 0.16, 0.0, 1.0);
            case UNSEEN_TERRITORY -> clamp(0.14 + curiosity * 0.38
                    + (exploring ? 0.22 : 0.0) + food * 0.06 + health * 0.08
                    + (1.0 - x[11]) * 0.05 - danger * 0.12
                    - x[35] * 0.20, 0.0, 1.0);
        };
    }

    private double riskFit(Variant variant, float[] x) {
        double health = x[0];
        double danger = x[1];
        double food = x[4];
        double hasFood = x[12];
        double air = x[6];
        double inWater = x[7];
        double night = x[9];
        // Context index 11 is inventory occupancy, not a weapon flag.
        // Weapon, shield and tool facts have dedicated sensory inputs.
        double hasWeapon = Math.max(x[13], Math.min(x[31], x[32])); // sword or bow with arrows
        double hasShield = x[20];
        double hasPickaxe = x[21];
        double pickaxeTier = x[14];
        double axeTier = x[15];
        double torch = x[16];
        double armor = x[17];
        double inventoryPressure = x[11];
        double hasBlocks = x[24];
        double hasBed = x[25];
        double hasFurnace = x[27];
        double hasBucket = x[28];
        double hasArrows = x[32];
        double inNether = x[34];
        double inEnd = x[35];
        double skyLight = x[36];
        double belowLava = x[37];
        double lowAir = x[38];
        double emergency = x[39];
        double nearbyAnimals = x[47];

        return switch (variant.riskStyle()) {
            case CAUTIOUS -> clamp(0.22 + danger * 0.28 + (1.0 - health) * 0.22
                    + (1.0 - air) * inWater * 0.12 + lowAir * 0.10
                    + belowLava * 0.10 + emergency * 0.12, 0.0, 1.0);
            case BALANCED -> clamp(0.58 + hasShield * 0.04 - danger * 0.08
                    - emergency * 0.20, 0.0, 1.0);
            case ADVENTUROUS -> clamp(0.12 + health * 0.30 + hasWeapon * 0.16
                    + hasShield * 0.08 + armor * 0.12 + food * 0.12
                    + nearbyAnimals * 0.08 - danger * 0.16 - night * 0.06
                    - emergency * 0.20, 0.0, 1.0);
            case HEALTH_FIRST -> clamp(0.16 + (1.0 - health) * 0.48
                    + danger * 0.16 + inWater * (1.0 - air) * 0.10
                    + lowAir * 0.10 + emergency * 0.20, 0.0, 1.0);
            case FOOD_CONSERVING -> clamp(0.18 + (1.0 - food) * 0.48
                    + (1.0 - hasFood) * 0.16 + (1.0 - health) * 0.10
                    + inventoryPressure * 0.08, 0.0, 1.0);
            case TOOL_CONSERVING -> clamp(0.12 + (1.0 - pickaxeTier) * 0.24
                    + (1.0 - hasPickaxe) * 0.12 + (1.0 - axeTier) * 0.08
                    + (1.0 - torch) * 0.14 + (1.0 - armor) * 0.10
                    + inventoryPressure * 0.08
                    + (variant.goal() == GoalPlanner.Goal.MINE ? 0.14 : 0.0), 0.0, 1.0);
            case NIGHT_SAFE -> clamp(0.14 + night * 0.36 + (1.0 - torch) * 0.14
                    + danger * 0.12 + (1.0 - skyLight) * 0.10
                    + (inNether + inEnd) * 0.07, 0.0, 1.0);
            case OPPORTUNISTIC -> clamp(0.12 + (1.0 - danger) * 0.24
                    + health * 0.16 + food * 0.10 + curiosity(x) * 0.08
                    + (variant.goal() == GoalPlanner.Goal.HUNT ? nearbyAnimals * 0.14 : 0.0)
                    + hasBlocks * 0.06 + hasBed * 0.03
                    + hasFurnace * 0.03 + hasBucket * 0.04 + hasArrows * 0.02, 0.0, 1.0);
        };
    }

    private static double curiosity(float[] x) {
        return x[3];
    }

    void rewardLastDecision(double reward) {
        if (lastSelectedId < 0 || lastSelectedContext == null || !Double.isFinite(reward)) return;
        double bounded = clamp(reward, -1.0, 1.0);
        Variant selected = variants[lastSelectedId];
        int goalIndex = selected.goal().ordinal();
        float baseline = rewardBaseline[goalIndex];
        double advantage = bounded - baseline;
        rewardBaseline[goalIndex] = (float) clamp(baseline * 0.94 + bounded * 0.06, -1.0, 1.0);

        int id = lastSelectedId;
        double prediction = sigmoid(dot(weights[id], lastSelectedContext) + bias[id]);
        double direction = advantage >= 0.0 ? 1.0 - prediction : -prediction;
        double learningRate = 0.09 / Math.sqrt(1.0 + trials[id] / 16.0);
        double gradient = direction * clamp(Math.abs(advantage), 0.0, 1.0);
        bias[id] = (float) clamp(bias[id] + learningRate * gradient, -3.0, 3.0);
        for (int i = 0; i < CONTEXT_FEATURES; i++) {
            weights[id][i] = (float) clamp(weights[id][i]
                    + learningRate * gradient * lastSelectedContext[i], -2.0, 2.0);
        }
        trials[id] = Math.min(Integer.MAX_VALUE - 1, trials[id] + 1);
        totalTrials = Math.min(Integer.MAX_VALUE - 1, totalTrials + 1);
        dirty = true;
    }

    void saveState(YamlConfiguration state) {
        if (state == null || !dirty) return;
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(48_000);
            try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(bytes))) {
                out.writeInt(FORMAT_MAGIC);
                out.writeInt(FORMAT_VERSION);
                out.writeInt(VARIANT_COUNT);
                out.writeInt(CONTEXT_FEATURES);
                out.writeInt(totalTrials);
                for (int goal = 0; goal < rewardBaseline.length; goal++) out.writeFloat(rewardBaseline[goal]);
                for (int id = 0; id < VARIANT_COUNT; id++) {
                    out.writeFloat(bias[id]);
                    out.writeInt(trials[id]);
                    for (int i = 0; i < CONTEXT_FEATURES; i++) out.writeFloat(weights[id][i]);
                }
            }
            state.set(STATE_KEY, Base64.getEncoder().encodeToString(bytes.toByteArray()));
            dirty = false;
        } catch (IOException impossible) {
            throw new IllegalStateException("Unable to serialize behavior policy", impossible);
        }
    }

    void loadState(YamlConfiguration state) {
        loadState(state, true);
    }

    /**
     * The startup self-test feeds a synthetic v1 policy through the real loader.
     * Suppress the production migration log for that synthetic test payload.
     */
    private void loadState(YamlConfiguration state, boolean reportMigration) {
        if (state == null) return;
        String encoded = state.getString(STATE_KEY, "");
        boolean migratingLegacy = encoded.isBlank();
        if (migratingLegacy) encoded = state.getString(LEGACY_STATE_KEY, "");
        if (encoded.isBlank()) return;
        try (DataInputStream in = new DataInputStream(new GZIPInputStream(
                new ByteArrayInputStream(Base64.getDecoder().decode(encoded))))) {
            int magic = in.readInt();
            int storedVersion = in.readInt();
            int storedVariants = in.readInt();
            int storedFeatures = in.readInt();
            boolean supportedLegacy = storedVersion == 1 && storedFeatures == 20;
            boolean supportedCurrent = storedVersion == FORMAT_VERSION
                    && storedFeatures == CONTEXT_FEATURES;
            if (magic != FORMAT_MAGIC || storedVariants != VARIANT_COUNT
                    || (!supportedLegacy && !supportedCurrent)) {
                throw new IOException("unsupported behavior policy format v" + storedVersion
                        + " with " + storedFeatures + " features");
            }
            int restoredTrials = in.readInt();
            float[] newBaseline = new float[rewardBaseline.length];
            float[] newBias = new float[VARIANT_COUNT];
            int[] newTrials = new int[VARIANT_COUNT];
            float[][] newWeights = new float[VARIANT_COUNT][CONTEXT_FEATURES];
            for (int i = 0; i < newBaseline.length; i++) newBaseline[i] = finite(in.readFloat());
            for (int id = 0; id < VARIANT_COUNT; id++) {
                newBias[id] = finite(in.readFloat());
                newTrials[id] = Math.max(0, in.readInt());
                // v1 learned weights keep their original feature slots; new facts start neutral.
                for (int i = 0; i < storedFeatures; i++) newWeights[id][i] = finite(in.readFloat());
            }
            if (in.read() != -1) throw new IOException("trailing behavior policy data");
            System.arraycopy(newBaseline, 0, rewardBaseline, 0, rewardBaseline.length);
            System.arraycopy(newBias, 0, bias, 0, bias.length);
            System.arraycopy(newTrials, 0, trials, 0, trials.length);
            for (int id = 0; id < VARIANT_COUNT; id++)
                System.arraycopy(newWeights[id], 0, weights[id], 0, CONTEXT_FEATURES);
            totalTrials = Math.max(0, restoredTrials);
            dirty = storedVersion < FORMAT_VERSION; // Only migrated v1 data needs rewriting.
            if (migratingLegacy && reportMigration) {
                org.bukkit.Bukkit.getLogger().info("[IgrokAI] BEHAVIOR_POLICY_MIGRATED oldFeatures="
                        + storedFeatures + " newFeatures=" + CONTEXT_FEATURES
                        + "; learned tactical history preserved.");
            }
        } catch (Exception error) {
            org.bukkit.Bukkit.getLogger().warning("[IgrokAI] Не удалось загрузить тактическую память 512 вариантов: "
                    + error.getMessage() + ". Создаю новую политику; исходная запись в agent-state.yml сохранена.");
        }
    }

    static boolean selfTest() {
        BehaviorVariantEngine engine = new BehaviorVariantEngine();
        if (engine.variantCount() != 512) return false;
        Set<String> unique = new HashSet<>();
        for (Variant variant : engine.variants) {
            if (variant == null || !unique.add(variant.goal() + "/" + variant.routeStyle() + "/" + variant.riskStyle())) {
                return false;
            }
        }
        if (unique.size() != 512 || SOURCE_FEATURES.length != CONTEXT_FEATURES) return false;
        // The Paper 1.21.4 mountain biome names do not contain "mountain".
        // Guard the real names so the mountain feature cannot silently stay zero.
        if (!GoalPlanner.isMountainBiomeName("jagged_peaks")
                || !GoalPlanner.isMountainBiomeName("frozen_peaks")
                || !GoalPlanner.isMountainBiomeName("stony_peaks")
                || !GoalPlanner.isMountainBiomeName("windswept_hills")
                || !GoalPlanner.isMountainBiomeName("windswept_gravelly_hills")
                || !GoalPlanner.isMountainBiomeName("snowy_slopes")
                || GoalPlanner.isMountainBiomeName("plains")
                || GoalPlanner.isMountainBiomeName("ocean")) return false;
        for (int sourceFeature : SOURCE_FEATURES) {
            if (sourceFeature < 0 || sourceFeature >= MiniBrainNetwork.INPUTS) return false;
        }

        // A nearly full backpack must not be mistaken for a sword or pickaxe.
        double[] mappingProbe = new double[MiniBrainNetwork.INPUTS];
        mappingProbe[78] = 0.98;
        mappingProbe[80] = 0.0;
        mappingProbe[82] = 0.0;
        mappingProbe[224] = 0.0;
        float[] mapped = context(mappingProbe);
        if (Math.abs(mapped[11] - 0.98f) > 0.001f
                || mapped[13] != 0.0f || mapped[14] != 0.0f || mapped[21] != 0.0f) return false;

        // Biome vocabulary follows GoalPlanner's explicit 114..127 layout:
        // 114 ocean, 115 forest, 116 plains, 118 taiga, 119 swamp, 120 mountain.
        double[] biomeProbe = new double[MiniBrainNetwork.INPUTS];
        biomeProbe[114] = 1.0;
        biomeProbe[115] = 1.0;
        biomeProbe[116] = 1.0;
        biomeProbe[118] = 1.0;
        biomeProbe[119] = 1.0;
        biomeProbe[120] = 1.0;
        float[] biomeContext = context(biomeProbe);
        if (biomeContext[41] != 1.0f || biomeContext[42] != 1.0f
                || biomeContext[43] != 1.0f || biomeContext[44] != 1.0f
                || biomeContext[45] != 1.0f || biomeContext[46] != 1.0f) return false;

        Variant combatProbe = engine.variants[index(GoalPlanner.Goal.MINE,
                RouteStyle.FASTEST_PATH, RiskStyle.ADVENTUROUS)];
        double noWeaponRisk = engine.riskFit(combatProbe, mapped);
        mappingProbe[80] = 1.0;
        double armedRisk = engine.riskFit(combatProbe, context(mappingProbe));
        if (armedRisk <= noWeaponRisk) return false;

        // Stress situations prove that the policy reacts to the right facts:
        // danger/low health should select safe retreat; missing mining gear should
        // favor a tool-conserving mining plan rather than reckless exploration.
        double[] fleeFacts = new double[MiniBrainNetwork.INPUTS];
        fleeFacts[0] = 0.20; fleeFacts[2] = 0.90; fleeFacts[64] = 0.75;
        fleeFacts[66] = 1.0; fleeFacts[71] = 0.0; fleeFacts[79] = 1.0;
        fleeFacts[96] = 0.0; fleeFacts[252] = 0.2; fleeFacts[254] = 0.4;
        BehaviorVariantEngine.Selection flee = engine.selectForGoal(
                GoalPlanner.Goal.FLEE, fleeFacts, GoalPlanner.Goal.IDLE);
        if (flee == null || flee.variant().routeStyle() != RouteStyle.SAFE_GROUND
                || flee.variant().riskStyle() != RiskStyle.HEALTH_FIRST) return false;

        double[] mineFacts = new double[MiniBrainNetwork.INPUTS];
        mineFacts[0] = 0.95; mineFacts[64] = 0.90; mineFacts[66] = 1.0;
        mineFacts[69] = 1.0; mineFacts[79] = 1.0; mineFacts[87] = 1.0;
        mineFacts[252] = 0.2; // dim cave, but no hazard
        BehaviorVariantEngine.Selection mine = engine.selectForGoal(
                GoalPlanner.Goal.MINE, mineFacts, GoalPlanner.Goal.IDLE);
        if (mine == null
                || (mine.variant().routeStyle() != RouteStyle.CAVE_SYSTEMS
                    && mine.variant().routeStyle() != RouteStyle.RESOURCE_EDGES)
                || mine.variant().riskStyle() != RiskStyle.TOOL_CONSERVING) return false;

        // Complete tactics must make sense for the goal they serve:
        // fleeing prefers safe/health-first combinations; mining prefers cave
        // and resource-edge routes with tools conserved.
        double safeFlee = engine.synergyFit(engine.variants[index(GoalPlanner.Goal.FLEE,
                RouteStyle.SAFE_GROUND, RiskStyle.HEALTH_FIRST)]);
        double recklessFlee = engine.synergyFit(engine.variants[index(GoalPlanner.Goal.FLEE,
                RouteStyle.UNSEEN_TERRITORY, RiskStyle.ADVENTUROUS)]);
        double practicalMine = engine.synergyFit(engine.variants[index(GoalPlanner.Goal.MINE,
                RouteStyle.CAVE_SYSTEMS, RiskStyle.TOOL_CONSERVING)]);
        double recklessMine = engine.synergyFit(engine.variants[index(GoalPlanner.Goal.MINE,
                RouteStyle.FASTEST_PATH, RiskStyle.ADVENTUROUS)]);
        if (safeFlee <= recklessFlee || practicalMine <= recklessMine) return false;

        double[] scores = new double[GoalPlanner.Goal.values().length];
        scores[GoalPlanner.Goal.MINE.ordinal()] = 0.9;
        scores[GoalPlanner.Goal.EXPLORE.ordinal()] = 0.8;
        double[] sensory = new double[MiniBrainNetwork.INPUTS];
        sensory[0] = 0.95;
        sensory[7] = 0.9;
        sensory[8] = 0.8;
        sensory[64] = 0.9;
        sensory[82] = 1.0;
        sensory[86] = 1.0;
        sensory[96] = 1.0;
        BehaviorVariantEngine.Selection first = engine.select(scores, sensory, GoalPlanner.Goal.IDLE);
        if (first == null || first.variant() == null || first.variant().goal() == GoalPlanner.Goal.IDLE) return false;
        double before = sigmoid(dot(engine.weights[first.variant().id()], engine.lastSelectedContext)
                + engine.bias[first.variant().id()]);
        engine.rewardLastDecision(1.0);
        double after = sigmoid(dot(engine.weights[first.variant().id()], engine.lastSelectedContext)
                + engine.bias[first.variant().id()]);
        if (!(after > before) || engine.trials[first.variant().id()] != 1) return false;

        YamlConfiguration saved = new YamlConfiguration();
        engine.saveState(saved);
        BehaviorVariantEngine restored = new BehaviorVariantEngine();
        restored.loadState(saved);
        int id = first.variant().id();
        if (restored.trials[id] != 1
                || Math.abs(restored.bias[id] - engine.bias[id]) >= 0.000001f
                || restored.variantCount() != 512 || restored.dirty) return false;

        // Build a real v1 payload and confirm the previous 20 weights survive migration.
        try {
            YamlConfiguration legacy = new YamlConfiguration();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(bytes))) {
                out.writeInt(FORMAT_MAGIC);
                out.writeInt(1);
                out.writeInt(VARIANT_COUNT);
                out.writeInt(20);
                out.writeInt(7);
                for (int i = 0; i < GoalPlanner.Goal.values().length; i++) out.writeFloat(0.0f);
                for (int variant = 0; variant < VARIANT_COUNT; variant++) {
                    out.writeFloat(0.0f);
                    out.writeInt(variant == id ? 3 : 0);
                    for (int feature = 0; feature < 20; feature++)
                        out.writeFloat(variant == id && feature == 0 ? 0.75f : 0.0f);
                }
            }
            legacy.set(LEGACY_STATE_KEY, Base64.getEncoder().encodeToString(bytes.toByteArray()));
            BehaviorVariantEngine migrated = new BehaviorVariantEngine();
            migrated.loadState(legacy, false);
            return migrated.trials[id] == 3
                    && Math.abs(migrated.weights[id][0] - 0.75f) < 0.000001f
                    && migrated.weights[id][CONTEXT_FEATURES - 1] == 0.0f
                    && migrated.variantCount() == 512 && migrated.dirty;
        } catch (IOException error) {
            return false;
        }
    }

    private static int index(GoalPlanner.Goal goal, RouteStyle route, RiskStyle risk) {
        return (goal.ordinal() * ROUTE_COUNT + route.ordinal()) * RISK_COUNT + risk.ordinal();
    }

    private static float[] context(double[] sensory) {
        float[] result = new float[CONTEXT_FEATURES];
        for (int i = 0; i < CONTEXT_FEATURES; i++) {
            double value = sensory[SOURCE_FEATURES[i]];
            result[i] = (float) clamp(value, -1.0, 1.0);
        }
        return result;
    }

    private static float finite(float value) throws IOException {
        if (!Float.isFinite(value)) throw new IOException("non-finite policy weight");
        return (float) clamp(value, -3.0, 3.0);
    }

    private static float dot(float[] weights, float[] input) {
        float result = 0.0f;
        for (int i = 0; i < weights.length; i++) result += weights[i] * input[i];
        return result;
    }

    private static double sigmoid(double value) {
        value = clamp(value, -8.0, 8.0);
        return 1.0 / (1.0 + Math.exp(-value));
    }

    private static double clamp(double value, double min, double max) {
        if (!Double.isFinite(value)) return min;
        return Math.max(min, Math.min(max, value));
    }
}
