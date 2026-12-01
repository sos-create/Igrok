package ru.soscreate.igrok;

import org.bukkit.configuration.file.YamlConfiguration;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Random;
import java.util.zip.GZIPInputStream;

/**
 * Large local policy network for survival decisions.
 *
 * 256 inputs -> 512 neurons -> 128 neurons -> 8 goal scores.
 * Float32 weights occupy 793,120 bytes plus the 12-byte file header.
 * This is a decision policy, not a language model or a substitute for the
 * live Bukkit recipe/block/entity knowledge registry.
 */
final class MiniBrainNetwork {
    static final int INPUTS = 256, HIDDEN_1 = 512, HIDDEN_2 = 128;
    static final int OUTPUTS = GoalPlanner.Goal.values().length;
    static final int FORMAT_VERSION = 6;
    static final long EXPECTED_MODEL_BYTES = 793_132L;
    // The 0.9.67 migration preserved 321 real training samples. Let that
    // existing experience contribute immediately while the rule-based teacher
    // remains dominant and gradually increases neural influence as new outcomes arrive.
    private static final long TRAINING_WARMUP = 320;
    private static final float LEARNING_RATE = 0.00035f, MAX_WEIGHT = 3.0f;
    private final File modelFile;
    private final float[][] w1 = new float[HIDDEN_1][INPUTS];
    private final float[][] w2 = new float[HIDDEN_2][HIDDEN_1];
    private final float[][] w3 = new float[OUTPUTS][HIDDEN_2];
    private final float[] b1 = new float[HIDDEN_1], b2 = new float[HIDDEN_2], b3 = new float[OUTPUTS];
    private long samples;
    private boolean initialized;
    private boolean modelDirty;
    private long modelRevision;
    private boolean modelSaveInProgress;
    private long lastTrainingMillis;
    private long lastPredictionMillis;
    private double[] cachedInput;
    private double[] cachedPrediction;
    // Bounded experience replay: several recent real outcomes survive the
    // training throttle and server restarts without an unbounded memory queue.
    private static final int MAX_PENDING_REWARDS = 24;
    private static final String REPLAY_KEY = "brain.learning.replay.v1";
    private static final class ReplaySample {
        final float[] input;
        final float[] target;
        final double priority;
        ReplaySample(float[] input, float[] target, double priority) {
            this.input = input;
            this.target = target;
            this.priority = priority;
        }
    }
    private final ArrayDeque<ReplaySample> pendingRewards = new ArrayDeque<>();

    MiniBrainNetwork(File modelFile) {
        this.modelFile = modelFile;
        // Defer expensive random initialization/loading until the single explicit
        // loadState call. The previous constructor + loadState path migrated twice.
    }

    private void initializeFreshWeights() {
        Random random = new Random(0x1A680068L);
        init(w1, random, (float) Math.sqrt(2.0 / INPUTS));
        init(w2, random, (float) Math.sqrt(2.0 / HIDDEN_1));
        init(w3, random, (float) Math.sqrt(2.0 / HIDDEN_2));
        initialized = true;
        modelDirty = true;
        modelRevision++;
        cachedPrediction = null;
    }

    private static void init(float[][] weights, Random random, float scale) {
        for (float[] row : weights) for (int i = 0; i < row.length; i++)
            row[i] = (random.nextFloat() * 2f - 1f) * scale;
    }

    boolean isTrained() { return samples >= TRAINING_WARMUP; }
    long samples() { return samples; }
    double influence() {
        return isTrained() ? Math.min(0.18, 0.025 + (samples - TRAINING_WARMUP) / 8000.0 * 0.155) : 0.0;
    }

