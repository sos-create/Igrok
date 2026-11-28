package ru.soscreate.igrok;

import org.bukkit.configuration.file.YamlConfiguration;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Base64;
import java.util.Random;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Expanded two-hidden-layer policy network.
 * 128 inputs -> 480 neurons -> 400 neurons -> 8 goal scores.
 * Float32 weights and biases occupy 1,030,112 bytes (about 1 MB). Every neuron
 * participates in inference; inputs include live survival, inventory, biome,
 * weather, dimension, movement and equipment context.
 */
final class MiniBrainNetwork {
    static final int INPUTS=128, HIDDEN_1=480, HIDDEN_2=400, OUTPUTS=GoalPlanner.Goal.values().length;
    private static final long TRAINING_WARMUP=200;
    private static final float LEARNING_RATE=0.0015f, MAX_WEIGHT=3.0f;
    private final File modelFile;
    private final float[][] w1=new float[HIDDEN_1][INPUTS];
    private final float[][] w2=new float[HIDDEN_2][HIDDEN_1];
    private final float[][] w3=new float[OUTPUTS][HIDDEN_2];
    private final float[] b1=new float[HIDDEN_1], b2=new float[HIDDEN_2], b3=new float[OUTPUTS];
    private long samples;

    MiniBrainNetwork(File modelFile) {
        this.modelFile = modelFile;
        Random r=new Random(0x1A640064L);
        init(w1,r,(float)Math.sqrt(2.0/INPUTS));
        init(w2,r,(float)Math.sqrt(2.0/HIDDEN_1));
        init(w3,r,(float)Math.sqrt(2.0/HIDDEN_2));
        loadModel();
    }
    private static void init(float[][] w,Random r,float scale) {
        for(float[] row:w) for(int i=0;i<row.length;i++) row[i]=(r.nextFloat()*2f-1f)*scale;
    }
    boolean isTrained(){return samples>=TRAINING_WARMUP;}
    long samples(){return samples;}
    double influence(){return isTrained()?Math.min(0.15,0.03+(samples-TRAINING_WARMUP)/5000.0*0.12):0.0;}

    double[] predict(double[] input) {
        float[] x=normalize(input), a=activate(w1,b1,x), b=activate(w2,b2,a);
        double[] out=new double[OUTPUTS];
        for(int o=0;o<OUTPUTS;o++) out[o]=sigmoid(dot(w3[o],b)+b3[o]);
        return out;
    }

    /** Online back-propagation toward the current safe rule-planner scores. */
    void learn(double[] input,double[] target) {
        if(input==null||input.length!=INPUTS||target==null||target.length!=OUTPUTS)return;
        float[] x=normalize(input), a=activate(w1,b1,x), b=activate(w2,b2,a);
        float[] out=new float[OUTPUTS], d3=new float[OUTPUTS], d2=new float[HIDDEN_2], d1=new float[HIDDEN_1];
        for(int o=0;o<OUTPUTS;o++) {
            out[o]=(float)sigmoid(dot(w3[o],b)+b3[o]);
            float t=(float)clamp(target[o],0,1);
            d3[o]=(out[o]-t)*out[o]*(1f-out[o]);
        }
        for(int j=0;j<HIDDEN_2;j++) {
            float sum=0; for(int o=0;o<OUTPUTS;o++)sum+=d3[o]*w3[o][j];
            d2[j]=sum*(1f-b[j]*b[j]);
        }
        for(int j=0;j<HIDDEN_1;j++) {
            float sum=0; for(int k=0;k<HIDDEN_2;k++)sum+=d2[k]*w2[k][j];
            d1[j]=sum*(1f-a[j]*a[j]);
        }
        for(int o=0;o<OUTPUTS;o++) {
            for(int j=0;j<HIDDEN_2;j++)w3[o][j]=bound(w3[o][j]-LEARNING_RATE*d3[o]*b[j]);
            b3[o]=bound(b3[o]-LEARNING_RATE*d3[o]);
        }
        for(int k=0;k<HIDDEN_2;k++) {
            for(int j=0;j<HIDDEN_1;j++)w2[k][j]=bound(w2[k][j]-LEARNING_RATE*d2[k]*a[j]);
            b2[k]=bound(b2[k]-LEARNING_RATE*d2[k]);
        }
        for(int j=0;j<HIDDEN_1;j++) {
            for(int i=0;i<INPUTS;i++)w1[j][i]=bound(w1[j][i]-LEARNING_RATE*d1[j]*x[i]);
            b1[j]=bound(b1[j]-LEARNING_RATE*d1[j]);
        }
        samples++;
    }

