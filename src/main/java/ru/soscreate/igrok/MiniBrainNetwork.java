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
    private static final long TRAINING_WARMUP = 500;
    private static final float LEARNING_RATE = 0.00035f, MAX_WEIGHT = 3.0f;
    private final File modelFile;
    private final float[][] w1 = new float[HIDDEN_1][INPUTS];
    private final float[][] w2 = new float[HIDDEN_2][HIDDEN_1];
    private final float[][] w3 = new float[OUTPUTS][HIDDEN_2];
    private final float[] b1 = new float[HIDDEN_1], b2 = new float[HIDDEN_2], b3 = new float[OUTPUTS];
    private long samples;

    MiniBrainNetwork(File modelFile) {
        this.modelFile = modelFile;
        Random random = new Random(0x1A680068L);
        init(w1, random, (float) Math.sqrt(2.0 / INPUTS));
        init(w2, random, (float) Math.sqrt(2.0 / HIDDEN_1));
        init(w3, random, (float) Math.sqrt(2.0 / HIDDEN_2));
        loadModel();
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

    double[] predict(double[] input) {
        float[] x = normalize(input), a = activate(w1, b1, x), b = activate(w2, b2, a);
        double[] output = new double[OUTPUTS];
        for (int o = 0; o < OUTPUTS; o++) output[o] = sigmoid(dot(w3[o], b) + b3[o]);
        return output;
    }

    /** Online learning follows safe planner targets; hard survival rules stay outside the network. */
    void learn(double[] input, double[] target) {
        if (input == null || input.length != INPUTS || target == null || target.length != OUTPUTS) return;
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
    }

    void learnFromReward(double[] input, int action, double reward) {
        if (input == null || input.length != INPUTS || action < 0 || action >= OUTPUTS) return;
        double[] current = predict(input), target = current.clone();
        target[action] = clamp(current[action] + clamp(reward, -1.0, 1.0) * 0.30, 0.0, 1.0);
        learn(input, target);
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

    void saveState(YamlConfiguration ignored) {
        if (modelFile == null) return;
        File parent = modelFile.getParentFile();
        if (parent == null) return;
        File temporary = new File(parent, modelFile.getName() + ".tmp");
        try {
            if (!parent.exists() && !parent.mkdirs()) return;
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(temporary)))) {
                out.writeInt(FORMAT_VERSION);
                out.writeLong(samples);
                write(out, w1); write(out, b1); write(out, w2); write(out, b2); write(out, w3); write(out, b3);
            }
            try {
                Files.move(temporary.toPath(), modelFile.toPath(), StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException ignoredMove) {
                Files.move(temporary.toPath(), modelFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException error) {
            org.bukkit.Bukkit.getLogger().warning("[Igrok] Не удалось сохранить нейросеть: " + error.getMessage());
        }
    }

    void loadState(YamlConfiguration legacyState) {
        if (modelFile != null && modelFile.isFile()) {
            loadModel();
            return;
        }
        if (legacyState != null) {
            String encoded = legacyState.getString("brain.neural.model-v2");
            if (encoded != null && !encoded.isBlank() && migrateLegacyModel(encoded)) {
                legacyState.set("brain.neural.model-v2", null);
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
            saveState(null);
            org.bukkit.Bukkit.getLogger().info("[Igrok] Перенёс обучение старой нейросети в модель 30 МБ; "
                    + samples + " примеров сохранено.");
            return modelFile != null && modelFile.isFile() && modelFile.length() == EXPECTED_MODEL_BYTES;
        } catch (Exception error) {
            org.bukkit.Bukkit.getLogger().warning("[Igrok] Не удалось перенести старую нейросеть: " + error.getMessage());
            return false;
        }
    }

    private void loadModel() {
        if (modelFile == null || !modelFile.isFile()) return;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(modelFile)))) {
            int version = in.readInt();
            long loadedSamples = in.readLong();
            if (version == FORMAT_VERSION) {
                read(in, w1); read(in, b1); read(in, w2); read(in, b2); read(in, w3); read(in, b3);
                if (in.read() != -1) throw new IOException("trailing model data");
                samples = Math.max(0, loadedSamples);
                return;
            }
            if (version == 4) {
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
                saveState(null);
                org.bukkit.Bukkit.getLogger().info("[Igrok] Перенёс обучение модели 0.9.67 в новую нейросеть 30 МБ.");
                return;
            }
            throw new IOException("unsupported model version " + version);
        } catch (Exception error) {
            samples = 0;
            org.bukkit.Bukkit.getLogger().warning("[Igrok] Файл нейросети повреждён или несовместим; создаю новую модель: "
                    + error.getMessage());
            saveState(null);
        }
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