    synchronized double[] predict(double[] input) {
        if (!initialized || input == null || input.length != INPUTS) return new double[OUTPUTS];
        long now = System.currentTimeMillis();
        // Invalid sensory values must never enter the persistent policy network.
        double[] safeInput = input.clone();
        for (int i = 0; i < safeInput.length; i++) {
            if (!Double.isFinite(safeInput[i])) safeInput[i] = 0.0;
        }
        // Rules handle immediate danger. A slightly stale learned preference is
        // enough between deliberation intervals and avoids millions of multiplies/sec.
        if (cachedPrediction != null && cachedInput != null
                && Arrays.equals(cachedInput, safeInput)
                && now - lastPredictionMillis < 3_000L) {
            return cachedPrediction.clone();
        }
        float[] x = normalize(safeInput), a = activate(w1, b1, x), b = activate(w2, b2, a);
        double[] output = new double[OUTPUTS];
        for (int o = 0; o < OUTPUTS; o++) output[o] = sigmoid(dot(w3[o], b) + b3[o]);
        cachedInput = safeInput;
        cachedPrediction = output;
        lastPredictionMillis = now;
        return output.clone();
    }

    /** Online learning follows safe planner targets; hard survival rules stay outside the network. */
    synchronized void learn(double[] input, double[] target) {
        if (!initialized || !validVector(input, INPUTS) || !validVector(target, OUTPUTS)) return;
        long now = System.currentTimeMillis();
        // Full back-propagation over the 30 MB network is intentionally throttled.
        // At most one sample is trained per interval; queued real outcomes have
        // priority over generic teacher snapshots.
        if (now - lastTrainingMillis < 15_000L) return;
        lastTrainingMillis = now;

        ReplaySample reward = pollHighestPriorityReward(pendingRewards);
        if (reward != null) {
            trainSample(toDouble(reward.input), toDouble(reward.target));
        } else {
            trainSample(input, target);
        }
    }

    private void trainSample(double[] input, double[] target) {
        float[] x = normalize(input), a = activate(w1, b1, x), b = activate(w2, b2, a);
        float[] output = new float[OUTPUTS], d3 = new float[OUTPUTS];
        float[] d2 = new float[HIDDEN_2], d1 = new float[HIDDEN_1];
        for (int o = 0; o < OUTPUTS; o++) {
            output[o] = (float) sigmoid(dot(w3[o], b) + b3[o]);
            float t = (float) clamp(target[o], 0, 1);
            d3[o] = (output[o] - t) * output[o] * (1f - output[o]);
        }
        for (int j = 0; j < HIDDEN_2; j++) {
            float sum = 0;
            for (int o = 0; o < OUTPUTS; o++) sum += d3[o] * w3[o][j];
            d2[j] = sum * (1f - b[j] * b[j]);
        }
        for (int j = 0; j < HIDDEN_1; j++) {
            float sum = 0;
            for (int k = 0; k < HIDDEN_2; k++) sum += d2[k] * w2[k][j];
            d1[j] = sum * (1f - a[j] * a[j]);
        }
        for (int o = 0; o < OUTPUTS; o++) {
            for (int j = 0; j < HIDDEN_2; j++)
                w3[o][j] = bound(w3[o][j] - LEARNING_RATE * d3[o] * b[j]);
            b3[o] = bound(b3[o] - LEARNING_RATE * d3[o]);
        }
        for (int k = 0; k < HIDDEN_2; k++) {
            float delta = LEARNING_RATE * d2[k];
            for (int j = 0; j < HIDDEN_1; j++)
                w2[k][j] = bound(w2[k][j] - delta * a[j]);
            b2[k] = bound(b2[k] - delta);
        }
        for (int j = 0; j < HIDDEN_1; j++) {
            float delta = LEARNING_RATE * d1[j];
            for (int i = 0; i < INPUTS; i++)
                w1[j][i] = bound(w1[j][i] - delta * x[i]);
            b1[j] = bound(b1[j] - delta);
        }
        samples++;
        modelDirty = true;
        modelRevision++;
        cachedPrediction = null;
    }

    synchronized void learnFromReward(double[] input, int action, double reward) {
        if (!initialized || !validVector(input, INPUTS)
                || action < 0 || action >= OUTPUTS || !Double.isFinite(reward)) return;
        double[] safeInput = input.clone();
        for (int i = 0; i < safeInput.length; i++)
            if (!Double.isFinite(safeInput[i])) safeInput[i] = 0.0;
        double[] current = predict(safeInput);
        double[] target = current.clone();
        double boundedReward = clamp(reward, -1.0, 1.0);
        target[action] = clamp(current[action] + boundedReward * 0.30, 0.0, 1.0);
        if (Math.abs(boundedReward) >= 0.01)
            enqueueReward(pendingRewards, safeInput, target, Math.abs(boundedReward));
    }

