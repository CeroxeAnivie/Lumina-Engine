package top.ceroxe.luminaengine.bridge;

import top.ceroxe.rt.renderer.rtxpt.RtxptWorldAccess;
import java.util.Arrays;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import top.ceroxe.luminaengine.lighting.EmissionMaterials;

/** World-anchored indirect illumination. Only the client thread touches chunks or GPU resources. */
public final class SectionIrradiance {
    private static final int W=DiffuseTransport.X/4,H=DiffuseTransport.Y/4,N=W*H*W;
    private static final long EMPTY=Long.MIN_VALUE;
    private static final int[] ORDER=IntStream.range(0,N).boxed().sorted(Comparator.comparingInt(i->{
        int x=i%W-W/2,y=i/W%H-H/2,z=i/(W*H)-W/2;return x*x+y*y+z*z;
    })).mapToInt(i->i).toArray();
    private static final long[] owners=new long[N];
    private static final DiffuseTransport.Brick[] cache=new DiffuseTransport.Brick[N];
    private static final IdentityHashMap<BlockState,Material> materials=new IdentityHashMap<>();
    private static final DiffuseTransport.Brick SKY=new DiffuseTransport.Brick();
    static {Arrays.fill(owners,EMPTY);Arrays.fill(SKY.port,(short)-1);Arrays.fill(SKY.sky,(byte)255);}
    private static CompletableFuture<int[]> solve;
    private static final java.util.BitSet solvingSlots=new java.util.BitSet(N);
    private static boolean obsolete;
    private static int workX,workY,workZ,preview;
    private static long center=EMPTY;
    private static boolean changed,published;
    private static int nextSection;
    private static RtxptWorldAccess.Irradiance field;
    private static ClientLevel world;
    private static int transmission(int channel,double width){
        return (int)Math.round(255*Math.pow(TerrainOptics.stainedUnitTransmission(channel&255),width));
    }
    static int filter(BlockState state,int rgb){
        double width=OpticalBlockMaterials.isPane(state)?2./16.:1.;
        return transmission(rgb>>16,width)<<16 | transmission(rgb>>8,width)<<8 | transmission(rgb,width);
    }

