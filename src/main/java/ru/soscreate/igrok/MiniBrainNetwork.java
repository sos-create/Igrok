package ru.soscreate.igrok;

import org.bukkit.configuration.file.YamlConfiguration;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Base64;
import java.util.Random;
import java.util.zip.GZIPInputStream;

/**
 * Large local policy network for survival decisions.
 *
 * 256 inputs -> 6000 neurons -> 1024 neurons -> 8 goal scores.
 * Float32 weights occupy 30,780,896 bytes plus the 12-byte file header.
 * This is a decision policy, not a language model or a substitute for the
 * live Bukkit recipe/block/entity knowledge registry.
 */
final class MiniBrainNetwork {
    static final int INPUTS = 256, HIDDEN_1 = 6000, HIDDEN_2 = 1024;
    static final int OUTPUTS = GoalPlanner.Goal.values().length;
    static final int FORMAT_VERSION = 5;
    static final long EXPECTED_MODEL_BYTES = 30_780_908L;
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
    private long lastTrainingMillis;
    private long lastPredictionMillis;
    private double[] cachedInput;
    private double[] cachedPrediction;
    // One bounded pending outcome sample: feedback is queued instead of silently
    // discarded when the 15-second back-propagation throttle is active.
    private double[] pendingRewardInput;
    private double[] pendingRewardTarget;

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
        if (!initialized) return new double[OUTPUTS];
        long now = System.currentTimeMillis();
        // Rules handle immediate danger. A slightly stale learned preference is
        // enough between deliberation intervals and avoids millions of multiplies/sec.
        if (cachedPrediction != null && cachedInput != null
                && java.util.Arrays.equals(cachedInput, input)
                && now - lastPredictionMillis < 3_000L) {
            return cachedPrediction.clone();
        }
        float[] x = normalize(input), a = activate(w1, b1, x), b = activate(w2, b2, a);
        double[] output = new double[OUTPUTS];
        for (int o = 0; o < OUTPUTS; o++) output[o] = sigmoid(dot(w3[o], b) + b3[o]);
        cachedInput = input.clone();
        cachedPrediction = output;
        lastPredictionMillis = now;
        return output.clone();
    }

    /** Online learning follows safe planner targets; hard survival rules stay outside the network. */
    synchronized void learn(double[] input, double[] target) {
        if (!initialized || input == null || input.length != INPUTS
                || target == null || target.length != OUTPUTS) return;
        long now = System.currentTimeMillis();
        // Full back-propagation over the 30 MB network is intentionally throttled.
        // One queued outcome sample may share this interval, never creating an
        // unbounded training backlog or more frequent training bursts.
        if (now - lastTrainingMillis < 15_000L) return;
        lastTrainingMillis = now;

        // Train exactly one example per 15-second window. When a real outcome
        // is waiting, it takes priority over the generic teacher snapshot; this
        // avoids two consecutive full-network back-propagation passes.
        if (pendingRewardInput != null && pendingRewardTarget != null) {
            double[] rewardInput = pendingRewardInput;
            double[] rewardTarget = pendingRewardTarget;
            pendingRewardInput = null;
            pendingRewardTarget = null;
            trainSample(rewardInput, rewardTarget);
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
        cachedPrediction = null;
    }

    synchronized void learnFromReward(double[] input, int action, double reward) {
        if (!initialized || input == null || input.length != INPUTS
                || action < 0 || action >= OUTPUTS) return;
        double[] current = predict(input);
        double[] target = current.clone();
        target[action] = clamp(current[action] + clamp(reward, -1.0, 1.0) * 0.30, 0.0, 1.0);

        // Keep only the most recent real-world outcome until the next permitted
        // training interval. This makes success/failure feedback reliable while
        // bounding RAM usage and preserving the existing CPU throttle.
        pendingRewardInput = input.clone();
        pendingRewardTarget = target;
    }

    private static float[] normalize(double[] input) {
        float[] x = new float[INPUTS];
        for (int i = 0; i < Math.min(INPUTS, input.length); i++)
            x[i] = (float) clamp(input[i], -1, 1);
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
        return Math.max(min, Math.min(max, value));
    }

    synchronized void saveState(YamlConfiguration ignored) {
        if (modelFile == null || !initialized) return;
        // Persist the latest bounded outcome feedback on periodic save/shutdown
        // even when the regular 15-second training window has not elapsed.
        if (pendingRewardInput != null && pendingRewardTarget != null) {
            trainSample(pendingRewardInput, pendingRewardTarget);
            pendingRewardInput = null;
            pendingRewardTarget = null;
            lastTrainingMillis = System.currentTimeMillis();
        }
        if (!modelDirty && modelFile.isFile()) return;
        writeModelToDisk();
    }

    private boolean writeModelToDisk() {
        File parent = modelFile.getParentFile();
        if (parent == null) return false;
        File temporary = new File(parent, modelFile.getName() + ".tmp");
        try {
            if (!parent.exists() && !parent.mkdirs()) return false;
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(temporary)))) {
                out.writeInt(FORMAT_VERSION);
                out.writeLong(samples);
                write(out, w1); write(out, b1); write(out, w2); write(out, b2); write(out, w3); write(out, b3);
            }
            if (temporary.length() != EXPECTED_MODEL_BYTES)
                throw new IOException("temporary neural model has unexpected size " + temporary.length());
            replaceFileWithWindowsFallback(temporary, modelFile);
            if (modelFile.length() != EXPECTED_MODEL_BYTES)
                throw new IOException("saved neural model size verification failed");
            modelDirty = false;
            return true;
        } catch (IOException error) {
            org.bukkit.Bukkit.getLogger().warning("[Igrok] Не удалось сохранить нейросеть: " + error.getMessage());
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
        if (modelFile != null && modelFile.isFile() && loadModel()) return;

        initializeFreshWeights();
        if (legacyState != null) {
            String encoded = legacyState.getString("brain.neural.model-v2");
            if (encoded != null && !encoded.isBlank()) {
                // Remove the old snapshot only after the replacement has been verified.
                if (migrateLegacyModel(encoded)) legacyState.set("brain.neural.model-v2", null);
                return;
            }
        }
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
                        + "но файл 30 МБ пока не сохранён. Исходный снимок в agent-state.yml оставлен.");
                return false;
            }
            org.bukkit.Bukkit.getLogger().info("[Igrok] Перенёс обучение старой нейросети в модель 30 МБ; "
                    + samples + " примеров сохранено.");
            return true;
        } catch (Exception error) {
            org.bukkit.Bukkit.getLogger().warning("[Igrok] Не удалось перенести старую нейросеть: " + error.getMessage());
            return false;
        }
    }

    private boolean loadModel() {
        if (modelFile == null || !modelFile.isFile()) return false;
        boolean migratedLegacy = false;
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(new FileInputStream(modelFile)))) {
            int version = in.readInt();
            long loadedSamples = in.readLong();
            if (version == FORMAT_VERSION) {
                read(in, w1); read(in, b1); read(in, w2); read(in, b2); read(in, w3); read(in, b3);
                if (in.read() != -1 || modelFile.length() != EXPECTED_MODEL_BYTES)
                    throw new IOException("neural model length mismatch");
                samples = Math.max(0, loadedSamples);
                initialized = true;
                modelDirty = false;
                return true;
            }
            if (version != 4) throw new IOException("unsupported model version " + version);

            // Read the complete old file and close its stream before replacing it.
            // Windows will otherwise reject moving/copying brain.bin while this
            // process still has the old file open for reading.
            initializeFreshWeights();
            float[][] oldW1 = new float[480][128];
            float[] oldB1 = new float[480];
            float[][] oldW2 = new float[400][480];
            float[] oldB2 = new float[400];
            float[][] oldW3 = new float[8][400];
            float[] oldB3 = new float[8];
            read(in, oldW1); read(in, oldB1); read(in, oldW2);
            read(in, oldB2); read(in, oldW3); read(in, oldB3);
            if (in.read() != -1) throw new IOException("trailing legacy model data");
            copyIntoExpanded(oldW1, oldB1, oldW2, oldB2, oldW3, oldB3);
            samples = Math.max(0, loadedSamples);
            initialized = true;
            migratedLegacy = true;
        } catch (Exception error) {
            initialized = false;
            samples = 0;
            File backup = new File(modelFile.getParentFile(), modelFile.getName()
                    + ".corrupt-" + System.currentTimeMillis());
            try {
                Files.copy(modelFile.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ignored) { }
            org.bukkit.Bukkit.getLogger().warning("[Igrok] Файл нейросети повреждён или несовместим; "
                    + "копия оставлена, будет создана новая модель: " + error.getMessage());
            return false;
        }

        if (migratedLegacy) {
            // The old brain.bin input stream is now closed; Windows can replace it.
            if (writeModelToDisk()) {
                org.bukkit.Bukkit.getLogger().info("[Igrok] Перенёс обучение модели 0.9.67 в новую нейросеть 30 МБ.");
            } else {
                org.bukkit.Bukkit.getLogger().warning("[Igrok] Модель 0.9.67 загружена в память, "
                        + "но сохранение 30 МБ не удалось; исходный файл оставлен.");
            }
            return true;
        }
        return false;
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
        for (float[] row : values) for (int i = 0; i < row.length; i++) row[i] = bound(in.readFloat());
    }
    private static void read(DataInputStream in, float[] values) throws IOException {
        for (int i = 0; i < values.length; i++) values[i] = bound(in.readFloat());
    }
}
