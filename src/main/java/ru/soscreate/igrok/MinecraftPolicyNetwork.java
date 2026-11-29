package ru.soscreate.igrok;
import org.bukkit.configuration.file.YamlConfiguration;
import java.io.*;
import java.util.Base64;
import java.util.Random;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Minecraft-specific contextual policy: progression state -> project, goal and resource preferences. */
final class MinecraftPolicyNetwork {
 static final int INPUTS=72,HIDDEN_1=128,HIDDEN_2=64,PROJECTS=26,GOALS=GoalPlanner.Goal.values().length,RESOURCES=5;
 private static final int MAGIC=0x49474D50,VERSION=1,WARMUP=24;
 private static final double MAX_INFLUENCE=0.24,LR=0.012;
 private static final String STATE_KEY="brain.minecraft-policy.v1";
 private static final String[] PHASES={"INDEPENDENT_LIFE","DISCOVERY","SURVIVAL","REST","BASIC_TOOLS","STONE_TOOLS","WOODCUTTING","CHARCOAL","FUEL","FURNACE","IRON","SHELTER_READY","SHELTER_WOOD","SHELTER_STONE","WORKSHOP","LOOKOUT","PISTON_LAB_STONE","PISTON_RECIPE_STONE","PISTON_PLANKS","PISTON_WOOD","REDSTONE","PISTON_IRON","PISTON_CRAFT","REDSTONE_BLOCK","PISTON_LAB_READY","PERSONAL_TIME"};
 private static final String[] RES={"wood","stone","coal","iron","redstone"};
 private final float[][] w1=new float[HIDDEN_1][INPUTS],w2=new float[HIDDEN_2][HIDDEN_1],wp=new float[PROJECTS][HIDDEN_2],wg=new float[GOALS][HIDDEN_2],wr=new float[RESOURCES][HIDDEN_2];
 private final float[] b1=new float[HIDDEN_1],b2=new float[HIDDEN_2],bp=new float[PROJECTS],bg=new float[GOALS],br=new float[RESOURCES];
 private long samples,lastRewardMillis; private double[] lastInput; private int lastProject=-1,lastGoal=-1,lastResource=-1;
 record Prediction(double[] projects,double[] goals,double[] resources){}
 private record Forward(double[] input,float[] h1,float[] h2,Prediction prediction){}
 MinecraftPolicyNetwork(){Random r=new Random(0x4D43524146544L);init(w1,r,Math.sqrt(2.0/INPUTS));init(w2,r,Math.sqrt(2.0/HIDDEN_1));init(wp,r,Math.sqrt(2.0/HIDDEN_2));init(wg,r,Math.sqrt(2.0/HIDDEN_2));init(wr,r,Math.sqrt(2.0/HIDDEN_2));}
 long samples(){return samples;}
 double influence(){return samples<WARMUP?0:Math.min(MAX_INFLUENCE,MAX_INFLUENCE*(samples-WARMUP)/480.0);}
 static int biomeGroup(String s){if(s==null)return 0;String n=s.toLowerCase(java.util.Locale.ROOT);
  if(n.contains("forest")||n.contains("birch")||n.contains("dark_forest")||n.contains("cherry_grove"))return 1;
  if(n.contains("plains")||n.equals("meadow"))return 2;if(n.contains("desert"))return 3;
  if(n.contains("taiga")||n.contains("grove"))return 4;if(n.contains("swamp")||n.contains("mangrove"))return 5;
  if(GoalPlanner.isMountainBiomeName(n))return 6;if(n.contains("jungle")||n.contains("bamboo"))return 7;
  if(n.contains("savanna"))return 8;if(n.contains("snow")||n.contains("ice")||n.contains("frozen"))return 9;return 0;}
 static double[] encode(AutonomousPlanner.Snapshot s){
  double[] x=new double[INPUTS];
  x[0]=unit(s.foodLevel()/20.0);x[1]=b(s.hasFood());x[2]=b(s.night());x[3]=b(s.bedAvailable());x[4]=b(s.huntReady());
  x[5]=unit(s.logs()/16.0);x[6]=unit(s.planks()/64.0);x[7]=unit(s.cobblestone()/64.0);x[8]=unit(s.coal()/16.0);
  x[9]=unit(s.charcoal()/16.0);x[10]=unit(s.torches()/32.0);x[11]=unit(s.rawIron()/32.0);x[12]=unit(s.ironIngots()/32.0);
  x[13]=unit(s.pickaxeTier()/6.0);x[14]=unit(s.axeTier()/6.0);x[15]=b(s.craftingTableAvailable());x[16]=b(s.furnaceAvailable());
  x[17]=b(s.shelterCompleted());x[18]=b(s.shelterReady());x[19]=unit(s.buildingSkill()/10.0);x[20]=b(s.watchtowerCompleted());
  x[21]=b(s.workshopCompleted());x[22]=b(s.woodSearchReady());x[23]=b(s.stoneSearchReady());x[24]=b(s.coalSearchReady());
  x[25]=b(s.ironSearchReady());x[26]=unit(s.curiosity());x[27]=unit(s.creativity());x[28]=unit(s.developmentStage()/4.0);
  x[29]=b("exploration".equals(s.preferredBranch()));x[30]=b("survival".equals(s.preferredBranch()));
  x[31]=b("craft".equals(s.preferredBranch()));x[32]=b("social".equals(s.preferredBranch()));x[33]=b(s.workshopUnlocked());
  x[34]=unit(s.redstoneDust()/64.0);x[35]=b(s.redstoneSearchReady());x[36]=unit(s.pistons()/8.0);
  x[37]=unit(s.redstoneBlocks()/8.0);x[38]=b(s.pistonLabUnlocked());x[39]=b(s.pistonLabCompleted());
  x[40]=unit(s.shelterMissingPlanks()/64.0);x[41]=unit(s.shelterMissingCobblestone()/64.0);
  x[42]=unit(s.projectMissingCobblestone()/64.0);x[43]=unit(s.projectMissingPiston()/8.0);
  x[44]=unit(s.projectMissingRedstoneBlock()/8.0);x[45]=b(s.projectReady());x[46]=unit((s.logs()*4.0+s.planks())/96.0);
  x[47]=unit((s.rawIron()+s.ironIngots())/32.0);x[48]=unit(s.healthRatio());x[49]=unit(s.inventoryFill());
  x[50]=unit(s.nearbyAnimals()/8.0);x[51]=unit(s.nearbyMonsters()/8.0);x[52]=unit(s.lightLevel()/15.0);
  x[53]=unit(s.temperature());x[54]=b(s.environment()==0);x[55]=b(s.environment()==1);x[56]=b(s.environment()==2);
  for(int i=1;i<=9;i++)x[56+i]=b(s.biomeGroup()==i);
  x[66]=b(s.inWater());x[67]=b(s.storm());x[68]=b(s.thundering());x[69]=b(s.daylight());
  x[70]=unit(s.heightNormalized());x[71]=unit(s.foodLevel()/20.0)*b(s.hasFood());return x;
 }
 Prediction predict(double[] input){return forward(input).prediction;}
 double adjustment(Prediction prediction,AutonomousPlanner.Decision d){
  if(prediction==null||d==null||influence()<=0)return 0;double score=0;int pi=phaseIndex(d.phase());
  if(pi>=0)score+=(prediction.projects()[pi]-0.5)*0.45;
  if(d.goal()!=null)score+=(prediction.goals()[d.goal().ordinal()]-0.5)*0.15;
  int ri=resourceIndex(d.miningMode());if(ri>=0)score+=(prediction.resources()[ri]-0.5)*0.12;
  return influence()*score;
 }
 void rememberDecision(double[] input,AutonomousPlanner.Decision d){
  if(input==null||input.length!=INPUTS||d==null){lastInput=null;lastProject=lastGoal=lastResource=-1;return;}
  lastInput=input.clone();lastProject=phaseIndex(d.phase());lastGoal=d.goal()==null?-1:d.goal().ordinal();lastResource=resourceIndex(d.miningMode());
 }
 void rewardLastDecision(double reward){
  if(lastInput==null||!Double.isFinite(reward)||Math.abs(reward)<0.005)return;
  long now=System.currentTimeMillis();if(now-lastRewardMillis<750)return;lastRewardMillis=now;
  double r=Math.max(-1,Math.min(1,reward));Forward f=forward(lastInput);float[] gh2=new float[HIDDEN_2];
  if(lastProject>=0)updateHead(wp,bp,f.h2,f.prediction.projects()[lastProject],lastProject,r,gh2);
  if(lastGoal>=0&&lastGoal<GOALS)updateHead(wg,bg,f.h2,f.prediction.goals()[lastGoal],lastGoal,r,gh2);
  if(lastResource>=0)updateHead(wr,br,f.h2,f.prediction.resources()[lastResource],lastResource,r,gh2);
  float[] gh1=new float[HIDDEN_1];
  for(int j=0;j<HIDDEN_2;j++){float d=gh2[j]*(1-f.h2[j]*f.h2[j]);b2[j]=bound(b2[j]+(float)(LR*d));
   for(int k=0;k<HIDDEN_1;k++){gh1[k]+=d*w2[j][k];w2[j][k]=bound(w2[j][k]+(float)(LR*d*f.h1[k]));}}
  for(int k=0;k<HIDDEN_1;k++){float d=gh1[k]*(1-f.h1[k]*f.h1[k]);b1[k]=bound(b1[k]+(float)(LR*d));
   for(int i=0;i<INPUTS;i++)w1[k][i]=bound(w1[k][i]+(float)(LR*d*f.input[i]));}
  samples=Math.min(Long.MAX_VALUE-1,samples+1);
 }
 private void updateHead(float[][] w,float[] bias,float[] h,double p,int selected,double reward,float[] gradient){
  double d=reward>=0?reward*(1-p):reward*p;bias[selected]=bound(bias[selected]+(float)(LR*d));
  for(int j=0;j<HIDDEN_2;j++){float old=w[selected][j];gradient[j]+=(float)d*old;w[selected][j]=bound(old+(float)(LR*d*h[j]));}
 }
 private Forward forward(double[] input){
  double[] safe=new double[INPUTS];if(input!=null)for(int i=0;i<Math.min(INPUTS,input.length);i++)safe[i]=Double.isFinite(input[i])?unit(input[i]):0;
  float[] x=new float[INPUTS];for(int i=0;i<INPUTS;i++)x[i]=(float)safe[i];
  float[] h1=activate(w1,b1,x),h2=activate(w2,b2,h1);
  return new Forward(safe,h1,h2,new Prediction(output(wp,bp,h2),output(wg,bg,h2),output(wr,br,h2)));
 }
 private record Forward(double[] input,float[] h1,float[] h2,Prediction prediction){}
 private static float[] activate(float[][] w,float[] bias,float[] x){float[] y=new float[w.length];for(int n=0;n<w.length;n++){float s=bias[n];for(int i=0;i<x.length;i++)s+=w[n][i]*x[i];y[n]=(float)Math.tanh(s);}return y;}
 private static double[] output(float[][] w,float[] bias,float[] x){double[] y=new double[w.length];for(int n=0;n<w.length;n++){double s=bias[n];for(int i=0;i<x.length;i++)s+=w[n][i]*x[i];y[n]=sigmoid(s);}return y;}
 private static int phaseIndex(String s){if(s==null)return -1;for(int i=0;i<PHASES.length;i++)if(PHASES[i].equals(s))return i;return -1;}
 private static int resourceIndex(String s){if(s==null)return -1;for(int i=0;i<RES.length;i++)if(RES[i].equalsIgnoreCase(s))return i;return -1;}
 void saveState(YamlConfiguration state){
  if(state==null)return;try{ByteArrayOutputStream bytes=new ByteArrayOutputStream(80000);
   try(DataOutputStream out=new DataOutputStream(new GZIPOutputStream(bytes))){out.writeInt(MAGIC);out.writeInt(VERSION);out.writeLong(samples);
    write(out,w1);write(out,b1);write(out,w2);write(out,b2);write(out,wp);write(out,bp);write(out,wg);write(out,bg);write(out,wr);write(out,br);}
   state.set(STATE_KEY,Base64.getEncoder().encodeToString(bytes.toByteArray()));
  }catch(IOException e){throw new IllegalStateException("Unable to save Minecraft policy",e);}
 }
 void loadState(YamlConfiguration state){
  if(state==null)return;String encoded=state.getString(STATE_KEY,"");if(encoded.isBlank())return;
  try(DataInputStream in=new DataInputStream(new GZIPInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(encoded))))){
   if(in.readInt()!=MAGIC)throw new IOException("bad magic");if(in.readInt()!=VERSION)throw new IOException("unsupported version");
   long loaded=Math.max(0,in.readLong());
   float[][] a1=new float[HIDDEN_1][INPUTS],a2=new float[HIDDEN_2][HIDDEN_1],ap=new float[PROJECTS][HIDDEN_2],ag=new float[GOALS][HIDDEN_2],ar=new float[RESOURCES][HIDDEN_2];
   float[] ab1=new float[HIDDEN_1],ab2=new float[HIDDEN_2],abp=new float[PROJECTS],abg=new float[GOALS],abr=new float[RESOURCES];
   read(in,a1);read(in,ab1);read(in,a2);read(in,ab2);read(in,ap);read(in,abp);read(in,ag);read(in,abg);read(in,ar);read(in,abr);
   if(in.read()!=-1)throw new IOException("trailing bytes");
   copy(a1,w1);copy(ab1,b1);copy(a2,w2);copy(ab2,b2);copy(ap,wp);copy(abp,bp);copy(ag,wg);copy(abg,bg);copy(ar,wr);copy(abr,br);samples=loaded;
  }catch(Exception e){org.bukkit.Bukkit.getLogger().warning("[IgrokAI] Minecraft policy load failed: "+e.getMessage()+". Previous data preserved.");}
 }
 static boolean selfTest(){
  MinecraftPolicyNetwork net=new MinecraftPolicyNetwork();
  AutonomousPlanner.Snapshot s=new AutonomousPlanner.Snapshot(16,true,false,true,true,5,12,28,3,1,8,2,1,3,2,true,true,false,false,1,false,false,true,true,true,true,0.7,0.6,1,"craft",false,0,true,0,0,false,false,24,12,0,0,0,false,0.9,0.55,2,1,13,0.4,0,1,false,false,false,true,0.45);
  double[] input=encode(s);if(input.length!=INPUTS)return false;for(double v:input)if(!Double.isFinite(v)||v<0||v>1)return false;
  Prediction a=net.predict(input);if(a.projects().length!=PROJECTS||a.goals().length!=GOALS||a.resources().length!=RESOURCES||net.influence()!=0)return false;
  AutonomousPlanner.Decision d=new AutonomousPlanner.Decision(GoalPlanner.Goal.MINE,"wood",0.8,"BASIC_TOOLS","test");
  net.rememberDecision(input,d);double p0=a.projects()[phaseIndex("BASIC_TOOLS")],g0=a.goals()[GoalPlanner.Goal.MINE.ordinal()],r0=a.resources()[resourceIndex("wood")];
  net.rewardLastDecision(0.8);Prediction b=net.predict(input);
  if(!(b.projects()[phaseIndex("BASIC_TOOLS")]>p0)||!(b.goals()[GoalPlanner.Goal.MINE.ordinal()]>g0)||!(b.resources()[resourceIndex("wood")]>r0)||net.samples()!=1)return false;
  YamlConfiguration state=new YamlConfiguration();net.saveState(state);MinecraftPolicyNetwork copy=new MinecraftPolicyNetwork();copy.loadState(state);Prediction c=copy.predict(input);
  return copy.samples()==1&&Math.abs(c.projects()[phaseIndex("BASIC_TOOLS")]-b.projects()[phaseIndex("BASIC_TOOLS")])<1e-6
   &&Math.abs(c.goals()[GoalPlanner.Goal.MINE.ordinal()]-b.goals()[GoalPlanner.Goal.MINE.ordinal()])<1e-6
   &&Math.abs(c.resources()[resourceIndex("wood")]-b.resources()[resourceIndex("wood")])<1e-6;
 }
 private static void init(float[][] w,Random r,double s){float k=(float)s;for(float[] row:w)for(int i=0;i<row.length;i++)row[i]=(r.nextFloat()*2-1)*k;}
 private static void write(DataOutputStream out,float[][] w)throws IOException{for(float[] row:w)for(float v:row)out.writeFloat(v);}
 private static void write(DataOutputStream out,float[] w)throws IOException{for(float v:w)out.writeFloat(v);}
 private static void read(DataInputStream in,float[][] w)throws IOException{for(float[] row:w)for(int i=0;i<row.length;i++)row[i]=finite(in.readFloat());}
 private static void read(DataInputStream in,float[] w)throws IOException{for(int i=0;i<w.length;i++)w[i]=finite(in.readFloat());}
 private static void copy(float[][] a,float[][] b){for(int i=0;i<a.length;i++)System.arraycopy(a[i],0,b[i],0,a[i].length);}
 private static void copy(float[] a,float[] b){System.arraycopy(a,0,b,0,a.length);}
 private static float finite(float v)throws IOException{if(!Float.isFinite(v))throw new IOException("non-finite weight");return bound(v);}
 private static float bound(float v){return Math.max(-3,Math.min(3,v));}
 private static double b(boolean v){return v?1:0;}
 private static double unit(double v){return Double.isFinite(v)?Math.max(0,Math.min(1,v)):0;}
 private static double sigmoid(double v){v=Math.max(-10,Math.min(10,v));return 1/(1+Math.exp(-v));}
}