    private record Material(boolean open,int colour,int power,int transmission){}
    private static Material material(BlockState s){
        var b=s.getBlock();var dye=b instanceof StainedGlassBlock g?g.getColor():b instanceof StainedGlassPaneBlock p?p.getColor():null;
        if(dye!=null)return new Material(true,dye.getTextureDiffuseColor()&0xffffff,0,filter(s,dye.getTextureDiffuseColor()));
        int power=s.getLightEmission();
        if(power==0 && b==Blocks.AMETHYST_BLOCK){var emission=EmissionMaterials.block(s);power=emission.level();}
        int rgb=power==0?0:EmissionMaterials.block(s).rgb()&0xffffff;
        if(b==Blocks.LAVA)rgb=0xff6526;
        return new Material(!s.isSolidRender() || power!=0,rgb,power,0);
    }
    private static DiffuseTransport.Brick read(ClientLevel level,int sx,int sy,int sz){
        var chunk=level.getChunkSource().getChunkNow(sx,sz);int n=level.getSectionIndexFromSectionY(sy);
        if(chunk==null || n<0 || n>=chunk.getSections().length)return null;
        var section=chunk.getSection(n);var key=SectionPos.of(sx,sy,sz);var engine=level.getLightEngine();
        var sky=engine.getLayerListener(LightLayer.SKY).getDataLayerData(key);
        var block=engine.getLayerListener(LightLayer.BLOCK).getDataLayerData(key);
        int implicit=sky==null?level.getBrightness(LightLayer.SKY,new BlockPos(sx*16+8,sy*16+8,sz*16+8)):0;
        if(section.hasOnlyAir() && sky==null && (implicit==0 || implicit==15))return implicit==15?SKY:DiffuseTransport.AIR;
        var brick=new DiffuseTransport.Brick();int[] tint=new int[64],colony=new int[64];
        for(int y=0;y<16;y++)for(int z=0;z<16;z++)for(int x=0;x<16;x++){
            int i=(x>>2)+4*(y>>2)+16*(z>>2);var state=section.getBlockState(x,y,z);
            if(!state.isAir()){
                var m=materials.get(state);if(m==null){m=material(state);materials.put(state,m);}if(!m.open)continue;
                boolean filter=m.transmission!=0;
                if(filter)brick.filter(i,x&3,y&3,z&3,m.transmission);
                int power=filter?(block==null?0:block.get(x,y,z)):m.power;
                if(state.is(Blocks.GLOW_LICHEN))power=Math.min(15,power+(++colony[i]>>1));
                if(power>0){
                    int[] dst=filter?tint:brick.seed;int rgb=m.colour;
                    // Store incident chromaticity, not squared display RGB. A dark filter still colours bright incident light.
                    int peak=Math.max(1,Math.max(rgb>>16,Math.max((rgb>>8)&255,rgb&255)));
                    int q=power*power*255/225;
                    int r=(rgb>>16)*q/peak,g=((rgb>>8)&255)*q/peak,b=(rgb&255)*q/peak;
                    dst[i]=Math.max(dst[i]>>16,r)<<16|Math.max((dst[i]>>8)&255,g)<<8|Math.max(dst[i]&255,b);
                }
            }
            DiffuseTransport.open(brick,i,x&3,y&3,z&3);
            int light=sky==null?implicit:sky.get(x,y,z);brick.sky[i]=(byte)Math.max(brick.sky[i]&255,17*light);
        }
        for(int i=0;i<64;i++)if(tint[i]!=0){
            int f=tint[i],e=brick.seed[i],p=Math.max(e>>16,Math.max((e>>8)&255,e&255));
            int k=Math.max(f>>16,Math.max((f>>8)&255,f&255));
            if(k<p)f=(((f>>16)*p/k)<<16)|((((f>>8)&255)*p/k)<<8)|((f&255)*p/k);
            brick.seed[i]=f;
        }
        return brick;
    }
    private static int slot(int x,int y,int z){return Math.floorMod(x,W)+W*(Math.floorMod(y,H)+H*Math.floorMod(z,W));}
    private static void invalidateSlot(int i){
        if(solve!=null&&solvingSlots.get(i))obsolete=true;
        owners[i]=EMPTY;nextSection=0;changed=true;
    }
    static void invalidate(int x,int y,int z){
        NearDiffuse.invalidate(x,y,z);
        int i=slot(x,y,z);if(owners[i]==SectionPos.asLong(x,y,z))invalidateSlot(i);
    }
    public static void columnChanged(ClientLevel level,int x,int z){
        if(level!=world||center==EMPTY)return;
        NearDiffuse.invalidateColumn(x,z);
        for(int y=0;y<H;y++){
            int i=slot(x,y,z);long o=owners[i];
            if(o!=EMPTY&&SectionPos.x(o)==x&&SectionPos.z(o)==z)invalidateSlot(i);
        }
    }
    static boolean settled(){return published&&nextSection==N&&!changed&&solve==null;}
    private static int anchor(double eye,int previous){
        return eye>=previous*16.-1 && eye<previous*16.+17 ? previous:(int)Math.floor(eye/16.);
    }
    public static RtxptWorldAccess.Irradiance prepare(ClientLevel level,CameraFrame eye){
        if(level!=world){close();world=level;}
        int sx=(int)Math.floor(eye.x()/16),sy=(int)Math.floor(eye.y()/16),sz=(int)Math.floor(eye.z()/16);
        int cx=center==EMPTY?sx:anchor(eye.x(),SectionPos.x(center)),cy=center==EMPTY?sy:anchor(eye.y(),SectionPos.y(center)),cz=center==EMPTY?sz:anchor(eye.z(),SectionPos.z(center));
        int x0=cx-W/2,y0=cy-H/2,z0=cz-W/2;
        long key=SectionPos.asLong(cx,cy,cz);
        if(key!=center){changed=true;center=key;nextSection=0;obsolete=solve!=null;}
        if(solve!=null && solve.isDone()){
            int[] result=solve.join();solve=null;
            if(obsolete){
                changed=true;
                if(!published)preview=0;
            }else{
                field=new RtxptWorldAccess.Irradiance(workX*16,workY*16,workZ*16,result);
                published=true;
            }
        }
        int reads=0;while(nextSection<N){int k=ORDER[nextSection++],x=x0+k%W,y=y0+k/W%H,z=z0+k/(W*H),i=slot(x,y,z);long owner=SectionPos.asLong(x,y,z);
            if(owners[i]==owner)continue;var brick=read(level,x,y,z);cache[i]=brick;owners[i]=owner;changed=true;
            // Absent sections and uniform air use shared bricks, not a 4096-block scan.
            if(brick!=null && brick!=SKY && brick!=DiffuseTransport.AIR && ++reads==5)break;
        }
        // Publish progressively on first entry only. Once populated, never
        // replace the visible window before its entering shell has been read.
        int nextPreview=nextSection==N?3:nextSection>=650?2:nextSection>=80?1:0;
        if(changed && solve==null && (nextSection==N || nextPreview>preview)){
            var snapshot=new DiffuseTransport.Brick[N];
            solvingSlots.clear();obsolete=false;
            for(int i=0;i<N;i++){
                int x=x0+i%W,y=y0+i/W%H,z=z0+i/(W*H),k=slot(x,y,z);
                if(owners[k]==SectionPos.asLong(x,y,z)){snapshot[i]=cache[k];solvingSlots.set(k);}
            }
            workX=x0;workY=y0;workZ=z0;solve=CompletableFuture.supplyAsync(()->DiffuseTransport.solve(snapshot));preview=Math.max(preview,nextPreview);changed=false;
        }
        return field;
    }
    public static void close(){
        NearDiffuse.clear();
        field=null;world=null;
        if(solve!=null){solve.cancel(false);solve=null;}
        Arrays.fill(owners,EMPTY);Arrays.fill(cache,null);materials.clear();center=EMPTY;changed=published=false;preview=0;
    }
    private SectionIrradiance(){}
}
