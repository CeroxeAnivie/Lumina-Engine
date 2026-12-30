package top.ceroxe.luminaengine.bridge;

import java.util.Arrays;
import java.util.IdentityHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import top.ceroxe.luminaengine.lighting.EmissionMaterials;
import top.ceroxe.rt.renderer.rtxpt.RtxptWorldAccess.BounceBrick;

/** Voxel properties only. Visibility, bounce integration and display all stay in D3D12. */
public final class NearDiffuse {
    private static final int SLOTS=75;
    private static final BounceBrick[] bricks=new BounceBrick[SLOTS];
    private static final IdentityHashMap<BlockState,Integer> colors=new IdentityHashMap<>();
    private static int cursor;
    private NearDiffuse(){}
    static void clear(){Arrays.fill(bricks,null);colors.clear();cursor=0;}
    static int slot(int x,int y,int z){return Math.floorMod(x,5)+5*Math.floorMod(z,5)+25*Math.floorMod(y,3);}
    static void invalidate(int x,int y,int z){
        int i=slot(x,y,z);if(bricks[i]!=null&&bricks[i].owns(x,y,z))bricks[i]=null;
    }
    static void invalidateColumn(int x,int z){
        for(int y=0;y<3;y++){
            int i=slot(x,y,z);
            if(bricks[i]!=null&&bricks[i].inColumn(x,z))bricks[i]=null;
        }
    }
    public static BounceBrick[] snapshot(ClientLevel level,CameraFrame eye){
        int x0=(int)Math.floor(eye.x()/16)-2,y0=(int)Math.floor(eye.y()/16)-1,z0=(int)Math.floor(eye.z()/16)-2;
        var active=new BounceBrick[SLOTS];int next=cursor;boolean updated=false;
        for(int j=0;j<SLOTS;j++){
            int k=(cursor+j+SLOTS/2)%SLOTS,x=x0+k%5,z=z0+k/5%5,y=y0+k/25,i=slot(x,y,z);
            if(bricks[i]==null||!bricks[i].owns(x,y,z)){
                if(updated)continue;
                bricks[i]=read(level,x,y,z);updated=true;next=(cursor+j+1)%SLOTS;
            }
            active[i]=bricks[i];
        }
        cursor=next;return active;
    }
    private static BounceBrick read(ClientLevel level,int sx,int sy,int sz){
        var chunk=level.getChunkSource().getChunkNow(sx,sz);
        if(chunk==null)return null;
        int index=level.getSectionIndexFromSectionY(sy);
        var section=index<0||index>=chunk.getSections().length?null:chunk.getSection(index);
        boolean blocks=section!=null&&!section.hasOnlyAir();
        var key=SectionPos.of(sx,sy,sz);var engine=level.getLightEngine();
        var sky=engine.getLayerListener(LightLayer.SKY).getDataLayerData(key);
        var lamp=engine.getLayerListener(LightLayer.BLOCK).getDataLayerData(key);
        var pos=new BlockPos.MutableBlockPos();int[] data=new int[4096];
        for(int z=0;z<16;z++)for(int x=0;x<16;x++){
            int implied=sky==null?level.getBrightness(LightLayer.SKY,pos.set(sx*16+x,sy*16,sz*16+z)):0;
            for(int y=0;y<16;y++){
                var state=blocks?section.getBlockState(x,y,z):null;
                int block=lamp==null?0:lamp.get(x,y,z),cell;
                if(state==null||state.isAir())cell=(((sky==null?implied:sky.get(x,y,z))<<4)|block)<<24;
                else{
                    cell=colors.computeIfAbsent(state,NearDiffuse::surface);
                    int tag=cell>>>24;if(tag==32||tag==48)cell|=block<<24;
                }
                data[x+16*z+256*y]=cell;
            }
        }
        return new BounceBrick(sx,sy,sz,data);
    }
    private static int surface(BlockState state){
        var emission=EmissionMaterials.block(state);var b=state.getBlock();
        if(emission.level()==0){
            var dye=b instanceof StainedGlassBlock glass?glass.getColor():b instanceof StainedGlassPaneBlock pane?pane.getColor():null;
            if(dye!=null)return ((OpticalBlockMaterials.isPane(state)?48:32)<<24)|SectionIrradiance.filter(state,dye.getTextureDiffuseColor());
        }
        if(state.isSolidRender()){
            var sprite=Minecraft.getInstance().getModelManager().getBlockStateModelSet().getParticleMaterial(state).sprite().contents();
            var image=((SpritePixels)(Object)sprite).luminaengine$image();
            int r=0,g=0,blue=0,n=0;
            for(int j=0;j<4;j++)for(int i=0;i<4;i++){
                int c=image.getPixel((2*i+1)*sprite.width()/8,(2*j+1)*sprite.height()/8);
                if((c>>>24)<128)continue;
                r+=c>>16&255;g+=c>>8&255;blue+=c&255;n++;
            }
            return n==0?1:(emission.level()<<24)|Math.max(2,r/n<<16|g/n<<8|blue/n);
        }
        return emission.level()==0?1:((128+emission.level())<<24)|Math.max(2,emission.rgb()&0xffffff);
    }
}
