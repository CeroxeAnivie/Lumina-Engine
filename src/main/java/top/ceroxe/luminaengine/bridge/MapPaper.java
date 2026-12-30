package top.ceroxe.luminaengine.bridge;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.entity.state.ItemFrameRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import top.ceroxe.luminaengine.RenderSettings;
import top.ceroxe.luminaengine.RenderStatus;
import top.ceroxe.luminaengine.lighting.BlockLightIndex;
import top.ceroxe.luminaengine.lighting.ClientBlockLights;
import top.ceroxe.luminaengine.lighting.ClientDynamicLights;

/** Map ink is submitted as host text. Adjust its light coordinates, never the frame model. */
public final class MapPaper {
    private final ClientLevel level;
    private final Vec3 paper;
    private final Direction normal;
    private double best;

    private MapPaper(ClientLevel level,ItemFrameRenderState frame){
        this.level=level;normal=frame.direction;
        paper=new Vec3(frame.x,frame.y,frame.z).relative(normal,.08);
    }
    static int response(int block,double strength){
        return Math.max(block,Math.min(208,(int)Math.round(240*Math.sqrt(Math.clamp(57*strength,0.,1.)))));
    }
    private void consider(double x,double y,double z){
        double dx=x-paper.x,dy=y-paper.y,dz=z-paper.z,d2=dx*dx+dy*dy+dz*dz;
        if(d2<.01||d2>576||best>=1./57)return;
        double strength=(dx*normal.getStepX()+dy*normal.getStepY()+dz*normal.getStepZ())/(Math.sqrt(d2)*(d2+3));
        if(strength<=best)return;
        var light=new Vec3(x,y,z);
        var hit=level.clip(new ClipContext(paper,light,ClipContext.Block.VISUAL,ClipContext.Fluid.NONE,CollisionContext.empty()));
        if(hit.getType()==HitResult.Type.MISS||hit.getBlockPos().equals(BlockPos.containing(light)))best=strength;
    }
    public static int light(ItemFrameRenderState frame,int original){
        if(frame.isGlowFrame||frame.mapId==null||frame.distanceToCameraSq>1024||LightCoordsUtil.block(original)>=14
                ||!RenderSettings.LOCAL_LIGHTS.enabled()||!RenderSettings.LOCAL_DIFFUSE_FILL.enabled()
                ||RenderStatus.current().mode()!=RenderStatus.Mode.ACTIVE||!WorldAtmosphere.airView())return original;
        var level=Minecraft.getInstance().level;
        if(!ClientBlockLights.current(level))return original;
        var sample=new MapPaper(level,frame);
        var p=BlockPos.containing(sample.paper);int x=p.getX(),y=p.getY(),z=p.getZ();
        var bounds=new BlockLightIndex.SectionRange((x-24)>>4,(y-24)>>4,(z-24)>>4,(x+24)>>4,(y+24)>>4,(z+24)>>4);
        ClientBlockLights.index().visitLocal(bounds,(a,b,c,power)->{if(power>0)sample.consider(a+.5,b+.5,c+.5);});
        if(RenderSettings.DYNAMIC_LIGHTS.enabled())for(var lamp:ClientDynamicLights.currentSources())
            if(lamp.level()>0)sample.consider(lamp.x(),lamp.y(),lamp.z());
        return LightCoordsUtil.smoothPack(response(LightCoordsUtil.smoothBlock(original),sample.best),LightCoordsUtil.smoothSky(original));
    }
}