    private static void enqueueReward(ArrayDeque<ReplaySample> queue, double[] input, double[] target, double priority) {
        if (!validVector(input, INPUTS) || !validVector(target, OUTPUTS)) return;
        float[] compactInput = new float[INPUTS];
        float[] compactTarget = new float[OUTPUTS];
        for (int i = 0; i < INPUTS; i++)
            compactInput[i] = (float) clamp(input[i], -1.0, 1.0);
        for (int i = 0; i < OUTPUTS; i++)
            compactTarget[i] = (float) clamp(target[i], 0.0, 1.0);

        // Merge repeated states instead of spending replay slots on duplicates.
        for (ReplaySample sample : queue) {
            if (!Arrays.equals(sample.input, compactInput)) continue;
            float[] mergedTarget = new float[OUTPUTS];
            for (int i = 0; i < OUTPUTS; i++)
                mergedTarget[i] = (sample.target[i] + compactTarget[i]) * 0.5f;
            ReplaySample merged = new ReplaySample(sample.input, mergedTarget,
                    Math.max(sample.priority, clamp(priority, 0.0, 1.0)));
            replaceReplaySample(queue, sample, merged);
            return;
        }

        ReplaySample added = new ReplaySample(compactInput, compactTarget, clamp(priority, 0.0, 1.0));
        if (queue.size() < MAX_PENDING_REWARDS) {
            queue.addLast(added);
            return;
        }

        ReplaySample weakest = null;
        for (ReplaySample sample : queue)
            if (weakest == null || sample.priority < weakest.priority) weakest = sample;
        if (weakest != null && added.priority > weakest.priority) {
            queue.remove(weakest);
            queue.addLast(added);
        }
    }

    private static void replaceReplaySample(ArrayDeque<ReplaySample> queue, ReplaySample oldSample, ReplaySample replacement) {
        ArrayDeque<ReplaySample> rebuilt = new ArrayDeque<>(queue.size());
        for (ReplaySample sample : queue)
            rebuilt.addLast(sample == oldSample ? replacement : sample);
        queue.clear();
        queue.addAll(rebuilt);
    }

    private static ReplaySample pollHighestPriorityReward(ArrayDeque<ReplaySample> queue) {
        ReplaySample best = null;
        for (ReplaySample sample : queue)
            if (best == null || sample.priority > best.priority) best = sample;
        if (best != null) queue.remove(best);
        return best;
    }

    private static void restoreReplay(ArrayDeque<ReplaySample> queue, YamlConfiguration state) {
        queue.clear();
        if (state == null) return;
        List<?> rows = state.getList(REPLAY_KEY);
        if (rows == null) return;
        int restored = 0;
        for (Object row : rows) {
            if (!(row instanceof List<?> values) || values.size() != 1 + INPUTS + OUTPUTS) continue;
            double priority = number(values.get(0), Double.NaN);
            if (!Double.isFinite(priority)) continue;
            double[] input = new double[INPUTS];
            double[] target = new double[OUTPUTS];
            boolean valid = true;
            for (int i = 0; i < INPUTS; i++) {
                input[i] = number(values.get(i + 1), Double.NaN);
                if (!Double.isFinite(input[i])) { valid = false; break; }
            }
            if (!valid) continue;
            for (int i = 0; i < OUTPUTS; i++) {
                target[i] = number(values.get(1 + INPUTS + i), Double.NaN);
                if (!Double.isFinite(target[i])) { valid = false; break; }
            }
            if (!valid) continue;
            enqueueReward(queue, input, target, priority);
            restored++;
            if (restored >= MAX_PENDING_REWARDS) break;
        }
    }