    /** Reinforcement update from a real action outcome, not a planner-generated label. */
    void learnFromReward(double[] input, int action, double reward) {
        if (input == null || input.length != INPUTS || action < 0 || action >= OUTPUTS) return;
        double[] current = predict(input);
        double[] target = current.clone();
        // A bounded reward changes only the selected action's target. Positive
        // feedback strengthens it; stalls and deaths weaken it.
        target[action] = clamp(current[action] + clamp(reward, -1.0, 1.0) * 0.30, 0.0, 1.0);
        learn(input, target);
    }

    private static float[] normalize(double[] input) {
        float[] x=new float[INPUTS];
        if(input!=null)for(int i=0;i<Math.min(INPUTS,input.length);i++)x[i]=(float)clamp(input[i],-1,1);
        return x;
    }
    private static float[] activate(float[][] weights,float[] bias,float[] input) {
        float[] out=new float[weights.length];
        for(int n=0;n<weights.length;n++)out[n]=(float)Math.tanh(dot(weights[n],input)+bias[n]);
        return out;
    }
    private static float dot(float[] a,float[] b){float s=0;for(int i=0;i<a.length;i++)s+=a[i]*b[i];return s;}
    private static double sigmoid(double x){x=clamp(x,-12,12);return 1.0/(1.0+Math.exp(-x));}
    private static float bound(float v){return (float)clamp(v,-MAX_WEIGHT,MAX_WEIGHT);}
    private static double clamp(double v,double lo,double hi){return Math.max(lo,Math.min(hi,v));}

    /** Store the standalone one-megabyte policy model outside agent-state.yml. */
    void saveState(YamlConfiguration ignored) {
        if (modelFile == null) return;
        File parent = modelFile.getParentFile();
        if (parent == null) return;
        File temporary = new File(parent, modelFile.getName() + ".tmp");
        try {
            if (!parent.exists() && !parent.mkdirs()) return;
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(temporary)))) {
                out.writeInt(4);
                out.writeLong(samples);
                write(out, w1); write(out, b1); write(out, w2); write(out, b2); write(out, w3); write(out, b3);
            }
            try {
                Files.move(temporary.toPath(), modelFile.toPath(), StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary.toPath(), modelFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException error) {
            org.bukkit.Bukkit.getLogger().warning("[Igrok] Не удалось сохранить отдельную нейросеть: " + error.getMessage());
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
        // First install, or no compatible legacy snapshot: create a clean
        // standalone model immediately so the data file exists after startup.
        saveState(null);
    }

    /**
     * Preserve learning from 0.9.65's 64-448-256-8 policy. Existing weights
     * are copied into the matching upper-left regions of the expanded network;
     * newly added inputs/neurons keep deterministic fresh initialization.
     */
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

            for (int i=0;i<oldW1.length;i++) {
                System.arraycopy(oldW1[i], 0, w1[i], 0, oldW1[i].length);
            }
            System.arraycopy(oldB1, 0, b1, 0, oldB1.length);
            for (int i=0;i<oldW2.length;i++) {
                System.arraycopy(oldW2[i], 0, w2[i], 0, oldW2[i].length);
            }
            System.arraycopy(oldB2, 0, b2, 0, oldB2.length);
            for (int i=0;i<oldW3.length;i++) {
                System.arraycopy(oldW3[i], 0, w3[i], 0, oldW3[i].length);
            }
            System.arraycopy(oldB3, 0, b3, 0, oldB3.length);
            samples = Math.max(0, oldSamples);
            saveState(null);
            org.bukkit.Bukkit.getLogger().info("[Igrok] Старая нейросеть 0.9.65 перенесена в новый формат; "
                    + samples + " обучающих примеров сохранено.");
            return modelFile != null && modelFile.isFile();
        } catch (Exception error) {
            org.bukkit.Bukkit.getLogger().warning("[Igrok] Не удалось перенести старую нейросеть; "
                    + "будет создана новая модель: " + error.getMessage());
            return false;
        }
    }

    private void loadModel() {
        if (modelFile == null || !modelFile.isFile()) return;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(modelFile)))) {
            if (in.readInt() != 4) return;
            long loadedSamples = in.readLong();
            read(in, w1); read(in, b1); read(in, w2); read(in, b2); read(in, w3); read(in, b3);
            if (in.read() != -1) return;
            samples = Math.max(0, loadedSamples);
        } catch (Exception error) {
            samples = 0;
            // Ignore a truncated/old model; deterministic initialized weights remain usable.
        }
    }

    private static void write(DataOutputStream out,float[][] a)throws IOException{for(float[] r:a)for(float v:r)out.writeFloat(v);}
    private static void write(DataOutputStream out,float[] a)throws IOException{for(float v:a)out.writeFloat(v);}
    private static void read(DataInputStream in,float[][] a)throws IOException{for(float[] r:a)for(int i=0;i<r.length;i++)r[i]=bound(in.readFloat());}
    private static void read(DataInputStream in,float[] a)throws IOException{for(int i=0;i<a.length;i++)a[i]=bound(in.readFloat());}
}
