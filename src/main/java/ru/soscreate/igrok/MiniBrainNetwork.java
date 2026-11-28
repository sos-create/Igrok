package ru.soscreate.igrok;
import org.bukkit.configuration.file.YamlConfiguration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
/** Tiny online-trained policy network distilled from the existing rule planner. */
final class MiniBrainNetwork {
 private static final int INPUTS=17,HIDDEN=16,OUTPUTS=GoalPlanner.Goal.values().length,TRAINING_WARMUP=40;
 private static final double LEARNING_RATE=0.018,MAX_WEIGHT=4.0;
 private final double[][] inputWeights=new double[HIDDEN][INPUTS],outputWeights=new double[OUTPUTS][HIDDEN];
 private final double[] hiddenBias=new double[HIDDEN],outputBias=new double[OUTPUTS];
 private long samples;
 MiniBrainNetwork(){Random r=new Random(0x1A60BEEFL);double a=Math.sqrt(2.0/INPUTS),b=Math.sqrt(2.0/HIDDEN);
  for(int h=0;h<HIDDEN;h++)for(int i=0;i<INPUTS;i++)inputWeights[h][i]=(r.nextDouble()*2-1)*a;
  for(int o=0;o<OUTPUTS;o++)for(int h=0;h<HIDDEN;h++)outputWeights[o][h]=(r.nextDouble()*2-1)*b;}
 boolean isTrained(){return samples>=TRAINING_WARMUP;}
 double[] predict(double[] x){double[] h=hidden(x),y=new double[OUTPUTS];for(int o=0;o<OUTPUTS;o++){double z=outputBias[o];for(int j=0;j<HIDDEN;j++)z+=outputWeights[o][j]*h[j];y[o]=sigmoid(z);}return y;}
 /** One bounded back-propagation step toward the rule planner's target scores. */
 void learn(double[] x,double[] target){if(x==null||x.length!=INPUTS||target==null||target.length!=OUTPUTS)return;
  double[] h=hidden(x),y=new double[OUTPUTS],od=new double[OUTPUTS],hd=new double[HIDDEN];
  for(int o=0;o<OUTPUTS;o++){double z=outputBias[o];for(int j=0;j<HIDDEN;j++)z+=outputWeights[o][j]*h[j];y[o]=sigmoid(z);od[o]=(y[o]-clamp(target[o],0,1))*y[o]*(1-y[o]);for(int j=0;j<HIDDEN;j++)hd[j]+=od[o]*outputWeights[o][j];}
  for(int o=0;o<OUTPUTS;o++){for(int j=0;j<HIDDEN;j++)outputWeights[o][j]=bounded(outputWeights[o][j]-LEARNING_RATE*od[o]*h[j]);outputBias[o]=bounded(outputBias[o]-LEARNING_RATE*od[o]);}
  for(int j=0;j<HIDDEN;j++){double d=hd[j]*(1-h[j]*h[j]);for(int i=0;i<INPUTS;i++)inputWeights[j][i]=bounded(inputWeights[j][i]-LEARNING_RATE*d*x[i]);hiddenBias[j]=bounded(hiddenBias[j]-LEARNING_RATE*d);}samples++;}
 private double[] hidden(double[] x){double[] h=new double[HIDDEN];if(x==null||x.length!=INPUTS)return h;for(int j=0;j<HIDDEN;j++){double z=hiddenBias[j];for(int i=0;i<INPUTS;i++)z+=inputWeights[j][i]*clamp(x[i],-1,1);h[j]=Math.tanh(z);}return h;}
 void saveState(YamlConfiguration d){d.set("brain.neural.samples",samples);d.set("brain.neural.input-weights",flatten(inputWeights));d.set("brain.neural.hidden-bias",list(hiddenBias));d.set("brain.neural.output-weights",flatten(outputWeights));d.set("brain.neural.output-bias",list(outputBias));}
 void loadState(YamlConfiguration d){List<Double> iw=d.getDoubleList("brain.neural.input-weights"),hb=d.getDoubleList("brain.neural.hidden-bias"),ow=d.getDoubleList("brain.neural.output-weights"),ob=d.getDoubleList("brain.neural.output-bias");
  if(iw.size()!=HIDDEN*INPUTS||hb.size()!=HIDDEN||ow.size()!=OUTPUTS*HIDDEN||ob.size()!=OUTPUTS)return;int n=0;
  for(int j=0;j<HIDDEN;j++)for(int i=0;i<INPUTS;i++)inputWeights[j][i]=bounded(iw.get(n++));for(int j=0;j<HIDDEN;j++)hiddenBias[j]=bounded(hb.get(j));n=0;
  for(int o=0;o<OUTPUTS;o++)for(int j=0;j<HIDDEN;j++)outputWeights[o][j]=bounded(ow.get(n++));for(int o=0;o<OUTPUTS;o++)outputBias[o]=bounded(ob.get(o));samples=Math.max(0,d.getLong("brain.neural.samples",0));}
 private static List<Double> flatten(double[][] a){List<Double> r=new ArrayList<>();for(double[] row:a)for(double v:row)r.add(v);return r;}
 private static List<Double> list(double[] a){List<Double> r=new ArrayList<>();for(double v:a)r.add(v);return r;}
 private static double sigmoid(double x){x=clamp(x,-12,12);return 1/(1+Math.exp(-x));}
 private static double bounded(double x){return clamp(x,-MAX_WEIGHT,MAX_WEIGHT);}
 private static double clamp(double x,double a,double b){return Math.max(a,Math.min(b,x));}
}