    private static void persistReplay(ArrayDeque<ReplaySample> queue, YamlConfiguration state) {
        if (state == null) return;
        if (queue.isEmpty()) {
            state.set(REPLAY_KEY, null);
            return;
        }
        List<List<Double>> rows = new ArrayList<>(queue.size());
        for (ReplaySample sample : queue) {
            List<Double> row = new ArrayList<>(1 + INPUTS + OUTPUTS);
            row.add(sample.priority);
            for (float value : sample.input) row.add((double) value);
            for (float value : sample.target) row.add((double) value);
            rows.add(row);
        }
        state.set(REPLAY_KEY, rows);
    }

    private static double number(Object value, double fallback) {
        return value instanceof Number n ? n.doubleValue() : fallback;
    }

    private static boolean validVector(double[] values, int expected) {
        if (values == null || values.length != expected) return false;
        for (double value : values) if (!Double.isFinite(value)) return false;
        return true;
    }

    private static double[] toDouble(float[] values) {
        double[] converted = new double[values.length];
        for (int i = 0; i < values.length; i++) converted[i] = values[i];
        return converted;
    }

    static boolean replayBufferSelfTest() {
        // Exercise the exact production queue and YAML serializer without
        // constructing the 30 MB neural weight arrays during plugin startup.
        ArrayDeque<ReplaySample> queue = new ArrayDeque<>();
        double[] target = new double[OUTPUTS];
        Arrays.fill(target, 0.5);
        for (int i = 0; i < MAX_PENDING_REWARDS; i++) {
            double[] input = new double[INPUTS];
            input[0] = i / 100.0;
            enqueueReward(queue, input, target, 0.05 + i / 100.0);
        }
        if (queue.size() != MAX_PENDING_REWARDS) return false;
        double[] priorityInput = new double[INPUTS];
        priorityInput[0] = 0.99;
        enqueueReward(queue, priorityInput, target, 1.0);
        if (queue.size() != MAX_PENDING_REWARDS) return false;
        enqueueReward(queue, priorityInput, target, 0.8);
        if (queue.size() != MAX_PENDING_REWARDS) return false;
        // A malformed experience is ignored instead of contaminating the model.
        double[] invalid = new double[INPUTS];
        invalid[3] = Double.NaN;
        enqueueReward(queue, invalid, target, 1.0);
        if (queue.size() != MAX_PENDING_REWARDS) return false;

        // The bounded replay set must survive the same YAML persistence path used
        // by agent-state.yml, without forcing a training pass during saving.
        YamlConfiguration persisted = new YamlConfiguration();
        persistReplay(queue, persisted);
        YamlConfiguration reloaded = new YamlConfiguration();
        try {
            reloaded.loadFromString(persisted.saveToString());
        } catch (org.bukkit.configuration.InvalidConfigurationException error) {
            return false;
        }
        ArrayDeque<ReplaySample> restored = new ArrayDeque<>();
        restoreReplay(restored, reloaded);
        if (restored.size() != MAX_PENDING_REWARDS) return false;

        ReplaySample strongest = pollHighestPriorityReward(restored);
        return strongest != null && strongest.priority == 1.0
                && strongest.input.length == INPUTS && strongest.target.length == OUTPUTS
                && restored.size() == MAX_PENDING_REWARDS - 1;
    }

    private static float[] normalize(double[] input) {
        float[] x = new float[INPUTS];
        if (input == null) return x;
        for (int i = 0; i < Math.min(INPUTS, input.length); i++)
            x[i] = Double.isFinite(input[i]) ? (float) clamp(input[i], -1, 1) : 0.0f;
        return x;
    }

    private static float[] activate(float[][] weights, float[] bias, float[] input) {
        float[] output = new float[weights.length];
        for (int n = 0; n < weights.length; n++)
            output[n] = (float) Math.tanh(dot(weights[n], input) + bias[n]);
        return output;
    }

