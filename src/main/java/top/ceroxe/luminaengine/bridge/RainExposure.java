package top.ceroxe.luminaengine.bridge;

import top.ceroxe.luminaengine.RenderSettings;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.material.FogType;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;

/** Rain reaches the first exposed surface in each column, regardless of where the viewer stands. */
public final class RainExposure {
    private static final int SIDE=5, TILES=SIDE*SIDE, TILE_BYTES=16+256*2;
    private final ByteBuffer columns=ByteBuffer.allocateDirect(TILES*TILE_BYTES).order(ByteOrder.nativeOrder());
    private final BlockPos.MutableBlockPos pos=new BlockPos.MutableBlockPos();
    private ClientLevel world;
    private long lastTick=Long.MIN_VALUE;
    private int cursor;

    public int[] surfaceFrame(ClientLevel level,boolean cameraIntegrated){
        var mc=Minecraft.getInstance();var game=mc.gameRenderer.gameRenderState();var state=game.levelRenderState;
        var sky=state.skyRenderState;var camera=state.cameraRenderState;
        boolean air=WorldAtmosphere.airView();
        boolean ores=RenderSettings.CINEMATIC_ATMOSPHERE.enabled()&&RenderSettings.ORE_GLOW.enabled()&&(camera.fogType==FogType.ATMOSPHERIC||camera.fogType==FogType.NONE)&&!LiquidMedia.submerged();
        float rain=air&&RenderSettings.RAIN_SURFACE_FILM.enabled()?level.getRainLevel(1)*RenderSettings.WETNESS.factor():0;
        boolean raining=rain>.01f;
        var eye=camera.blockPos;
        if(world!=level){
            close(); world=level;
            for(int i=0;i<TILES;i++) columns.putInt(i*TILE_BYTES+8,0);
        }
        long tick=level.getGameTime();
        if(raining && lastTick!=tick){
            lastTick=tick;
            for(int i=0;i<2;i++){
                int cell=(cursor+12)%TILES;cursor=(cursor+1)%TILES;
                refresh((eye.getX()>>4)+cell%SIDE-2,(eye.getZ()>>4)+cell/SIDE-2);
            }
        }
        double ticks=state.gameTime+(double)mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
        boolean frozen=Boolean.getBoolean("luminaengine.freezePlantWind");
        double time=frozen?30:WeatherClock.PLANTS.time(ticks)*.05;
        int zenith=sky.skyColor;float y=(float)Math.cos(sky.sunAngle),glow=ores?RenderSettings.ORE_INTENSITY.factor():0;
        int[] frame=new int[20+(raining?TILES*TILE_BYTES/4:0)];
        int optics=(LiquidMedia.dielectricSurfaceEnabled()?1:0)|(RenderSettings.DIELECTRIC_REFINEMENT.enabled()?2:0)
                |(RenderSettings.SHADOW_RECONSTRUCTION.enabled()?4:0)|(RenderSettings.SHADOW_MOTION.enabled()?8:0);
        float[] values={-(float)Math.sin(sky.sunAngle),y,0,Math.clamp(y*3,0,1)*sky.rainBrightness,
                (zenith>>16&255)/255f,(zenith>>8&255)/255f,(zenith&255)/255f,air?1:0,
                (float)(time*.91%(2*Math.PI)),(float)(time*1.37%(2*Math.PI)),rain,(float)((frozen?30:ticks*.05)%256),
                OreVeins.VEIN_RADIANCE*glow,OreVeins.SPRITE_RADIANCE*glow,air?Math.clamp(-y*4,0,1)*(1-game.lightmapRenderState.nightVisionEffectIntensity):0,optics};
        for(int i=0;i<values.length;i++)frame[i]=Float.floatToIntBits(values[i]);
        var liquid=LiquidMedia.cameraExtinction(camera.fogData,cameraIntegrated);
        for(int i=0;i<4;i++)frame[16+i]=Float.floatToIntBits(liquid[i]);
        if(raining)columns.asIntBuffer().get(frame,20,frame.length-20);
        return frame;
    }
    private void refresh(int cx,int cz){
        int start=(Math.floorMod(cz,SIDE)*SIDE+Math.floorMod(cx,SIDE))*TILE_BYTES;
        var chunk=world.getChunkSource().getChunk(cx,cz,ChunkStatus.FULL,false);
        int valid=chunk!=null?1:0;
        columns.putInt(start,cx).putInt(start+4,cz).putInt(start+8,valid);
        if(chunk!=null)for(int z=0;z<16;z++)for(int x=0;x<16;x++){
            int top=chunk.getHeight(Heightmap.Types.MOTION_BLOCKING,x,z);
            pos.set(cx*16+x,top+1,cz*16+z);
            int height=world.getPrecipitationAt(pos)==Biome.Precipitation.RAIN?top+32768:0xffff;
            int offset=start+16+2*(z*16+x);short value=(short)height;
            columns.putShort(offset,value);
        }
    }
    public void close(){world=null;cursor=0;lastTick=Long.MIN_VALUE;}
}