    private static float dot(float[] a, float[] b) {
        float sum = 0;
        for (int i = 0; i < a.length; i++) sum += a[i] * b[i];
        return sum;
    }
    private static double sigmoid(double x) {
        x = clamp(x, -12, 12);
        return 1.0 / (1.0 + Math.exp(-x));
    }
    private static float bound(float value) { return (float) clamp(value, -MAX_WEIGHT, MAX_WEIGHT); }
    private static double clamp(double value, double min, double max) {
        if (!Double.isFinite(value)) return min;
        return Math.max(min, Math.min(max, value));
    }

    private record ModelSnapshot(long revision, long samples,
                                 float[][] w1, float[] b1,
                                 float[][] w2, float[] b2,
                                 float[][] w3, float[] b3) { }

    synchronized void saveState(YamlConfiguration state) {
        persistReplay(pendingRewards, state);
        if (modelFile == null || !initialized || (!modelDirty && modelFile.isFile())) return;
        scheduleModelSave();
    }

    /**
     * Copy the compact policy weights while holding the model lock, then perform
     * all filesystem work on the dedicated persistence thread. The live network
     * is never locked while a slow disk is writing.
     */
    private void scheduleModelSave() {
        if (modelSaveInProgress || !modelDirty || !initialized || modelFile == null) return;
        modelSaveInProgress = true;
        ModelSnapshot snapshot = new ModelSnapshot(modelRevision, samples,
                copy(w1), b1.clone(), copy(w2), b2.clone(), copy(w3), b3.clone());

        AsyncFileWriter.execute(() -> {
            boolean saved = writeModelToDisk(snapshot);
            synchronized (MiniBrainNetwork.this) {
                modelSaveInProgress = false;
                if (saved && modelRevision == snapshot.revision()) modelDirty = false;
                // Training may have updated the live network during the write.
                // Queue a fresh immutable snapshot after the older one completes.
                if (saved && modelDirty) scheduleModelSave();
            }
        });
    }

    private static float[][] copy(float[][] source) {
        float[][] result = new float[source.length][];
        for (int i = 0; i < source.length; i++) result[i] = source[i].clone();
        return result;
    }

    /**
     * One-time synchronous migration helper used only while loading legacy
     * on-disk formats at startup. Periodic saves always use scheduleModelSave().
     */
    private synchronized boolean writeModelToDisk() {
        ModelSnapshot snapshot = new ModelSnapshot(modelRevision, samples,
                copy(w1), b1.clone(), copy(w2), b2.clone(), copy(w3), b3.clone());
        boolean saved = writeModelToDisk(snapshot);
        if (saved && modelRevision == snapshot.revision()) modelDirty = false;
        return saved;
    }

    private boolean writeModelToDisk(ModelSnapshot snapshot) {
        File parent = modelFile.getParentFile();
        if (parent == null) return false;
        File temporary = new File(parent, modelFile.getName() + ".tmp");
        try {
            if (!parent.exists() && !parent.mkdirs()) return false;
            try (DataOutputStream out = new DataOutputStream(
                    new BufferedOutputStream(new FileOutputStream(temporary)))) {
                out.writeInt(FORMAT_VERSION);
                out.writeLong(snapshot.samples());
                write(out, snapshot.w1()); write(out, snapshot.b1());
                write(out, snapshot.w2()); write(out, snapshot.b2());
                write(out, snapshot.w3()); write(out, snapshot.b3());
            }
            if (temporary.length() != EXPECTED_MODEL_BYTES)
                throw new IOException("temporary neural model has unexpected size " + temporary.length());
            replaceFileWithWindowsFallback(temporary, modelFile);
            if (modelFile.length() != EXPECTED_MODEL_BYTES)
                throw new IOException("saved neural model size verification failed");
            return true;
        } catch (IOException error) {
            org.bukkit.Bukkit.getLogger().warning(
                    "[Igrok] Не удалось сохранить нейросеть: " + error.getMessage());
            return false;
        }
    }

    private static void replaceFileWithWindowsFallback(File temporary, File destination) throws IOException {
        IOException firstFailure;
        try {
            Files.move(temporary.toPath(), destination.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return;
        } catch (IOException error) {
            firstFailure = error;
        }
        try {
            Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return;
        } catch (IOException ignored) {
            // A Windows file scanner may briefly deny rename; try a direct overwrite copy.
        }
        try {
            Files.copy(temporary.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING);
            if (Files.size(destination.toPath()) != Files.size(temporary.toPath()))
                throw new IOException("copied neural model size mismatch");
            Files.deleteIfExists(temporary.toPath());
        } catch (IOException copyFailure) {
            copyFailure.addSuppressed(firstFailure);
            throw copyFailure;
        }
    }

    void loadState(YamlConfiguration legacyState) {
        if (initialized) return;
        if (modelFile != null && modelFile.isFile() && loadModel()) {
            restoreReplay(pendingRewards, legacyState);
            return;
        }

        initializeFreshWeights();
        if (legacyState != null) {
            String encoded = legacyState.getString("brain.neural.model-v2");
            if (encoded != null && !encoded.isBlank()) {
                // Remove the old snapshot only after the replacement has been verified.
                if (migrateLegacyModel(encoded)) legacyState.set("brain.neural.model-v2", null);
            }
        }
        restoreReplay(pendingRewards, legacyState);
        saveState(null);
    }

    private boolean migrateLegacyModel(String encoded) {
        try (DataInputStream in = new DataInputStream(new GZIPInputStream(
                new ByteArrayInputStream(Base64.getDecoder().decode(encoded))))) {
            if (in.readInt() != 2) return false;
            long oldSamples = in.readLong();
            float[][] oldW1 = new float[448][64];
            float[] oldB1 = new float[448];
            float[][] oldW2 = new float[256][448];
            float[] oldB2 = new float[256];
            float[][] oldW3 = new float[8][256];
            float[] oldB3 = new float[8];
            read(in, oldW1); read(in, oldB1); read(in, oldW2);
            read(in, oldB2); read(in, oldW3); read(in, oldB3);
            if (in.read() != -1) return false;
            copyIntoExpanded(oldW1, oldB1, oldW2, oldB2, oldW3, oldB3);
            samples = Math.max(0, oldSamples);
            initialized = true;
            if (!writeModelToDisk()) {
                org.bukkit.Bukkit.getLogger().warning("[Igrok] Старое обучение перенесено в память процесса, "
                        + "но файл policy пока не сохранён. Исходный снимок в agent-state.yml оставлен.");
                return false;
            }
            org.bukkit.Bukkit.getLogger().info("[Igrok] Перенёс доступные старые веса в компактную policy; "
                    + samples + " примеров сохранено.");
            return true;
        } catch (Exception error) {
            org.bukkit.Bukkit.getLogger().warning("[Igrok] Не удалось перенести старую нейросеть: " + error.getMessage());
            return false;
        }
    }

    private boolean loadModel() {
        if (modelFile == null || !modelFile.isFile()) return false;
        int version;
        try (DataInputStream header = new DataInputStream(
                new BufferedInputStream(new FileInputStream(modelFile)))) {
            version = header.readInt();
        } catch (Exception error) {
            preserveCorruptModel(error);
            return false;
        }

        // Version 5 was the oversized 6,000x1,024 policy (about 30 MiB).
        // It is intentionally discarded in 1.0: replay samples and world/player
        // memories remain in agent-state.yml; fresh compact weights are generated.
        if (version == 5) {
            try {
                Files.deleteIfExists(modelFile.toPath());
            } catch (IOException error) {
                org.bukkit.Bukkit.getLogger().warning("[Igrok] Не удалось удалить старую 30-МБ policy: "
                        + error.getMessage() + "; попробую заменить её компактной моделью.");
            }
            org.bukkit.Bukkit.getLogger().info("[Igrok] Сброшена старая 30-МБ policy; сохранённые игровые уроки и replay остаются.");
            return false;
        }

        boolean migratedLegacy = false;
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(new FileInputStream(modelFile)))) {
            int storedVersion = in.readInt();
            long loadedSamples = in.readLong();
            if (storedVersion == FORMAT_VERSION) {
                read(in, w1); read(in, b1); read(in, w2); read(in, b2); read(in, w3); read(in, b3);
                if (in.read() != -1 || modelFile.length() != EXPECTED_MODEL_BYTES)
                    throw new IOException("compact policy length mismatch");
                samples = Math.max(0, loadedSamples);
                initialized = true;
                modelDirty = false;
                return true;
            }
            if (storedVersion != 4) throw new IOException("unsupported policy version " + storedVersion);

            // Version 4 is smaller and can be cropped into the new compact topology.
            initializeFreshWeights();
            float[][] oldW1 = new float[480][128];
            float[] oldB1 = new float[480];
            float[][] oldW2 = new float[400][480];
            float[] oldB2 = new float[400];
            float[][] oldW3 = new float[8][400];
            float[] oldB3 = new float[8];
            read(in, oldW1); read(in, oldB1); read(in, oldW2);
            read(in, oldB2); read(in, oldW3); read(in, oldB3);
            if (in.read() != -1) throw new IOException("trailing legacy policy data");
            copyIntoExpanded(oldW1, oldB1, oldW2, oldB2, oldW3, oldB3);
            samples = Math.max(0, loadedSamples);
            initialized = true;
            migratedLegacy = true;
        } catch (Exception error) {
            initialized = false;
            samples = 0;
            preserveCorruptModel(error);
            return false;
        }

        if (migratedLegacy) {
            if (writeModelToDisk()) {
                org.bukkit.Bukkit.getLogger().info("[Igrok] Перенёс доступную часть старого обучения в компактную policy 1.0; "
                        + samples + " примеров сохранено.");
            } else {
                org.bukkit.Bukkit.getLogger().warning("[Igrok] Старая policy загружена в память, "
                        + "но компактный файл пока не сохранён.");
            }
            return true;
        }
        return false;
    }

    private void preserveCorruptModel(Exception error) {
        File backup = new File(modelFile.getParentFile(), modelFile.getName()
                + ".corrupt-" + System.currentTimeMillis());
        try {
            Files.copy(modelFile.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) { }
        org.bukkit.Bukkit.getLogger().warning("[Igrok] Файл policy повреждён или несовместим; "
                + "копия оставлена, будет создана новая компактная policy: " + error.getMessage());
    }

    private void copyIntoExpanded(float[][] oldW1, float[] oldB1,
                                  float[][] oldW2, float[] oldB2,
                                  float[][] oldW3, float[] oldB3) {
        for (int i = 0; i < oldW1.length; i++)
            System.arraycopy(oldW1[i], 0, w1[i], 0, Math.min(oldW1[i].length, INPUTS));
        System.arraycopy(oldB1, 0, b1, 0, Math.min(oldB1.length, b1.length));
        for (int i = 0; i < oldW2.length; i++)
            System.arraycopy(oldW2[i], 0, w2[i], 0, Math.min(oldW2[i].length, HIDDEN_1));
        System.arraycopy(oldB2, 0, b2, 0, Math.min(oldB2.length, b2.length));
        for (int i = 0; i < oldW3.length; i++)
            System.arraycopy(oldW3[i], 0, w3[i], 0, Math.min(oldW3[i].length, HIDDEN_2));
        System.arraycopy(oldB3, 0, b3, 0, Math.min(oldB3.length, b3.length));
    }

    private static void write(DataOutputStream out, float[][] values) throws IOException {
        for (float[] row : values) for (float value : row) out.writeFloat(value);
    }
    private static void write(DataOutputStream out, float[] values) throws IOException {
        for (float value : values) out.writeFloat(value);
    }
    private static void read(DataInputStream in, float[][] values) throws IOException {
        for (float[] row : values) for (int i = 0; i < row.length; i++) {
            float value = in.readFloat();
            if (!Float.isFinite(value)) throw new IOException("non-finite neural weight");
            row[i] = bound(value);
        }
    }
    private static void read(DataInputStream in, float[] values) throws IOException {
        for (int i = 0; i < values.length; i++) {
            float value = in.readFloat();
            if (!Float.isFinite(value)) throw new IOException("non-finite neural bias");
            values[i] = bound(value);
        }
    }
}
